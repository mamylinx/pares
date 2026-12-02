package com.pares.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pares.app.workspace.WorkspaceFilesystem
import com.pares.app.workspace.WorkspaceFolderBrowser
import java.io.File
import kotlinx.coroutines.launch

@Composable
internal fun AndroidFolderPickerDialog(
    initialPath: String,
    hasAllFilesAccess: Boolean,
    selectionEnabled: Boolean,
    onRequestAllFilesAccess: () -> Unit,
    onDismiss: () -> Unit,
    onSelect: (File) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var storageRoot by remember { mutableStateOf<File?>(null) }
    var currentDir by remember { mutableStateOf<File?>(null) }
    var subdirectories by remember { mutableStateOf<List<File>?>(null) }
    var browseError by remember { mutableStateOf<String?>(null) }
    var showNewFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var folderError by remember { mutableStateOf<String?>(null) }
    var creatingFolder by remember { mutableStateOf(false) }

    LaunchedEffect(initialPath, hasAllFilesAccess) {
        if (!hasAllFilesAccess) return@LaunchedEffect
        WorkspaceFolderBrowser.open(initialPath).fold(
            onSuccess = { location ->
                storageRoot = location.root
                currentDir = location.initial
            },
            onFailure = { browseError = it.message ?: "Could not open device storage" },
        )
    }

    val directory = currentDir
    val atStorageRoot = directory == storageRoot
    LaunchedEffect(directory, hasAllFilesAccess) {
        subdirectories = null
        if (!hasAllFilesAccess || directory == null) return@LaunchedEffect
        browseError = null
        WorkspaceFolderBrowser.list(directory).fold(
            onSuccess = { subdirectories = it },
            onFailure = { browseError = it.message ?: "Could not read this folder" },
        )
    }

    if (showNewFolder) {
        AlertDialog(
            onDismissRequest = { showNewFolder = false },
            title = { Text("New folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newFolderName,
                        onValueChange = {
                            newFolderName = it
                            folderError = null
                        },
                        label = { Text("Folder name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    folderError?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = directory != null && !creatingFolder,
                    onClick = {
                        val parent = directory ?: return@TextButton
                        val name = newFolderName
                        creatingFolder = true
                        scope.launch {
                            try {
                                WorkspaceFolderBrowser.create(parent, name).fold(
                                    onSuccess = {
                                        currentDir = it
                                        newFolderName = ""
                                        showNewFolder = false
                                    },
                                    onFailure = { folderError = it.message ?: "Could not create folder" },
                                )
                            } finally {
                                creatingFolder = false
                            }
                        }
                    },
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolder = false }) { Text("Cancel") }
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose sync folder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = if (directory == null || atStorageRoot) "Device storage"
                    else WorkspaceFilesystem.displayRoot(directory.absolutePath),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (!hasAllFilesAccess) {
                    Text(
                        "Grant All Files Access to browse device folders.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onRequestAllFilesAccess) {
                        Text("Grant All Files Access")
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = directory?.parentFile != null && !atStorageRoot,
                            onClick = { currentDir = directory?.parentFile },
                        ) {
                            Text("Up")
                        }
                        OutlinedButton(
                            enabled = directory != null,
                            onClick = {
                                newFolderName = ""
                                folderError = null
                                showNewFolder = true
                            },
                        ) {
                            Text("New folder")
                        }
                    }
                    val folders = subdirectories
                    if (browseError != null) {
                        Text(browseError.orEmpty(), color = MaterialTheme.colorScheme.error)
                    } else if (folders == null) {
                        Text("Loading folders…", style = MaterialTheme.typography.bodySmall)
                    } else if (folders.isEmpty()) {
                        Text("No subfolders here.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxWidth().height(240.dp)) {
                            items(folders, key = { it.absolutePath }) { dir ->
                                Text(
                                    text = dir.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { currentDir = dir }
                                        .padding(vertical = 10.dp, horizontal = 4.dp),
                                )
                            }
                        }
                    }
                    if (atStorageRoot) {
                        Text(
                            "Open or create a subfolder to use for sync.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selectionEnabled && hasAllFilesAccess && directory != null &&
                    !atStorageRoot && browseError == null,
                onClick = { directory?.let(onSelect) },
            ) {
                Text("Use this folder")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
