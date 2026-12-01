package com.pares.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pares.app.model.PairingQrPayload
import com.pares.app.sync.PairingCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SetupViewModel(private val pairing: PairingCoordinator) : ViewModel() {
    var feedback by mutableStateOf<String?>(null)
        private set
    var isSubmitting by mutableStateOf(false)
        private set

    fun pairViaQr(payload: PairingQrPayload, ssid: String, folder: String) =
        submit { pairing.pairViaQr(payload, ssid, folder) }

    fun restorePairing() = submit("Previous pairing restored") {
        pairing.restorePreviousPairing().getOrThrow()
    }

    fun switchFolder(folder: String) = submit { pairing.switchAndroidSyncFolder(folder) }

    fun reportQrError(message: String) {
        feedback = message
    }

    private fun submit(success: String? = null, action: () -> Unit) {
        if (isSubmitting) return
        isSubmitting = true
        feedback = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runCatching(action) }
                feedback = result.fold(
                    onSuccess = { success },
                    onFailure = { it.message ?: "Setup action failed" },
                )
            } finally {
                isSubmitting = false
            }
        }
    }
}
