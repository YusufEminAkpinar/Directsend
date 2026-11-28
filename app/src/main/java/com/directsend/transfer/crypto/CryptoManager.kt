package com.directsend.transfer.crypto

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CryptoManager {

    private const val ALGORITHM_AES = "AES"
    private const val TRANSFORMATION_RSA = "RSA/ECB/PKCS1Padding"
    private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val ITERATION_COUNT = 10000
    private const val KEY_LENGTH_BITS = 256

    const val SALT_SIZE_BYTES = 16
    const val IV_SIZE_BYTES = 12
    const val CHUNK_SIZE_BYTES = 256 * 1024 // 256 KB per chunk for high throughput & low latency

    // Authenticated chunk framing (v2). Each chunk on the wire is:
    //   [1 byte type][4 byte big-endian ciphertext length][ciphertext+tag]
    // The type byte is bound into the GCM AAD together with the chunk index, so
    // any tamper (reorder, drop, truncate, flip final flag) fails tag ver
    // verification instead of being silently accepted.
    const val CHUNK_TYPE_DATA: Int = 0x00
    const val CHUNK_TYPE_FINAL: Int = 0x01
    const val GCM_TAG_BYTES = 16
    // Largest ciphertext length a receiver will allocate for one chunk. Bounds
    // memory use against a peer/relay that announces a huge length.
    const val MAX_ENCRYPTED_CHUNK_BYTES = CHUNK_SIZE_BYTES + 256

    private val secureRandom = SecureRandom()

    /**
     * HKDF-SHA256 expand (RFC 5869) to an arbitrary output length.
     * Used to stretch a high-entropy shared secret (e.g. the 128-bit Cloud
     * Staging key) into a 256-bit AES key bound to the transfer salt.
     */
    fun hkdfExpand(prk: ByteArray, info: ByteArray, outLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val out = ByteArray(outLen)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < outLen) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, outLen - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }

    /**
     * Derive a 256-bit AES-GCM key for Cloud Staging from a random 128-bit key
     * (carried out-of-band in the QR code / long manual code, never sent to the
     * relay) and the per-transfer salt. Because the key is high-entropy, a relay
     * that holds the ciphertext cannot brute-force it (unlike a 6-digit code).
     */
    fun deriveStagingKey(stagingKey128: ByteArray, salt: ByteArray): SecretKey {
        val prk = hmacSha256(salt, stagingKey128)
        val keyBytes = hkdfExpand(prk, "DirectSend-Staging-v2-aes-key".toByteArray(Charsets.UTF_8), 32)
        return SecretKeySpec(keyBytes, ALGORITHM_AES)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * Derive a 256-bit AES secret key from a 6-digit pairing code and salt using PBKDF2.
     */
    fun deriveKey(pairingCode: String, salt: ByteArray): SecretKey {
        val pbeKeySpec = PBEKeySpec(
            pairingCode.toCharArray(),
            salt,
            ITERATION_COUNT,
            KEY_LENGTH_BITS
        )
        val keyFactory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM)
        val keyBytes = keyFactory.generateSecret(pbeKeySpec).encoded
        return SecretKeySpec(keyBytes, ALGORITHM_AES)
    }

    /**
     * Compute a deterministic 4-digit Safety PIN from a shared SecretKey + IV.
     * Later show it to user to ensure the file is not intercepted.
     */
    fun computeSafetyPin(secretKey: SecretKey, iv: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(secretKey.encoded)
        digest.update(iv)
        val hash = digest.digest()
        val num = ((hash[0].toInt() and 0xFF) shl 8) or (hash[1].toInt() and 0xFF)
        val pin = num % 10000
        return String.format(Locale.US, "%04d", pin)
    }

    /**
     * Generate a cryptographically secure random 256-bit AES SecretKey.
     */
    fun generateAesKey(): SecretKey {
        val keyGen = KeyGenerator.getInstance(ALGORITHM_AES)
        keyGen.init(KEY_LENGTH_BITS, secureRandom)
        return keyGen.generateKey()
    }

    /**
     * Generate an RSA-2048 KeyPair for asymmetric key exchange.
     */
    fun generateRsaKeyPair(): KeyPair {
        val keyGen = KeyPairGenerator.getInstance("RSA")
        keyGen.initialize(2048, secureRandom)
        return keyGen.generateKeyPair()
    }

    /**
     * Reconstruct an RSA PublicKey from encoded X.509 bytes.
     */
    fun decodeRsaPublicKey(encodedBytes: ByteArray): PublicKey {
        val spec = X509EncodedKeySpec(encodedBytes)
        val keyFactory = KeyFactory.getInstance("RSA")
        return keyFactory.generatePublic(spec)
    }

    /**
     * Encrypt an AES SecretKey with an RSA PublicKey.
     */
    fun encryptSecretKey(secretKey: SecretKey, publicKey: PublicKey): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION_RSA)
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        return cipher.doFinal(secretKey.encoded)
    }

    /**
     * Decrypt an AES SecretKey with an RSA PrivateKey.
     */
    fun decryptSecretKey(encryptedKeyBytes: ByteArray, privateKey: PrivateKey): SecretKey {
        val cipher = Cipher.getInstance(TRANSFORMATION_RSA)
        cipher.init(Cipher.DECRYPT_MODE, privateKey)
        val aesKeyBytes = cipher.doFinal(encryptedKeyBytes)
        return SecretKeySpec(aesKeyBytes, ALGORITHM_AES)
    }

    /**
     * Generate 16 cryptographically secure random bytes for PBKDF2 salt.
     */
    fun generateSalt(): ByteArray {
        val salt = ByteArray(SALT_SIZE_BYTES)
        secureRandom.nextBytes(salt)
        return salt
    }

    /**
     * Generate 12 cryptographically secure random bytes for AES-GCM IV (Nonce).
     */
    fun generateIv(): ByteArray {
        val iv = ByteArray(IV_SIZE_BYTES)
        secureRandom.nextBytes(iv)
        return iv
    }

    /**
     * Compute a unique 12-byte IV for a specific chunk index by XORing the chunkIndex into baseIv.
     */
    fun computeChunkIv(baseIv: ByteArray, chunkIndex: Long): ByteArray {
        val iv = baseIv.copyOf(IV_SIZE_BYTES)
        for (i in 0 until 8) {
            val byteVal = ((chunkIndex ushr (56 - i * 8)) and 0xFF).toByte()
            iv[4 + i] = (iv[4 + i].toInt() xor byteVal.toInt()).toByte()
        }
        return iv
    }

    fun createChunkedEncryptedOutputStream(
        delegate: OutputStream,
        key: SecretKey,
        baseIv: ByteArray,
        chunkSize: Int = CHUNK_SIZE_BYTES
    ): OutputStream = ChunkedEncryptedOutputStream(delegate, key, baseIv, chunkSize)

    fun createChunkedDecryptedInputStream(
        delegate: InputStream,
        key: SecretKey,
        baseIv: ByteArray
    ): InputStream = ChunkedDecryptedInputStream(delegate, key, baseIv)
}

