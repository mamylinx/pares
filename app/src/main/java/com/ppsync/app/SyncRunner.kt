package com.ppsync.app

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.AtomicFile
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal const val WIFI_UNAVAILABLE = "No active Wi-Fi connection"

class PpSyncApplication : Application() {
    val syncRunner: SyncRunner by lazy { SyncRunner(this) }

    override fun onCreate() {
        super.onCreate()
        syncRunner.markUnfinishedRunsInterrupted()
    }
}

enum class SyncOutcome {
    COMPLETE,
    PARTIAL,
    INTERRUPTED,
    FAILED,
    BLOCKED,
}

data class PairingConfig(
    val officeSsid: String = "",
    val host: String = "",
    val port: Int = 22,
    val inboxUser: String = "pp-sync",
    val inboxKeyPath: String = "",
    val hostPubKey: String = "",
    val syncFolder: String = "",
) {
    val isConfigured: Boolean
        get() = officeSsid.isNotBlank() &&
            host.isNotBlank() &&
            port in 1..65535 &&
            inboxUser.isNotBlank() &&
            inboxKeyPath.isNotBlank() &&
            hostPubKey.isNotBlank()
}

data class RunRecord(
    val runId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long?,
    val direction: String,
    val outcome: SyncOutcome?,
    val exitCode: Int? = null,
    val blockedReason: String? = null,
    val notificationSuppressed: Boolean = false,
)

data class RunLogState(
    val runs: List<RunRecord> = emptyList(),
)

data class BinaryProbeResult(
    val name: String,
    val path: String,
    val exitCode: Int,
    val output: String,
)

private data class ProcessResult(
    val exitCode: Int,
    val timedOutReason: String?,
    val outputTail: String,
)

data class UiSyncState(
    val pairing: PairingConfig = PairingConfig(),
    val runLog: RunLogState = RunLogState(),
    val isRunning: Boolean = false,
    val statusMessage: String = "Idle",
    val notificationSuppressed: Boolean = false,
    val binaryProbes: List<BinaryProbeResult> = emptyList(),
    val pendingPairing: PairingConfig? = null,
    val pendingPublicKey: String = "",
    val pairingVerified: Boolean = false,
    val pairingFeedback: String = "",
    val isVerifyingPairing: Boolean = false,
    val isDiscoveringHost: Boolean = false,
    val hasPreviousPairing: Boolean = false,
    val workspaceReviews: List<WorkspaceReview> = emptyList(),
    val workspaceRecoveryPending: Boolean = false,
)

class SyncRunner(private val context: Context) {

    companion object {
        private const val TAG = "pp_sync"
        private const val CHANNEL_ID = "pp_sync_status"
        private const val NOTIFICATION_ID = 1001
        private const val PAIRING_FILE = "pairing.json"
        private const val PENDING_PAIRING_FILE = "pending_pairing.json"
        private const val PREVIOUS_PAIRING_FILE = "previous_pairing.json"
        private const val RUN_LOG_FILE = "run_log.json"
        private const val MAX_RUN_RECORDS = 10
        private const val MIN_FREE_BYTES = 50L * 1024L * 1024L
        private const val CONNECT_DEADLINE_MS = 10_000L
        private const val IDLE_DEADLINE_MS = 60_000L
        private const val WIFI_SSID_TIMEOUT_MS = 1_500L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeRun = AtomicBoolean(false)
    private val fileLock = Any()
    private val networkBindingLock = Any()

    private val sshHomeDir: File
        get() = File(context.filesDir, "ssh").apply { mkdirs() }

    private val sshDotDir: File
        get() = File(sshHomeDir, ".ssh").apply { mkdirs() }

    private val pendingKeyRoot: File
        get() = File(sshHomeDir, "managed").apply { mkdirs() }

    private val knownHostsFile: File
        get() = File(sshDotDir, "known_hosts")

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<UiSyncState> = _state.asStateFlow()

    init {
        ensureNotificationChannel()
    }

    private fun loadInitialState(): UiSyncState {
        val pairing = readPairing()
        synchronized(fileLock) {
            writeKnownHosts(pairing)
        }
        val runLog = readRunLog()
        val pending = readPendingPairing()?.takeUnless { it.inboxKeyPath == pairing.inboxKeyPath }
        val workspaceState = loadWorkspaceState(pairing)
        return UiSyncState(
            pairing = pairing,
            pendingPairing = pending,
            pendingPublicKey = pending?.let(::readManagedPublicKey).orEmpty(),
            hasPreviousPairing = readPairingRecord(PREVIOUS_PAIRING_FILE)?.isConfigured == true,
            workspaceReviews = workspaceState?.reviews.orEmpty(),
            workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
            runLog = runLog,
            notificationSuppressed = !canPostNotifications(),
        )
    }

    fun refreshPermissionsState() {
        _state.value = _state.value.copy(
            notificationSuppressed = !canPostNotifications(),
        )
    }

    fun markUnfinishedRunsInterrupted() {
        synchronized(fileLock) {
            val current = readRunLog()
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
                writeRunLog(updatedLog)
                _state.value = _state.value.copy(runLog = updatedLog)
            }
        }
    }

