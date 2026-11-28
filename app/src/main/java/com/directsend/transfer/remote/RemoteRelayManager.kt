package com.directsend.transfer.remote

import java.security.SecureRandom

/**
 * Transfer-code model.
 *
 * A code has two independent parts:
 *  - a CHANNEL (4 digits): the matchmaking id sent to the relay in the clear.
 *    It only decides which two sockets get paired.
 *  - a SECRET that NEVER reaches the relay:
 *      * Live Direct Relay: a 6-digit password fed into the CPace PAKE.
 *      * Cloud Staging: a random 128-bit key (base32), used to derive the
 *        AES-256 key. High entropy, so the relay can't brute-force stored
 *        ciphertext.
 *
 * Previously the single 6-digit code was BOTH the relay lookup key and the
 * encryption password, so the relay (and anyone on the path) learned the
 * password and could decrypt / MITM. Splitting them fixes that.
 */
object RemoteRelayManager {

    const val CHANNEL_LEN = 4
    const val PASSWORD_LEN = 6
    const val LIVE_CODE_LEN = CHANNEL_LEN + PASSWORD_LEN // 10 digits
    const val STAGING_KEY_BYTES = 16                     // 128-bit
    const val STAGING_KEY_B32_LEN = 26                   // ceil(128/5)

    const val QR_PREFIX = "NETCAT:"
    private const val QR_LIVE = "L:"
    private const val QR_STAGING = "S:"

    private const val B32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    private val secureRandom = SecureRandom()

    // ---------------------------------------------------------------- Live codes

    /** Generate a 10-digit live code: 4-digit channel + 6-digit CPace password (CSPRNG). */
    fun generatePairingCode(): String {
        val channel = secureRandom.nextInt(9000) + 1000          // 1000..9999
        val password = secureRandom.nextInt(900000) + 100000     // 100000..999999
        return "$channel$password"
    }

    /** Generate only a fresh 4-digit channel (used when the relay reports a collision). */
    fun generateChannel(): String = (secureRandom.nextInt(9000) + 1000).toString()

    /** The relay-visible channel part of a live code. */
    fun channelOf(code: String): String {
        val digits = code.filter { it.isDigit() }
        return if (digits.length >= LIVE_CODE_LEN) digits.substring(0, CHANNEL_LEN) else digits.take(CHANNEL_LEN)
    }

    /** The secret password part (never sent to the relay). */
    fun passwordOf(code: String): String {
        val digits = code.filter { it.isDigit() }
        return if (digits.length >= LIVE_CODE_LEN) digits.substring(CHANNEL_LEN, LIVE_CODE_LEN) else digits.drop(CHANNEL_LEN)
    }

    /** Replace the channel of a live code, keeping its password. */
    fun withChannel(code: String, newChannel: String): String = newChannel + passwordOf(code)

    fun isLiveCode(code: String): Boolean = sanitizeCode(code).length == LIVE_CODE_LEN

    /** Format a live code for display: "CCCC-PPPPPP". */
    fun formatDisplayCode(code: String): String {
        val clean = sanitizeCode(code)
        return if (clean.length == LIVE_CODE_LEN) {
            "${clean.substring(0, CHANNEL_LEN)}-${clean.substring(CHANNEL_LEN)}"
        } else {
            code
        }
    }

    /** Keep only digits (for live manual entry / QR payloads). */
    fun sanitizeCode(input: String): String = input.filter { it.isDigit() }

    // ------------------------------------------------------------- Staging codes

    data class StagingCode(val channel: String, val keyBytes: ByteArray) {
        /** Compact text form: channel digits followed by base32(key). */
        fun asText(): String = channel + base32Encode(keyBytes)

        override fun equals(other: Any?): Boolean =
            other is StagingCode && channel == other.channel && keyBytes.contentEquals(other.keyBytes)
        override fun hashCode(): Int = 31 * channel.hashCode() + keyBytes.contentHashCode()
    }

    fun generateStagingCode(): StagingCode {
        val key = ByteArray(STAGING_KEY_BYTES)
        secureRandom.nextBytes(key)
        return StagingCode(generateChannel(), key)
    }

