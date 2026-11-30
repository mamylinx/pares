package com.pares.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.pares.app.sync.UiSyncState
import com.pares.app.workspace.WorkspaceFilesystem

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
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val pending = state.pendingPairing
    val switchesActiveFolder = state.pairing.isConfigured && pending == null
    val editable = !state.isVerifyingPairing && !setup.isSubmitting

    val verifiedInputs = pending != null &&
        pending.officeSsid == ssid.trim() &&
        pending.host == form.host.trim() &&
        pending.port == form.portText.toIntOrNull() &&
        pending.inboxUser == form.sshUser.trim() &&
        pending.hostPubKey == form.hostPubKey.trim() &&
        WorkspaceFilesystem.resolveRoot(pending.syncFolder).absolutePath ==
        WorkspaceFilesystem.resolveRoot(syncFolder).absolutePath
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
                SetupForm {
                    SetupField(
                        value = form.sshUser,
                        onValueChange = { form.sshUser = it },
                        label = "SSH username",
                        enabled = editable,
                    )
                    SetupField(
                        value = form.hostPubKey,
                        onValueChange = {
                            if (form.hostPubKey.trim() != it.trim()) form.hostKeyEdited = true
                            form.hostPubKey = it
                        },
                        label = "Host public key",
                        modifier = Modifier.onFocusChanged { form.hostKeyFocused = it.isFocused },
                        supporting = "Confirms your phone is talking to the right machine.",
                        singleLine = false,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                        enabled = editable,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SetupField(
                            value = form.host,
                            onValueChange = {
                                form.hostKeyEdited = false
                                form.host = it
                            },
                            label = "Host or IP",
                            modifier = Modifier.weight(1f),
                            icon = SyncIcon.Computer,
                            supporting = if (state.isDiscoveringHost) "Scanning Wi-Fi…" else null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            enabled = editable,
                        )
                        SetupField(
                            value = form.portText,
                            onValueChange = { form.portText = it },
                            label = "SSH port",
                            modifier = Modifier.width(84.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            enabled = editable,
                        )
                    }
                }
                if (pending == null && !state.isDiscoveringHost && state.pairingFeedback.isNotBlank()) {
                    SetupFeedback(state.pairingFeedback)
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
            SetupSectionBlock("Security") {
                if (pending == null) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = editable,
                        onClick = { setup.generateKey(syncFolder) },
                    ) {
                        ButtonLabel(
                            SyncIcon.Key,
                            if (state.pairing.isConfigured) "Generate replacement key" else "Generate shared-folder key",
                        )
                    }
                    if (state.hasPreviousPairing) {
                        TextButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = editable && !state.isRunning,
                            onClick = onRestore,
                        ) { Text("Restore previous pairing") }
                    }
                } else {
                    SetupForm {
                        Text("Install this public key in Pares Setup on Linux.")
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                clipboard.setText(AnnotatedString(state.pendingPublicKey))
                                setup.onPublicKeyCopied()
                            },
                        ) { Text("Copy phone public key") }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = editable && !state.isDiscoveringHost,
                            onClick = {
                                setup.verifyPairing(ssid, form.host, form.portText.toIntOrNull(), form.sshUser, form.hostPubKey, syncFolder)
                            },
                        ) { Text(if (state.isVerifyingPairing) "Verifying…" else "Verify shared folder") }
                        if (state.pairingVerified) {
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = editable && verifiedInputs,
                                onClick = setup::activatePairing,
                            ) { Text("Activate pairing") }
                        }
                        TextButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = editable,
                            onClick = setup::cancelPairing,
                        ) { Text("Cancel pending pairing") }
                        if (state.pairingFeedback.isNotBlank()) {
                            SetupFeedback(state.pairingFeedback)
                        }
                    }
                }
                setup.feedback?.let { SetupFeedback(it) }
            }
        }
    }
}
