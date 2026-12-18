package dev.mandel.layer.remote

import dev.mandel.layer.remote.adb.AdbConnection
import dev.mandel.layer.remote.adb.AdbKey
import dev.mandel.layer.remote.adb.Bytes
import dev.mandel.layer.remote.adb.Pairing
import dev.mandel.layer.remote.adb.Spake2
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64

class AdbCryptoAndFramingTest {
    @Test
    fun spake2AgreementMatchesOnSamePasswordAndDiffersOnWrongPassword() {
        val clientName = "adb pair client\u0000".toByteArray(StandardCharsets.US_ASCII)
        val serverName = "adb pair server\u0000".toByteArray(StandardCharsets.US_ASCII)
        val pw = "123456".toByteArray(StandardCharsets.US_ASCII)
        val wrongPw = "654321".toByteArray(StandardCharsets.US_ASCII)
        val rng = SecureRandom()

        val alice = Spake2(true, clientName, serverName, pw, rng)
        val bob = Spake2(false, serverName, clientName, pw, rng)
        val aliceKey = alice.finish(bob.message)
        val bobKey = bob.finish(alice.message)

        assertNotNull(aliceKey)
        assertNotNull(bobKey)
        assertEquals(64, aliceKey!!.size)
        assertArrayEquals(aliceKey, bobKey)

        val wrongBob = Spake2(false, serverName, clientName, wrongPw, rng)
        val wrongKey = alice.finish(wrongBob.message)
        assertNotNull(wrongKey)
        assertFalse(aliceKey.contentEquals(wrongKey!!))

        // Invalid length / off-curve point rejected.
        assertNull(alice.finish(ByteArray(16)))
    }

    @Test
    fun hkdfProducesDeterministicExpectedLength() {
        val ikm = "shared-secret".toByteArray(StandardCharsets.US_ASCII)
        val info = "adb pairing_auth aes-128-gcm key".toByteArray(StandardCharsets.US_ASCII)
        val k1 = Pairing.hkdf(ikm, info, 16)
        val k2 = Pairing.hkdf(ikm, info, 16)
        assertEquals(16, k1.size)
        assertArrayEquals(k1, k2)
    }

    @Test
    fun adbKeyGeneratesPersistsAndFormatsPublicKeyStruct() {
        val dir = Files.createTempDirectory("adbkey-test").toFile()
        try {
            val k1 = AdbKey.load(dir)
            val pub1 = k1.adbPublicKey()
            assertTrue(pub1.endsWith(" layer@phone"))
            val b64 = pub1.substringBefore(" ")
            val struct = Base64.getDecoder().decode(b64)
            assertEquals(524, struct.size)
            assertEquals(64, Bytes.getIntLE(struct, 0)) // 64 32-bit words = 2048 bits

            // Reload returns identical key material.
            val k2 = AdbKey.load(dir)
            assertEquals(pub1, k2.adbPublicKey())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun adbWireMessageRoundTripsAndRejectsCorruptMagic() {
        val payload = "exec:id\u0000".toByteArray(StandardCharsets.UTF_8)
        val bos = ByteArrayOutputStream()
        AdbConnection.write(bos, AdbConnection.OPEN, 7, 0, payload)
        val raw = bos.toByteArray()
        assertEquals(24 + payload.size, raw.size)

        val decoded = AdbConnection.read(ByteArrayInputStream(raw))
        assertEquals(AdbConnection.OPEN, decoded.command)
        assertEquals(7, decoded.arg0)
        assertEquals(0, decoded.arg1)
        assertArrayEquals(payload, decoded.payload)

        // Corrupt magic field (bytes 20..23) -> must fail.
        raw[20] = (raw[20].toInt() xor 0xff).toByte()
        var threw = false
        try {
            AdbConnection.read(ByteArrayInputStream(raw))
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("expected IOException on corrupt adb header magic", threw)
    }
}
