package com.pares.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.pares.app.model.PairingConfig

internal class SetupFormState(
    ssidOverrideState: MutableState<String?>,
    hostState: MutableState<String>,
    portState: MutableState<String>,
    userState: MutableState<String>,
    hostKeyState: MutableState<String>,
    hostKeyFocusedState: MutableState<Boolean>,
    hostKeyEditedState: MutableState<Boolean>,
    folderState: MutableState<String>,
) {
    var ssidOverride by ssidOverrideState
    var host by hostState
    var portText by portState
    var sshUser by userState
    var hostPubKey by hostKeyState
    var hostKeyFocused by hostKeyFocusedState
    var hostKeyEdited by hostKeyEditedState
    var folderDraft by folderState
}

@Composable
internal fun rememberSetupForm(pairing: PairingConfig, showSetup: Boolean): SetupFormState = SetupFormState(
    ssidOverrideState = rememberSaveable(pairing.officeSsid) { mutableStateOf<String?>(null) },
    hostState = rememberSaveable(pairing.host) { mutableStateOf(pairing.host) },
    portState = rememberSaveable(pairing.port) { mutableStateOf(pairing.port.toString()) },
    userState = rememberSaveable(pairing.inboxUser) {
        mutableStateOf(if (!pairing.isConfigured && pairing.inboxUser == "pp-sync") "" else pairing.inboxUser)
    },
    hostKeyState = rememberSaveable(pairing.hostPubKey) { mutableStateOf(pairing.hostPubKey) },
    hostKeyFocusedState = remember(showSetup) { mutableStateOf(false) },
    hostKeyEditedState = rememberSaveable(pairing.hostPubKey) { mutableStateOf(false) },
    folderState = rememberSaveable(pairing.syncFolder) { mutableStateOf(pairing.syncFolder) },
)