    /** Parse a staging text code: 4 channel digits + 26 base32 key chars. */
    fun parseStagingCode(input: String): StagingCode? {
        val cleaned = input.trim().uppercase().filter { it.isLetterOrDigit() }
        if (cleaned.length < CHANNEL_LEN + STAGING_KEY_B32_LEN) return null
        val channel = cleaned.substring(0, CHANNEL_LEN)
        if (!channel.all { it.isDigit() }) return null
        val b32 = cleaned.substring(CHANNEL_LEN, CHANNEL_LEN + STAGING_KEY_B32_LEN)
        val key = base32Decode(b32) ?: return null
        if (key.size != STAGING_KEY_BYTES) return null
        return StagingCode(channel, key)
    }

    fun looksLikeStagingText(input: String): Boolean {
        val cleaned = input.trim().uppercase().filter { it.isLetterOrDigit() }
        return cleaned.length >= CHANNEL_LEN + STAGING_KEY_B32_LEN && cleaned.any { it.isLetter() }
    }

    // --------------------------------------------------------------------- QR

    sealed class ParsedQr {
        data class Live(val code: String) : ParsedQr()
        data class Staging(val code: StagingCode) : ParsedQr()
    }

    fun encodeLiveQr(code: String): String = QR_PREFIX + QR_LIVE + sanitizeCode(code)
    fun encodeStagingQr(code: StagingCode): String = QR_PREFIX + QR_STAGING + code.asText()

    /** Encode whatever code string the UI holds (auto-detects live vs staging). */
    fun encodeQr(code: String): String =
        if (looksLikeStagingText(code)) QR_PREFIX + QR_STAGING + code.trim().uppercase().filter { it.isLetterOrDigit() }
        else encodeLiveQr(code)

    /** True once the user has entered/scanned a complete, usable receive code. */
    fun isCompleteReceiveCode(code: String): Boolean =
        isLiveCode(code) || parseStagingCode(code) != null

    /** Parse a scanned QR payload. Tolerates the legacy prefix-less and un-tagged forms. */
    fun parseQr(raw: String?): ParsedQr? {
        if (raw == null) return null
        var body = raw.trim()
        if (body.startsWith(QR_PREFIX)) body = body.substring(QR_PREFIX.length)
        return when {
            body.startsWith(QR_LIVE) -> {
                val c = sanitizeCode(body.substring(QR_LIVE.length))
                if (c.length == LIVE_CODE_LEN) ParsedQr.Live(c) else null
            }
            body.startsWith(QR_STAGING) -> parseStagingCode(body.substring(QR_STAGING.length))?.let { ParsedQr.Staging(it) }
            looksLikeStagingText(body) -> parseStagingCode(body)?.let { ParsedQr.Staging(it) }
            else -> {
                val c = sanitizeCode(body)
                if (c.length == LIVE_CODE_LEN) ParsedQr.Live(c) else null
            }
        }
    }

    // ----------------------------------------------------------------- base32

    fun base32Encode(data: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bitsLeft = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                val idx = (buffer ushr (bitsLeft - 5)) and 0x1F
                sb.append(B32_ALPHABET[idx])
                bitsLeft -= 5
            }
        }
        if (bitsLeft > 0) {
            val idx = (buffer shl (5 - bitsLeft)) and 0x1F
            sb.append(B32_ALPHABET[idx])
        }
        return sb.toString()
    }

    fun base32Decode(s: String): ByteArray? {
        val clean = s.trim().uppercase().filter { !it.isWhitespace() }
        val out = ArrayList<Byte>(clean.length * 5 / 8)
        var buffer = 0
        var bitsLeft = 0
        for (c in clean) {
            val idx = B32_ALPHABET.indexOf(c)
            if (idx < 0) return null
            buffer = (buffer shl 5) or idx
            bitsLeft += 5
            if (bitsLeft >= 8) {
                out.add(((buffer ushr (bitsLeft - 8)) and 0xFF).toByte())
                bitsLeft -= 8
            }
        }
        return out.toByteArray()
    }
}