    private fun writePairing(name: String, config: PairingConfig) {
        val json = JSONObject().apply {
            put("version", 3)
            put("officeSsid", config.officeSsid.trim())
            put("host", config.host.trim())
            put("port", config.port)
            put("inboxUser", config.inboxUser.trim())
            put("inboxKeyPath", config.inboxKeyPath)
            put("hostPubKey", config.hostPubKey.trim())
            if (config.syncFolder.isNotBlank()) {
                put("syncFolder", config.syncFolder.trim())
            }
        }
        val file = AtomicFile(File(context.filesDir, name))
        val stream = file.startWrite()
        try {
            stream.write(json.toString(2).toByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    fun generateManagedKey(syncFolder: String = ""): Result<Unit> = runCatching {
        synchronized(fileLock) {
            check(!_state.value.isVerifyingPairing) { "Wait for the pairing check to finish" }
            val pending = _state.value.pendingPairing
            check(pending == null) { "Cancel the pending pairing before generating another key" }
            val generator = resolveNativeBinary("libdropbearkey.so", "dropbearkey")
                ?: error("Missing dropbearkey")
            val key = File(pendingKeyRoot, UUID.randomUUID().toString())
            try {
                val process = ProcessBuilder(generator.absolutePath, "-t", "ed25519", "-f", key.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor() == 0) { "Could not generate the phone key" }
                val publicKey = output.lineSequence().map(String::trim)
                    .firstOrNull { it.startsWith("ssh-ed25519 ") } ?: error("Public key is missing")
                File("${key.path}.pub").writeText(publicKey)
                val chosenFolder = syncFolder.trim().ifBlank { _state.value.pairing.syncFolder }
                val config = (_state.value.pairing).copy(
                    inboxKeyPath = key.absolutePath,
                    syncFolder = chosenFolder,
                )
                writePairing(PENDING_PAIRING_FILE, config)
                _state.value = _state.value.copy(pendingPairing = config, pendingPublicKey = publicKey)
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
                _state.value = _state.value.copy(pairingFeedback = "Wait for the current transfer to finish")
                return
            }
            try {
                val pending = readPendingPairing() ?: error("Generate a phone key first")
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
                writePairing(PENDING_PAIRING_FILE, staged)
                _state.value = _state.value.copy(
                    pendingPairing = staged,
                    isVerifyingPairing = true,
                    pairingVerified = false,
                    pairingFeedback = "Checking both directions…",
                )
                staged
            } catch (error: Exception) {
                activeRun.set(false)
                _state.value = _state.value.copy(
                    pairingVerified = false,
                    pairingFeedback = error.message ?: "Could not stage pairing",
                )
                return
            }
        }
        scope.launch {
            val result = runCatching {
                verifyWorkspacePairing(config)
            }
            synchronized(fileLock) {
                _state.value = _state.value.copy(
                    isVerifyingPairing = false,
                    pairingVerified = result.isSuccess,
                    pairingFeedback = result.fold(
                        onSuccess = { "Both directions verified. Activate this pairing to switch." },
                        onFailure = { it.message ?: "Pairing verification failed" },
                    ),
                )
                activeRun.set(false)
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
                _state.value = _state.value.copy(pairingFeedback = "Enter the Wi-Fi SSID first")
                return
            }
            if (validPort == null) {
                _state.value = _state.value.copy(pairingFeedback = "Enter a valid SSH port")
                return
            }
            if (LanDiscovery.parseHostKeyTokens(hostKey) == null) {
                _state.value = _state.value.copy(pairingFeedback = "Paste the workstation SSH public host key first")
                return
            }
            _state.value = _state.value.copy(
                isDiscoveringHost = true,
                pairingFeedback = "Scanning Wi-Fi for workstation…",
            )
        }
        scope.launch {
            val result = runCatching {
                val validPort = port ?: 22
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val (network, observed) = probeOfficeWifiNetwork(cm, ssid.trim())
                checkNotNull(network) { describeWifiBlock(observed, ssid.trim()) }
                val dbclient = resolveNativeBinary("libdbclient.so", "dbclient")
                    ?: error("Missing dbclient")
                withWorkspaceNetwork(cm, network) {
                    LanDiscovery.discoverByHostKey(cm, network, dbclient, validPort, hostKey, context.cacheDir)
                }
            }
            val foundIp = result.getOrNull()
            if (foundIp != null) {
                LanDiscovery.postMain { onFound(foundIp) }
            }
            _state.value = _state.value.copy(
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

    fun switchAndroidSyncFolder(syncFolder: String) {
        val (updated, tempFile) = synchronized(fileLock) {
            if (!activeRun.compareAndSet(false, true)) {
                _state.value = _state.value.copy(pairingFeedback = "Wait for the current transfer to finish")
                return
            }
            try {
                check(_state.value.pendingPairing == null) { "Cancel the pending pairing first" }
                val current = readPairing()
                check(current.isConfigured) { "Set up a shared-folder pairing first" }
                val folder = WorkspaceFilesystem.resolveRoot(syncFolder)
                val storageRoot = Environment.getExternalStorageDirectory().canonicalFile
                val canonicalParent = folder.parentFile?.canonicalFile
                require(folder.canonicalFile != storageRoot && canonicalParent != null) {
                    "Choose a subfolder inside device storage, not the storage root itself"
                }
                val candidate = current.copy(syncFolder = folder.absolutePath)
                val temp = File(context.filesDir, "workspace-${File(current.inboxKeyPath).name}.pending.json")
                temp.delete()
                _state.value = _state.value.copy(
                    isVerifyingPairing = true,
                    pairingFeedback = "Checking new Android sync folder…",
                )
                candidate to temp
            } catch (error: Exception) {
                activeRun.set(false)
                _state.value = _state.value.copy(
                    pairingFeedback = error.message ?: "Could not switch sync folder",
                )
                return
            }
        }
        scope.launch {
            val tempStore = WorkspaceStore(tempFile)
            val result = runCatching { verifyWorkspacePairing(updated, tempStore, expectedSsid = null) }
            synchronized(fileLock) {
                try {
                    if (result.isSuccess) {
                        workspaceStore(updated).save(tempStore.load())
                        writePairing(PAIRING_FILE, updated)
                        _state.value = _state.value.copy(
                            pairing = updated,
                            workspaceReviews = emptyList(),
                            workspaceRecoveryPending = false,
                            isVerifyingPairing = false,
                            pairingFeedback = "Android sync folder updated.",
                        )
                    } else {
                        _state.value = _state.value.copy(
                            isVerifyingPairing = false,
                            pairingFeedback = result.exceptionOrNull()?.message ?: "Could not switch sync folder",
                        )
                    }
                } finally {
                    tempFile.delete()
                    activeRun.set(false)
                }
            }
        }
    }

    fun confirmManagedPairing(): Result<Unit> = runCatching {
        synchronized(fileLock) {
            check(!activeRun.get()) { "Wait for the current transfer to finish" }
            check(_state.value.pairingVerified) { "Verify both directions first" }
            val pending = readPendingPairing() ?: error("Pending pairing is missing")
            val previous = readPairing()
            if (previous.isConfigured) writePairing(PREVIOUS_PAIRING_FILE, previous)
            writePairing(PAIRING_FILE, pending)
            AtomicFile(File(context.filesDir, PENDING_PAIRING_FILE)).delete()
            val workspaceState = loadWorkspaceState(pending)
            _state.value = _state.value.copy(
                pairing = pending,
                workspaceReviews = workspaceState?.reviews.orEmpty(),
                workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
                pendingPairing = null,
                pendingPublicKey = "",
                pairingVerified = false,
                hasPreviousPairing = previous.isConfigured || _state.value.hasPreviousPairing,
                pairingFeedback = "Pairing activated. Remove the retired phone key on Linux when ready.",
            )
        }
    }

    fun restorePreviousPairing(): Result<Unit> = runCatching {
        synchronized(fileLock) {
            check(!activeRun.get()) { "Wait for the current transfer to finish" }
            check(_state.value.pendingPairing == null) { "Cancel the pending pairing first" }
            val previous = readPairingRecord(PREVIOUS_PAIRING_FILE)
                ?: error("Previous pairing is missing")
            check(previous.isConfigured) { "Previous pairing is incomplete" }
            writePairing(PAIRING_FILE, previous)
            AtomicFile(File(context.filesDir, PREVIOUS_PAIRING_FILE)).delete()
            val workspaceState = loadWorkspaceState(previous)
            _state.value = _state.value.copy(
                pairing = previous, hasPreviousPairing = false,
                workspaceReviews = workspaceState?.reviews.orEmpty(),
                workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
            )
        }
    }

    fun cancelManagedPairing(): Result<Unit> = runCatching {
        synchronized(fileLock) {
            check(!_state.value.isVerifyingPairing) { "Wait for the pairing check to finish" }
            val pending = readPendingPairing()
            AtomicFile(File(context.filesDir, PENDING_PAIRING_FILE)).delete()
            if (pending != null && pending.inboxKeyPath != _state.value.pairing.inboxKeyPath) {
                val key = File(pending.inboxKeyPath)
                if (key.parentFile == pendingKeyRoot) {
                    key.delete()
                    File("${key.path}.pub").delete()
                }
            }
            _state.value = _state.value.copy(
                pendingPairing = null,
                pendingPublicKey = "",
                pairingVerified = false,
                pairingFeedback = "Pairing canceled. Remove the pending phone key in the Linux app.",
            )
        }
    }

    private fun workspaceStore(config: PairingConfig): WorkspaceStore {
        val name = File(config.inboxKeyPath).name
        require(name.matches(Regex("[a-f0-9-]{36}"))) { "Invalid workspace pairing identity" }
        return WorkspaceStore(File(context.filesDir, "workspace-$name.json"))
    }

    private fun loadWorkspaceState(config: PairingConfig): WorkspaceState? =
        if (config.isConfigured) runCatching { workspaceStore(config).load() }.getOrNull() else null

    private fun verifyWorkspacePairing(
        config: PairingConfig,
        store: WorkspaceStore = workspaceStore(config),
        expectedSsid: String? = config.officeSsid,
    ) {
        writeKnownHosts(config)
        try {
            validateCommonPrerequisites(config)?.let { error(it) }
            val rsync = resolveNativeBinary("librsync.so", "rsync") ?: error("Missing rsync")
            val ssh = resolveNativeBinary("libdbclient.so", "dbclient") ?: error("Missing dbclient")
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val network = if (expectedSsid == null) {
                checkNotNull(currentWifiNetwork(cm)) { WIFI_UNAVAILABLE }
            } else {
                val (matched, observed) = probeOfficeWifiNetwork(cm, expectedSsid)
                checkNotNull(matched) { describeWifiBlock(observed, expectedSsid) }
            }
            withWorkspaceNetwork(cm, network) { lost ->
                WorkspaceTransfer(config, ssh, rsync, sshHomeDir, lost, WorkspaceFilesystem.resolveRoot(config.syncFolder))
                    .verify(store)
            }
        } finally {
            writeKnownHosts(readPairing())
        }
    }

    private fun <T> withWorkspaceNetwork(
        cm: ConnectivityManager,
        network: Network,
        operation: (() -> Boolean) -> T,
    ): T = synchronized(networkBindingLock) {
        val lost = AtomicBoolean(false)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(disconnected: Network) {
                if (disconnected == network) lost.set(true)
            }
        }
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            callback,
        )
        try {
            check(cm.bindProcessToNetwork(network)) { "Could not bind to Wi-Fi" }
            operation(lost::get)
        } finally {
            cm.bindProcessToNetwork(null)
            cm.unregisterNetworkCallback(callback)
        }
    }

    fun recoverWorkspace() = launchSync("workspace-recovery", null)

    fun resolveWorkspaceReview(
        review: WorkspaceReview, choice: WorkspaceChoice, side: WorkspaceSide, name: String? = null,
    ) {
        launchSync("review", Triple(review, choice, side to name))
    }

    private fun readManagedPublicKey(config: PairingConfig): String =
        runCatching { File("${config.inboxKeyPath}.pub").readText().trim() }.getOrDefault("")

    private fun writeKnownHosts(config: PairingConfig) {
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

    fun probeNativeBinaries() {
        scope.launch {
            val probes = listOf(
                probeOne("rsync", listOf("librsync.so", "rsync"), "--version"),
                probeOne("dbclient", listOf("libdbclient.so", "dbclient"), "-h"),
                probeOne("dropbearkey", listOf("libdropbearkey.so", "dropbearkey"), "-h"),
            )
            _state.value = _state.value.copy(binaryProbes = probes)
        }
    }

    private fun probeOne(label: String, candidates: List<String>, arg: String): BinaryProbeResult {
        val file = resolveNativeBinary(*candidates.toTypedArray())
            ?: return BinaryProbeResult(label, "NOT FOUND in ${context.applicationInfo.nativeLibraryDir}", -1, "")
        return try {
            val proc = ProcessBuilder(file.absolutePath, arg)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            Log.i(TAG, "Probe $label (${file.name}) exit=$code")
            BinaryProbeResult(label, file.absolutePath, code, out.take(400))
        } catch (t: Throwable) {
            BinaryProbeResult(label, file.absolutePath, -1, t.message ?: t.javaClass.simpleName)
        }
    }

    // ── Sync session ────────────────────────────────────────────────────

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
            } finally {
                activeRun.set(false)
            }
        }
    }

    private fun executeSyncSession(
        trigger: String,
        resolution: Triple<WorkspaceReview, WorkspaceChoice, Pair<WorkspaceSide, String?>>?,
    ) {
        val suppressed = !canPostNotifications()
        val pairing = readPairing()
        synchronized(fileLock) { writeKnownHosts(pairing) }

        _state.value = _state.value.copy(
            isRunning = true,
            statusMessage = "Checking prerequisites ($trigger)...",
            notificationSuppressed = suppressed,
        )

        // Common prerequisites
        val commonBlock = validateCommonPrerequisites(pairing)
        if (commonBlock != null) {
            handleSessionBlock(reason = commonBlock, suppressed = suppressed)
            return
        }

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifiNetwork = currentWifiNetwork(cm)
        if (wifiNetwork == null) {
            handleSessionBlock(reason = WIFI_UNAVAILABLE, suppressed = suppressed)
            return
        }

        // Resolve native binaries
        val rsyncBin = resolveNativeBinary("librsync.so", "rsync")
        val dbclientBin = resolveNativeBinary("libdbclient.so", "dbclient")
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
        upsertRunRecord(record)
        var activePairing = pairing
        var result = runCatching {
            withWorkspaceNetwork(cm, network) { lost ->
                val transfer = WorkspaceTransfer(activePairing, ssh, rsync, sshHomeDir, lost, WorkspaceFilesystem.resolveRoot(activePairing.syncFolder))
                val store = workspaceStore(activePairing)
                if (recoverInterrupted) transfer.recoverAndStop(store) else transfer.run(store, resolution)
            }
        }
        if (result.isFailure && isConnectionFailure(result.exceptionOrNull())) {
            val discoveredIp = runCatching {
                withWorkspaceNetwork(cm, network) {
                    LanDiscovery.discoverByHostKey(
                        cm, network, ssh, activePairing.port, activePairing.hostPubKey, context.cacheDir,
                    )
                }
            }.getOrNull()
            if (discoveredIp != null && discoveredIp != activePairing.host) {
                val updatedPairing = activePairing.copy(host = discoveredIp)
                synchronized(fileLock) {
                    writePairing(PAIRING_FILE, updatedPairing)
                    writeKnownHosts(updatedPairing)
                }
                activePairing = updatedPairing
                _state.value = _state.value.copy(
                    pairing = updatedPairing,
                    statusMessage = "Workstation IP updated to $discoveredIp, retrying…",
                )
                result = runCatching {
                    withWorkspaceNetwork(cm, network) { lost ->
                        val transfer = WorkspaceTransfer(activePairing, ssh, rsync, sshHomeDir, lost, WorkspaceFilesystem.resolveRoot(activePairing.syncFolder))
                        val store = workspaceStore(activePairing)
                        if (recoverInterrupted) transfer.recoverAndStop(store) else transfer.run(store, resolution)
                    }
                }
            }
        }
        val workspaceState = result.getOrNull() ?: loadWorkspaceState(activePairing)
        val reviews = workspaceState?.reviews.orEmpty()
        val error = result.exceptionOrNull()?.message
        val status = when {
            result.isFailure -> error ?: "Workspace sync needs attention"
            reviews.isNotEmpty() -> "${reviews.size} items need review"
            recoverInterrupted -> "Stopped retrying the interrupted transfer"
            else -> "Shared folder is synced"
        }
        val log = upsertRunRecord(record.copy(
            endedAtEpochMs = System.currentTimeMillis(),
            outcome = if (result.isFailure) SyncOutcome.FAILED
                else if (reviews.isEmpty()) SyncOutcome.COMPLETE else SyncOutcome.PARTIAL,
            blockedReason = error,
        ))
        _state.value = _state.value.copy(
            isRunning = false, statusMessage = status, workspaceReviews = reviews, runLog = log,
            workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
        )
        if (!suppressed) postNotification(status)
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
        _state.value = _state.value.copy(
            isRunning = false,
            statusMessage = msg,
            runLog = readRunLog(),
        )
        if (!suppressed) postNotification(msg)
    }

    private fun recordBlockedRun(direction: String, reason: String, suppressed: Boolean) {
        val now = System.currentTimeMillis()
        upsertRunRecord(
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

    // ── Process management ──────────────────────────────────────────────

    private fun drainAndWait(
        process: Process,
        wifiLost: AtomicBoolean,
        transferStartMs: Long,
    ): ProcessResult {
        val lastOutputMs = AtomicLong(System.currentTimeMillis())
        val outputTail = StringBuilder()

        val stdoutThread = startStreamDrainThread(process.inputStream, lastOutputMs, outputTail)
        val stderrThread = startStreamDrainThread(process.errorStream, lastOutputMs, outputTail)

        var timedOutReason: String? = null
        while (process.isAlive) {
            if (wifiLost.get()) {
                timedOutReason = "Wi-Fi lost during transfer"
                terminateProcessTree(process)
                break
            }
            val now = System.currentTimeMillis()
            val idleMs = now - lastOutputMs.get()
            if (now - transferStartMs > CONNECT_DEADLINE_MS && idleMs > IDLE_DEADLINE_MS) {
                timedOutReason = "Transfer idle deadline exceeded"
                terminateProcessTree(process)
                break
            }
            process.waitFor(250, TimeUnit.MILLISECONDS)
        }
        if (wifiLost.get() && timedOutReason == null) {
            timedOutReason = "Wi-Fi lost during transfer"
        }

        stdoutThread.join(1000)
        stderrThread.join(1000)

        val exitCode = if (process.isAlive) -1 else process.exitValue()
        return ProcessResult(exitCode, timedOutReason, outputTail.toString())
    }

    private fun startStreamDrainThread(
        stream: java.io.InputStream,
        lastOutputMs: AtomicLong,
        outputTail: StringBuilder,
    ): Thread = Thread {
        runCatching {
            stream.bufferedReader().forEachLine { line ->
                lastOutputMs.set(System.currentTimeMillis())
                synchronized(outputTail) {
                    if (outputTail.length > 2000) outputTail.delete(0, 1000)
                    outputTail.appendLine(line)
                }
            }
        }
    }.apply { start() }

    private fun terminateProcessTree(process: Process) {
        runCatching {
            val pid = runCatching {
                val field = process.javaClass.getDeclaredField("pid")
                field.isAccessible = true
                field.getInt(process)
            }.getOrNull()
            // Kill child processes (e.g. dbclient) immediately so network traffic stops.
            if (pid != null && pid > 0) {
                runCatching {
                    ProcessBuilder("pkill", "-KILL", "-P", pid.toString()).start().waitFor(500, TimeUnit.MILLISECONDS)
                }
            }
            // Send SIGTERM to rsync first so it can flush in-progress data to --partial-dir.
            process.destroy()
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
            }
        }
    }

    // ── Prerequisite validation ─────────────────────────────────────────

    private fun validateCommonPrerequisites(pairing: PairingConfig): String? {
        if (!pairing.isConfigured) return "Pairing not configured"
        if (!Environment.isExternalStorageManager()) return "All-files storage permission missing"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "Location permission missing"
        }
        val locationManager = context.getSystemService(LocationManager::class.java)
        if (!locationManager.isLocationEnabled) return "System Location Services disabled"
        val statFs = StatFs(Environment.getExternalStorageDirectory().absolutePath)
        if (statFs.availableBytes < MIN_FREE_BYTES) {
            return "Insufficient local storage (< 50 MiB free)"
        }
        if (!knownHostsFile.exists() || knownHostsFile.readText().isBlank()) {
            return "Workstation SSH host key not pinned"
        }
        return null
    }

    // ── Wi-Fi probing ───────────────────────────────────────────────────

    suspend fun readCurrentWifiSsid(): String? = withContext(Dispatchers.IO) {
        if (!canReadWifiSsid()) return@withContext null
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val defaultNetwork = cm.activeNetwork
            val networks = directWifiNetworks(cm)
            val selected = selectWifiNetwork(defaultNetwork, networks) ?: return@withContext null

            var usedLegacyInfo = false
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                awaitWifiSsid(cm, selected)
            } else {
                val capabilities = cm.getNetworkCapabilities(selected)
                val networkSsid = extractSsid(capabilities?.transportInfo as? WifiInfo)
                networkSsid ?: if (networks.singleOrNull() == selected) {
                    usedLegacyInfo = true
                    readLegacyWifiSsid()
                } else {
                    null
                }
            } ?: return@withContext null

            val currentDefault = cm.activeNetwork
            val currentNetworks = directWifiNetworks(cm)
            if (selectWifiNetwork(currentDefault, currentNetworks) != selected) return@withContext null
            if (usedLegacyInfo && currentNetworks.singleOrNull() != selected) return@withContext null
            ssid.takeIf { canReadWifiSsid() }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun canReadWifiSsid(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(LocationManager::class.java).isLocationEnabled

    @Suppress("DEPRECATION")
    private fun directWifiNetworks(cm: ConnectivityManager): List<Network> =
        cm.allNetworks.filter { network ->
            val capabilities = cm.getNetworkCapabilities(network) ?: return@filter false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }

    private fun selectWifiNetwork(defaultNetwork: Network?, networks: List<Network>): Network? =
        if (defaultNetwork in networks) defaultNetwork else networks.singleOrNull()

    private fun currentWifiNetwork(cm: ConnectivityManager): Network? =
        selectWifiNetwork(cm.activeNetwork, directWifiNetworks(cm))

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun awaitWifiSsid(cm: ConnectivityManager, selected: Network): String? {
        val result = CompletableDeferred<String?>()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (network != selected) return
                val ssid = extractSsid(capabilities.transportInfo as? WifiInfo) ?: return
                result.complete(ssid)
            }

            override fun onLost(network: Network) {
                if (network == selected) result.complete(null)
            }
        }

        try {
            cm.registerNetworkCallback(request, callback)
        } catch (_: RuntimeException) {
            return null
        }
        return try {
            withTimeoutOrNull(WIFI_SSID_TIMEOUT_MS) { result.await() }
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }

    /**
     * Locates an active non-VPN Wi-Fi network matching [expectedSsid].
     *
     * On Android 12+ (API 31+), synchronous [ConnectivityManager.getNetworkCapabilities]
     * returns a redacted [WifiInfo] (`<unknown ssid>`), so we also register a short-lived
     * [ConnectivityManager.NetworkCallback] with [ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO].
     */
    private fun probeOfficeWifiNetwork(
        cm: ConnectivityManager,
        expectedSsid: String,
    ): Pair<Network?, String?> {
        val targetSsid = expectedSsid.trim()
        var hasWifiNetwork = false
        var firstObservedSsid: String? = null

        @Suppress("DEPRECATION")
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
            hasWifiNetwork = true
            val ssid = readSsid(caps)
            if (ssid != null) {
                firstObservedSsid = firstObservedSsid ?: ssid
                if (ssid == targetSsid) {
                    return network to ssid
                }
            }
        }

        if (!hasWifiNetwork || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return null to firstObservedSsid
        }

        val matchedNetwork = AtomicReference<Network?>(null)
        val callbackSsid = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val ssid = extractSsid(networkCapabilities.transportInfo as? WifiInfo) ?: return
                callbackSsid.compareAndSet(null, ssid)
                if (ssid == targetSsid && matchedNetwork.compareAndSet(null, network)) {
                    latch.countDown()
                }
            }
        }

