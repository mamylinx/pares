package com.pares.app.sync

/** Why a workspace sync was started. */
enum class SyncTrigger {
    LAUNCH,
    NEW_INTENT,
    MANUAL,
    REVIEW,
    RECOVERY,
}

/**
 * Typed lifecycle of a workspace sync. Replaces message/substring matching
 * between the sync engine and the UI.
 */
sealed interface SyncStatus {
    data object Idle : SyncStatus
    data object Preparing : SyncStatus
    data object Transferring : SyncStatus
    data class Reconnecting(val host: String) : SyncStatus
    data class Blocked(val reason: String) : SyncStatus
    data class NeedsReview(val count: Int) : SyncStatus
    data object Synced : SyncStatus
    data object RecoveryStopped : SyncStatus
    data class Failed(val message: String) : SyncStatus

    val isActive: Boolean
        get() = this is Preparing || this is Transferring || this is Reconnecting

    val displayMessage: String
        get() = when (this) {
            Idle -> "Idle"
            Preparing -> "Checking the network and shared folder…"
            Transferring -> "Syncing the shared folder…"
            is Reconnecting -> "Workstation IP updated to $host, retrying…"
            is Blocked -> "Blocked: $reason"
            is NeedsReview -> "$count items need review"
            Synced -> "Shared folder is synced"
            RecoveryStopped -> "Stopped retrying the interrupted transfer"
            is Failed -> message
        }
}
