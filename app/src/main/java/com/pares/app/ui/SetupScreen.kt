package com.pares.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.pares.app.model.PairingQrPayload
import com.pares.app.sync.UiSyncState

@Composable
internal fun SetupScreen(
    state: UiSyncState,
    setup: SetupViewModel,
    form: SetupFormState,
    ssid: String,
    syncFolder: String,
    scroll: LazyListState,
    hasStorage: Boolean,
    hasLocation: Boolean,
    canChooseFolder: Boolean,
    onStorage: () -> Unit,
    onPermissions: () -> Unit,
    onChooseFolder: () -> Unit,
    onRestore: () -> Unit,
) {
    val context = LocalContext.current
    val switchesActiveFolder = state.pairing.isConfigured && state.pendingPairing == null
    val editable = !state.isVerifyingPairing && !setup.isSubmitting
    val canScanQr = editable && hasStorage && hasLocation && syncFolder.isNotBlank() && ssid.isNotBlank()

    val latestSsid by rememberUpdatedState(ssid)
    val latestSyncFolder by rememberUpdatedState(syncFolder)
    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents == null) {
            Log.i("pares", "QR scan canceled or returned empty contents")
            return@rememberLauncherForActivityResult
        }
        Log.i("pares", "QR scanned (${contents.length} chars), parsing payload")
        PairingQrPayload.parse(contents).fold(
            onSuccess = { payload -> setup.pairViaQr(payload, latestSsid, latestSyncFolder) },
            onFailure = { err ->
                Log.w("pares", "QR parse failed: ${err.message}")
                setup.reportQrError(err.message ?: "Invalid pairing QR code")
            },
        )
    }
    val launchScanner: () -> Unit = {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Scan the QR code in Pares Setup on Linux")
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
        qrLauncher.launch(options)
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            launchScanner()
        } else {
            setup.reportQrError("Camera permission is required to scan the setup QR code")
        }
    }
    LazyColumn(
        modifier = Modifier.widthIn(max = 560.dp).fillMaxSize(),
        state = scroll,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(SetupSection.Heading.name) { ScreenHeading("Setup", "Manage your sync connection.") }
        item(SetupSection.Pairing.name) {
            PairingCard(
                pairing = state.pairing,
                hasStorage = hasStorage,
                hasPermissions = hasLocation && !state.notificationSuppressed,
                onStorage = onStorage,
                onPermissions = onPermissions,
            )
        }
        item(SetupSection.Network.name) {
            SetupSectionBlock("Network") {
                SetupForm {
                    SetupField(
                        value = ssid,
                        onValueChange = { form.ssidOverride = it },
                        label = "Wi-Fi SSID",
                        icon = SyncIcon.Wifi,
                        supporting = "Defaults to your current Wi-Fi for pairing.",
                        enabled = editable,
                    )
                }
            }
        }
        item(SetupSection.Workstation.name) {
            SetupSectionBlock("Workstation") {
                if (state.pairing.isConfigured) {
                    Text("${state.pairing.inboxUser}@${state.pairing.host}:${state.pairing.port}")
                } else {
                    Text("Scan the QR code in Pares Setup on Linux to fill workstation details automatically.")
                }
            }
        }
        item(SetupSection.Folder.name) {
            SetupSectionBlock("Sync folder") {
                SetupFolderCard(
                    folder = syncFolder,
                    enabled = canChooseFolder,
                    onChoose = onChooseFolder,
                )
                if (switchesActiveFolder) {
                    if (state.workspaceRecoveryPending) {
                        SetupFeedback("Retry or stop the interrupted transfer before switching folders.")
                    } else if (state.folderSwitchFeedback.isNotBlank()) {
                        SetupFeedback(state.folderSwitchFeedback)
                    }
                }
            }
        }
        item(SetupSection.Security.name) {
            SetupSectionBlock("Pair") {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = canScanQr,
                    onClick = {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            launchScanner()
                        } else {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                ) {
                    Text(if (state.isVerifyingPairing) "Pairing…" else "Scan Setup QR")
                }
                if (!hasStorage || !hasLocation || syncFolder.isBlank()) {
                    SetupFeedback("Grant storage and location permissions and choose a sync folder before scanning.")
                }
                if (state.hasPreviousPairing) {
                    TextButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = editable && !state.isRunning,
                        onClick = onRestore,
                    ) { Text("Restore previous pairing") }
                }
                if (state.pairingFeedback.isNotBlank()) {
                    SetupFeedback(state.pairingFeedback)
                }
                setup.feedback?.let { SetupFeedback(it) }
            }
        }
    }
}