        try {
            cm.registerNetworkCallback(request, callback)
            latch.await(WIFI_SSID_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }

        val matched = matchedNetwork.get()
        val observed = if (matched != null) targetSsid else (callbackSsid.get() ?: firstObservedSsid)
        return matched to observed
    }

    private fun describeWifiBlock(observedSsid: String?, expectedSsid: String): String {
        return when (observedSsid) {
            null -> "Wi-Fi unavailable or SSID hidden"
            else -> "Connected to $observedSsid. Join $expectedSsid and try again."
        }
    }

    private fun readSsid(caps: NetworkCapabilities): String? =
        extractSsid(caps.transportInfo as? WifiInfo) ?: readLegacyWifiSsid()

    private fun readLegacyWifiSsid(): String? {
        @Suppress("DEPRECATION")
        val legacyInfo = context.applicationContext
            .getSystemService(WifiManager::class.java)
            ?.connectionInfo
        return extractSsid(legacyInfo)
    }

    private fun extractSsid(info: WifiInfo?): String? {
        val raw = info?.ssid ?: return null
        val normalized = raw.removePrefix("\"").removeSuffix("\"")
        return normalized.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    }

    // ── Binary resolution ───────────────────────────────────────────────

    private fun resolveNativeBinary(vararg names: String): File? {
        val dir = File(context.applicationInfo.nativeLibraryDir)
        return names.map { File(dir, it) }.firstOrNull { it.exists() && it.canExecute() }
            ?: names.map { File(dir, it) }.firstOrNull { it.exists() }
    }

