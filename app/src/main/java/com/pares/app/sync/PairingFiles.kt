package com.pares.app.sync

import android.util.AtomicFile
import com.pares.app.model.PairingConfig
import com.pares.app.workspace.WorkspaceState
import com.pares.app.workspace.WorkspaceStore
import java.io.File
import org.json.JSONObject

internal class PairingFiles(private val filesDir: File) {
    companion object {
        const val PAIRING_FILE = "pairing.json"
        const val PENDING_PAIRING_FILE = "pending_pairing.json"
        const val PREVIOUS_PAIRING_FILE = "previous_pairing.json"
    }

    val sshHomeDir: File
        get() = File(filesDir, "ssh").apply { mkdirs() }

    private val sshDotDir: File
        get() = File(sshHomeDir, ".ssh").apply { mkdirs() }

    val pendingKeyRoot: File
        get() = File(sshHomeDir, "managed").apply { mkdirs() }

    val knownHostsFile: File
        get() = File(sshDotDir, "known_hosts")

    fun writePairing(name: String, config: PairingConfig) {
        val json = JSONObject().apply {
            put("version", 3)
            put("officeSsid", config.officeSsid.trim())
            put("host", config.host.trim())
            put("port", config.port)
            put("inboxUser", config.inboxUser.trim())
            put("inboxKeyPath", config.inboxKeyPath)
            put("hostPubKey", config.hostPubKey.trim())
            config.workspaceJournalId?.let { put("workspaceJournalId", it) }
            if (config.syncFolder.isNotBlank()) {
                put("syncFolder", config.syncFolder.trim())
            }
        }
        val file = AtomicFile(File(filesDir, name))
        val stream = file.startWrite()
        try {
            stream.write(json.toString(2).toByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    fun workspaceStore(config: PairingConfig): WorkspaceStore {
        val name = config.workspaceJournalId ?: File(config.inboxKeyPath).name
        require(name.matches(Regex("[a-f0-9-]{36}"))) { "Invalid workspace pairing identity" }
        return WorkspaceStore(File(filesDir, "workspace-$name.json"))
    }

    fun loadWorkspaceState(config: PairingConfig): WorkspaceState? =
        if (config.isConfigured) runCatching { workspaceStore(config).load() }.getOrNull() else null

    fun readManagedPublicKey(config: PairingConfig): String =
        runCatching { File("${config.inboxKeyPath}.pub").readText().trim() }.getOrDefault("")

    fun writeKnownHosts(config: PairingConfig) {
        if (config.host.isBlank() || config.hostPubKey.isBlank()) {
            knownHostsFile.delete()
            return
        }
        // Dropbear matches only the hostname in its private known_hosts file.
        val hostEntry = config.host.trim()
        val keyTokens = config.hostPubKey.trim().split(Regex("\\s+")).take(2)
        if (keyTokens.size < 2) {
            knownHostsFile.delete()
            return
        }
        knownHostsFile.writeText("$hostEntry ${keyTokens[0]} ${keyTokens[1]}\n")
    }

    fun readPairing(): PairingConfig =
        readPairingRecord(PAIRING_FILE) ?: PairingConfig()

    fun readPendingPairing(): PairingConfig? =
        readPairingRecord(PENDING_PAIRING_FILE)

    fun readPairingRecord(name: String): PairingConfig? = runCatching {
        val json = JSONObject(AtomicFile(File(filesDir, name)).readFully().decodeToString())
        val version = json.optInt("version", 3)
        require(version == 3)
        PairingConfig(
            officeSsid = json.optString("officeSsid"),
            host = json.optString("host"),
            port = json.optInt("port", 22),
            inboxUser = json.optString("inboxUser", "pp-sync"),
            inboxKeyPath = json.optString("inboxKeyPath"),
            hostPubKey = json.optString("hostPubKey"),
            syncFolder = json.optString("syncFolder").takeIf { !json.isNull("syncFolder") && it.isNotBlank() } ?: "",
            workspaceJournalId = json.optString("workspaceJournalId").takeIf { !json.isNull("workspaceJournalId") },
        )
    }.getOrNull()

    fun deletePairing(name: String) {
        AtomicFile(File(filesDir, name)).delete()
    }
}
