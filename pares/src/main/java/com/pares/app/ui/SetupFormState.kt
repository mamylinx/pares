package com.pares.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.pares.app.model.PairingConfig

internal class SetupFormState(
    ssidOverrideState: MutableState<String?>,
    folderState: MutableState<String>,
) {
    var ssidOverride by ssidOverrideState
    var folderDraft by folderState
}

@Composable
internal fun rememberSetupForm(pairing: PairingConfig, showSetup: Boolean): SetupFormState = SetupFormState(
    ssidOverrideState = rememberSaveable(pairing.officeSsid) { mutableStateOf<String?>(null) },
    folderState = rememberSaveable(pairing.syncFolder) { mutableStateOf(pairing.syncFolder) },
)
