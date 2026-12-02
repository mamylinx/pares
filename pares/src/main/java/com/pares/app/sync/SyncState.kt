package com.pares.app.sync

import com.pares.app.model.PairingConfig
import com.pares.app.workspace.WorkspaceReview

enum class SyncOutcome {
    COMPLETE,
    PARTIAL,
    INTERRUPTED,
    FAILED,
    BLOCKED,
}

data class RunRecord(
    val runId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long?,
    val direction: String,
    val outcome: SyncOutcome?,
    val exitCode: Int? = null,
    val blockedReason: String? = null,
    val notificationSuppressed: Boolean = false,
)

data class RunLogState(
    val runs: List<RunRecord> = emptyList(),
)

/** Pairing/setup concerns, separate from transfer progress. */
data class PairingUiState(
    val config: PairingConfig = PairingConfig(),
    val pending: PairingConfig? = null,
    val pendingPublicKey: String = "",
    val hasPrevious: Boolean = false,
    val feedback: String = "",
    val isVerifying: Boolean = false,
    val isDiscoveringHost: Boolean = false,
)

/** Transfer concerns, separate from pairing/setup. */
data class SyncUiState(
    val status: SyncStatus = SyncStatus.Idle,
    val runLog: RunLogState = RunLogState(),
    val reviews: List<WorkspaceReview> = emptyList(),
    val recoveryPending: Boolean = false,
)

data class UiSyncState(
    val connection: PairingUiState = PairingUiState(),
    val workspace: SyncUiState = SyncUiState(),
    val notificationSuppressed: Boolean = false,
) {
    // Read-only accessors keep the UI expressive without a flat 14-field bag.
    val pairing: PairingConfig get() = connection.config
    val pendingPairing: PairingConfig? get() = connection.pending
    val pendingPublicKey: String get() = connection.pendingPublicKey
    val hasPreviousPairing: Boolean get() = connection.hasPrevious
    val setupFeedback: String get() = connection.feedback
    val isVerifyingPairing: Boolean get() = connection.isVerifying
    val isDiscoveringHost: Boolean get() = connection.isDiscoveringHost

    val status: SyncStatus get() = workspace.status
    val isRunning: Boolean get() = workspace.status.isActive
    val runLog: RunLogState get() = workspace.runLog
    val workspaceReviews: List<WorkspaceReview> get() = workspace.reviews
    val workspaceRecoveryPending: Boolean get() = workspace.recoveryPending
}
