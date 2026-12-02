package com.pares.app.model

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingQrPayloadTest {
    private val validFp = ByteArray(32) { it.toByte() }
    private val validKey = ByteArray(64) { (it + 10).toByte() }

    private fun encode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun validJson(
        v: Any = 1,
        h: String = "192.168.1.42",
        p: Any = 22,
        u: String = "mamy",
        fp: String = encode(validFp),
        k: String = encode(validKey),
    ): String = JSONObject().apply {
        put("v", v)
        put("h", h)
        put("p", p)
        put("u", u)
        put("fp", fp)
        put("k", k)
    }.toString()

    @Test
    fun parsesValidV1Payload() {
        val result = PairingQrPayload.parse(validJson())
        assertTrue(result.isSuccess)
        val payload = result.getOrThrow()
        assertEquals(1, payload.version)
        assertEquals("192.168.1.42", payload.host)
        assertEquals(22, payload.port)
        assertEquals("mamy", payload.username)
        assertArrayEquals(validFp, payload.hostKeyFingerprintSha256)
        assertArrayEquals(validKey, payload.tempPrivateKey)
    }

    @Test
    fun rejectsUnsupportedVersion() {
        val result = PairingQrPayload.parse(validJson(v = 2))
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("Unsupported pairing QR version 2") == true)
    }

    @Test
    fun rejectsMalformedJson() {
        val result = PairingQrPayload.parse("not-json")
        assertTrue(result.isFailure)
    }

    @Test
    fun rejectsBlankHostOrUsername() {
        val blankHost = PairingQrPayload.parse(validJson(h = "  "))
        assertTrue(blankHost.isFailure)
        assertTrue(blankHost.exceptionOrNull()?.message?.contains("'h'") == true)

        val blankUser = PairingQrPayload.parse(validJson(u = ""))
        assertTrue(blankUser.isFailure)
        assertTrue(blankUser.exceptionOrNull()?.message?.contains("'u'") == true)
    }

    @Test
    fun rejectsOutOfRangePort() {
        assertTrue(PairingQrPayload.parse(validJson(p = 0)).isFailure)
        assertTrue(PairingQrPayload.parse(validJson(p = 65536)).isFailure)
    }

    @Test
    fun rejectsInvalidBase64OrWrongLengths() {
        assertTrue(PairingQrPayload.parse(validJson(fp = "!!!")).isFailure)
        assertTrue(PairingQrPayload.parse(validJson(fp = encode(ByteArray(31)))).isFailure)
        assertTrue(PairingQrPayload.parse(validJson(k = encode(ByteArray(32)))).isFailure)
        // Padded Base64 must be rejected.
        val padded = Base64.getUrlEncoder().encodeToString(validFp)
        assertTrue(PairingQrPayload.parse(validJson(fp = padded)).isFailure)
    }
}