class ChunkedEncryptedOutputStream(
    private val delegate: OutputStream,
    private val key: SecretKey,
    private val baseIv: ByteArray,
    private val chunkSize: Int = CryptoManager.CHUNK_SIZE_BYTES
) : OutputStream() {

    private val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val buffer = ByteArray(chunkSize)
    private val encryptedBuffer = ByteArray(chunkSize + CryptoManager.GCM_TAG_BYTES + 16)
    private val headerBuf = ByteArray(5)
    private val aad = ByteArray(9)
    private var bufferPos = 0
    private var chunkIndex = 0L
    private var isClosed = false

    override fun write(b: Int) {
        if (isClosed) throw IOException("Stream is closed")
        buffer[bufferPos++] = b.toByte()
        if (bufferPos == chunkSize) {
            emitChunk(buffer, bufferPos, CryptoManager.CHUNK_TYPE_DATA)
            bufferPos = 0
        }
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (isClosed) throw IOException("Stream is closed")
        var bytesWritten = 0
        while (bytesWritten < len) {
            val toCopy = minOf(len - bytesWritten, chunkSize - bufferPos)
            System.arraycopy(b, off + bytesWritten, buffer, bufferPos, toCopy)
            bufferPos += toCopy
            bytesWritten += toCopy
            if (bufferPos == chunkSize) {
                emitChunk(buffer, bufferPos, CryptoManager.CHUNK_TYPE_DATA)
                bufferPos = 0
            }
        }
    }

    /**
     * Encrypt and write one framed chunk. The chunk index and type byte are
     * authenticated as AAD so the receiver can detect reordering, dropped
     * chunks, truncation, and a forged final marker.
     */
    private fun emitChunk(data: ByteArray, len: Int, type: Int) {
        val idx = chunkIndex++
        val chunkIv = CryptoManager.computeChunkIv(baseIv, idx)
        val spec = GCMParameterSpec(128, chunkIv)
        cipher.init(Cipher.ENCRYPT_MODE, key, spec)
        cipher.updateAAD(buildAad(idx, type))
        val encryptedLen = cipher.doFinal(data, 0, len, encryptedBuffer, 0)
        headerBuf[0] = (type and 0xFF).toByte()
        headerBuf[1] = ((encryptedLen ushr 24) and 0xFF).toByte()
        headerBuf[2] = ((encryptedLen ushr 16) and 0xFF).toByte()
        headerBuf[3] = ((encryptedLen ushr 8) and 0xFF).toByte()
        headerBuf[4] = (encryptedLen and 0xFF).toByte()
        delegate.write(headerBuf, 0, 5)
        delegate.write(encryptedBuffer, 0, encryptedLen)
        delegate.flush() // push chunk + header to socket immediately
    }

    private fun buildAad(idx: Long, type: Int): ByteArray {
        for (i in 0 until 8) {
            aad[i] = ((idx ushr (56 - i * 8)) and 0xFF).toByte()
        }
        aad[8] = (type and 0xFF).toByte()
        return aad
    }

    override fun flush() {
        // Partial data must NOT be emitted here as a chunk: a chunk boundary is
        // only created when the buffer is full or at close(). Flushing mid-chunk
        // would otherwise fragment a single logical chunk. Just flush the socket.
        delegate.flush()
    }

    override fun close() {
        if (isClosed) return
        try {
            if (bufferPos > 0) {
                emitChunk(buffer, bufferPos, CryptoManager.CHUNK_TYPE_DATA)
                bufferPos = 0
            }
            // Authenticated end-of-stream: an empty FINAL chunk. The receiver
            // treats a stream that ends WITHOUT this marker as truncated.
            emitChunk(buffer, 0, CryptoManager.CHUNK_TYPE_FINAL)
            delegate.flush()
        } finally {
            isClosed = true
        }
    }
}

