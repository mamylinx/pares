package com.pares.app.sync

import android.os.Environment
import com.pares.app.sync.PairingFiles.Companion.PAIRING_FILE
import com.pares.app.sync.PairingFiles.Companion.PENDING_PAIRING_FILE
import com.pares.app.sync.PairingFiles.Companion.PREVIOUS_PAIRING_FILE
import com.pares.app.workspace.WorkspaceFilesystem
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class PairingCoordinator(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<UiSyncState>,
    private val activeRun: AtomicBoolean,
    private val fileLock: Any,
    private val files: PairingFiles,
    private val binaries: NativeBinaries,
    private val verification: WorkspaceVerification,
) {
    fun generateManagedKey(syncFolder: String = ""): Result<Unit> = runCatching {
        synchronized(fileLock) {
            check(!state.value.isVerifyingPairing) { "Wait for the pairing check to finish" }
            val pending = state.value.pendingPairing
            check(pending == null) { "Cancel the pending pairing before generating another key" }
            val generator = binaries.resolveNativeBinary("libdropbearkey.so", "dropbearkey")
                ?: error("Missing dropbearkey")
            val key = File(files.pendingKeyRoot, UUID.randomUUID().toString())
            try {
                val process = ProcessBuilder(generator.absolutePath, "-t", "ed25519", "-f", key.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor() == 0) { "Could not generate the phone key" }
                val publicKey = output.lineSequence().map(String::trim)
                    .firstOrNull { it.startsWith("ssh-ed25519 ") } ?: error("Public key is missing")
                File("${key.path}.pub").writeText(publicKey)
                val chosenFolder = syncFolder.trim().ifBlank { state.value.pairing.syncFolder }
                val config = (state.value.pairing).copy(
                    inboxKeyPath = key.absolutePath,
                    syncFolder = chosenFolder,
                    workspaceJournalId = null,
                )
                files.writePairing(PENDING_PAIRING_FILE, config)
                state.update { it.copy(pendingPairing = config, pendingPublicKey = publicKey) }
            } catch (error: Exception) {
                key.delete()
                File("${key.path}.pub").delete()
                throw error
            }
        }
    }

    fun verifyManagedPairing(ssid: String, host: String, port: Int?, user: String, hostKey: String, syncFolder: String = "") {
        val config = synchronized(fileLock) {
            if (!activeRun.compareAndSet(false, true)) {
                state.update { it.copy(pairingFeedback = "Wait for the current transfer to finish") }
                return
            }
            try {
                val pending = files.readPendingPairing() ?: error("Generate a phone key first")
                val destination = host.trim()
                val username = user.trim()
                require(port != null && port in 1..65535) { "Enter a valid SSH port" }
                require(destination.matches(Regex("[A-Za-z0-9][A-Za-z0-9.-]*"))) {
                    "Enter a hostname or IPv4 address"
                }
                require(username.matches(Regex("[A-Za-z_][A-Za-z0-9_.-]*[$]?"))) {
                    "Enter the Linux username"
                }
                require(ssid.isNotBlank()) { "Enter the Wi-Fi SSID" }
                val key = hostKey.trim()
                require(LanDiscovery.parseHostKeyTokens(key) != null) {
                    "Paste the verified workstation SSH public host key"
                }
                val folder = WorkspaceFilesystem.resolveRoot(syncFolder)
                val storageRoot = Environment.getExternalStorageDirectory().canonicalFile
                val canonicalParent = folder.parentFile?.canonicalFile
                require(folder.canonicalFile != storageRoot && canonicalParent != null) {
                    "Choose a subfolder inside device storage, not the storage root itself"
                }
                val staged = pending.copy(
                    officeSsid = ssid.trim(),
                    host = destination,
                    port = port,
                    inboxUser = username,
                    hostPubKey = key,
                    syncFolder = folder.absolutePath,
                )
                files.writePairing(PENDING_PAIRING_FILE, staged)
                state.update { current ->
                    current.copy(
                        pendingPairing = staged,
                        isVerifyingPairing = true,
                        pairingVerified = false,
                        pairingFeedback = "Checking both directions…",
                    )
                }
                staged
            } catch (error: Exception) {
                activeRun.set(false)
                state.update { current ->
                    current.copy(
                        pairingVerified = false,
                        pairingFeedback = error.message ?: "Could not stage pairing",
                    )
                }
                return
            }
        }
        scope.launch {
            val result = runCatching {
                verification.verifyWorkspacePairing(config)
            }
            synchronized(fileLock) {
                state.update { current ->
                    current.copy(
                        isVerifyingPairing = false,
                        pairingVerified = result.isSuccess,
                        pairingFeedback = result.fold(
                            onSuccess = { "Both directions verified. Activate this pairing to switch." },
                            onFailure = { it.message ?: "Pairing verification failed" },
                        ),
                    )
                }
                activeRun.set(false)
            }
        }
    }

    fun switchAndroidSyncFolder(syncFolder: String) {
        val updated = synchronized(fileLock) {
            if (!activeRun.compareAndSet(false, true)) {
                state.update { it.copy(folderSwitchFeedback = "Wait for the current transfer to finish") }
                return
            }
            try {
                check(state.value.pendingPairing == null) { "Cancel the pending pairing first" }
                val current = files.readPairing()
                check(current.isConfigured) { "Set up a shared-folder pairing first" }
                check(files.workspaceStore(current).load().pending.isEmpty()) {
                    "Retry or stop the interrupted transfer before switching folders"
                }
                val folder = WorkspaceFilesystem.resolveRoot(syncFolder).canonicalFile
                val storageRoot = Environment.getExternalStorageDirectory().canonicalFile
                require(folder != storageRoot && folder.parentFile != null) {
                    "Choose a subfolder inside device storage, not the storage root itself"
                }
                check(folder != WorkspaceFilesystem.resolveRoot(current.syncFolder).canonicalFile) {
                    "This folder is already selected"
                }
                state.update {
                    it.copy(isVerifyingPairing = true, folderSwitchFeedback = "Checking new Android sync folder…")
                }
                current.copy(syncFolder = folder.absolutePath, workspaceJournalId = UUID.randomUUID().toString())
            } catch (error: Exception) {
                activeRun.set(false)
                state.update { it.copy(folderSwitchFeedback = error.message ?: "Could not switch sync folder") }
                return
            }
        }
        scope.launch {
            try {
                val journal = files.workspaceStore(updated)
                verification.verifyWorkspacePairing(updated, journal, expectedSsid = null)
                journal.load()
                synchronized(fileLock) {
                    // Commit the root and its journal together by replacing the pairing record.
                    files.writePairing(PAIRING_FILE, updated)
                    check(files.readPairing() == updated) { "Could not save the new Android sync folder" }
                    state.update {
                        it.copy(
                            pairing = updated,
                            workspaceReviews = emptyList(),
                            workspaceRecoveryPending = false,
                            isVerifyingPairing = false,
                            folderSwitchFeedback = "Android sync folder updated.",
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                state.update {
                    it.copy(
                        isVerifyingPairing = false,
                        folderSwitchFeedback = error.message ?: "Could not switch sync folder",
                    )
                }
            } finally {
                state.update { it.copy(isVerifyingPairing = false) }
                activeRun.set(false)
            }
        }
    }

    fun confirmManagedPairing(): Result<Unit> = runCatching {
        synchronized(fileLock) {
            check(!activeRun.get()) { "Wait for the current transfer to finish" }
            check(state.value.pairingVerified) { "Verify both directions first" }
            val pending = files.readPendingPairing() ?: error("Pending pairing is missing")
            val previous = files.readPairing()
            if (previous.isConfigured) files.writePairing(PREVIOUS_PAIRING_FILE, previous)
            files.writePairing(PAIRING_FILE, pending)
            files.deletePairing(PENDING_PAIRING_FILE)
            val workspaceState = files.loadWorkspaceState(pending)
            state.update { current ->
                current.copy(
                    pairing = pending,
                    folderSwitchFeedback = "",
                    workspaceReviews = workspaceState?.reviews.orEmpty(),
                    workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
                    pendingPairing = null,
                    pendingPublicKey = "",
                    pairingVerified = false,
                    hasPreviousPairing = previous.isConfigured || current.hasPreviousPairing,
                    pairingFeedback = "Pairing activated. Remove the retired phone key on Linux when ready.",
                )
            }
        }
    }

    fun restorePreviousPairing(): Result<Unit> = runCatching {
        synchronized(fileLock) {
            check(!activeRun.get()) { "Wait for the current transfer to finish" }
            check(state.value.pendingPairing == null) { "Cancel the pending pairing first" }
            val previous = files.readPairingRecord(PREVIOUS_PAIRING_FILE)
                ?: error("Previous pairing is missing")
            check(previous.isConfigured) { "Previous pairing is incomplete" }
            files.writePairing(PAIRING_FILE, previous)
            files.deletePairing(PREVIOUS_PAIRING_FILE)
            val workspaceState = files.loadWorkspaceState(previous)
            state.update { current ->
                current.copy(
                    pairing = previous,
                    hasPreviousPairing = false,
                    folderSwitchFeedback = "",
                    workspaceReviews = workspaceState?.reviews.orEmpty(),
                    workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
                )
            }
        }
    }

    fun cancelManagedPairing(): Result<Unit> = runCatching {
        synchronized(fileLock) {
            check(!state.value.isVerifyingPairing) { "Wait for the pairing check to finish" }
            val pending = files.readPendingPairing()
            files.deletePairing(PENDING_PAIRING_FILE)
            if (pending != null && pending.inboxKeyPath != state.value.pairing.inboxKeyPath) {
                val key = File(pending.inboxKeyPath)
                if (key.parentFile == files.pendingKeyRoot) {
                    key.delete()
                    File("${key.path}.pub").delete()
                }
            }
            state.update { current ->
                current.copy(
                    pendingPairing = null,
                    pendingPublicKey = "",
                    pairingVerified = false,
                    pairingFeedback = "Pairing canceled. Remove the pending phone key in the Linux app.",
                )
            }
        }
    }
}
