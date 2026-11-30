package com.ppsync.app

import android.os.Environment
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal object WorkspaceFilesystem {
    val root: File get() = File(Environment.getExternalStorageDirectory(), "Documents/pp_sync")
    private const val partials = ".pp-sync-partials"

    fun resolveRoot(path: String?): File =
        if (path.isNullOrBlank()) root else File(path)

    fun displayRoot(path: String?): String {
        val target = resolveRoot(path)
        val ext = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val abs = target.absolutePath
        return if (abs.startsWith("$ext/")) abs.removePrefix("$ext/") else abs
    }

    init { System.loadLibrary("pp_sync_fs") }

    private external fun renameNoReplace(source: ByteArray, destination: ByteArray): Int

    fun renameNew(from: File, to: File) {
        val error = renameNoReplace(from.absolutePath.toByteArray() + 0.toByte(), to.absolutePath.toByteArray() + 0.toByte())
        if (error != 0) throw IOException("Safe publication failed: ${Os.strerror(error)}")
    }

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
        val work = File(folder.parentFile, ".pp-sync-workspace/$id")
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
            check(depth <= 64 && ++count <= 10001) { "The sync tree exceeds the inventory limit" }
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

    fun partialArgument(): String = "--partial-dir=$partials"
}

internal class WorkspaceTransfer(
    private val config: PairingConfig,
    private val ssh: File,
    private val rsync: File,
    private val sshHome: File,
    private val wifiLost: () -> Boolean,
    private val root: File = WorkspaceFilesystem.root,
) {
    private val device: Long get() = Os.stat(root.path).st_dev
    private val transport = listOf(
        ssh.absolutePath, "-o", "BatchMode=yes", "-i", config.inboxKeyPath,
        "-p", config.port.toString(), "-l", config.inboxUser,
    )

    fun verify(store: WorkspaceStore): WorkspaceState {
        check(root.isDirectory || root.mkdirs()) { "Could not create ${WorkspaceFilesystem.displayRoot(root.absolutePath)}" }
        val local = WorkspaceFilesystem.rootIdentity(root)
        val work = WorkspaceFilesystem.workArea(File(config.inboxKeyPath), root)
        WorkspaceFilesystem.checkPublication(work)
        val response = control("hello")
        check(response.getInt("version") == 1) { "Linux workspace protocol is incompatible" }
        val remote = response.getString("root")
        val verification = WorkspaceState(local, remote)
        // Check both data directions using a temporary Linux snapshot outside the live root.
        val token = token()
        val probe = File(work, "verify-$token").apply { mkdir() }
        try {
            val content = "pp_sync workspace probe v1"
            control("probe", JSONObject().put("id", token))
            val upload = File(probe, "item").apply { writeText(content) }
            transfer(token, upload, upload = true)
            control("probe_commit", JSONObject().put("id", token))
            check(upload.delete())
            transfer(token, probe, upload = false)
            check(upload.readText() == content) { "Workspace round-trip verification failed" }
        } finally {
            runCatching { finish(token) }
            probe.deleteRecursively()
        }
        inventories(verification)
        if (store.exists()) {
            val state = store.load()
            check(state.localRoot == local && state.remoteRoot == remote) { "Workspace roots changed" }
            return state
        }
        store.save(verification)
        return verification
    }

    fun run(
        store: WorkspaceStore,
        resolution: Triple<WorkspaceReview, WorkspaceChoice, Pair<WorkspaceSide, String?>>? = null,
    ): WorkspaceState {
        var state = store.load()
        val work = WorkspaceFilesystem.workArea(File(config.inboxKeyPath), root)
        fun recover() {
            for (step in state.pending.toList()) {
                apply(step, state, work)
                val local = WorkspaceFilesystem.pathUnder(root, step.path)
                val matched = remoteIdentity(state, step.path) == step.after &&
                    WorkspaceFilesystem.observed(local, device) == step.after
                val common = if (matched) {
                    val next = state.common.filterKeys { it != step.path && !it.startsWith("${step.path}/") }.toMutableMap()
                    if (step.after != null) {
                        for ((path, identity) in WorkspaceFilesystem.inventory(local, device)) {
                            next[if (path.isEmpty()) step.path else "${step.path}/$path"] = identity
                        }
                        check(next[step.path] == step.after) { "The shared path changed during verification" }
                    }
                    next
                } else {
                    state.common
                }
                state = state.copy(common = common, pending = state.pending.drop(1))
                store.save(state)
                runCatching { finish(step.id) }
                File(work, "operations/${step.id}").deleteRecursively()
            }
        }
        if (state.pending.isNotEmpty()) {
            inventories(state)
            recover()
        }
        var (android, linux) = inventories(state)
        if (resolution != null) {
            val (review, action, selection) = resolution
            val (side, name) = selection
            val plan = workspacePlan(android, linux, state.common)
            state = state.copy(common = plan.common, reviews = plan.reviews)
            store.save(state)
            check(review in plan.reviews) { "This conflict changed. Review the updated versions." }
            check(!review.reason.startsWith("Name collides")) { "Rename the conflicting name on its device, then sync again" }
            val steps = decision(review, action, side, name, android, linux)
            state = state.copy(pending = steps)
            store.save(state)
            recover()
            val scans = inventories(state)
            android = scans.first
            linux = scans.second
        }
        val plan = workspacePlan(android, linux, state.common)
        state = state.copy(common = plan.common, reviews = plan.reviews)
        store.save(state)
        if (plan.copies.isEmpty()) return state
        for (copy in plan.copies) {
            val step = WorkspaceStep(token(), other(copy.from), copy.path, copy.before, copy.identity, copy.path)
            state = state.copy(pending = listOf(step))
            store.save(state)
            recover()
        }
        val (finalAndroid, finalLinux) = inventories(state)
        val finalPlan = workspacePlan(finalAndroid, finalLinux, state.common)
        return state.copy(common = finalPlan.common, reviews = finalPlan.reviews).also(store::save)
    }

    fun recoverAndStop(store: WorkspaceStore): WorkspaceState {
        var state = store.load()
        inventories(state)
        val work = WorkspaceFilesystem.workArea(File(config.inboxKeyPath), root)
        for (step in state.pending.toList()) {
            if (step.destination == WorkspaceSide.ANDROID) {
                val target = WorkspaceFilesystem.pathUnder(root, step.path)
                val backup = File(work, "recovery/${step.id}")
                if (WorkspaceFilesystem.observed(target, device) == null && WorkspaceFilesystem.observed(backup, device) != null) {
                    WorkspaceFilesystem.renameNew(backup, target)
                }
            }
            control("cancel", JSONObject().put("id", step.id))
            state = state.copy(pending = state.pending.drop(1))
            store.save(state)
            File(work, "operations/${step.id}").deleteRecursively()
        }
        val (android, linux) = inventories(state)
        val refreshed = workspacePlan(android, linux, state.common)
        return state.copy(common = refreshed.common, reviews = refreshed.reviews).also(store::save)
    }

    private fun decision(
        review: WorkspaceReview,
        action: WorkspaceChoice,
        side: WorkspaceSide,
        name: String?,
        android: Map<String, String>,
        linux: Map<String, String>,
    ): List<WorkspaceStep> {
        val selected = if (side == WorkspaceSide.ANDROID) review.android else review.linux
        val opposite = if (side == WorkspaceSide.ANDROID) review.linux else review.android
        checkNotNull(selected) { "Choose the device with the surviving item" }
        return when (action) {
            WorkspaceChoice.OVERWRITE, WorkspaceChoice.RESTORE -> listOf(
                WorkspaceStep(token(), other(side), review.path, opposite, selected, review.path),
            )
            WorkspaceChoice.REMOVE -> {
                check(review.missing)
                listOf(WorkspaceStep(token(), side, review.path, selected, null, null))
            }
            WorkspaceChoice.RENAME -> {
                checkNotNull(opposite)
                require(name != null && workspaceName(name)) { "Enter a name valid on both devices" }
                val parent = review.path.substringBeforeLast('/', "")
                val newPath = if (parent.isEmpty()) name else "$parent/$name"
                check((android.keys + linux.keys).none { workspaceFold(it) == workspaceFold(newPath) }) {
                    "That name is already in use"
                }
                listOf(
                    WorkspaceStep(token(), other(side), newPath, null, selected, review.path),
                    WorkspaceStep(token(), side, newPath, null, selected, newPath),
                    WorkspaceStep(token(), side, review.path, selected, opposite, review.path),
                )
            }
        }
    }

    private fun inventories(state: WorkspaceState): Pair<Map<String, String>, Map<String, String>> {
        check(WorkspaceFilesystem.rootIdentity(root) == state.localRoot) { "Android workspace folder changed" }
        val remote = control("inventory")
        check(remote.getString("root") == state.remoteRoot) { "Linux workspace folder changed" }
        val json = remote.getJSONObject("entries")
        val linux = json.keys().asSequence().associateWith(json::getString)
        val android = WorkspaceFilesystem.inventory(root, device).filterKeys { it.isNotEmpty() }
        return android to linux
    }

    private fun remoteIdentity(state: WorkspaceState, path: String): String? {
        val response = control("fingerprint", JSONObject().put("path", path))
        check(response.getString("root") == state.remoteRoot) { "Linux workspace folder changed" }
        return response.optString("value").takeUnless { response.isNull("value") }
    }

    private fun apply(step: WorkspaceStep, state: WorkspaceState, work: File) {
        val local = step.destination == WorkspaceSide.ANDROID
        val localPath = WorkspaceFilesystem.pathUnder(root, if (local) step.path else step.sourcePath ?: step.path)
        val stage = File(work, "operations/${step.id}").apply {
            check((isDirectory || mkdirs()) && canonicalFile == absoluteFile) { "Cannot open transfer staging" }
        }
        val payload = File(stage, "item")
        val backup = File(work, "recovery/${step.id}").apply { parentFile?.mkdirs() }
        val request = JSONObject().put("id", step.id)
        if (local) {
            val current = WorkspaceFilesystem.observed(localPath, device)
            if (current == step.after && (step.before == null || WorkspaceFilesystem.observed(backup, device) == step.before)) return
            if (step.after != null && WorkspaceFilesystem.observed(payload, device) != step.after) {
                control("read", request.put("path", step.sourcePath).put("before", step.after))
                transfer(step.id, stage, upload = false)
            }
            if (step.after != null) {
                check(remoteIdentity(state, checkNotNull(step.sourcePath)) == step.after) { "The Linux source changed" }
            } else {
                check(remoteIdentity(state, step.path) == null) { "The missing Linux item reappeared" }
            }
            publishLocal(step, localPath, payload, backup)
        } else {
            val details = request.put("path", step.path)
                .put("before", step.before ?: JSONObject.NULL).put("after", step.after ?: JSONObject.NULL)
            val staged = control(if (step.after == null) "remove" else "write", details)
            if (!staged.optBoolean("committed") && step.after != null) {
                check(WorkspaceFilesystem.observed(localPath, device) == step.after) { "The Android source changed" }
                val snapshot = File(stage, "item")
                if (WorkspaceFilesystem.observed(snapshot, device) != step.after) {
                    snapshot.deleteRecursively()
                    check(localPath.copyRecursively(snapshot)) { "Could not stage the Android source" }
                }
                check(WorkspaceFilesystem.observed(snapshot, device) == step.after) { "The Android source changed during staging" }
                transfer(step.id, snapshot, upload = true)
                check(WorkspaceFilesystem.observed(localPath, device) == step.after) { "The Android source changed" }
            } else if (!staged.optBoolean("committed")) {
                check(WorkspaceFilesystem.observed(localPath, device) == null) { "The missing Android item reappeared" }
            }
            control("commit", request)
        }
        stage.deleteRecursively()
    }

    private fun publishLocal(step: WorkspaceStep, target: File, stage: File, backup: File) {
        fun identity(file: File) = WorkspaceFilesystem.observed(file, device)
        val current = identity(target)
        val saved = identity(backup)
        if (current == step.after && (step.before == null || saved == step.before)) return
        check(current == step.before || (current == null && saved == step.before)) {
            "Android destination changed. Existing copies were kept."
        }
        if (step.after != null) check(identity(stage) == step.after) { "Staged item failed verification" }
        if (step.before != null && current == step.before) {
            check(saved == null) { "Android operation already has a recovery copy" }
            val metadata = android.util.AtomicFile(File(backup.parentFile, "${step.id}.json"))
            val stream = metadata.startWrite()
            try {
                stream.write(JSONObject().put("path", step.path).put("before", step.before).toString().toByteArray())
                metadata.finishWrite(stream)
            } catch (error: Exception) {
                metadata.failWrite(stream)
                throw error
            }
            WorkspaceFilesystem.renameNew(target, backup)
            if (identity(backup) != step.before) {
                if (identity(target) == null) WorkspaceFilesystem.renameNew(backup, target)
                error("Android destination changed during publication")
            }
        }
        if (step.after != null) {
            try {
                WorkspaceFilesystem.renameNew(stage, target)
            } catch (error: IOException) {
                if (step.before != null && identity(target) == null && identity(backup) == step.before) {
                    WorkspaceFilesystem.renameNew(backup, target)
                }
                throw error
            }
        }
        check(identity(target) == step.after) { "Android publication needs recovery" }
    }

    private fun finish(id: String) {
        control("finish", JSONObject().put("id", id))
    }

    private fun control(action: String, request: JSONObject = JSONObject()): JSONObject {
        val response = JSONObject(command(transport + listOf(config.host, "pp-sync-workspace-v1"), request.put("action", action).toString()))
        check(response.getBoolean("ok")) { response.optString("error", "Linux workspace operation failed") }
        return response
    }

    private fun transfer(id: String, path: File, upload: Boolean) {
        val shell = transport.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
        val remote = "${config.host}::stage$id/"
        val endpoints = if (upload) listOf(path.absolutePath, remote) else listOf(remote + "item", path.absolutePath + "/")
        command(listOf(rsync.absolutePath, "-r", "--checksum", "--fsync", WorkspaceFilesystem.partialArgument(), "-e", shell) + endpoints)
    }

    private fun command(args: List<String>, input: String? = null): String {
        check(!wifiLost()) { "Wi-Fi disconnected" }
        val process = ProcessBuilder(args).apply { environment()["HOME"] = sshHome.absolutePath }.start()
        val stderr = StringBuilder()
        val errors = thread(isDaemon = true) {
            runCatching {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach {
                        stderr.appendLine(it)
                        if (stderr.length > 1400) stderr.delete(0, stderr.length - 1400)
                    }
                }
            }
        }
        val stdout = java.io.ByteArrayOutputStream()
        val output = thread(isDaemon = true) {
            runCatching {
                process.inputStream.use { stream ->
                    val bytes = ByteArray(8192)
                    while (true) {
                        val n = stream.read(bytes)
                        if (n < 0) break
                        if (stdout.size() + n > 16 * 1024 * 1024) {
                            process.destroyForcibly()
                            break
                        }
                        stdout.write(bytes, 0, n)
                    }
                }
            }
        }
        try {
            if (input != null) process.outputStream.bufferedWriter().use { it.write(input) }
            else process.outputStream.close()
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                check(!wifiLost()) { "Wi-Fi disconnected" }
                check(System.nanoTime() < deadline) { "Workspace operation timed out" }
            }
            output.join(2000)
            errors.join(2000)
            check(!output.isAlive && !errors.isAlive) { "Workspace command did not close its streams" }
            check(process.exitValue() == 0) { stderr.toString().trim().ifEmpty { "Workspace transport failed" } }
            return stdout.toString(Charsets.UTF_8.name())
        } finally {
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }

    private fun token(): String = UUID.randomUUID().toString().replace("-", "")
    private fun other(side: WorkspaceSide) = if (side == WorkspaceSide.ANDROID) WorkspaceSide.LINUX else WorkspaceSide.ANDROID
}
