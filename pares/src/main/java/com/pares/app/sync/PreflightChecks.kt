package com.pares.app.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Environment
import android.os.StatFs
import androidx.core.content.ContextCompat
import com.pares.app.model.PairingConfig
import com.pares.app.workspace.WorkspaceFilesystem

/** Local device prerequisites that must hold before any workspace operation. */
internal class PreflightChecks(private val context: Context, private val files: PairingFiles) {
    companion object {
        private const val MIN_FREE_BYTES = 50L * 1024L * 1024L
    }

    fun validate(pairing: PairingConfig): String? {
        if (!pairing.isConfigured) return "Pairing not configured"
        if (!Environment.isExternalStorageManager()) return "All-files storage permission missing"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "Location permission missing"
        }
        val locationManager = context.getSystemService(LocationManager::class.java)
        if (!locationManager.isLocationEnabled) return "System Location Services disabled"
        val statFs = StatFs(WorkspaceFilesystem.storageRoot.absolutePath)
        if (statFs.availableBytes < MIN_FREE_BYTES) {
            return "Insufficient local storage (< 50 MiB free)"
        }
        if (!files.knownHostsFile.exists() || files.knownHostsFile.readText().isBlank()) {
            return "Workstation SSH host key not pinned"
        }
        return null
    }
}
