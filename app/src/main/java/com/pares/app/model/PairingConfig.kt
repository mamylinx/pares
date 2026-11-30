package com.pares.app.model

data class PairingConfig(
    val officeSsid: String = "",
    val host: String = "",
    val port: Int = 22,
    val inboxUser: String = "pp-sync",
    val inboxKeyPath: String = "",
    val hostPubKey: String = "",
    val syncFolder: String = "",
    val workspaceJournalId: String? = null,
) {
    val isConfigured: Boolean
        get() = officeSsid.isNotBlank() &&
            host.isNotBlank() &&
            port in 1..65535 &&
            inboxUser.isNotBlank() &&
            inboxKeyPath.isNotBlank() &&
            hostPubKey.isNotBlank()
}
