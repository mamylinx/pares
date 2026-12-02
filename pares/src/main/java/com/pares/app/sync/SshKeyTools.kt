package com.pares.app.sync

import java.io.File

/** Creates and converts the Dropbear keys used during QR pairing. */
internal class SshKeyTools(private val binaries: NativeBinaries, private val runner: ProcessRunner) {
    fun generatePermanentDropbearKey(keyFile: File): String {
        val generator = binaries.requireDropbearKey()
        val result = runner.run(
            listOf(generator.absolutePath, "-t", "ed25519", "-f", keyFile.absolutePath),
            timeoutMs = 15_000,
        )
        check(result.exitCode == 0) { "Could not generate the phone key" }
        val publicKey = result.stdout.lineSequence().map(String::trim)
            .firstOrNull { it.startsWith("ssh-ed25519 ") } ?: error("Public key is missing")
        File("${keyFile.path}.pub").writeText(publicKey)
        return publicKey
    }

    fun convertTempEd25519ToDropbear(priv64: ByteArray, tempDir: File): File {
        require(priv64.size == 64) { "Invalid temporary Ed25519 key size" }
        val converter = binaries.requireDropbearConvert()
        val pub32 = priv64.copyOfRange(32, 64)
        val openSshFile = File(tempDir, "temp_openssh")
        val dropbearFile = File(tempDir, "temp_dropbear")
        openSshFile.writeText(Ed25519KeyCodec.encodeOpenSshPrivateKey(pub32, priv64))

        val result = runner.run(
            listOf(converter.absolutePath, "openssh", "dropbear", openSshFile.absolutePath, dropbearFile.absolutePath),
            timeoutMs = 15_000,
        )
        check(result.exitCode == 0) { "Could not prepare temporary SSH key: ${result.stdout}" }
        return dropbearFile
    }
}
