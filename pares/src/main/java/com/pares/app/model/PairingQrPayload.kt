package com.pares.app.model

import java.util.Base64
import org.json.JSONObject

data class PairingQrPayload(
    val version: Int,
    val host: String,
    val port: Int,
    val username: String,
    val hostKeyFingerprintSha256: ByteArray,
    val tempPrivateKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PairingQrPayload) return false
        return version == other.version &&
            host == other.host &&
            port == other.port &&
            username == other.username &&
            hostKeyFingerprintSha256.contentEquals(other.hostKeyFingerprintSha256) &&
            tempPrivateKey.contentEquals(other.tempPrivateKey)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + host.hashCode()
        result = 31 * result + port
        result = 31 * result + username.hashCode()
        result = 31 * result + hostKeyFingerprintSha256.contentHashCode()
        result = 31 * result + tempPrivateKey.contentHashCode()
        return result
    }

    companion object {
        const val SUPPORTED_VERSION = 1
        private const val FINGERPRINT_BYTES = 32
        private const val ED25519_PRIVATE_KEY_BYTES = 64

        fun parse(raw: String): Result<PairingQrPayload> = runCatching {
            val trimmed = raw.trim()
            require(trimmed.startsWith("{")) { "QR code is not a valid Pares pairing payload" }
            val json = JSONObject(trimmed)

            require(json.has("v")) { "QR payload is missing version field 'v'" }
            val version = json.getInt("v")
            require(version == SUPPORTED_VERSION) {
                "Unsupported pairing QR version $version; update Pares on both devices"
            }

            val host = json.optString("h", "").trim()
            require(host.isNotBlank()) { "QR payload is missing host address 'h'" }

            require(json.has("p")) { "QR payload is missing SSH port 'p'" }
            val port = json.getInt("p")
            require(port in 1..65535) { "QR payload has invalid SSH port $port" }

            val username = json.optString("u", "").trim()
            require(username.isNotBlank()) { "QR payload is missing Linux username 'u'" }

            val fpEncoded = json.optString("fp", "").trim()
            require(fpEncoded.isNotBlank()) { "QR payload is missing host fingerprint 'fp'" }
            val fp = decodeBase64Url(fpEncoded, "fp")
            require(fp.size == FINGERPRINT_BYTES) {
                "QR payload field 'fp' must decode to $FINGERPRINT_BYTES bytes (got ${fp.size})"
            }

            val keyEncoded = json.optString("k", "").trim()
            require(keyEncoded.isNotBlank()) { "QR payload is missing temporary key 'k'" }
            val tempKey = decodeBase64Url(keyEncoded, "k")
            require(tempKey.size == ED25519_PRIVATE_KEY_BYTES) {
                "QR payload field 'k' must decode to $ED25519_PRIVATE_KEY_BYTES bytes (got ${tempKey.size})"
            }

            PairingQrPayload(
                version = version,
                host = host,
                port = port,
                username = username,
                hostKeyFingerprintSha256 = fp,
                tempPrivateKey = tempKey,
            )
        }

        private fun decodeBase64Url(encoded: String, field: String): ByteArray {
            require(!encoded.contains('=')) { "QR payload field '$field' must use unpadded Base64url" }
            return try {
                Base64.getUrlDecoder().decode(encoded)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("QR payload field '$field' has invalid Base64url", e)
            }
        }
    }
}
