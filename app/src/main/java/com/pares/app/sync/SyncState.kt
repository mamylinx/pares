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

data class BinaryProbeResult(
    val name: String,
    val path: String,
    val exitCode: Int,
    val output: String,
)

data class UiSyncState(
    val pairing: PairingConfig = PairingConfig(),
    val runLog: RunLogState = RunLogState(),
    val isRunning: Boolean = false,
    val statusMessage: String = "Idle",
    val notificationSuppressed: Boolean = false,
    val binaryProbes: List<BinaryProbeResult> = emptyList(),
    val pendingPairing: PairingConfig? = null,
    val pendingPublicKey: String = "",
    val pairingVerified: Boolean = false,
    val pairingFeedback: String = "",
    val isVerifyingPairing: Boolean = false,
    val isDiscoveringHost: Boolean = false,
    val hasPreviousPairing: Boolean = false,
    val workspaceReviews: List<WorkspaceReview> = emptyList(),
    val workspaceRecoveryPending: Boolean = false,
    val folderSwitchFeedback: String = "",
)
