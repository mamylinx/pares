package com.pares.app.sync

import android.content.Context
import com.pares.app.model.PairingConfig
import com.pares.app.workspace.WorkspaceFilesystem
import com.pares.app.workspace.WorkspaceStore
import com.pares.app.workspace.WorkspaceTransfer

/** Verifies a candidate pairing end-to-end before it is persisted. */
internal class PairingVerifier(
    context: Context,
    private val files: PairingFiles,
    private val binaries: NativeBinaries,
    private val wifi: WifiConnection,
) {
    private val preflight = PreflightChecks(context, files)

    fun verifyWorkspacePairing(
        config: PairingConfig,
        store: WorkspaceStore = files.workspaceStore(config),
        expectedSsid: String? = config.officeSsid,
    ) {
        files.writeKnownHosts(config)
        try {
            preflight.validate(config)?.let { error(it) }
            val rsync = binaries.requireRsync()
            val ssh = binaries.requireDbclient()
            val cm = wifi.connectivityManager()
            val network = if (expectedSsid == null) {
                checkNotNull(wifi.currentWifiNetwork(cm)) { WIFI_UNAVAILABLE }
            } else {
                val (matched, observed) = wifi.probeOfficeWifiNetwork(cm, expectedSsid)
                checkNotNull(matched) { wifi.describeWifiBlock(observed, expectedSsid) }
            }
            wifi.withWorkspaceNetwork(cm, network) { lost ->
                WorkspaceTransfer(config, ssh, rsync, files.sshHomeDir, lost, WorkspaceFilesystem.resolveRoot(config.syncFolder))
                    .verify(store)
            }
        } finally {
            files.writeKnownHosts(files.readPairing())
        }
    }
}
