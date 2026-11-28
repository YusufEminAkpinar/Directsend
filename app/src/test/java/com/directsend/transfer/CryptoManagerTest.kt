package com.directsend.transfer

import com.directsend.transfer.crypto.CryptoManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random

class CryptoManagerTest {

    @Test
    fun benchmarkChunkedEncryptionSpeed() {
        val sizeMb = 20
        val testData = ByteArray(sizeMb * 1024 * 1024)
        Random(1).nextBytes(testData)

        val aesKey = CryptoManager.generateAesKey()
        val iv = CryptoManager.generateIv()

        val start = System.currentTimeMillis()

        val networkOut = ByteArrayOutputStream()
        val chunkedOut = CryptoManager.createChunkedEncryptedOutputStream(networkOut, aesKey, iv)
        chunkedOut.write(testData)
        chunkedOut.close()

        val encryptedData = networkOut.toByteArray()

        val chunkedIn = CryptoManager.createChunkedDecryptedInputStream(ByteArrayInputStream(encryptedData), aesKey, iv)
        val decryptedData = chunkedIn.readBytes()
        chunkedIn.close()

        val elapsedMs = System.currentTimeMillis() - start
        val speedMbPerSec = (sizeMb.toDouble() / (elapsedMs.toDouble() / 1000.0))
        println("Encryption + Decryption benchmark ($sizeMb MB): $elapsedMs ms -> $speedMbPerSec MB/s")

        assertArrayEquals(testData, decryptedData)
    }

    @Test
    fun testChunkedAesGcmStreamRoundtripSmallPayload() {
        val pairingCode = "482910"
        val originalText = "Hello Netcat Android Chunked E2EE Encryption!"
        val originalBytes = originalText.toByteArray(Charsets.UTF_8)

        val salt = CryptoManager.generateSalt()
        val iv = CryptoManager.generateIv()

        assertEquals(16, salt.size)
        assertEquals(12, iv.size)

        val key = CryptoManager.deriveKey(pairingCode, salt)

        // Encrypt stream using ChunkedEncryptedOutputStream
        val networkOut = ByteArrayOutputStream()
        val chunkedOut = CryptoManager.createChunkedEncryptedOutputStream(networkOut, key, iv)
        chunkedOut.write(originalBytes)
        chunkedOut.flush()
        chunkedOut.close()

        val ciphertext = networkOut.toByteArray()

        // Decrypt stream using ChunkedDecryptedInputStream
        val chunkedIn = CryptoManager.createChunkedDecryptedInputStream(ByteArrayInputStream(ciphertext), key, iv)
        val decryptedBytes = chunkedIn.readBytes()
        chunkedIn.close()

        assertArrayEquals(originalBytes, decryptedBytes)
        assertEquals(originalText, String(decryptedBytes, Charsets.UTF_8))
    }

    @Test
    fun testChunkedAesGcmStreamRoundtripLargePayload() {
        // Test large payload spanning across multiple 64 KB chunks
        val largeDataSize = 500 * 1024 // 500 KB (requires ~8 chunks of 64KB)
        val originalBytes = ByteArray(largeDataSize)
        Random(42).nextBytes(originalBytes)

        val aesKey = CryptoManager.generateAesKey()
        val iv = CryptoManager.generateIv()

        val networkOut = ByteArrayOutputStream()
        val chunkedOut = CryptoManager.createChunkedEncryptedOutputStream(networkOut, aesKey, iv, chunkSize = 64 * 1024)

        // Stream data in arbitrary 8 KB blocks
        val buffer = ByteArray(8192)
        val inStream = ByteArrayInputStream(originalBytes)
        var read: Int
        while (inStream.read(buffer).also { read = it } != -1) {
            chunkedOut.write(buffer, 0, read)
        }
        chunkedOut.close()

        val ciphertext = networkOut.toByteArray()

        // Decrypt stream
        val chunkedIn = CryptoManager.createChunkedDecryptedInputStream(ByteArrayInputStream(ciphertext), aesKey, iv)
        val decryptedBytes = chunkedIn.readBytes()
        chunkedIn.close()

        assertEquals(largeDataSize, decryptedBytes.size)
        assertArrayEquals(originalBytes, decryptedBytes)
    }

    @Test
    fun testRsaKeyExchangeAndChunkedAesGcmLocalE2EE() {
        // 1. Receiver generates RSA-2048 KeyPair
        val receiverKeyPair = CryptoManager.generateRsaKeyPair()
        val receiverPublicKeyBytes = receiverKeyPair.public.encoded

        // 2. Sender receives public key bytes and decodes it
        val reconstructedPublicKey = CryptoManager.decodeRsaPublicKey(receiverPublicKeyBytes)

        // 3. Sender generates random AES-256 session key & IV
        val aesKey = CryptoManager.generateAesKey()
        val iv = CryptoManager.generateIv()

        // 4. Sender encrypts AES key with Receiver's public key
        val encryptedAesKey = CryptoManager.encryptSecretKey(aesKey, reconstructedPublicKey)

        // 5. Receiver decrypts AES key using its private key
        val decryptedAesKey = CryptoManager.decryptSecretKey(encryptedAesKey, receiverKeyPair.private)

        assertEquals(aesKey.encoded.size, decryptedAesKey.encoded.size)
        assertArrayEquals(aesKey.encoded, decryptedAesKey.encoded)

        // 6. Verify chunked stream encryption/decryption with the exchanged key
        val originalText = "Local Chunked E2EE Payload Stream Test"
        val originalBytes = originalText.toByteArray(Charsets.UTF_8)

        val networkOut = ByteArrayOutputStream()
        val chunkedOut = CryptoManager.createChunkedEncryptedOutputStream(networkOut, aesKey, iv)
        chunkedOut.write(originalBytes)
        chunkedOut.close()

        val chunkedIn = CryptoManager.createChunkedDecryptedInputStream(ByteArrayInputStream(networkOut.toByteArray()), decryptedAesKey, iv)
        val decryptedBytes = chunkedIn.readBytes()
        chunkedIn.close()

        assertArrayEquals(originalBytes, decryptedBytes)
        assertEquals(originalText, String(decryptedBytes, Charsets.UTF_8))
    }
}
