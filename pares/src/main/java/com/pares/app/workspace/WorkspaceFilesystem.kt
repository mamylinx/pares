package com.pares.app.workspace

import android.os.Environment
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import org.json.JSONObject

internal object WorkspaceFilesystem {
    const val MAX_INVENTORY_DEPTH = 64
    const val MAX_INVENTORY_ENTRIES = 10_000

    /** The shared storage volume that contains user-visible folders. */
    val storageRoot: File get() = Environment.getExternalStorageDirectory()

    /**
     * The platform's default workspace root. Only UI and setup boundaries use
     * this convenience; transfer logic always receives an explicit root.
     */
    val defaultRoot: File get() = File(storageRoot, "Documents/pares")

    fun resolveRoot(path: String?): File =
        if (path.isNullOrBlank()) defaultRoot else File(path)

    fun isStorageRoot(folder: File): Boolean = folder.canonicalFile == storageRoot.canonicalFile

    fun displayRoot(path: String?): String {
        val target = resolveRoot(path)
        val ext = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val abs = target.absolutePath
        return if (abs.startsWith("$ext/")) abs.removePrefix("$ext/") else abs
    }

    init { System.loadLibrary("pares_fs") }

    private external fun renameNoReplace(source: ByteArray, destination: ByteArray): Int

    fun renameNew(from: File, to: File) {
        val error = renameNoReplace(from.absolutePath.toByteArray() + 0.toByte(), to.absolutePath.toByteArray() + 0.toByte())
        if (error != 0) throw IOException("Safe publication failed: ${Os.strerror(error)}")
    }

    fun device(folder: File): Long = Os.stat(folder.path).st_dev

    fun rootIdentity(folder: File): String {
        check(Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS) && folder.canonicalFile == folder.absoluteFile) {
            "Android sync folder is missing or has changed"
        }
        val stat = Os.stat(folder.path)
        return "${stat.st_dev}:${stat.st_ino}"
    }

    fun workArea(keyFile: File, folder: File): File {
        val id = keyFile.name
        check(id.matches(Regex("[a-f0-9-]{36}"))) { "Invalid workspace pairing identity" }
        val work = File(folder.parentFile, ".pares-workspace/$id")
        check((work.isDirectory || work.mkdirs()) && work.canonicalFile == work.absoluteFile) {
            "Cannot open private workspace recovery"
        }
        check(Os.stat(work.path).st_dev == Os.stat(folder.path).st_dev) { "Recovery must share the sync filesystem" }
        return work
    }

    fun checkPublication(work: File) {
        val probe = Files.createTempDirectory(work.toPath(), "check-").toFile()
        try {
            val first = File(probe, "first").apply { writeText("first") }
            val second = File(probe, "second").apply { writeText("second") }
            val error = renameNoReplace(first.absolutePath.toByteArray() + 0.toByte(), second.absolutePath.toByteArray() + 0.toByte())
            check(error == OsConstants.EEXIST && first.readText() == "first" && second.readText() == "second") {
                "Android storage cannot prevent replacement of an occupied path"
            }
            renameNew(first, File(probe, "new"))
            check(first.mkdir())
            renameNew(first, File(probe, "folder"))
        } finally {
            probe.deleteRecursively()
        }
    }

    fun pathUnder(root: File, relative: String): File {
        val parts = relative.split('/')
        check(relative.toByteArray().size <= 4096 && parts.all(::workspaceName)) { "Unsupported sync path" }
        var parent = root
        for (part in parts.dropLast(1)) {
            parent = File(parent, part)
            check(Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS)) { "Sync parent folder changed" }
            check(Os.stat(parent.path).st_dev == Os.stat(root.path).st_dev) { "Path crosses a filesystem boundary" }
        }
        return File(parent, parts.last())
    }

    fun observed(file: File, device: Long): String? =
        if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) null else inventory(file, device).getValue("")

    fun inventory(root: File, device: Long): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var count = 0
        fun visit(file: File, relative: String, depth: Int): String {
            check(depth <= MAX_INVENTORY_DEPTH && ++count <= MAX_INVENTORY_ENTRIES) {
                "The sync tree exceeds the inventory limit"
            }
            val path = file.toPath()
            val before = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            val stat = Os.lstat(file.path)
            check(stat.st_dev == device) { "The sync tree crosses a filesystem boundary" }
            val hash = MessageDigest.getInstance("SHA-256")
            val prefix = when {
                before.isRegularFile && stat.st_nlink == 1L -> {
                    file.inputStream().buffered().use { stream ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            val countRead = stream.read(buffer)
                            if (countRead < 0) break
                            hash.update(buffer, 0, countRead)
                        }
                    }
                    "f:"
                }
                before.isDirectory -> {
                    val children = checkNotNull(file.listFiles()) { "Could not read a sync directory" }
                        .sortedWith { first, second -> compareUtf8(first.name, second.name) }
                    for (child in children) {
                        val name = child.name
                        check(workspaceName(name)) { "Unsupported name in Android sync folder" }
                        val childPath = if (relative.isEmpty()) name else "$relative/$name"
                        val identity = visit(child, childPath, depth + 1)
                        hash.update("$name\u0000$identity\n".toByteArray())
                    }
                    "d:"
                }
                else -> error("Sync supports ordinary files and folders")
            }
            val after = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(before.lastModifiedTime() == after.lastModifiedTime() && before.fileKey() == after.fileKey() &&
                before.size() == after.size() && before.isDirectory == after.isDirectory
            ) { "A sync item changed during inventory" }
            return (prefix + hash.digest().joinToString("") { "%02x".format(it) }).also { result[relative] = it }
        }
        visit(root, "", 0)
        return result
    }

    private fun compareUtf8(left: String, right: String): Int {
        val a = left.toByteArray()
        val b = right.toByteArray()
        for (i in 0 until minOf(a.size, b.size)) {
            val diff = (a[i].toInt() and 255) - (b[i].toInt() and 255)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    fun partialArgument(): String = "--partial-dir=$WORKSPACE_PARTIAL_DIR"

    fun publish(step: WorkspaceStep, target: File, stage: File, backup: File, device: Long) {
        fun identity(file: File) = observed(file, device)
        val current = identity(target)
        val saved = identity(backup)
        if (current == step.after && (step.before == null || saved == step.before)) return
        check(current == step.before || (current == null && saved == step.before)) {
            "Android destination changed. Existing copies were kept."
        }
        if (step.after != null) check(identity(stage) == step.after) { "Staged item failed verification" }
        if (step.before != null && current == step.before) {
            check(saved == null) { "Android operation already has a recovery copy" }
            val metadata = AtomicFile(File(backup.parentFile, "${step.id}.json"))
            val stream = metadata.startWrite()
            try {
                stream.write(JSONObject().put("path", step.path).put("before", step.before).toString().toByteArray())
                metadata.finishWrite(stream)
            } catch (error: Exception) {
                metadata.failWrite(stream)
                throw error
            }
            renameNew(target, backup)
            if (identity(backup) != step.before) {
                if (identity(target) == null) renameNew(backup, target)
                error("Android destination changed during publication")
            }
        }
        if (step.after != null) {
            try {
                renameNew(stage, target)
            } catch (error: IOException) {
                if (step.before != null && identity(target) == null && identity(backup) == step.before) {
                    renameNew(backup, target)
                }
                throw error
            }
        }
        check(identity(target) == step.after) { "Android publication needs recovery" }
    }
}
