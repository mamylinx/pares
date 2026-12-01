package com.pares.app

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.pares.app.model.PairingConfig
import com.pares.app.workspace.WorkspaceChoice
import com.pares.app.workspace.WorkspaceFilesystem
import com.pares.app.workspace.WorkspaceResolution
import com.pares.app.workspace.WorkspaceSide
import com.pares.app.workspace.WorkspaceStep
import com.pares.app.workspace.WorkspaceStore
import com.pares.app.workspace.WorkspaceTransfer
import java.io.File
import java.nio.file.Files

/** Exercises real storage and packaged binaries against a disposable, fixture-backed receiver. */
class WorkspaceSmoke : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun onStart() {
        val result = runCatching { verifyWorkspace() }
        val report = Bundle().apply {
            putString("result", result.exceptionOrNull()?.stackTraceToString() ?: "Workspace smoke passed")
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }

    private fun verifyWorkspace() {
        val config = PairingConfig(
            host = required("host"),
            port = required("port").toInt(),
            inboxUser = required("user"),
            inboxKeyPath = required("key"),
        )
        val sshHome = File(required("sshHome"))
        val lib = File(targetContext.applicationInfo.nativeLibraryDir)
        val testRoot = Files.createTempDirectory(checkNotNull(targetContext.getExternalFilesDir(null)).toPath(), "workspace-smoke-").toFile()
        try {
            val root = File(testRoot, "Work").apply { mkdir() }
            val store = WorkspaceStore(File(sshHome, "smoke.json"))
            val transfer = WorkspaceTransfer(config, File(lib, "libdbclient.so"), File(lib, "librsync.so"), sshHome, { false }, root)
            transfer.verify(store)
            File(root, "phone.txt").writeText("new from Android")
            File(root, "conflict.txt").writeText("Android version")
            File(root, "type").writeText("Android file")
            var state = transfer.run(store)
            check(File(root, "linux.txt").readText() == "new from Linux")
            check(state.reviews.map { it.path }.toSet() == setOf("conflict.txt", "type"))
            var conflict = state.reviews.single { it.path == "conflict.txt" }
            File(root, "conflict.txt").writeText("changed while review was open")
            check(runCatching {
                transfer.run(store, WorkspaceResolution(conflict, WorkspaceChoice.OVERWRITE, WorkspaceSide.LINUX))
            }.isFailure)
            check(File(root, "conflict.txt").readText() == "changed while review was open")
            File(root, "conflict.txt").writeText("Android version")
            conflict = transfer.run(store).reviews.single { it.path == "conflict.txt" }
            state = transfer.run(store, WorkspaceResolution(conflict, WorkspaceChoice.RENAME, WorkspaceSide.ANDROID, "conflict (Android).txt"))
            check(File(root, "conflict.txt").readText() == "Linux version")
            check(File(root, "conflict (Android).txt").readText() == "Android version")
            conflict = state.reviews.single { it.path == "type" }
            state = transfer.run(store, WorkspaceResolution(conflict, WorkspaceChoice.OVERWRITE, WorkspaceSide.LINUX))
            check(File(root, "type/empty").isDirectory && state.reviews.isEmpty())
            File(root, "phone.txt").writeText("updated from Android")
            check(transfer.run(store).reviews.isEmpty())
            check(File(root, "linux.txt").delete())
            state = transfer.run(store)
            check(state.reviews.isEmpty())
            check(File(root, "linux.txt").readText() == "new from Linux")

            val stopped = "a".repeat(32)
            val previous = store.load()
            val original = File(root, "linux.txt")
            val identity = previous.common.getValue("linux.txt")
            store.save(previous.copy(pending = listOf(
                WorkspaceStep(stopped, WorkspaceSide.ANDROID, "linux.txt", identity, null, null),
            )))
            val work = WorkspaceFilesystem.workArea(File(config.inboxKeyPath), root)
            val recovery = File(work, "recovery/$stopped").apply { parentFile?.mkdirs() }
            WorkspaceFilesystem.renameNew(original, recovery)
            check(transfer.recoverAndStop(store).pending.isEmpty())
            check(original.readText() == "new from Linux")
        } finally {
            testRoot.deleteRecursively()
        }
    }

    private fun required(name: String): String = checkNotNull(arguments.getString(name)) { "Missing $name" }
}
