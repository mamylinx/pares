package com.pares.app.sync

import android.net.Network
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Performs the first half of an SSH handshake solely to read and pin the
 * server host key. Kept separate from pairing orchestration so the security
 * critical path can be reviewed in isolation.
 */
internal object SshHostKeyProbe {
    fun fetch(network: Network, host: String, port: Int, expectedFingerprint: ByteArray): String {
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
}
