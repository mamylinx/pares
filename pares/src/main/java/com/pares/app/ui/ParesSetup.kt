package com.pares.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.pares.app.model.PairingConfig
import com.pares.app.workspace.WorkspaceFilesystem

internal enum class SetupSection {
    Heading, Pairing, Network, Workstation, Folder, Security,
}

@Composable
internal fun PairingCard(
    pairing: PairingConfig,
    hasStorage: Boolean,
    hasPermissions: Boolean,
    onStorage: () -> Unit,
    onPermissions: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val palette = LocalSyncPalette.current
    val paired = pairing.isConfigured
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = if (paired) palette.successContainer else scheme.secondaryContainer,
        contentColor = if (paired) palette.onSuccessContainer else scheme.onSecondaryContainer,
    ) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                IconTile(
                    SyncIcon.Shield,
                    container = if (paired) palette.successEmphasis else LocalContentColor.current.copy(alpha = 0.12f),
                    content = LocalContentColor.current,
                    size = 48.dp,
                    iconSize = 24.dp,
                    radius = 18.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        if (paired) "Paired with your workstation" else "Pair with your workstation",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        if (paired) "${pairing.inboxUser}@${pairing.host}" else "Set up access to the shared folder on Linux.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PairingPermissionButton("Storage", hasStorage, onStorage, Modifier.weight(1f))
                PairingPermissionButton("Permissions", hasPermissions, onPermissions, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PairingPermissionButton(label: String, granted: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val content = LocalContentColor.current
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.semantics { stateDescription = if (granted) "Granted" else "Required" },
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = content),
        border = BorderStroke(1.dp, content.copy(alpha = 0.33f)),
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 8.dp),
    ) {
        ButtonLabel(if (granted) SyncIcon.Check else SyncIcon.Attention, label)
    }
}

@Composable
internal fun SetupSectionBlock(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(title)
        content()
    }
}

@Composable
internal fun SetupForm(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
internal fun SetupFolderCard(folder: String, enabled: Boolean, onChoose: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconTile(SyncIcon.Folder)
            Column(Modifier.weight(1f)) {
                Text(WorkspaceFilesystem.resolveRoot(folder).name, style = MaterialTheme.typography.titleSmall)
                Text(
                    WorkspaceFilesystem.displayRoot(folder),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalButton(onClick = onChoose, enabled = enabled) { Text("Choose") }
        }
    }
}

@Composable
internal fun SetupFeedback(message: String) {
    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
