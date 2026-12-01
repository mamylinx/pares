package com.pares.app.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.pares.app.model.PairingConfig
import com.pares.app.sync.PairingFiles.Companion.PAIRING_FILE
import com.pares.app.sync.PairingFiles.Companion.PREVIOUS_PAIRING_FILE
import com.pares.app.workspace.WorkspaceChoice
import com.pares.app.workspace.WorkspaceFilesystem
import com.pares.app.workspace.WorkspaceReview
import com.pares.app.workspace.WorkspaceSide
import com.pares.app.workspace.WorkspaceTransfer
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class SyncRunner(private val context: Context) {
    companion object {
        private const val TAG = "pares"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeRun = AtomicBoolean(false)
    private val fileLock = Any()
    private val files = PairingFiles(context.filesDir)
    private val binaries = NativeBinaries(context)
    private val wifi = WifiConnection(context)
    private val notifications = SyncNotifications(context)
    private val history = RunHistory(context.filesDir, fileLock)
    private val verification = WorkspaceVerification(context, files, binaries, wifi)

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<UiSyncState> = _state.asStateFlow()

    internal val pairingCoordinator = PairingCoordinator(scope, _state, activeRun, fileLock, files, binaries, verification, context.cacheDir, wifi)

    init {
        notifications.ensureNotificationChannel()
    }

    suspend fun readCurrentWifiSsid(): String? = wifi.readCurrentWifiSsid()

    private fun loadInitialState(): UiSyncState {
        val pairing = files.readPairing()
        synchronized(fileLock) {
            files.writeKnownHosts(pairing)
        }
        val runLog = history.readRunLog()
        val pending = files.readPendingPairing()?.takeUnless { it.inboxKeyPath == pairing.inboxKeyPath }
        val workspaceState = files.loadWorkspaceState(pairing)
        return UiSyncState(
            pairing = pairing,
            pendingPairing = pending,
            pendingPublicKey = pending?.let(files::readManagedPublicKey).orEmpty(),
            hasPreviousPairing = files.readPairingRecord(PREVIOUS_PAIRING_FILE)?.isConfigured == true,
            workspaceReviews = workspaceState?.reviews.orEmpty(),
            workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
            runLog = runLog,
            notificationSuppressed = !notifications.canPostNotifications(),
        )
    }

    fun refreshPermissionsState() {
        val suppressed = !notifications.canPostNotifications()
        _state.update { it.copy(notificationSuppressed = suppressed) }
    }

    fun markUnfinishedRunsInterrupted() {
        synchronized(fileLock) {
            val current = history.readRunLog()
            var changed = false
            val now = System.currentTimeMillis()
            val updatedRuns = current.runs.map { run ->
                if (run.endedAtEpochMs == null || run.outcome == null) {
                    changed = true
                    run.copy(
                        endedAtEpochMs = now,
                        outcome = SyncOutcome.INTERRUPTED,
                        blockedReason = run.blockedReason ?: "Process restarted before completion",
                    )
                } else {
                    run
                }
            }
            if (changed) {
                val updatedLog = current.copy(runs = updatedRuns)
                history.writeRunLog(updatedLog)
                _state.update { it.copy(runLog = updatedLog) }
            }
        }
    }

    fun discoverWorkstationIp(
        ssid: String,
        port: Int?,
        hostKey: String,
        onFound: (String) -> Unit,
    ) {
        synchronized(fileLock) {
            if (_state.value.isDiscoveringHost || _state.value.isVerifyingPairing) return
            val validPort = port?.takeIf { it in 1..65535 }
            if (ssid.isBlank()) {
                _state.update { it.copy(pairingFeedback = "Enter the Wi-Fi SSID first") }
                return
            }
            if (validPort == null) {
                _state.update { it.copy(pairingFeedback = "Enter a valid SSH port") }
                return
            }
            if (LanDiscovery.parseHostKeyTokens(hostKey) == null) {
                _state.update { it.copy(pairingFeedback = "Paste the workstation SSH public host key first") }
                return
            }
            _state.update { current ->
                current.copy(
                    isDiscoveringHost = true,
                    pairingFeedback = "Scanning Wi-Fi for workstation…",
                )
            }
        }
        scope.launch {
            val result = runCatching {
                val validPort = port ?: 22
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val (network, observed) = wifi.probeOfficeWifiNetwork(cm, ssid.trim())
                checkNotNull(network) { wifi.describeWifiBlock(observed, ssid.trim()) }
                val dbclient = binaries.resolveNativeBinary("libdbclient.so", "dbclient")
                    ?: error("Missing dbclient")
                wifi.withWorkspaceNetwork(cm, network) {
                    LanDiscovery.discoverByHostKey(cm, network, dbclient, validPort, hostKey, context.cacheDir)
                }
            }
            val foundIp = result.getOrNull()
            if (foundIp != null) {
                LanDiscovery.postMain { onFound(foundIp) }
            }
            _state.update { current ->
                current.copy(
                    isDiscoveringHost = false,
                    pairingFeedback = result.fold(
                        onSuccess = { ip ->
                            if (ip != null) "Found workstation at $ip"
                            else "No workstation matching that SSH host key found on ${ssid.trim()}"
                        },
                        onFailure = { it.message ?: "Workstation discovery failed" },
                    ),
                )
            }
        }
    }

    fun recoverWorkspace() = launchSync("workspace-recovery", null)

    fun resolveWorkspaceReview(
        review: WorkspaceReview, choice: WorkspaceChoice, side: WorkspaceSide, name: String? = null,
    ) {
        launchSync("review", Triple(review, choice, side to name))
    }

    fun probeNativeBinaries() {
        scope.launch {
            val probes = listOf(
                binaries.probeOne("rsync", listOf("librsync.so", "rsync"), "--version"),
                binaries.probeOne("dbclient", listOf("libdbclient.so", "dbclient"), "-h"),
                binaries.probeOne("dropbearkey", listOf("libdropbearkey.so", "dropbearkey"), "-h"),
            )
            _state.update { it.copy(binaryProbes = probes) }
        }
    }

    fun requestSync(trigger: String) = launchSync(trigger, null)

    private fun launchSync(
        trigger: String,
        resolution: Triple<WorkspaceReview, WorkspaceChoice, Pair<WorkspaceSide, String?>>?,
    ) {
        if (!synchronized(fileLock) { activeRun.compareAndSet(false, true) }) {
            Log.i(TAG, "Sync already active; ignoring duplicate request ($trigger)")
            return
        }
        scope.launch {
            try {
                executeSyncSession(trigger, resolution)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Could not complete sync ($trigger)", error)
                val workspace = files.loadWorkspaceState(files.readPairing())
                _state.update {
                    it.copy(
                        isRunning = false,
                        statusMessage = error.message ?: "Workspace sync failed",
                        workspaceReviews = workspace?.reviews ?: it.workspaceReviews,
                        workspaceRecoveryPending = workspace?.pending?.isNotEmpty() ?: it.workspaceRecoveryPending,
                    )
                }
            } finally {
                _state.update { it.copy(isRunning = false) }
                activeRun.set(false)
            }
        }
    }

    private fun executeSyncSession(
        trigger: String,
        resolution: Triple<WorkspaceReview, WorkspaceChoice, Pair<WorkspaceSide, String?>>?,
    ) {
        val suppressed = !notifications.canPostNotifications()
        val pairing = files.readPairing()
        synchronized(fileLock) { files.writeKnownHosts(pairing) }

        _state.update { current ->
            current.copy(
                isRunning = true,
                statusMessage = "Checking prerequisites ($trigger)...",
                notificationSuppressed = suppressed,
            )
        }

        // Common prerequisites
        val commonBlock = verification.validateCommonPrerequisites(pairing)
        if (commonBlock != null) {
            handleSessionBlock(reason = commonBlock, suppressed = suppressed)
            return
        }

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifiNetwork = wifi.currentWifiNetwork(cm)
        if (wifiNetwork == null) {
            handleSessionBlock(reason = WIFI_UNAVAILABLE, suppressed = suppressed)
            return
        }

        // Resolve native binaries
        val rsyncBin = binaries.resolveNativeBinary("librsync.so", "rsync")
        val dbclientBin = binaries.resolveNativeBinary("libdbclient.so", "dbclient")
        if (rsyncBin == null || dbclientBin == null) {
            handleSessionBlock(reason = "Missing native rsync or dbclient binary", suppressed = suppressed)
            return
        }

        executeWorkspaceSession(pairing, wifiNetwork, cm, suppressed, rsyncBin, dbclientBin, resolution, trigger == "workspace-recovery")
    }

    private fun executeWorkspaceSession(
        pairing: PairingConfig,
        network: Network,
        cm: ConnectivityManager,
        suppressed: Boolean,
        rsync: File,
        ssh: File,
        resolution: Triple<WorkspaceReview, WorkspaceChoice, Pair<WorkspaceSide, String?>>?,
        recoverInterrupted: Boolean,
    ) {
        val now = System.currentTimeMillis()
        val record = RunRecord(UUID.randomUUID().toString(), now, null, "WORKSPACE", null,
            notificationSuppressed = suppressed)
        history.upsertRunRecord(record)
        var activePairing = pairing
        var result = runCatching {
            wifi.withWorkspaceNetwork(cm, network) { lost ->
                val transfer = WorkspaceTransfer(activePairing, ssh, rsync, files.sshHomeDir, lost, WorkspaceFilesystem.resolveRoot(activePairing.syncFolder))
                val store = files.workspaceStore(activePairing)
                if (recoverInterrupted) transfer.recoverAndStop(store) else transfer.run(store, resolution)
            }
        }
        if (result.isFailure && isConnectionFailure(result.exceptionOrNull())) {
            val discoveredIp = runCatching {
                wifi.withWorkspaceNetwork(cm, network) {
                    LanDiscovery.discoverByHostKey(
                        cm, network, ssh, activePairing.port, activePairing.hostPubKey, context.cacheDir,
                    )
                }
            }.getOrNull()
            if (discoveredIp != null && discoveredIp != activePairing.host) {
                val updatedPairing = activePairing.copy(host = discoveredIp)
                synchronized(fileLock) {
                    files.writePairing(PAIRING_FILE, updatedPairing)
                    files.writeKnownHosts(updatedPairing)
                }
                activePairing = updatedPairing
                _state.update { current ->
                    current.copy(
                        pairing = updatedPairing,
                        statusMessage = "Workstation IP updated to $discoveredIp, retrying…",
                    )
                }
                result = runCatching {
                    wifi.withWorkspaceNetwork(cm, network) { lost ->
                        val transfer = WorkspaceTransfer(activePairing, ssh, rsync, files.sshHomeDir, lost, WorkspaceFilesystem.resolveRoot(activePairing.syncFolder))
                        val store = files.workspaceStore(activePairing)
                        if (recoverInterrupted) transfer.recoverAndStop(store) else transfer.run(store, resolution)
                    }
                }
            }
        }
        val workspaceState = result.getOrNull() ?: files.loadWorkspaceState(activePairing)
        val reviews = workspaceState?.reviews.orEmpty()
        val error = result.exceptionOrNull()?.message
        val status = when {
            result.isFailure -> error ?: "Workspace sync needs attention"
            reviews.isNotEmpty() -> "${reviews.size} items need review"
            recoverInterrupted -> "Stopped retrying the interrupted transfer"
            else -> "Shared folder is synced"
        }
        val log = history.upsertRunRecord(record.copy(
            endedAtEpochMs = System.currentTimeMillis(),
            outcome = if (result.isFailure) SyncOutcome.FAILED
                else if (reviews.isEmpty()) SyncOutcome.COMPLETE else SyncOutcome.PARTIAL,
            blockedReason = error,
        ))
        _state.update { current ->
            current.copy(
                isRunning = false, statusMessage = status, workspaceReviews = reviews, runLog = log,
                workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
            )
        }
        if (!suppressed) notifications.postNotification(status)
    }

    private fun isConnectionFailure(error: Throwable?): Boolean {
        val msg = error?.message?.lowercase() ?: return false
        return "connect failed" in msg ||
            "connection refused" in msg ||
            "timed out" in msg ||
            "no route to host" in msg ||
            "unreachable" in msg ||
            "workspace transport failed" in msg
    }

    private fun handleSessionBlock(reason: String, suppressed: Boolean) {
        recordBlockedRun("WORKSPACE", reason, suppressed)
        val msg = "Blocked: $reason"
        val log = history.readRunLog()
        _state.update { current ->
            current.copy(
                isRunning = false,
                statusMessage = msg,
                runLog = log,
            )
        }
        if (!suppressed) notifications.postNotification(msg)
    }

    private fun recordBlockedRun(direction: String, reason: String, suppressed: Boolean) {
        val now = System.currentTimeMillis()
        history.upsertRunRecord(
            RunRecord(
                runId = UUID.randomUUID().toString().take(8),
                startedAtEpochMs = now,
                endedAtEpochMs = now,
                direction = direction,
                outcome = SyncOutcome.BLOCKED,
                blockedReason = reason,
                notificationSuppressed = suppressed,
            ),
        )
    }
}
