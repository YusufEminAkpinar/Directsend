package com.directsend.transfer.crypto

import org.bouncycastle.math.ec.rfc7748.X25519
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * CPace Curve25519 PAKE (Password-Authenticated Key Exchange).
 *
 * Balanced PAKE on Curve25519:
 * 1. A base generator G is derived from the (secret) pairing password and salt
 *    via an Elligator2 map-to-curve. The password NEVER leaves the device, and
 *    is never sent to the relay (the relay only ever sees the separate channel
 *    number used for matchmaking).
 * 2. Each party sends an ephemeral public share Y = x*G (32-byte Curve25519 u).
 * 3. Both compute the shared secret K = a*b*G.
 * 4. Keys and confirmation tags are derived with HKDF-SHA256, and the derived
 *    key is bound to a transcript (protocol version + both public shares) so a
 *    relay that substitutes shares produces mismatched keys and the mutual
 *    confirmation fails.
 *
 * Curve arithmetic uses BouncyCastle's constant-time rfc7748 implementation,
 * which works on every supported API level (the JDK/JCA "X25519" provider only
 * exists on API 33+, below the app's minSdk of 24).
 */
object CpaceManager {

    const val SHARE_SIZE_BYTES = 32
    const val TAG_SIZE_BYTES = 32

    /** Wire/transcript version. Bump on any change to the handshake or framing. */
    const val PROTOCOL_VERSION: Byte = 2

    private const val HKDF_LABEL_PREFIX = "DirectSend-CPace-v2 "

    private val secureRandom = SecureRandom()

    // Curve25519 field parameters for the Elligator2 map: y^2 = x^3 + 486662 x^2 + x (mod 2^255 - 19)
    private val P: BigInteger = BigInteger.valueOf(2).pow(255).subtract(BigInteger.valueOf(19))
    private val A: BigInteger = BigInteger.valueOf(486662)
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val THREE: BigInteger = BigInteger.valueOf(3)
    private val P_MINUS_ONE_DIV_TWO: BigInteger = P.subtract(BigInteger.ONE).divide(TWO)

    data class CpaceSession(
        val privateScalar: ByteArray,
        val publicShare: ByteArray,
        val salt: ByteArray
    ) {
        // Alias kept for backwards compatibility with earlier call sites.
        val maskedPublicShare: ByteArray get() = publicShare

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CpaceSession) return false
            if (!privateScalar.contentEquals(other.privateScalar)) return false
            if (!publicShare.contentEquals(other.publicShare)) return false
            if (!salt.contentEquals(other.salt)) return false
            return true
        }

        override fun hashCode(): Int {
            var result = privateScalar.contentHashCode()
            result = 31 * result + publicShare.contentHashCode()
            result = 31 * result + salt.contentHashCode()
            return result
        }
    }

    data class CpaceKeys(
        val aesKey: SecretKey,
        val localConfirmationTag: ByteArray,
        val peerExpectedConfirmationTag: ByteArray
    )

    /**
     * Start a CPace PAKE session from the secret password and salt.
     * Computes the ephemeral public share Y = scalar * G on Curve25519.
     */
    fun startCpaceSession(pairingCode: String, salt: ByteArray = CryptoManager.generateSalt()): CpaceSession {
        val generatorBytes = deriveGenerator(pairingCode, salt)

        val priv = ByteArray(X25519.SCALAR_SIZE)
        X25519.generatePrivateKey(secureRandom, priv) // fills + clamps per RFC 7748

        val share = ByteArray(X25519.POINT_SIZE)
        X25519.scalarMult(priv, 0, generatorBytes, 0, share, 0)

        if (share.all { it == 0.toByte() }) {
            // Degenerate generator produced the identity; retry with fresh scalar.
            return startCpaceSession(pairingCode, salt)
        }

        return CpaceSession(priv, share, salt)
    }

    /**
     * Derive the AES key, local confirmation tag, and expected peer confirmation
     * tag. The derived material is bound to the transcript (version + both
     * public shares) so a man-in-the-middle who swaps shares cannot agree keys.
     */
    fun deriveKeys(
        session: CpaceSession,
        peerShare: ByteArray,
        pairingCode: String,
        isSender: Boolean
    ): CpaceKeys {
        require(peerShare.size == SHARE_SIZE_BYTES) {
            "Invalid peer share size: expected $SHARE_SIZE_BYTES bytes, got ${peerShare.size}"
        }

        // K = a * (b*G). calculateAgreement returns false for an all-zero
        // (small-order) result, giving contributory-behaviour protection.
        val rawSharedSecret = ByteArray(X25519.POINT_SIZE)
        val ok = X25519.calculateAgreement(session.privateScalar, 0, peerShare, 0, rawSharedSecret, 0)
        if (!ok || rawSharedSecret.all { it == 0.toByte() }) {
            throw IllegalStateException("Invalid curve point received during key exchange.")
        }

        // Fixed ordering (sender share first) so both parties build the same transcript.
        val senderShare = if (isSender) session.publicShare else peerShare
        val receiverShare = if (isSender) peerShare else session.publicShare
        val transcript = buildTranscript(senderShare, receiverShare)

        // HKDF: PRK = HMAC(salt, K); then expand per-label with the transcript bound in.
        val prk = hmacSha256(session.salt, rawSharedSecret)
        val aesKeyBytes = expand(prk, "aes-key", transcript)
        val senderTag = expand(prk, "confirm-sender", transcript)
        val receiverTag = expand(prk, "confirm-recv", transcript)

        val (localTag, peerExpectedTag) = if (isSender) {
            Pair(senderTag, receiverTag)
        } else {
            Pair(receiverTag, senderTag)
        }

        return CpaceKeys(
            aesKey = SecretKeySpec(aesKeyBytes, "AES"),
            localConfirmationTag = localTag,
            peerExpectedConfirmationTag = peerExpectedTag
        )
    }

    /** Constant-time comparison of a confirmation tag. */
    fun verifyConfirmationTag(expectedTag: ByteArray, receivedTag: ByteArray): Boolean {
        return MessageDigest.isEqual(expectedTag, receivedTag)
    }

    /** Helper: compute this party's confirmation tag for a session. */
    fun computeConfirmationTag(
        session: CpaceSession,
        peerShare: ByteArray,
        pairingCode: String,
        isSender: Boolean
    ): ByteArray {
        return deriveKeys(session, peerShare, pairingCode, isSender).localConfirmationTag
    }

    /**
     * Complete a CPace session: derive keys and, if provided, verify the peer's
     * confirmation tag. A mismatch means a wrong password or an active attacker.
     */
    fun finishCpaceSession(
        session: CpaceSession,
        peerShare: ByteArray,
        pairingCode: String,
        peerConfirmationTag: ByteArray? = null,
        isSender: Boolean = true
    ): SecretKey {
        val keys = deriveKeys(session, peerShare, pairingCode, isSender)

        if (peerConfirmationTag != null) {
            if (!verifyConfirmationTag(keys.peerExpectedConfirmationTag, peerConfirmationTag)) {
                throw IllegalStateException("Invalid 6-digit code. The pairing code entered does not match.")
            }
        }

        return keys.aesKey
    }

    // transcript = PROTOCOL_VERSION || senderShare(32) || receiverShare(32)
    private fun buildTranscript(senderShare: ByteArray, receiverShare: ByteArray): ByteArray {
        val t = ByteArray(1 + SHARE_SIZE_BYTES + SHARE_SIZE_BYTES)
        t[0] = PROTOCOL_VERSION
        System.arraycopy(senderShare, 0, t, 1, SHARE_SIZE_BYTES)
        System.arraycopy(receiverShare, 0, t, 1 + SHARE_SIZE_BYTES, SHARE_SIZE_BYTES)
        return t
    }

    private fun expand(prk: ByteArray, label: String, transcript: ByteArray): ByteArray {
        val info = (HKDF_LABEL_PREFIX + label).toByteArray(Charsets.UTF_8) + transcript
        return CryptoManager.hkdfExpand(prk, info, 32)
    }

    /**
     * Derive a base generator point on Curve25519 from the password + salt via
     * Elligator2 map-to-curve. (BigInteger arithmetic here is not constant-time;
     * the resulting timing signal on the password is a minor local-only concern.)
     */
    private fun deriveGenerator(pairingCode: String, salt: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        md.update("CPACE-X25519-GENERATOR-v1".toByteArray(Charsets.UTF_8))
        md.update(pairingCode.toByteArray(Charsets.UTF_8))
        md.update(salt)
        val hash = md.digest()

        val r = BigInteger(1, hash)
        val u = elligator2(r)
        return toLittleEndian32(u)
    }

    private fun elligator2(r: BigInteger): BigInteger {
        var rMod = r.mod(P)
        if (rMod == BigInteger.ZERO) rMod = BigInteger.ONE

        val denom = BigInteger.ONE.add(TWO.multiply(rMod.modPow(TWO, P))).mod(P)
        val d = A.negate().multiply(denom.modInverse(P)).mod(P)

        val fd = d.modPow(THREE, P)
            .add(A.multiply(d.modPow(TWO, P)))
            .add(d).mod(P)

        return if (isSquare(fd, P)) {
            d
        } else {
            d.negate().subtract(A).mod(P)
        }
    }

    private fun isSquare(x: BigInteger, p: BigInteger): Boolean {
        if (x == BigInteger.ZERO) return true
        return x.modPow(P_MINUS_ONE_DIV_TWO, p) == BigInteger.ONE
    }

    private fun toLittleEndian32(n: BigInteger): ByteArray {
        val res = ByteArray(32)
        val src = n.toByteArray()
        val unpadded = if (src.isNotEmpty() && src[0] == 0.toByte()) src.copyOfRange(1, src.size) else src
        for (i in unpadded.indices) {
            val destIdx = unpadded.size - 1 - i
            if (destIdx < 32) {
                res[destIdx] = unpadded[i]
            }
        }
        return res
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
