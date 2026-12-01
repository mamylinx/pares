package com.pares.app.sync

import android.net.ConnectivityManager
import android.net.Network
import android.os.Environment
import android.util.Log
import com.pares.app.model.PairingConfig
import com.pares.app.model.PairingQrPayload
import com.pares.app.sync.PairingFiles.Companion.PAIRING_FILE
import com.pares.app.sync.PairingFiles.Companion.PREVIOUS_PAIRING_FILE
import com.pares.app.workspace.WorkspaceFilesystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class PairingCoordinator(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<UiSyncState>,
    private val activeRun: AtomicBoolean,
    private val fileLock: Any,
    private val files: PairingFiles,
    private val binaries: NativeBinaries,
    private val verification: WorkspaceVerification,
    private val cacheDir: File,
    private val wifi: WifiConnection,
) {
    fun pairViaQr(payload: PairingQrPayload, ssid: String, syncFolder: String) {
        val folder = WorkspaceFilesystem.resolveRoot(syncFolder).canonicalFile
        val storageRoot = Environment.getExternalStorageDirectory().canonicalFile
        require(folder != storageRoot && folder.parentFile != null) {
            "Choose a subfolder inside device storage, not the storage root itself"
        }
        synchronized(fileLock) {
            if (!activeRun.compareAndSet(false, true)) {
                state.update { it.copy(pairingFeedback = "Wait for the current transfer to finish") }
                return
            }
            state.update {
                it.copy(
                    isVerifyingPairing = true,
                    pairingVerified = false,
                    pairingFeedback = "Pairing with ${payload.host}…",
                )
            }
        }

        scope.launch {
            var tempDir: File? = null
            var permanentKeyFile: File? = null
            try {
                val resolvedSsid = ssid.trim().ifBlank { wifi.readCurrentWifiSsid().orEmpty().trim() }
                require(resolvedSsid.isNotBlank()) { "Connect to Wi-Fi or enter the Wi-Fi SSID first" }
                Log.i("pares", "Starting QR pairing with ${payload.username}@${payload.host}:${payload.port} on $resolvedSsid")
                val cm = verification.connectivityManager()
                val (matched, observed) = wifi.probeOfficeWifiNetwork(cm, resolvedSsid)
                val network = checkNotNull(matched) { wifi.describeWifiBlock(observed, resolvedSsid) }

                tempDir = Files.createTempDirectory(cacheDir.toPath(), "qr-pair-").toFile()
                val dotSsh = File(tempDir, ".ssh").apply { mkdirs() }

                val hostKeyLine = fetchAndVerifyHostKey(
                    network = network,
                    host = payload.host,
                    port = payload.port,
                    expectedFingerprint = payload.hostKeyFingerprintSha256,
                )
                val keyTokens = hostKeyLine.split(' ')
                File(dotSsh, "known_hosts").writeText("${payload.host} ${keyTokens[0]} ${keyTokens[1]}\n")

                val tempDropbearKey = convertTempEd25519ToDropbear(payload.tempPrivateKey, tempDir)
                val keyId = UUID.randomUUID().toString()
                permanentKeyFile = File(files.pendingKeyRoot, keyId)
                val permanentPubKey = generatePermanentDropbearKey(permanentKeyFile)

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
                verification.verifyWorkspacePairing(candidate)

                synchronized(fileLock) {
                    val previous = files.readPairing()
                    if (previous.isConfigured) {
                        files.writePairing(PREVIOUS_PAIRING_FILE, previous)
                    }
                    files.writePairing(PAIRING_FILE, candidate)
                    files.writeKnownHosts(candidate)
                    val workspaceState = files.loadWorkspaceState(candidate)
                    state.update { current ->
                        current.copy(
                            pairing = candidate,
                            folderSwitchFeedback = "",
                            workspaceReviews = workspaceState?.reviews.orEmpty(),
                            workspaceRecoveryPending = workspaceState?.pending?.isNotEmpty() == true,
                            pendingPairing = null,
                            pendingPublicKey = "",
                            pairingVerified = false,
                            hasPreviousPairing = previous.isConfigured || current.hasPreviousPairing,
                            isVerifyingPairing = false,
                            pairingFeedback = "Paired and verified.",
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
                        isVerifyingPairing = false,
                        pairingVerified = false,
                        pairingFeedback = error.message ?: "QR pairing failed",
                    )
                }
            } finally {
                tempDir?.deleteRecursively()
                activeRun.set(false)
            }
        }
    }

    private fun generatePermanentDropbearKey(keyFile: File): String {
        val generator = binaries.resolveNativeBinary("libdropbearkey.so", "dropbearkey")
            ?: error("Missing dropbearkey")
        val process = ProcessBuilder(generator.absolutePath, "-t", "ed25519", "-f", keyFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "Could not generate the phone key" }
        val publicKey = output.lineSequence().map(String::trim)
            .firstOrNull { it.startsWith("ssh-ed25519 ") } ?: error("Public key is missing")
        File("${keyFile.path}.pub").writeText(publicKey)
        return publicKey
    }

    private fun convertTempEd25519ToDropbear(priv64: ByteArray, tempDir: File): File {
        require(priv64.size == 64) { "Invalid temporary Ed25519 key size" }
        val converter = binaries.resolveNativeBinary("libdropbearconvert.so", "dropbearconvert")
            ?: error("Missing dropbearconvert")
        val pub32 = priv64.copyOfRange(32, 64)
        val openSshFile = File(tempDir, "temp_openssh")
        val dropbearFile = File(tempDir, "temp_dropbear")
        openSshFile.writeText(encodeOpenSshEd25519PrivateKey(pub32, priv64))

        val process = ProcessBuilder(
            converter.absolutePath,
            "openssh",
            "dropbear",
            openSshFile.absolutePath,
            dropbearFile.absolutePath,
        ).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "Could not prepare temporary SSH key: $out" }
        return dropbearFile
    }

    private fun exchangeKeysOverSsh(
        network: Network,
        cm: ConnectivityManager,
        tempHome: File,
        tempKey: File,
        payload: PairingQrPayload,
        permanentPubKey: String,
    ): String {
        val dbclient = binaries.resolveNativeBinary("libdbclient.so", "dbclient")
            ?: error("Missing dbclient")
        var hostPubKey = ""
        wifi.withWorkspaceNetwork(cm, network) {
            val process = ProcessBuilder(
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
            ).apply {
                environment()["HOME"] = tempHome.absolutePath
            }.start()

            val requestJson = JSONObject().put("publicKey", permanentPubKey).toString() + "\n"
            process.outputStream.use { it.write(requestJson.toByteArray()) }

            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                error("SSH pairing timed out")
            }
            val stdout = process.inputStream.bufferedReader().readText().trim()
            val stderr = process.errorStream.bufferedReader().readText().trim()
            if (process.exitValue() != 0) {
                val detail = stderr.ifBlank { "SSH authentication failed (QR code may be expired or already used)" }
                error("SSH pairing failed: $detail")
            }
            val json = JSONObject(stdout)
            check(json.optBoolean("ok", false)) { "Linux rejected pairing request" }
            hostPubKey = json.optString("hostPubKey", "").trim()
            check(LanDiscovery.parseHostKeyTokens(hostPubKey) != null) { "Invalid host public key returned by Linux" }
        }
        return hostPubKey
    }

    private fun fetchAndVerifyHostKey(
        network: Network,
        host: String,
        port: Int,
        expectedFingerprint: ByteArray,
    ): String {
        val socket = network.socketFactory.createSocket()
        return socket.use { s ->
            s.soTimeout = 5_000
            s.connect(InetSocketAddress(host, port), 5_000)
            val input = DataInputStream(s.getInputStream())
            val output = DataOutputStream(s.getOutputStream())

            // Read server banner line (ignore optional pre-banner lines per RFC 4253 §4.2).
            var banner = ""
            for (i in 0 until 16) {
                val line = readLineCrLf(input)
                if (line.startsWith("SSH-2.0-")) {
                    banner = line
                    break
                }
            }
            check(banner.startsWith("SSH-2.0-")) { "Target did not send an SSH-2.0 banner" }
            output.write("SSH-2.0-Pares_1.0\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()

            // Read server SSH_MSG_KEXINIT (20).
            val serverKex = readSshPacket(input)
            check(serverKex.isNotEmpty() && serverKex[0] == 20.toByte()) { "Expected SSH KEXINIT from server" }

            // Send minimal client SSH_MSG_KEXINIT (20) preferring curve25519-sha256 + ssh-ed25519.
            writeSshPacket(output, buildClientKexInit())

            // Send SSH_MSG_KEX_ECDH_INIT (30) with 32-byte ephemeral client key.
            val ecdhInit = ByteArrayOutputStream().apply {
                write(30)
                val qc = ByteArray(32).also { SecureRandom().nextBytes(it) }
                qc[0] = (qc[0].toInt() or 1).toByte()
                writeSshString(this, qc)
            }.toByteArray()
            writeSshPacket(output, ecdhInit)
            output.flush()

            // Read SSH_MSG_KEX_ECDH_REPLY (31) and extract K_S (host public key blob).
            var reply = readSshPacket(input)
            while (reply.isNotEmpty() && (reply[0].toInt() and 0xFF) == 2) { // SSH_MSG_IGNORE
                reply = readSshPacket(input)
            }
            check(reply.isNotEmpty() && (reply[0].toInt() and 0xFF) == 31) {
                "Expected SSH_MSG_KEX_ECDH_REPLY from server"
            }
            val buf = ByteBuffer.wrap(reply, 1, reply.size - 1)
            val ksLen = buf.getInt()
            check(ksLen in 1..4096 && buf.remaining() >= ksLen) { "Invalid host key blob in SSH reply" }
            val ks = ByteArray(ksLen).also { buf.get(it) }

            val digest = MessageDigest.getInstance("SHA-256").digest(ks)
            check(MessageDigest.isEqual(digest, expectedFingerprint)) {
                "Host key fingerprint mismatch: scanned QR does not match the computer at $host:$port"
            }

            // Verify key blob starts with ssh-ed25519.
            val ksBuf = ByteBuffer.wrap(ks)
            val typeLen = ksBuf.getInt()
            check(typeLen == 11 && ksBuf.remaining() >= 11) { "Host key is not ssh-ed25519" }
            val typeBytes = ByteArray(typeLen).also { ksBuf.get(it) }
            check(String(typeBytes, Charsets.US_ASCII) == "ssh-ed25519") { "Host key is not ssh-ed25519" }

            "ssh-ed25519 " + Base64.getEncoder().encodeToString(ks)
        }
    }

    private fun encodeOpenSshEd25519PrivateKey(pub32: ByteArray, priv64: ByteArray): String {
        val pubBlob = ByteArrayOutputStream().apply {
            writeSshString(this, "ssh-ed25519".toByteArray(Charsets.US_ASCII))
            writeSshString(this, pub32)
        }.toByteArray()

        val checkInt = SecureRandom().nextInt()
        val privSection = ByteArrayOutputStream().apply {
            writeInt(this, checkInt)
            writeInt(this, checkInt)
            writeSshString(this, "ssh-ed25519".toByteArray(Charsets.US_ASCII))
            writeSshString(this, pub32)
            writeSshString(this, priv64)
            writeSshString(this, ByteArray(0))
            var pad = 1
            while (size() % 8 != 0) {
                write(pad++)
            }
        }.toByteArray()

        val keyBytes = ByteArrayOutputStream().apply {
            write("openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII))
            writeSshString(this, "none".toByteArray(Charsets.US_ASCII))
            writeSshString(this, "none".toByteArray(Charsets.US_ASCII))
            writeSshString(this, ByteArray(0))
            writeInt(this, 1)
            writeSshString(this, pubBlob)
            writeSshString(this, privSection)
        }.toByteArray()

        val b64 = Base64.getEncoder().encodeToString(keyBytes).chunked(70).joinToString("\n")
        return "-----BEGIN OPENSSH PRIVATE KEY-----\n$b64\n-----END OPENSSH PRIVATE KEY-----\n"
    }

    private fun buildClientKexInit(): ByteArray = ByteArrayOutputStream().apply {
        write(20)
        write(ByteArray(16).also { SecureRandom().nextBytes(it) })
        val nameLists = listOf(
            "curve25519-sha256,curve25519-sha256@libssh.org",
            "ssh-ed25519",
            "aes128-ctr",
            "aes128-ctr",
            "hmac-sha2-256",
            "hmac-sha2-256",
            "none",
            "none",
            "",
            "",
        )
        for (list in nameLists) {
            writeSshString(this, list.toByteArray(Charsets.US_ASCII))
        }
        write(0)
        writeInt(this, 0)
    }.toByteArray()

    private fun readLineCrLf(input: DataInputStream): String {
        val out = ByteArrayOutputStream()
        while (out.size() < 256) {
            val b = input.readByte().toInt() and 0xFF
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString(Charsets.US_ASCII.name())
    }

    private fun readSshPacket(input: DataInputStream): ByteArray {
        val packetLen = input.readInt()
        check(packetLen in 2..65536) { "Invalid SSH packet length $packetLen" }
        val padLen = input.readUnsignedByte()
        val payloadLen = packetLen - 1 - padLen
        check(payloadLen >= 0) { "Invalid SSH padding length" }
        val payload = ByteArray(payloadLen)
        input.readFully(payload)
        if (padLen > 0) input.readFully(ByteArray(padLen))
        return payload
    }

    private fun writeSshPacket(output: DataOutputStream, payload: ByteArray) {
        val blockSize = 8
        var padLen = blockSize - ((payload.size + 5) % blockSize)
        if (padLen < 4) padLen += blockSize
        val packetLen = 1 + payload.size + padLen
        output.writeInt(packetLen)
        output.writeByte(padLen)
        output.write(payload)
        output.write(ByteArray(padLen))
    }

    private fun writeInt(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeSshString(out: ByteArrayOutputStream, data: ByteArray) {
        writeInt(out, data.size)
        out.write(data)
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
}
