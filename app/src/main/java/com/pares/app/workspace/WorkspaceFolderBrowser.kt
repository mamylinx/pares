package com.pares.app.workspace

import android.os.Environment
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class WorkspaceFolderLocation(val root: File, val initial: File)

internal object WorkspaceFolderBrowser {
    suspend fun open(initialPath: String): Result<WorkspaceFolderLocation> = withContext(Dispatchers.IO) {
        runCatching {
            val root = Environment.getExternalStorageDirectory().canonicalFile
            val candidate = WorkspaceFilesystem.resolveRoot(initialPath).canonicalFile
            WorkspaceFolderLocation(root, if (candidate.isDirectory) candidate else root)
        }
    }

    suspend fun list(directory: File): Result<List<File>> = withContext(Dispatchers.IO) {
        runCatching {
            directory.listFiles { entry -> entry.isDirectory && !entry.name.startsWith(".") }
                ?.map(File::getCanonicalFile)
                ?.distinct()
                ?.sortedBy { it.name.lowercase() }
                ?: error("Could not read this folder")
        }
    }

    suspend fun create(directory: File, name: String): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = name.trim()
            require(workspaceName(trimmed) && !trimmed.startsWith(".")) { "Enter a valid folder name" }
            val target = File(directory, trimmed)
            check(!target.exists()) { "That name already exists" }
            check(target.mkdir()) { "Could not create folder" }
            target.canonicalFile
        }
    }
}
