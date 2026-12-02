package com.pares.app.sync

import com.pares.app.model.PairingQrPayload

/** Pairing/setup operations exposed to the UI. */
internal interface PairingOperations {
    suspend fun pairViaQr(payload: PairingQrPayload, ssid: String, syncFolder: String)

    suspend fun switchAndroidSyncFolder(syncFolder: String)

    fun restorePreviousPairing(): Result<Unit>

    fun reportSetupError(message: String)
}
