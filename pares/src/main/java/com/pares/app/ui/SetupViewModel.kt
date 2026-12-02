package com.pares.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pares.app.model.PairingQrPayload
import com.pares.app.sync.PairingOperations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SetupViewModel(private val pairing: PairingOperations) : ViewModel() {
    var isSubmitting by mutableStateOf(false)
        private set

    fun pairViaQr(payload: PairingQrPayload, ssid: String, folder: String) =
        submit { pairing.pairViaQr(payload, ssid, folder) }

    fun restorePairing() = submit {
        pairing.restorePreviousPairing().getOrThrow()
    }

    fun switchFolder(folder: String) = submit { pairing.switchAndroidSyncFolder(folder) }

    fun reportQrError(message: String) = pairing.reportSetupError(message)

    private fun submit(action: suspend () -> Unit) {
        if (isSubmitting) return
        isSubmitting = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                pairing.reportSetupError(error.message ?: "Setup action failed")
            } finally {
                isSubmitting = false
            }
        }
    }
}
