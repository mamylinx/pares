package com.pares.app.ui

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.pares.app.sync.RunRecord
import com.pares.app.sync.SyncOutcome
import com.pares.app.sync.SyncStatus
import com.pares.app.sync.UiSyncState
import com.pares.app.sync.WIFI_UNAVAILABLE
import com.pares.app.workspace.WorkspaceFilesystem
import com.pares.app.workspace.WorkspaceReview

internal fun LazyListScope.statusContent(
    state: UiSyncState,
    currentWifiSsid: String?,
    showRecentRuns: Boolean,
    onToggleRuns: () -> Unit,
    onSync: () -> Unit,
    onSetup: () -> Unit,
    onNetwork: () -> Unit,
    onFolder: () -> Unit,
    onRecover: () -> Unit,
    onReview: (WorkspaceReview) -> Unit,
) {
    val runs = state.runLog.runs
    val lastSuccess = runs.firstOrNull { it.outcome == SyncOutcome.COMPLETE }?.let {
        it.endedAtEpochMs ?: it.startedAtEpochMs
    }

    item("status-heading") {
        ScreenHeading(
            "Sync overview",
            lastSuccess?.let { "Last successful sync · " + runTime(it) } ?: "No successful sync recorded yet.",
        )
    }
    item("sync-status") { SyncStatusCard(state, onSync, onSetup) }
    item("setup-shortcuts") {
        Row(Modifier.padding(top = 9.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SetupTile(
                icon = SyncIcon.Wifi,
                label = "Current Wi-Fi",
                value = currentWifiSsid ?: "Unavailable",
                onClick = onNetwork,
                modifier = Modifier.weight(1f),
            )
            SetupTile(
                icon = SyncIcon.Folder,
                label = "Sync folder",
                value = WorkspaceFilesystem.resolveRoot(state.pairing.syncFolder).name,
                onClick = onFolder,
                modifier = Modifier.weight(1f),
            )
        }
    }
    if (state.notificationSuppressed) {
        item("notification-permissions") {
            val scheme = MaterialTheme.colorScheme
            Surface(
                modifier = Modifier.fillMaxWidth().padding(top = 9.dp),
                shape = MaterialTheme.shapes.medium,
                color = scheme.tertiaryContainer,
                contentColor = scheme.onTertiaryContainer,
            ) {
                Text(
                    "Notifications are disabled. Sync results still appear here and in the run log.",
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
    if (state.workspaceRecoveryPending) {
        item("transfer-recovery") {
            TextButton(enabled = !state.isRunning, onClick = onRecover) {
                Text("Stop retrying interrupted transfer")
            }
        }
    }
    if (state.workspaceReviews.isNotEmpty()) {
        item("review-heading") { SectionTitle("Needs review (${state.workspaceReviews.size})") }
        itemsIndexed(state.workspaceReviews, key = { _, review -> "review-${review.path}" }) { _, review ->
            Surface(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(review.path, style = MaterialTheme.typography.titleSmall)
                    Text(review.reason, style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !state.isRunning, onClick = { onReview(review) }) { Text("Review") }
                }
            }
        }
    }
    item("recent-runs-heading") {
        Row(Modifier.fillMaxWidth().padding(top = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SectionTitle("Recent runs") }
            TextButton(
                modifier = Modifier.semantics {
                    stateDescription = if (showRecentRuns) "Recent runs expanded" else "Recent runs collapsed"
                },
                onClick = onToggleRuns,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (showRecentRuns) "Hide" else "Show")
                    Glyph(SyncIcon.Chevron, 18.dp, Modifier.rotate(if (showRecentRuns) 0f else -90f))
                }
            }
        }
    }
    if (showRecentRuns) {
        if (runs.isEmpty()) {
            item("empty-runs") {
                Text(
                    "No runs recorded yet.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 3.dp),
                )
            }
        } else {
            itemsIndexed(runs, key = { _, run -> "run-${run.runId}" }) { index, run ->
                RunRow(run, first = index == 0, last = index == runs.lastIndex)
            }
        }
    }
}

@Composable
private fun SyncStatusCard(state: UiSyncState, onSync: () -> Unit, onSetup: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val palette = LocalSyncPalette.current
    val configured = state.pairing.isConfigured
    val status = state.workspace.status
    val blocked = status as? SyncStatus.Blocked
    val waitingForWifi = !state.isRunning && configured && blocked?.reason == WIFI_UNAVAILABLE
    val warned = waitingForWifi || (configured && !state.isRunning && blocked != null)
    val synced = configured && !state.isRunning && status is SyncStatus.Synced
    val container = when {
        warned -> scheme.tertiaryContainer
        synced -> palette.successContainer
        else -> scheme.secondaryContainer
    }
    val content = when {
        warned -> scheme.onTertiaryContainer
        synced -> palette.onSuccessContainer
        else -> scheme.onSecondaryContainer
    }
    val emphasis = when {
        warned -> palette.warningEmphasis
        synced -> palette.successEmphasis
        else -> content.copy(alpha = 0.1f)
    }
    val connector = when {
        waitingForWifi -> SyncIcon.Offline
        warned -> SyncIcon.Attention
        synced -> SyncIcon.Check
        !configured -> SyncIcon.Setup
        else -> SyncIcon.Sync
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = container,
        contentColor = content,
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            ConnectionGraphic(
                connector = connector,
                container = container,
                content = content,
                emphasis = emphasis,
                accent = if (warned) scheme.tertiary else content,
                dashed = !synced,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Column(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    when {
                        !configured -> "Set up sync"
                        state.isRunning -> "Sync in progress"
                        waitingForWifi -> "Waiting for Wi-Fi"
                        warned -> "Sync blocked"
                        synced -> "Shared folder is synced"
                        else -> "Sync status"
                    },
                    style = MaterialTheme.typography.titleLarge,
                )
                if (waitingForWifi) {
                    Text(
                        "Connect to a Wi-Fi network that can reach your workstation, then tap Sync now.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else if (!synced) {
                    Text(
                        when {
                            !configured -> "Pair your phone with the Linux workstation to sync a shared folder."
                            status is SyncStatus.Idle -> "Your phone is paired with your workstation."
                            status is SyncStatus.Preparing -> "Checking the network and shared folder."
                            status is SyncStatus.Blocked -> status.reason
                            status is SyncStatus.Failed -> status.message
                            else -> status.displayMessage
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            Button(
                onClick = if (configured) onSync else onSetup,
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.isRunning,
            ) {
                ButtonLabel(
                    if (configured) SyncIcon.Sync else SyncIcon.Setup,
                    when {
                        !configured -> "Open setup"
                        state.isRunning -> "Syncing…"
                        else -> "Sync now"
                    },
                )
            }
        }
    }
}

@Composable
private fun ConnectionGraphic(
    connector: SyncIcon,
    container: Color,
    content: Color,
    emphasis: Color,
    accent: Color,
    dashed: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier.widthIn(max = 248.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(SyncIcon.Phone, emphasis, content, size = 56.dp, iconSize = 28.dp, radius = 22.dp)
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxWidth().height(2.dp)) {
                    val pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())) else null
                    drawLine(accent, Offset(0f, center.y), Offset(size.width, center.y), 1.dp.toPx(), pathEffect = pathEffect)
                }
                IconTile(connector, container, accent, radius = 17.dp, border = BorderStroke(1.dp, accent))
            }
            IconTile(SyncIcon.Computer, emphasis, content, size = 56.dp, iconSize = 28.dp, radius = 19.dp)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("This phone", style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
            Text("Workstation", style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun SetupTile(icon: SyncIcon, label: String, value: String, onClick: () -> Unit, modifier: Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(9.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconTile(icon, size = 32.dp)
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun RunRow(run: RunRecord, first: Boolean, last: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val palette = LocalSyncPalette.current
    val outcome = run.outcome
    val label = when (outcome) {
        null -> "Sync in progress"
        SyncOutcome.COMPLETE -> "Sync complete"
        SyncOutcome.PARTIAL -> "Review needed"
        SyncOutcome.FAILED -> "Sync failed"
        SyncOutcome.INTERRUPTED -> "Sync interrupted"
        SyncOutcome.BLOCKED -> "Sync blocked"
    }
    val blockedByWifi = run.blockedReason?.contains("Wi-Fi", ignoreCase = true) == true
    val detail = run.blockedReason ?: when (outcome) {
        null -> "Syncing the shared folder"
        SyncOutcome.COMPLETE -> "Shared folder synced successfully"
        SyncOutcome.PARTIAL -> "Some changes need review"
        else -> run.direction.lowercase().replaceFirstChar { it.titlecase() }
    }
    val top = if (first) 16.dp else 6.dp
    val bottom = if (last) 16.dp else 6.dp
    Box(Modifier.padding(top = if (first) 0.dp else 3.dp)) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = scheme.surfaceContainerLow,
            shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
        ) {
            Row(
                modifier = Modifier.padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (outcome) {
                    SyncOutcome.COMPLETE -> IconTile(SyncIcon.Check, palette.successContainer, palette.onSuccessContainer, radius = 17.dp)
                    null -> IconTile(SyncIcon.Sync, radius = 17.dp)
                    else -> IconTile(
                        if (blockedByWifi) SyncIcon.Offline else SyncIcon.Attention,
                        scheme.tertiaryContainer,
                        scheme.tertiary,
                        radius = 17.dp,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.titleSmall)
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                Column(horizontalAlignment = Alignment.End, modifier = Modifier.widthIn(max = 100.dp)) {
                    Text(runTime(run.startedAtEpochMs), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, textAlign = TextAlign.End)
                    val metadata = run.runId.take(8) + (run.exitCode?.let { " · $it" } ?: "")
                    Text(
                        metadata,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.semantics {
                            contentDescription = "Run ID ${run.runId}" + (run.exitCode?.let { ", exit code $it" } ?: "")
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun runTime(timestamp: Long): String {
    val context = LocalContext.current
    val time = DateFormat.getTimeFormat(context).format(timestamp)
    return if (DateUtils.isToday(timestamp)) time else DateFormat.getDateFormat(context).format(timestamp) + " · " + time
}