class ChunkedDecryptedInputStream(
    private val delegate: InputStream,
    private val key: SecretKey,
    private val baseIv: ByteArray
) : InputStream() {

    private val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val headerBuf = ByteArray(5)
    private val aad = ByteArray(9)
    private var chunkIndex = 0L
    private var encryptedBuffer = ByteArray(CryptoManager.CHUNK_SIZE_BYTES + CryptoManager.GCM_TAG_BYTES + 16)
    private var decryptedBuffer = ByteArray(CryptoManager.CHUNK_SIZE_BYTES + CryptoManager.GCM_TAG_BYTES + 16)
    private var decryptedPos = 0
    private var decryptedLen = 0
    private var isEof = false
    private var sawFinal = false

    override fun read(): Int {
        if (!ensureData()) return -1
        val b = decryptedBuffer[decryptedPos].toInt() and 0xFF
        decryptedPos++
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!ensureData()) return -1
        val available = decryptedLen - decryptedPos
        val toRead = minOf(len, available)
        System.arraycopy(decryptedBuffer, decryptedPos, b, off, toRead)
        decryptedPos += toRead
        return toRead
    }

    private fun ensureData(): Boolean {
        while (decryptedPos >= decryptedLen) {
            if (isEof) return false

            val type = readTypeOrEof(delegate)
            if (type == -1) {
                // Stream ended. Only legitimate if we already consumed the
                // authenticated FINAL marker; otherwise it was truncated
                // (by a malicious relay, a dropped connection, or a short file).
                isEof = true
                if (!sawFinal) {
                    throw EOFException("Encrypted stream truncated: ended before authenticated final marker")
                }
                return false
            }
            if (type != CryptoManager.CHUNK_TYPE_DATA && type != CryptoManager.CHUNK_TYPE_FINAL) {
                throw IOException("Corrupt stream: unknown chunk type $type")
            }

            val encryptedChunkSize = readLen(delegate)
            if (encryptedChunkSize < CryptoManager.GCM_TAG_BYTES ||
                encryptedChunkSize > CryptoManager.MAX_ENCRYPTED_CHUNK_BYTES
            ) {
                throw IOException("Corrupt stream: implausible chunk length $encryptedChunkSize")
            }

            if (encryptedBuffer.size < encryptedChunkSize) {
                encryptedBuffer = ByteArray(encryptedChunkSize)
                decryptedBuffer = ByteArray(encryptedChunkSize)
            }
            readFully(delegate, encryptedBuffer, encryptedChunkSize)

            val idx = chunkIndex++
            val chunkIv = CryptoManager.computeChunkIv(baseIv, idx)
            val spec = GCMParameterSpec(128, chunkIv)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            cipher.updateAAD(buildAad(idx, type))
            // A wrong key/code, tampered byte, flipped type, reordered or dropped
            // chunk all make this throw AEADBadTagException.
            decryptedLen = cipher.doFinal(encryptedBuffer, 0, encryptedChunkSize, decryptedBuffer, 0)
            decryptedPos = 0

            if (type == CryptoManager.CHUNK_TYPE_FINAL) {
                sawFinal = true
                isEof = true
                // FINAL carries no plaintext; if it somehow did, ignore it.
                return decryptedLen > 0
            }
        }
        return true
    }

    private fun buildAad(idx: Long, type: Int): ByteArray {
        for (i in 0 until 8) {
            aad[i] = ((idx ushr (56 - i * 8)) and 0xFF).toByte()
        }
        aad[8] = (type and 0xFF).toByte()
        return aad
    }

    private fun readTypeOrEof(inStream: InputStream): Int {
        return inStream.read()
    }

    private fun readLen(inStream: InputStream): Int {
        var bytesRead = 0
        while (bytesRead < 4) {
            val r = inStream.read(headerBuf, bytesRead, 4 - bytesRead)
            if (r == -1) throw EOFException("Unexpected EOF reading chunk length header")
            bytesRead += r
        }
        return ((headerBuf[0].toInt() and 0xFF) shl 24) or
               ((headerBuf[1].toInt() and 0xFF) shl 16) or
               ((headerBuf[2].toInt() and 0xFF) shl 8) or
               (headerBuf[3].toInt() and 0xFF)
    }

    private fun readFully(inStream: InputStream, buffer: ByteArray, length: Int) {
        var bytesRead = 0
        while (bytesRead < length) {
            val read = inStream.read(buffer, bytesRead, length - bytesRead)
            if (read == -1) throw EOFException("Unexpected EOF reading $length bytes of chunk payload")
            bytesRead += read
        }
    }

    override fun close() {
        isEof = true
    }
}
