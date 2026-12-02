package com.pares.app.sync

import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.pares.app.model.PairingConfig
import com.pares.app.model.PairingQrPayload
import com.pares.app.sync.PairingFiles.Companion.PAIRING_FILE
import com.pares.app.sync.PairingFiles.Companion.PREVIOUS_PAIRING_FILE
import com.pares.app.workspace.WorkspaceFilesystem
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class PairingCoordinator(
    private val state: MutableStateFlow<UiSyncState>,
    private val gate: OperationGate,
    private val files: PairingFiles,
    private val binaries: NativeBinaries,
    private val verifier: PairingVerifier,
    private val cacheDir: File,
    private val wifi: WifiConnection,
) : PairingOperations {
    private val runner = ProcessRunner()
    private val keys = SshKeyTools(binaries, runner)

    override suspend fun pairViaQr(payload: PairingQrPayload, ssid: String, syncFolder: String) = withContext(Dispatchers.IO) {
        val folder = WorkspaceFilesystem.resolveRoot(syncFolder).canonicalFile
        require(!WorkspaceFilesystem.isStorageRoot(folder) && folder.parentFile != null) {
            "Choose a subfolder inside device storage, not the storage root itself"
        }
        val started = gate.locked {
            if (!gate.tryAcquire()) {
                state.update { it.copy(connection = it.connection.copy(feedback = "Wait for the current transfer to finish")) }
                false
            } else {
                state.update {
                    it.copy(
                        connection = it.connection.copy(
                            isVerifying = true,
                            feedback = "Pairing with ${payload.host}…",
                        ),
                    )
                }
                true
            }
        }
        if (!started) return@withContext

        var tempDir: File? = null
        var permanentKeyFile: File? = null
        try {
            val resolvedSsid = ssid.trim().ifBlank { wifi.readCurrentWifiSsid().orEmpty().trim() }
            require(resolvedSsid.isNotBlank()) { "Connect to Wi-Fi or enter the Wi-Fi SSID first" }
            Log.i("pares", "Starting QR pairing with ${payload.username}@${payload.host}:${payload.port} on $resolvedSsid")
            val cm = wifi.connectivityManager()
            val (matched, observed) = wifi.probeOfficeWifiNetwork(cm, resolvedSsid)
            val network = checkNotNull(matched) { wifi.describeWifiBlock(observed, resolvedSsid) }

            tempDir = Files.createTempDirectory(cacheDir.toPath(), "qr-pair-").toFile()
            val dotSsh = File(tempDir, ".ssh").apply { mkdirs() }

            val hostKeyLine = SshHostKeyProbe.fetch(
                network = network,
                host = payload.host,
                port = payload.port,
                expectedFingerprint = payload.hostKeyFingerprintSha256,
            )
            val keyTokens = hostKeyLine.split(' ')
            File(dotSsh, "known_hosts").writeText("${payload.host} ${keyTokens[0]} ${keyTokens[1]}\n")

            val tempDropbearKey = keys.convertTempEd25519ToDropbear(payload.tempPrivateKey, tempDir)
            val keyId = UUID.randomUUID().toString()
            permanentKeyFile = File(files.pendingKeyRoot, keyId)
            val permanentPubKey = keys.generatePermanentDropbearKey(permanentKeyFile)

            val fullHostPubKey = exchangeKeysOverSsh(
                network = network,
                cm = cm,
                tempHome = tempDir,
                tempKey = tempDropbearKey,
                payload = payload,
                permanentPubKey = permanentPubKey,
            )

            val candidate = PairingConfig(
                officeSsid = resolvedSsid,
                host = payload.host,
                port = payload.port,
                inboxUser = payload.username,
                inboxKeyPath = permanentKeyFile.absolutePath,
                hostPubKey = fullHostPubKey,
                syncFolder = folder.absolutePath,
                workspaceJournalId = keyId,
            )
            verifier.verifyWorkspacePairing(candidate)

            gate.locked {
                val previous = files.readPairing()
                if (previous.isConfigured) {
                    files.writePairing(PREVIOUS_PAIRING_FILE, previous)
                }
                files.writePairing(PAIRING_FILE, candidate)
                files.writeKnownHosts(candidate)
                val workspaceState = files.loadWorkspaceState(candidate)
                state.update { current ->
                    current.copy(
                        connection = current.connection.copy(
                            config = candidate,
                            pending = null,
                            pendingPublicKey = "",
                            hasPrevious = previous.isConfigured || current.connection.hasPrevious,
                            isVerifying = false,
                            feedback = "Paired and verified.",
                        ),
                        workspace = current.workspace.copy(
                            reviews = workspaceState?.reviews.orEmpty(),
                            recoveryPending = workspaceState?.pending?.isNotEmpty() == true,
                        ),
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e("pares", "QR pairing failed", error)
            permanentKeyFile?.let {
                it.delete()
                File("${it.path}.pub").delete()
            }
            state.update { current ->
                current.copy(
                    connection = current.connection.copy(
                        isVerifying = false,
                        feedback = error.message ?: "QR pairing failed",
                    ),
                )
            }
        } finally {
            tempDir?.deleteRecursively()
            gate.release()
        }
    }

    private fun exchangeKeysOverSsh(
        network: Network,
        cm: ConnectivityManager,
        tempHome: File,
        tempKey: File,
        payload: PairingQrPayload,
        permanentPubKey: String,
    ): String {
        val dbclient = binaries.requireDbclient()
        var hostPubKey = ""
        wifi.withWorkspaceNetwork(cm, network) {
            val result = try {
                runner.run(
                    command = listOf(
                        dbclient.absolutePath,
                        "-y",
                        "-i",
                        tempKey.absolutePath,
                        "-p",
                        payload.port.toString(),
                        "-o",
                        "BatchMode=yes",
                        "-o",
                        "ConnectTimeout=10",
                        "${payload.username}@${payload.host}",
                    ),
                    environment = mapOf("HOME" to tempHome.absolutePath),
                    input = JSONObject().put("publicKey", permanentPubKey).toString() + "\n",
                    timeoutMs = 15_000,
                    maxStdoutBytes = 64 * 1024,
                )
            } catch (error: IllegalStateException) {
                error("SSH pairing timed out")
            }
            if (result.exitCode != 0) {
                val detail = result.stderr.trim()
                    .ifBlank { "SSH authentication failed (QR code may be expired or already used)" }
                error("SSH pairing failed: $detail")
            }
            val json = JSONObject(result.stdout.trim())
            check(json.optBoolean("ok", false)) { "Linux rejected pairing request" }
            hostPubKey = json.optString("hostPubKey", "").trim()
            check(LanDiscovery.parseHostKeyTokens(hostPubKey) != null) { "Invalid host public key returned by Linux" }
        }
        return hostPubKey
    }

    override suspend fun switchAndroidSyncFolder(syncFolder: String) = withContext(Dispatchers.IO) {
        if (!gate.tryAcquire()) {
            state.update { it.copy(connection = it.connection.copy(feedback = "Wait for the current transfer to finish")) }
            return@withContext
        }
        val updated = try {
            gate.locked {
                check(state.value.connection.pending == null) { "Cancel the pending pairing first" }
                val current = files.readPairing()
                check(current.isConfigured) { "Set up a shared-folder pairing first" }
                check(files.workspaceStore(current).load().pending.isEmpty()) {
                    "Retry or stop the interrupted transfer before switching folders"
                }
                val folder = WorkspaceFilesystem.resolveRoot(syncFolder).canonicalFile
                require(!WorkspaceFilesystem.isStorageRoot(folder) && folder.parentFile != null) {
                    "Choose a subfolder inside device storage, not the storage root itself"
                }
                check(folder != WorkspaceFilesystem.resolveRoot(current.syncFolder).canonicalFile) {
                    "This folder is already selected"
                }
                state.update {
                    it.copy(connection = it.connection.copy(isVerifying = true, feedback = "Checking new Android sync folder…"))
                }
                current.copy(syncFolder = folder.absolutePath, workspaceJournalId = UUID.randomUUID().toString())
            }
        } catch (error: Exception) {
            gate.release()
            state.update {
                it.copy(connection = it.connection.copy(isVerifying = false, feedback = error.message ?: "Could not switch sync folder"))
            }
            return@withContext
        }

        try {
            val journal = files.workspaceStore(updated)
            verifier.verifyWorkspacePairing(updated, journal, expectedSsid = null)
            journal.load()
            gate.locked {
                // Commit the root and its journal together by replacing the pairing record.
                files.writePairing(PAIRING_FILE, updated)
                check(files.readPairing() == updated) { "Could not save the new Android sync folder" }
                state.update {
                    it.copy(
                        connection = it.connection.copy(
                            config = updated,
                            isVerifying = false,
                            feedback = "Android sync folder updated.",
                        ),
                        workspace = it.workspace.copy(reviews = emptyList(), recoveryPending = false),
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            state.update {
                it.copy(connection = it.connection.copy(isVerifying = false, feedback = error.message ?: "Could not switch sync folder"))
            }
        } finally {
            state.update { it.copy(connection = it.connection.copy(isVerifying = false)) }
            gate.release()
        }
    }

    override fun restorePreviousPairing(): Result<Unit> = runCatching {
        gate.locked {
            gate.requireIdle("Wait for the current transfer to finish")
            check(state.value.connection.pending == null) { "Cancel the pending pairing first" }
            val previous = files.readPairingRecord(PREVIOUS_PAIRING_FILE)
                ?: error("Previous pairing is missing")
            check(previous.isConfigured) { "Previous pairing is incomplete" }
            files.writePairing(PAIRING_FILE, previous)
            files.deletePairing(PREVIOUS_PAIRING_FILE)
            val workspaceState = files.loadWorkspaceState(previous)
            state.update { current ->
                current.copy(
                    connection = current.connection.copy(
                        config = previous,
                        hasPrevious = false,
                        feedback = "Previous pairing restored",
                    ),
                    workspace = current.workspace.copy(
                        reviews = workspaceState?.reviews.orEmpty(),
                        recoveryPending = workspaceState?.pending?.isNotEmpty() == true,
                    ),
                )
            }
        }
    }

    override fun reportSetupError(message: String) {
        state.update { it.copy(connection = it.connection.copy(feedback = message)) }
    }
}
