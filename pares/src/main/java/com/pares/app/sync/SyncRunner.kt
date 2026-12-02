package com.pares.app.sync

import android.content.Context
import android.util.Log
import com.pares.app.model.PairingConfig
import com.pares.app.sync.PairingFiles.Companion.PREVIOUS_PAIRING_FILE
import com.pares.app.workspace.WorkspaceChoice
import com.pares.app.workspace.WorkspaceResolution
import com.pares.app.workspace.WorkspaceReview
import com.pares.app.workspace.WorkspaceSide
import java.util.UUID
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
    private val gate = OperationGate()
    private val files = PairingFiles(context.filesDir)
    private val binaries = NativeBinaries(context)
    private val wifi = WifiConnection(context)
    private val notifications = SyncNotifications(context)
    private val history = RunHistory(context.filesDir)
    private val preflight = PreflightChecks(context, files)
    private val verifier = PairingVerifier(context, files, binaries, wifi)
    private val session = WorkspaceSyncSession(context, files, binaries, wifi, preflight, gate)

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<UiSyncState> = _state.asStateFlow()

    internal val pairingOperations: PairingOperations = PairingCoordinator(
        _state, gate, files, binaries, verifier, context.cacheDir, wifi,
    )

    init {
        notifications.ensureNotificationChannel()
    }

    suspend fun readCurrentWifiSsid(): String? = wifi.readCurrentWifiSsid()

    private fun loadInitialState(): UiSyncState {
        val pairing = files.readPairing()
        gate.locked { files.writeKnownHosts(pairing) }
        val pending = files.readPendingPairing()?.takeUnless { it.inboxKeyPath == pairing.inboxKeyPath }
        val workspaceState = files.loadWorkspaceState(pairing)
        return UiSyncState(
            connection = PairingUiState(
                config = pairing,
                pending = pending,
                pendingPublicKey = pending?.let(files::readManagedPublicKey).orEmpty(),
                hasPrevious = files.readPairingRecord(PREVIOUS_PAIRING_FILE)?.isConfigured == true,
            ),
            workspace = SyncUiState(
                runLog = history.readRunLog(),
                reviews = workspaceState?.reviews.orEmpty(),
                recoveryPending = workspaceState?.pending?.isNotEmpty() == true,
            ),
            notificationSuppressed = !notifications.canPostNotifications(),
        )
    }

    fun refreshPermissionsState() {
        val suppressed = !notifications.canPostNotifications()
        _state.update { it.copy(notificationSuppressed = suppressed) }
    }

    fun markUnfinishedRunsInterrupted() {
        val now = System.currentTimeMillis()
        val updated = history.mutate { current ->
            var changed = false
            val runs = current.runs.map { run ->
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
            if (changed) current.copy(runs = runs) else current
        }
        _state.update { it.copy(workspace = it.workspace.copy(runLog = updated)) }
    }

    fun discoverWorkstationIp(
        ssid: String,
        port: Int?,
        hostKey: String,
        onFound: (String) -> Unit,
    ) {
        val started = gate.locked {
            if (_state.value.isDiscoveringHost || _state.value.isVerifyingPairing) return@locked false
            val validPort = port?.takeIf { it in 1..65535 }
            if (ssid.isBlank()) {
                _state.update { it.copy(connection = it.connection.copy(feedback = "Enter the Wi-Fi SSID first")) }
                return@locked false
            }
            if (validPort == null) {
                _state.update { it.copy(connection = it.connection.copy(feedback = "Enter a valid SSH port")) }
                return@locked false
            }
            if (LanDiscovery.parseHostKeyTokens(hostKey) == null) {
                _state.update {
                    it.copy(connection = it.connection.copy(feedback = "Paste the workstation SSH public host key first"))
                }
                return@locked false
            }
            _state.update {
                it.copy(connection = it.connection.copy(isDiscoveringHost = true, feedback = "Scanning Wi-Fi for workstation…"))
            }
            true
        }
        if (!started) return

        scope.launch {
            val result = runCatching {
                val validPort = port ?: 22
                val cm = wifi.connectivityManager()
                val (network, observed) = wifi.probeOfficeWifiNetwork(cm, ssid.trim())
                checkNotNull(network) { wifi.describeWifiBlock(observed, ssid.trim()) }
                val dbclient = binaries.dbclient() ?: error("Missing dbclient")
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
                    connection = current.connection.copy(
                        isDiscoveringHost = false,
                        feedback = result.fold(
                            onSuccess = { ip ->
                                if (ip != null) "Found workstation at $ip"
                                else "No workstation matching that SSH host key found on ${ssid.trim()}"
                            },
                            onFailure = { it.message ?: "Workstation discovery failed" },
                        ),
                    ),
                )
            }
        }
    }

    fun recoverWorkspace() = launchSync(SyncTrigger.RECOVERY, null)

    fun resolveWorkspaceReview(
        review: WorkspaceReview, choice: WorkspaceChoice, side: WorkspaceSide, name: String? = null,
    ) {
        launchSync(SyncTrigger.REVIEW, WorkspaceResolution(review, choice, side, name))
    }

    fun requestSync(trigger: SyncTrigger) = launchSync(trigger, null)

    private fun launchSync(trigger: SyncTrigger, resolution: WorkspaceResolution?) {
        if (!gate.tryAcquire()) {
            Log.i(TAG, "Sync already active; ignoring duplicate request ($trigger)")
            return
        }
        scope.launch {
            try {
                executeSync(trigger, resolution)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Could not complete sync ($trigger)", error)
                val workspace = files.loadWorkspaceState(files.readPairing())
                _state.update {
                    it.copy(
                        workspace = it.workspace.copy(
                            status = SyncStatus.Failed(error.message ?: "Workspace sync failed"),
                            reviews = workspace?.reviews ?: it.workspace.reviews,
                            recoveryPending = workspace?.pending?.isNotEmpty() ?: it.workspace.recoveryPending,
                        ),
                    )
                }
            } finally {
                gate.release()
            }
        }
    }

    private fun executeSync(trigger: SyncTrigger, resolution: WorkspaceResolution?) {
        val suppressed = !notifications.canPostNotifications()
        val pairing = files.readPairing()
        gate.locked { files.writeKnownHosts(pairing) }
        _state.update {
            it.copy(
                notificationSuppressed = suppressed,
                workspace = it.workspace.copy(status = SyncStatus.Preparing),
            )
        }

        var record: RunRecord? = null
        val result = session.run(
            pairing = pairing,
            resolution = resolution,
            trigger = trigger,
            onStatus = { status -> _state.update { it.copy(workspace = it.workspace.copy(status = status)) } },
            onTransferStarted = {
                record = RunRecord(
                    UUID.randomUUID().toString(), System.currentTimeMillis(), null, "WORKSPACE", null,
                    notificationSuppressed = suppressed,
                )
                history.upsertRunRecord(record!!)
            },
        )
        when (result) {
            is SyncSessionResult.Blocked -> handleBlocked(result.reason, suppressed)
            is SyncSessionResult.Failed -> handleFailed(result.message, suppressed, record)
            is SyncSessionResult.Completed -> handleCompleted(result, pairing, suppressed, record)
        }
    }

    private fun handleCompleted(
        result: SyncSessionResult.Completed,
        previousPairing: PairingConfig,
        suppressed: Boolean,
        record: RunRecord?,
    ) {
        val status = when {
            result.reviews.isNotEmpty() -> SyncStatus.NeedsReview(result.reviews.size)
            result.recovered -> SyncStatus.RecoveryStopped
            else -> SyncStatus.Synced
        }
        val updatedLog = record?.let {
            history.upsertRunRecord(
                it.copy(
                    endedAtEpochMs = System.currentTimeMillis(),
                    outcome = if (result.reviews.isEmpty()) SyncOutcome.COMPLETE else SyncOutcome.PARTIAL,
                ),
            )
        }
        _state.update { current ->
            current.copy(
                connection = if (result.pairing != previousPairing) {
                    current.connection.copy(config = result.pairing)
                } else {
                    current.connection
                },
                workspace = current.workspace.copy(
                    status = status,
                    reviews = result.reviews,
                    recoveryPending = result.recoveryPending,
                    runLog = updatedLog ?: current.workspace.runLog,
                ),
            )
        }
        if (!suppressed) notifications.postNotification(status.displayMessage)
    }

    private fun handleFailed(message: String, suppressed: Boolean, record: RunRecord?) {
        val workspace = files.loadWorkspaceState(files.readPairing())
        val updatedLog = record?.let {
            history.upsertRunRecord(
                it.copy(
                    endedAtEpochMs = System.currentTimeMillis(),
                    outcome = SyncOutcome.FAILED,
                    blockedReason = message,
                ),
            )
        }
        _state.update { current ->
            current.copy(
                workspace = current.workspace.copy(
                    status = SyncStatus.Failed(message),
                    runLog = updatedLog ?: current.workspace.runLog,
                    reviews = workspace?.reviews ?: current.workspace.reviews,
                    recoveryPending = workspace?.pending?.isNotEmpty() ?: current.workspace.recoveryPending,
                ),
            )
        }
        if (!suppressed) notifications.postNotification(message)
    }

    private fun handleBlocked(reason: String, suppressed: Boolean) {
        recordBlockedRun("WORKSPACE", reason, suppressed)
        _state.update { current ->
            current.copy(
                workspace = current.workspace.copy(
                    status = SyncStatus.Blocked(reason),
                    runLog = history.readRunLog(),
                ),
            )
        }
        if (!suppressed) notifications.postNotification(SyncStatus.Blocked(reason).displayMessage)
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
