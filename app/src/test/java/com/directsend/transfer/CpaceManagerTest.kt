package com.directsend.transfer

import com.directsend.transfer.crypto.CpaceManager
import com.directsend.transfer.crypto.CryptoManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CpaceManagerTest {

    @Test
    fun testCpacePakeMatchingPairingCodesDeriveIdenticalKey() {
        val code = "482910"
        val salt = CryptoManager.generateSalt()

        // Party A (Sender) starts session
        val sessionA = CpaceManager.startCpaceSession(code, salt)

        // Party B (Receiver) starts session
        val sessionB = CpaceManager.startCpaceSession(code, salt)

        // Public shares are raw 32-byte Curve25519 points
        assertEquals(32, sessionA.publicShare.size)
        assertEquals(32, sessionB.publicShare.size)

        // Party A and B derive keys and mutual confirmation tags
        val keysA = CpaceManager.deriveKeys(sessionA, sessionB.publicShare, code, isSender = true)
        val keysB = CpaceManager.deriveKeys(sessionB, sessionA.publicShare, code, isSender = false)

        assertEquals(32, keysA.localConfirmationTag.size)
        assertEquals(32, keysB.localConfirmationTag.size)

        // Both parties MUST derive the exact same 256-bit AES SecretKey!
        assertArrayEquals(keysA.aesKey.encoded, keysB.aesKey.encoded)

        // Mutual key confirmation verification
        assertTrue(CpaceManager.verifyConfirmationTag(keysA.peerExpectedConfirmationTag, keysB.localConfirmationTag))
        assertTrue(CpaceManager.verifyConfirmationTag(keysB.peerExpectedConfirmationTag, keysA.localConfirmationTag))

        // finishCpaceSession with mutual confirmation tags succeeds
        val finishedKeyA = CpaceManager.finishCpaceSession(sessionA, sessionB.publicShare, code, keysB.localConfirmationTag, isSender = true)
        val finishedKeyB = CpaceManager.finishCpaceSession(sessionB, sessionA.publicShare, code, keysA.localConfirmationTag, isSender = false)
        assertArrayEquals(finishedKeyA.encoded, finishedKeyB.encoded)
    }

    @Test
    fun testCpacePakeMismatchedPairingCodesRejectsTransfer() {
        val codeA = "482910"
        val codeB = "111111" // Different code
        val salt = CryptoManager.generateSalt()

        val sessionA = CpaceManager.startCpaceSession(codeA, salt)
        val sessionB = CpaceManager.startCpaceSession(codeB, salt)

        val keysB = CpaceManager.deriveKeys(sessionB, sessionA.publicShare, codeB, isSender = false)

        try {
            // Party A receives Party B's confirmation tag computed with wrong codeB
            CpaceManager.finishCpaceSession(
                session = sessionA,
                peerShare = sessionB.publicShare,
                pairingCode = codeA,
                peerConfirmationTag = keysB.localConfirmationTag,
                isSender = true
            )
            fail("Expected IllegalStateException due to mismatched pairing code")
        } catch (e: IllegalStateException) {
            assertTrue("Exception message should indicate code mismatch", e.message?.contains("Invalid 6-digit code") == true)
        }
    }
}