    // ── Notifications ───────────────────────────────────────────────────

    private fun canPostNotifications(): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun ensureNotificationChannel() {
        val nm = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sync Status",
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        nm.createNotificationChannel(channel)
    }

    private fun postNotification(message: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    // ── Persistence ─────────────────────────────────────────────────────

    private fun readPairing(): PairingConfig =
        readPairingRecord(PAIRING_FILE) ?: PairingConfig()

    private fun readPendingPairing(): PairingConfig? =
        readPairingRecord(PENDING_PAIRING_FILE)

    private fun readPairingRecord(name: String): PairingConfig? = runCatching {
        val json = JSONObject(AtomicFile(File(context.filesDir, name)).readFully().decodeToString())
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
        )
    }.getOrNull()

    private fun readRunLog(): RunLogState {
        val file = File(context.filesDir, RUN_LOG_FILE)
        if (!file.exists()) return RunLogState()
        return runCatching {
            val json = JSONObject(file.readText())
            val arr = json.optJSONArray("runs") ?: JSONArray()
            val runs = buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val outcomeStr = item.optString("outcome", "")
                    val outcome = runCatching { SyncOutcome.valueOf(outcomeStr) }.getOrNull()
                    add(
                        RunRecord(
                            runId = item.getString("runId"),
                            startedAtEpochMs = item.getLong("startedAtEpochMs"),
                            endedAtEpochMs = if (item.isNull("endedAtEpochMs")) null else item.getLong("endedAtEpochMs"),
                            direction = item.optString("direction", "WORKSPACE"),
                            outcome = outcome,
                            exitCode = if (item.isNull("exitCode")) null else item.getInt("exitCode"),
                            blockedReason = item.optString("blockedReason").takeIf { !item.isNull("blockedReason") && it.isNotBlank() },
                            notificationSuppressed = item.optBoolean("notificationSuppressed", false),
                        ),
                    )
                }
            }
            RunLogState(runs = runs.take(MAX_RUN_RECORDS))
        }.getOrDefault(RunLogState())
    }

    private fun upsertRunRecord(record: RunRecord): RunLogState = synchronized(fileLock) {
        val current = readRunLog()
        val filtered = current.runs.filterNot { it.runId == record.runId }
        val updatedRuns = (listOf(record) + filtered).take(MAX_RUN_RECORDS)
        val updated = current.copy(runs = updatedRuns)
        writeRunLog(updated)
        updated
    }

    private fun writeRunLog(state: RunLogState) {
        val arr = JSONArray()
        state.runs.forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("runId", r.runId)
                    put("startedAtEpochMs", r.startedAtEpochMs)
                    put("endedAtEpochMs", r.endedAtEpochMs ?: JSONObject.NULL)
                    put("direction", r.direction)
                    put("outcome", r.outcome?.name ?: JSONObject.NULL)
                    put("exitCode", r.exitCode ?: JSONObject.NULL)
                    put("blockedReason", r.blockedReason ?: JSONObject.NULL)
                    put("notificationSuppressed", r.notificationSuppressed)
                },
            )
        }
        val json = JSONObject().apply {
            put("runs", arr)
        }
        File(context.filesDir, RUN_LOG_FILE).writeText(json.toString(2))
    }
}
