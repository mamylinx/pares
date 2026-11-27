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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    val outboxUser: String? = null,
    val outboxKeyPath: String? = null,
    val outboxEnabled: Boolean = false,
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
    val lastSuccessInboxEpochMs: Long? = null,
    val lastSuccessOutboxEpochMs: Long? = null,
    val runs: List<RunRecord> = emptyList(),
)

data class BinaryProbeResult(
    val name: String,
    val path: String,
    val exitCode: Int,
    val output: String,
)

data class UiSyncState(
    val pairing: PairingConfig = PairingConfig(),
    val inboxPublicKey: String = "",
    val runLog: RunLogState = RunLogState(),
    val isRunning: Boolean = false,
    val statusMessage: String = "Idle",
    val notificationSuppressed: Boolean = false,
    val binaryProbes: List<BinaryProbeResult> = emptyList(),
)

class SyncRunner(private val context: Context) {

    companion object {
        private const val TAG = "pp_sync"
        private const val CHANNEL_ID = "pp_sync_status"
        private const val NOTIFICATION_ID = 1001
        private const val PAIRING_FILE = "pairing.json"
        private const val RUN_LOG_FILE = "run_log.json"
        private const val MAX_RUN_RECORDS = 100
        private const val MIN_FREE_BYTES = 50L * 1024L * 1024L
        private const val CONNECT_DEADLINE_MS = 10_000L
        private const val IDLE_DEADLINE_MS = 60_000L

        val INBOX_DIR: File
            get() = File(Environment.getExternalStorageDirectory(), "Documents/Inbox")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeRun = AtomicBoolean(false)
    private val fileLock = Any()

    private val sshHomeDir: File
        get() = File(context.filesDir, "ssh").apply { mkdirs() }

    private val sshDotDir: File
        get() = File(sshHomeDir, ".ssh").apply { mkdirs() }

    private val inboxKeyFile: File
        get() = File(sshHomeDir, "inbox_ed25519")

    private val inboxPubFile: File
        get() = File(sshHomeDir, "inbox_ed25519.pub")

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
        val pubKey = if (inboxPubFile.exists()) inboxPubFile.readText().trim() else ""
        return UiSyncState(
            pairing = pairing,
            inboxPublicKey = pubKey,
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

    fun generateInboxKeyPair(): Result<String> = runCatching {
        val dropbearKey = resolveNativeBinary("libdropbearkey.so", "dropbearkey")
            ?: error("dropbearkey binary not found in ${context.applicationInfo.nativeLibraryDir}")

        if (inboxKeyFile.exists()) inboxKeyFile.delete()
        if (inboxPubFile.exists()) inboxPubFile.delete()

        val process = ProcessBuilder(dropbearKey.absolutePath, "-t", "ed25519", "-f", inboxKeyFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()
        if (exit != 0) {
            error("dropbearkey exited with $exit: $output")
        }

        val pubLine = output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("ssh-ed25519 ") }
            ?: error("Could not parse ssh-ed25519 public key from dropbearkey output")

        inboxPubFile.writeText("$pubLine\n")
        val updatedPairing = _state.value.pairing.copy(inboxKeyPath = inboxKeyFile.absolutePath)
        savePairing(updatedPairing)
        _state.value = _state.value.copy(
            pairing = updatedPairing,
            inboxPublicKey = pubLine,
        )
        pubLine
    }

    fun savePairing(config: PairingConfig) {
        val effective = config.copy(
            inboxKeyPath = config.inboxKeyPath.ifBlank { inboxKeyFile.absolutePath },
        )
        synchronized(fileLock) {
            val json = JSONObject().apply {
                put("officeSsid", effective.officeSsid.trim())
                put("host", effective.host.trim())
                put("port", effective.port)
                put("inboxUser", effective.inboxUser.trim())
                put("inboxKeyPath", effective.inboxKeyPath)
                put("hostPubKey", effective.hostPubKey.trim())
                put("outboxUser", effective.outboxUser ?: JSONObject.NULL)
                put("outboxKeyPath", effective.outboxKeyPath ?: JSONObject.NULL)
                put("outboxEnabled", effective.outboxEnabled)
            }
            File(context.filesDir, PAIRING_FILE).writeText(json.toString(2))
            writeKnownHosts(effective)
        }
        _state.value = _state.value.copy(pairing = effective)
    }

    private fun writeKnownHosts(config: PairingConfig) {
        if (config.host.isBlank() || config.hostPubKey.isBlank()) return
        val hostEntry = if (config.port == 22) {
            config.host.trim()
        } else {
            "[${config.host.trim()}]:${config.port}"
        }
        val keyTokens = config.hostPubKey.trim().split(Regex("\\s+")).take(2)
        if (keyTokens.size < 2) return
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

    fun requestSync(trigger: String) {
        if (!activeRun.compareAndSet(false, true)) {
            Log.i(TAG, "Sync already active; ignoring duplicate request ($trigger)")
            return
        }
        scope.launch {
            try {
                executeInboxSync(trigger)
            } finally {
                activeRun.set(false)
            }
        }
    }

    private fun executeInboxSync(trigger: String) {
        val runId = UUID.randomUUID().toString().take(8)
        val startedAt = System.currentTimeMillis()
        val suppressed = !canPostNotifications()
        val pairing = readPairing()
        synchronized(fileLock) {
            writeKnownHosts(pairing)
        }

        val initialRecord = RunRecord(
            runId = runId,
            startedAtEpochMs = startedAt,
            endedAtEpochMs = null,
            direction = "INBOX",
            outcome = null,
            notificationSuppressed = suppressed,
        )
        upsertRunRecord(initialRecord)
        _state.value = _state.value.copy(
            isRunning = true,
            statusMessage = "Checking prerequisites ($trigger)...",
            notificationSuppressed = suppressed,
        )

        val blockReason = validatePrerequisites(pairing)
        if (blockReason != null) {
            finishRun(
                record = initialRecord.copy(
                    endedAtEpochMs = System.currentTimeMillis(),
                    outcome = SyncOutcome.BLOCKED,
                    blockedReason = blockReason,
                ),
                statusMessage = "Blocked: $blockReason",
            )
            return
        }

        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
        val (wifiNetwork, observedSsid) = probeOfficeWifiNetwork(connectivityManager, pairing.officeSsid)
        if (wifiNetwork == null) {
            val reason = describeWifiBlock(observedSsid, pairing.officeSsid)
            finishRun(
                record = initialRecord.copy(
                    endedAtEpochMs = System.currentTimeMillis(),
                    outcome = SyncOutcome.BLOCKED,
                    blockedReason = reason,
                ),
                statusMessage = "Blocked: $reason",
            )
            return
        }

        val rsyncBin = resolveNativeBinary("librsync.so", "rsync")
        val dbclientBin = resolveNativeBinary("libdbclient.so", "dbclient")
        if (rsyncBin == null || dbclientBin == null) {
            finishRun(
                record = initialRecord.copy(
                    endedAtEpochMs = System.currentTimeMillis(),
                    outcome = SyncOutcome.FAILED,
                    blockedReason = "Missing native rsync or dbclient binary",
                ),
                statusMessage = "Failed: Missing native binaries",
            )
            return
        }

        val wifiLost = AtomicBoolean(false)
        var processRef: Process? = null
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (network == wifiNetwork) {
                    wifiLost.set(true)
                    processRef?.let(::terminateProcessTree)
                }
            }
        }

        try {
            connectivityManager.bindProcessToNetwork(wifiNetwork)
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            connectivityManager.registerNetworkCallback(request, networkCallback)

            val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(startedAt))
            val sshCmd = "${dbclientBin.absolutePath} -i ${pairing.inboxKeyPath} -p ${pairing.port}"
            val cmd = listOf(
                rsyncBin.absolutePath,
                "-rt",
                "--checksum",
                "--info=progress2",
                "--partial-dir=/Partials",
                "--backup",
                "--backup-dir=/DatedTrash/$dateStamp-$runId",
                "--exclude=Partials/",
                "--exclude=DatedTrash/",
                "-e",
                sshCmd,
                "${INBOX_DIR.absolutePath}/",
                "${pairing.inboxUser}@${pairing.host}:Inbox/",
            )

            _state.value = _state.value.copy(statusMessage = "Syncing Inbox...")
            val pb = ProcessBuilder(cmd).apply {
                environment()["HOME"] = sshHomeDir.absolutePath
            }
            val process = pb.start()
            processRef = process

            val lastOutputMs = AtomicLong(System.currentTimeMillis())
            val outputTail = StringBuilder()

            val stdoutThread = Thread {
                process.inputStream.bufferedReader().forEachLine { line ->
                    lastOutputMs.set(System.currentTimeMillis())
                    synchronized(outputTail) {
                        if (outputTail.length > 2000) outputTail.delete(0, 1000)
                        outputTail.appendLine(line)
                    }
                }
            }.apply { start() }

            val stderrThread = Thread {
                process.errorStream.bufferedReader().forEachLine { line ->
                    lastOutputMs.set(System.currentTimeMillis())
                    synchronized(outputTail) {
                        if (outputTail.length > 2000) outputTail.delete(0, 1000)
                        outputTail.appendLine(line)
                    }
                }
            }.apply { start() }

            var timedOutReason: String? = null
            val transferStartMs = System.currentTimeMillis()
            while (process.isAlive) {
                if (wifiLost.get()) {
                    timedOutReason = "Office Wi-Fi lost during transfer"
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

            stdoutThread.join(1000)
            stderrThread.join(1000)

            val exitCode = if (process.isAlive) -1 else process.exitValue()
            val (outcome, message) = when {
                wifiLost.get() -> SyncOutcome.INTERRUPTED to "Interrupted: Office Wi-Fi lost"
                timedOutReason != null -> SyncOutcome.INTERRUPTED to "Interrupted: $timedOutReason"
                exitCode == 0 -> SyncOutcome.COMPLETE to "Inbox sync complete"
                else -> SyncOutcome.FAILED to "Failed (exit $exitCode)"
            }

            finishRun(
                record = initialRecord.copy(
                    endedAtEpochMs = System.currentTimeMillis(),
                    outcome = outcome,
                    exitCode = exitCode,
                    blockedReason = timedOutReason ?: if (outcome == SyncOutcome.FAILED) outputTail.toString().takeLast(240) else null,
                ),
                statusMessage = message,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Inbox sync error", t)
            finishRun(
                record = initialRecord.copy(
                    endedAtEpochMs = System.currentTimeMillis(),
                    outcome = SyncOutcome.FAILED,
                    blockedReason = t.message ?: t.javaClass.simpleName,
                ),
                statusMessage = "Failed: ${t.message ?: t.javaClass.simpleName}",
            )
        } finally {
            runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
            connectivityManager.bindProcessToNetwork(null)
        }
    }

    private fun finishRun(record: RunRecord, statusMessage: String) {
        val updatedLog = upsertRunRecord(record)
        _state.value = _state.value.copy(
            isRunning = false,
            statusMessage = statusMessage,
            runLog = updatedLog,
            notificationSuppressed = record.notificationSuppressed,
        )
        if (!record.notificationSuppressed) {
            postNotification(statusMessage)
        }
    }

    private fun validatePrerequisites(pairing: PairingConfig): String? {
        if (!pairing.isConfigured) return "Pairing not configured"
        if (!Environment.isExternalStorageManager()) return "All-files storage permission missing"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "Location permission missing"
        }
        val locationManager = context.getSystemService(LocationManager::class.java)
        if (!locationManager.isLocationEnabled) return "System Location Services disabled"

        val inbox = INBOX_DIR
        if (!inbox.exists()) inbox.mkdirs()
        if (!inbox.isDirectory || !inbox.canRead()) return "Inbox folder unreadable (${inbox.absolutePath})"

        val statFs = StatFs(Environment.getExternalStorageDirectory().absolutePath)
        if (statFs.availableBytes < MIN_FREE_BYTES) {
            return "Insufficient local storage (< 50 MiB free)"
        }
        if (!knownHostsFile.exists() || knownHostsFile.readText().isBlank()) {
            return "Workstation SSH host key not pinned"
        }
        if (!File(pairing.inboxKeyPath).exists()) {
            return "Client SSH key missing"
        }
        return null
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
            latch.await(1500, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }

        val matched = matchedNetwork.get()
        val observed = if (matched != null) targetSsid else (callbackSsid.get() ?: firstObservedSsid)
        return matched to observed
    }

    private fun describeWifiBlock(observedSsid: String?, expectedSsid: String): String {
        return when (observedSsid) {
            null -> "Office Wi-Fi unavailable or SSID hidden"
            else -> "Not on office Wi-Fi (connected: $observedSsid, expected: $expectedSsid)"
        }
    }

    private fun readSsid(caps: NetworkCapabilities): String? {
        extractSsid(caps.transportInfo as? WifiInfo)?.let { return it }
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

    private fun terminateProcessTree(process: Process) {
        runCatching {
            val pid = runCatching {
                val field = process.javaClass.getDeclaredField("pid")
                field.isAccessible = true
                field.getInt(process)
            }.getOrNull()
            if (pid != null && pid > 0) {
                runCatching {
                    ProcessBuilder("pkill", "-KILL", "-P", pid.toString()).start().waitFor(500, TimeUnit.MILLISECONDS)
                }
            }
            process.destroyForcibly()
        }
    }

    private fun resolveNativeBinary(vararg names: String): File? {
        val dir = File(context.applicationInfo.nativeLibraryDir)
        return names.map { File(dir, it) }.firstOrNull { it.exists() && it.canExecute() }
            ?: names.map { File(dir, it) }.firstOrNull { it.exists() }
    }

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
            .setContentTitle("pp_sync")
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun readPairing(): PairingConfig {
        val file = File(context.filesDir, PAIRING_FILE)
        if (!file.exists()) return PairingConfig(inboxKeyPath = inboxKeyFile.absolutePath)
        return runCatching {
            val json = JSONObject(file.readText())
            PairingConfig(
                officeSsid = json.optString("officeSsid", ""),
                host = json.optString("host", ""),
                port = json.optInt("port", 22),
                inboxUser = json.optString("inboxUser", "pp-sync"),
                inboxKeyPath = json.optString("inboxKeyPath", inboxKeyFile.absolutePath),
                hostPubKey = json.optString("hostPubKey", ""),
                outboxUser = json.optString("outboxUser").takeIf { !json.isNull("outboxUser") && it.isNotBlank() },
                outboxKeyPath = json.optString("outboxKeyPath").takeIf { !json.isNull("outboxKeyPath") && it.isNotBlank() },
                outboxEnabled = json.optBoolean("outboxEnabled", false),
            )
        }.getOrDefault(PairingConfig(inboxKeyPath = inboxKeyFile.absolutePath))
    }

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
                            direction = item.optString("direction", "INBOX"),
                            outcome = outcome,
                            exitCode = if (item.isNull("exitCode")) null else item.getInt("exitCode"),
                            blockedReason = item.optString("blockedReason").takeIf { !item.isNull("blockedReason") && it.isNotBlank() },
                            notificationSuppressed = item.optBoolean("notificationSuppressed", false),
                        ),
                    )
                }
            }
            RunLogState(
                lastSuccessInboxEpochMs = if (json.isNull("lastSuccessInboxEpochMs")) null else json.getLong("lastSuccessInboxEpochMs"),
                lastSuccessOutboxEpochMs = if (json.isNull("lastSuccessOutboxEpochMs")) null else json.getLong("lastSuccessOutboxEpochMs"),
                runs = runs,
            )
        }.getOrDefault(RunLogState())
    }

    private fun upsertRunRecord(record: RunRecord): RunLogState = synchronized(fileLock) {
        val current = readRunLog()
        val filtered = current.runs.filterNot { it.runId == record.runId }
        val updatedRuns = (listOf(record) + filtered).take(MAX_RUN_RECORDS)
        val lastInbox = if (record.direction == "INBOX" && record.outcome == SyncOutcome.COMPLETE) {
            record.endedAtEpochMs ?: System.currentTimeMillis()
        } else {
            current.lastSuccessInboxEpochMs
        }
        val updated = current.copy(
            lastSuccessInboxEpochMs = lastInbox,
            runs = updatedRuns,
        )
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
            put("lastSuccessInboxEpochMs", state.lastSuccessInboxEpochMs ?: JSONObject.NULL)
            put("lastSuccessOutboxEpochMs", state.lastSuccessOutboxEpochMs ?: JSONObject.NULL)
            put("runs", arr)
        }
        File(context.filesDir, RUN_LOG_FILE).writeText(json.toString(2))
    }
}
