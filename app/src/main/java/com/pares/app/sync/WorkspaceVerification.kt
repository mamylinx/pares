package com.pares.app.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.os.Environment
import android.os.StatFs
import androidx.core.content.ContextCompat
import com.pares.app.model.PairingConfig
import com.pares.app.workspace.WorkspaceFilesystem
import com.pares.app.workspace.WorkspaceStore
import com.pares.app.workspace.WorkspaceTransfer

internal class WorkspaceVerification(
    private val context: Context,
    private val files: PairingFiles,
    private val binaries: NativeBinaries,
    private val wifi: WifiConnection,
) {
    companion object {
        private const val MIN_FREE_BYTES = 50L * 1024L * 1024L
    }

    fun connectivityManager(): ConnectivityManager =
        context.getSystemService(ConnectivityManager::class.java)

    fun verifyWorkspacePairing(
        config: PairingConfig,
        store: WorkspaceStore = files.workspaceStore(config),
        expectedSsid: String? = config.officeSsid,
    ) {
        files.writeKnownHosts(config)
        try {
            validateCommonPrerequisites(config)?.let { error(it) }
            val rsync = binaries.resolveNativeBinary("librsync.so", "rsync") ?: error("Missing rsync")
            val ssh = binaries.resolveNativeBinary("libdbclient.so", "dbclient") ?: error("Missing dbclient")
            val cm = context.getSystemService(ConnectivityManager::class.java)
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

    fun validateCommonPrerequisites(pairing: PairingConfig): String? {
        if (!pairing.isConfigured) return "Pairing not configured"
        if (!Environment.isExternalStorageManager()) return "All-files storage permission missing"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "Location permission missing"
        }
        val locationManager = context.getSystemService(LocationManager::class.java)
        if (!locationManager.isLocationEnabled) return "System Location Services disabled"
        val statFs = StatFs(Environment.getExternalStorageDirectory().absolutePath)
        if (statFs.availableBytes < MIN_FREE_BYTES) {
            return "Insufficient local storage (< 50 MiB free)"
        }
        if (!files.knownHostsFile.exists() || files.knownHostsFile.readText().isBlank()) {
            return "Workstation SSH host key not pinned"
        }
        return null
    }
}
