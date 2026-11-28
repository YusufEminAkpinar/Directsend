package com.directsend.transfer

import com.directsend.transfer.crypto.CpaceManager
import com.directsend.transfer.crypto.CryptoManager
import com.directsend.transfer.remote.RemoteRelayManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * Regression coverage for the security hardening:
 *  - authenticated chunk stream detects truncation / tampering,
 *  - Cloud Staging uses a high-entropy 128-bit key,
 *  - the transfer code is split into a relay channel + an off-relay secret.
 */
class SecurityHardeningTest {

    private val rnd = SecureRandom()

    private fun encrypt(key: javax.crypto.SecretKey, iv: ByteArray, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val enc = CryptoManager.createChunkedEncryptedOutputStream(out, key, iv)
        enc.write(data); enc.close()
        return out.toByteArray()
    }

    private fun decrypt(key: javax.crypto.SecretKey, iv: ByteArray, wire: ByteArray): ByteArray =
        CryptoManager.createChunkedDecryptedInputStream(ByteArrayInputStream(wire), key, iv).readBytes()

    @Test
    fun truncatedStreamIsRejected() {
        val key = CryptoManager.generateAesKey(); val iv = CryptoManager.generateIv()
        val data = ByteArray(200_000).also { rnd.nextBytes(it) }
        val wire = encrypt(key, iv, data)
        // Round trip is intact.
        assertArrayEquals(data, decrypt(key, iv, wire))
        // Dropping the authenticated FINAL marker must throw, not silently succeed.
        var threw = false
        try { decrypt(key, iv, wire.copyOf(wire.size - 21)) } catch (e: Exception) { threw = true }
        assertTrue("truncated stream must be rejected", threw)
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val key = CryptoManager.generateAesKey(); val iv = CryptoManager.generateIv()
        val wire = encrypt(key, iv, ByteArray(5000).also { rnd.nextBytes(it) })
        wire[10] = (wire[10].toInt() xor 1).toByte()
        var threw = false
        try { decrypt(key, iv, wire) } catch (e: Exception) { threw = true }
        assertTrue("tampered ciphertext must be rejected", threw)
    }

    @Test
    fun wrongKeyIsRejected() {
        val key = CryptoManager.generateAesKey(); val iv = CryptoManager.generateIv()
        val wire = encrypt(key, iv, ByteArray(5000).also { rnd.nextBytes(it) })
        var threw = false
        try { decrypt(CryptoManager.generateAesKey(), iv, wire) } catch (e: Exception) { threw = true }
        assertTrue("wrong key must be rejected", threw)
    }

    @Test
    fun stagingKeyDerivationIsDeterministicAndKeyed() {
        val k = ByteArray(16).also { rnd.nextBytes(it) }
        val salt = CryptoManager.generateSalt()
        assertArrayEquals(
            CryptoManager.deriveStagingKey(k, salt).encoded,
            CryptoManager.deriveStagingKey(k, salt).encoded
        )
        assertEquals(32, CryptoManager.deriveStagingKey(k, salt).encoded.size)
        val other = ByteArray(16).also { rnd.nextBytes(it) }
        assertFalse(
            CryptoManager.deriveStagingKey(other, salt).encoded
                .contentEquals(CryptoManager.deriveStagingKey(k, salt).encoded)
        )
    }

    @Test
    fun cpaceTranscriptBindingRejectsWrongPassword() {
        val salt = CryptoManager.generateSalt()
        val a = CpaceManager.startCpaceSession("482910", salt)
        val b = CpaceManager.startCpaceSession("111111", salt)
        val ka = CpaceManager.deriveKeys(a, b.publicShare, "482910", isSender = true)
        val kb = CpaceManager.deriveKeys(b, a.publicShare, "111111", isSender = false)
        assertFalse(ka.aesKey.encoded.contentEquals(kb.aesKey.encoded))
        assertFalse(CpaceManager.verifyConfirmationTag(ka.peerExpectedConfirmationTag, kb.localConfirmationTag))
    }

    @Test
    fun liveCodeSplitsIntoChannelAndSecret() {
        repeat(100) {
            val code = RemoteRelayManager.generatePairingCode()
            assertEquals(10, code.length)
            assertTrue(code.all { it.isDigit() })
            assertEquals(code.substring(0, 4), RemoteRelayManager.channelOf(code))
            assertEquals(code.substring(4), RemoteRelayManager.passwordOf(code))
            // The relay-visible channel must NOT reveal the secret password.
            assertFalse(RemoteRelayManager.channelOf(code).contains(RemoteRelayManager.passwordOf(code)))
        }
    }

    @Test
    fun stagingCodeBase32RoundTrips() {
        val sc = RemoteRelayManager.generateStagingCode()
        assertEquals(16, sc.keyBytes.size)
        val text = sc.asText()
        val parsed = RemoteRelayManager.parseStagingCode(text)
        assertNotNull(parsed)
        assertEquals(sc.channel, parsed!!.channel)
        assertArrayEquals(sc.keyBytes, parsed.keyBytes)
    }

    @Test
    fun qrParsingDistinguishesLiveAndStagingAndRejectsJunk() {
        val live = RemoteRelayManager.generatePairingCode()
        assertEquals(live, (RemoteRelayManager.parseQr(RemoteRelayManager.encodeLiveQr(live)) as? RemoteRelayManager.ParsedQr.Live)?.code)
        val sc = RemoteRelayManager.generateStagingCode()
        val ps = RemoteRelayManager.parseQr(RemoteRelayManager.encodeStagingQr(sc)) as? RemoteRelayManager.ParsedQr.Staging
        assertNotNull(ps)
        assertArrayEquals(sc.keyBytes, ps!!.code.keyBytes)
        assertNull(RemoteRelayManager.parseQr("123456"))
    }
}
