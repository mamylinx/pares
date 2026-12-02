package com.pares.app.sync

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64

/** Encodes an Ed25519 key pair in the unencrypted OpenSSH private-key format. */
internal object Ed25519KeyCodec {
    fun encodeOpenSshPrivateKey(pub32: ByteArray, priv64: ByteArray): String {
        val pubBlob = ByteArrayOutputStream().apply {
            writeString(this, "ssh-ed25519".toByteArray(Charsets.US_ASCII))
            writeString(this, pub32)
        }.toByteArray()

        val checkInt = SecureRandom().nextInt()
        val privSection = ByteArrayOutputStream().apply {
            writeInt(this, checkInt)
            writeInt(this, checkInt)
            writeString(this, "ssh-ed25519".toByteArray(Charsets.US_ASCII))
            writeString(this, pub32)
            writeString(this, priv64)
            writeString(this, ByteArray(0))
            var pad = 1
            while (size() % 8 != 0) {
                write(pad++)
            }
        }.toByteArray()

        val keyBytes = ByteArrayOutputStream().apply {
            write("openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII))
            writeString(this, "none".toByteArray(Charsets.US_ASCII))
            writeString(this, "none".toByteArray(Charsets.US_ASCII))
            writeString(this, ByteArray(0))
            writeInt(this, 1)
            writeString(this, pubBlob)
            writeString(this, privSection)
        }.toByteArray()

        val b64 = Base64.getEncoder().encodeToString(keyBytes).chunked(70).joinToString("\n")
        return "-----BEGIN OPENSSH PRIVATE KEY-----\n$b64\n-----END OPENSSH PRIVATE KEY-----\n"
    }

    private fun writeInt(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeString(out: ByteArrayOutputStream, data: ByteArray) {
        writeInt(out, data.size)
        out.write(data)
    }
}
