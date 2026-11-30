package com.pares.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.pares.app.workspace.WorkspaceChoice
import com.pares.app.workspace.WorkspaceReview
import com.pares.app.workspace.WorkspaceSide
import com.pares.app.workspace.workspaceName
import java.io.File

@Composable
internal fun WorkspaceReviewDialog(
    review: WorkspaceReview,
    onDismiss: () -> Unit,
    onApply: (WorkspaceChoice, WorkspaceSide, String?) -> Unit,
) {
    val surviving = if (review.android != null) WorkspaceSide.ANDROID else WorkspaceSide.LINUX
    var side by remember(review) { mutableStateOf(surviving) }
    var choice by remember(review) { mutableStateOf<WorkspaceChoice?>(null) }
    val originalName = review.path.substringAfterLast('/')
    var name by remember(review, side) { mutableStateOf(
        originalName.substringBeforeLast('.', originalName) + " (" +
            (if (side == WorkspaceSide.ANDROID) "Android" else "Linux") + ")" +
            if ('.' in originalName && !originalName.startsWith('.')) "." + originalName.substringAfterLast('.') else "",
    ) }
    val alias = review.reason.startsWith("Name collides")
    val selected = choice
    val source = if (side == WorkspaceSide.ANDROID) "Android" else "Linux"
    val destination = if (side == WorkspaceSide.ANDROID) "Linux" else "Android"
    fun version(identity: String?): String = when {
        identity == null -> "Missing"
        identity.startsWith("d:") -> "Folder · ${identity.substringAfter(':').take(8)}"
        else -> "File · ${identity.substringAfter(':').take(8)}"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(review.path) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(review.reason)
                Text("Android: ${version(review.android)}")
                Text("Linux: ${version(review.linux)}")
                if (alias) {
                    Text("Rename the colliding item on either device, then sync again.")
                } else if (review.missing) {
                    TextButton(onClick = { choice = WorkspaceChoice.RESTORE }) { Text("Restore missing copy") }
                    TextButton(onClick = { choice = WorkspaceChoice.REMOVE }) { Text("Move surviving copy to recovery") }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { side = WorkspaceSide.ANDROID }, enabled = side != WorkspaceSide.ANDROID) {
                            Text("Android")
                        }
                        OutlinedButton(onClick = { side = WorkspaceSide.LINUX }, enabled = side != WorkspaceSide.LINUX) {
                            Text("Linux")
                        }
                    }
                    TextButton(onClick = { choice = WorkspaceChoice.OVERWRITE }) { Text("Overwrite with $source") }
                    TextButton(onClick = { choice = WorkspaceChoice.RENAME }) { Text("Rename $source version") }
                }
                when (selected) {
                    WorkspaceChoice.OVERWRITE -> Text("Replace the $destination item and keep its prior version in recovery.")
                    WorkspaceChoice.RESTORE -> Text("Copy the surviving $source item to $destination.")
                    WorkspaceChoice.REMOVE -> Text("Both devices will lack this path. The $source copy will be in recovery.")
                    WorkspaceChoice.RENAME -> OutlinedTextField(
                        value = name, onValueChange = { name = it }, label = { Text("New name on both devices") }, singleLine = true,
                    )
                    null -> Unit
                }
            }
        },
        confirmButton = {
            if (selected != null) {
                TextButton(
                    enabled = selected != WorkspaceChoice.RENAME || workspaceName(name),
                    onClick = { onApply(selected, side, if (selected == WorkspaceChoice.RENAME) name else null) },
                ) { Text("Apply") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Skip for now") } },
    )
}
