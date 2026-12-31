package com.example

import com.example.core.FormatUtils
import com.example.security.CryptoEngine
import com.example.security.QrPairingManager
import com.example.security.SessionCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CryptoEngineTest {

    @Test
    fun contactIdIsAlways12DigitsNoLeadingZero() {
        repeat(50) {
            val id = CryptoEngine.generateContactId12()
            assertEquals(12, id.length)
            assertTrue(id.first() != '0')
            assertTrue(FormatUtils.isValidContactId(id))
            assertEquals(14, FormatUtils.formatContactId(id).length)
        }
    }

    @Test
    fun x25519AgreementMatchesOnBothSides() {
        val alice = CryptoEngine.generateX25519KeyPair()
        val bob = CryptoEngine.generateX25519KeyPair()
        val sharedA = CryptoEngine.x25519Agree(alice.privateKey, bob.publicKey)
        val sharedB = CryptoEngine.x25519Agree(bob.privateKey, alice.publicKey)
        assertArrayEquals(sharedA, sharedB)
    }

    @Test
    fun ed25519SignAndVerifyChallenge() {
        val keyPair = CryptoEngine.generateEd25519KeyPair()
        val challenge = CryptoEngine.generateRandomSecret(32)
        val sig = CryptoEngine.ed25519Sign(keyPair.privateKey, challenge)
        assertTrue(CryptoEngine.ed25519Verify(keyPair.publicKey, challenge, sig))
        val tampered = challenge.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        assertFalse(CryptoEngine.ed25519Verify(keyPair.publicKey, tampered, sig))
    }

    @Test
    fun sessionCipherEncryptsDecryptsAndRejectsReplays() {
        val rootKey = CryptoEngine.generateRandomSecret(32)
        val sender = SessionCipher(rootKey, "test-session")
        val receiver = SessionCipher(rootKey, "test-session")
        val msg = "Pure P2P encrypted payload".toByteArray(Charsets.UTF_8)
        val frame = sender.encrypt(msg)
        val decrypted = receiver.decrypt(frame)
        assertArrayEquals(msg, decrypted)
        try {
            receiver.decrypt(frame)
            fail("Expected replay rejection")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun pairingTokenIsOneTimeUseAndRequiresApproval() {
        val manager = QrPairingManager()
        val keys = CryptoEngine.generateEd25519KeyPair()
        val id = CryptoEngine.generateContactId12()
        val fp = CryptoEngine.identityFingerprintHex(id, keys.publicKey)
        val token = manager.issueToken(id, keys.publicKey.joinToString("") { "%02x".format(it) }, fp)
        assertFalse(token.toQrPayload().contains(keys.privateKey.joinToString("") { "%02x".format(it) }))
        assertTrue(manager.consumeWithApproval(token.tokenId, userApproved = false).isFailure)
        assertTrue(manager.consumeWithApproval(token.tokenId, userApproved = true).isSuccess)
        assertTrue(manager.consumeWithApproval(token.tokenId, userApproved = true).isFailure)
    }

    @Test
    fun ed25519DerSpkiAndServerContactIdDerivation() {
        val bundle = com.example.security.LocalIdentityBundle.generate("TestPeer")
        val rawPub = bundle.ed25519PublicHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val der = CryptoEngine.ed25519PublicKeyToDerSpki(rawPub)
        assertEquals(44, der.size)
        val derHex = der.joinToString("") { "%02x".format(it) }
        assertTrue(derHex.startsWith("302a300506032b6570032100"))

        val expectedId = java.math.BigInteger(1, CryptoEngine.sha256(der))
            .mod(java.math.BigInteger.valueOf(1_000_000_000_000L))
            .toString()
            .padStart(12, '0')
        assertEquals(expectedId, CryptoEngine.deriveContactIdFromEd25519Spki(rawPub))
        assertEquals(expectedId, bundle.contactId)
        assertTrue(FormatUtils.isValidContactId(expectedId))
    }
}
