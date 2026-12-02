package com.pares.app.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.pares.app.model.PairingConfig
import com.pares.app.workspace.WorkspaceFilesystem
import com.pares.app.workspace.WorkspaceResolution
import com.pares.app.workspace.WorkspaceReview
import com.pares.app.workspace.WorkspaceState
import com.pares.app.workspace.WorkspaceTransfer
import com.pares.app.workspace.WorkspaceTransportException
import java.io.File

internal sealed interface SyncSessionResult {
    data class Blocked(val reason: String) : SyncSessionResult
    data class Failed(val message: String) : SyncSessionResult
    data class Completed(
        val pairing: PairingConfig,
        val reviews: List<WorkspaceReview>,
        val recoveryPending: Boolean,
        val recovered: Boolean,
    ) : SyncSessionResult
}

/**
 * Executes one workspace sync: prerequisites, network binding, binary
 * resolution, transfer, and host rediscovery. Owns no UI state.
 */
internal class WorkspaceSyncSession(
    context: Context,
    private val files: PairingFiles,
    private val binaries: NativeBinaries,
    private val wifi: WifiConnection,
    private val preflight: PreflightChecks,
    private val gate: OperationGate,
) {
    private val cacheDir = context.cacheDir

    fun run(
        pairing: PairingConfig,
        resolution: WorkspaceResolution?,
        trigger: SyncTrigger,
        onStatus: (SyncStatus) -> Unit,
        onTransferStarted: () -> Unit,
    ): SyncSessionResult {
        onStatus(SyncStatus.Preparing)
        val commonBlock = preflight.validate(pairing)
        if (commonBlock != null) return SyncSessionResult.Blocked(commonBlock)

        val cm = wifi.connectivityManager()
        val network = wifi.currentWifiNetwork(cm) ?: return SyncSessionResult.Blocked(WIFI_UNAVAILABLE)
        val rsync = binaries.rsync()
        val dbclient = binaries.dbclient()
        if (rsync == null || dbclient == null) {
            return SyncSessionResult.Blocked("Missing native rsync or dbclient binary")
        }

        val recoverInterrupted = trigger == SyncTrigger.RECOVERY
        var activePairing = pairing
        onTransferStarted()
        var result = transfer(activePairing, cm, network, rsync, dbclient, resolution, recoverInterrupted, onStatus)
        if (result.isFailure && isConnectionFailure(result.exceptionOrNull())) {
            val discoveredIp = runCatching {
                wifi.withWorkspaceNetwork(cm, network) {
                    LanDiscovery.discoverByHostKey(
                        cm, network, dbclient, activePairing.port, activePairing.hostPubKey, cacheDir,
                    )
                }
            }.getOrNull()
            if (discoveredIp != null && discoveredIp != activePairing.host) {
                val updatedPairing = activePairing.copy(host = discoveredIp)
                gate.locked {
                    files.writePairing(PairingFiles.PAIRING_FILE, updatedPairing)
                    files.writeKnownHosts(updatedPairing)
                }
                activePairing = updatedPairing
                onStatus(SyncStatus.Reconnecting(discoveredIp))
                result = transfer(activePairing, cm, network, rsync, dbclient, resolution, recoverInterrupted, onStatus)
            }
        }

        val error = result.exceptionOrNull()
        if (error != null) {
            return SyncSessionResult.Failed(error.message ?: "Workspace sync failed")
        }
        val workspaceState = result.getOrNull() ?: files.loadWorkspaceState(activePairing)
        return SyncSessionResult.Completed(
            pairing = activePairing,
            reviews = workspaceState?.reviews.orEmpty(),
            recoveryPending = workspaceState?.pending?.isNotEmpty() == true,
            recovered = recoverInterrupted,
        )
    }

    private fun transfer(
        pairing: PairingConfig,
        cm: ConnectivityManager,
        network: Network,
        rsync: File,
        ssh: File,
        resolution: WorkspaceResolution?,
        recoverInterrupted: Boolean,
        onStatus: (SyncStatus) -> Unit,
    ): Result<WorkspaceState> {
        onStatus(SyncStatus.Transferring)
        return runCatching {
            wifi.withWorkspaceNetwork(cm, network) { lost ->
                val transfer = WorkspaceTransfer(
                    pairing, ssh, rsync, files.sshHomeDir, lost, WorkspaceFilesystem.resolveRoot(pairing.syncFolder),
                )
                val store = files.workspaceStore(pairing)
                if (recoverInterrupted) transfer.recoverAndStop(store) else transfer.run(store, resolution)
            }
        }
    }

    private fun isConnectionFailure(error: Throwable?): Boolean =
        error is WorkspaceTransportException && error.connectionFailure
}
