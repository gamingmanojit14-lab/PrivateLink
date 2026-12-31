package com.example

import com.example.core.FormatUtils.toHex
import com.example.security.CryptoEngine
import com.example.security.DataChannelSessionCrypto
import com.example.security.QrPairingManager
import com.example.security.SessionCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAuditRegressionTest {

    @Test
    fun sessionCipher_rotateKey_changesEpochAndNoncePrefix_andRejectsReplay() {
        val key = CryptoEngine.generateRandomSecret(32)
        val sender = SessionCipher(key, "call-alpha")
        val receiver = SessionCipher(key, "call-alpha")
        val aad = "call-alpha".toByteArray(Charsets.UTF_8)

        val frame1 = sender.encrypt("hello".toByteArray(Charsets.UTF_8), aad)
        assertEquals("hello", String(receiver.decrypt(frame1, aad), Charsets.UTF_8))

        // Replayed packet in same epoch must be rejected.
        val replayResult = runCatching { receiver.decrypt(frame1, aad) }
        assertTrue(replayResult.isFailure)
        assertTrue(replayResult.exceptionOrNull() is SecurityException)

        // Key rotation increments epoch and produces a distinct nonce prefix at seq 0.
        sender.rotateKey()
        receiver.rotateKey()
        assertEquals(2L, sender.keyEpoch)
        val frame2 = sender.encrypt("after-rotate".toByteArray(Charsets.UTF_8), aad)
        assertFalse(frame1.nonce.contentEquals(frame2.nonce))
        assertEquals("after-rotate", String(receiver.decrypt(frame2, aad), Charsets.UTF_8))
    }

    @Test
    fun dataChannelCrypto_rejectsLowOrderAllZeroX25519Key() {
        val dc = DataChannelSessionCrypto(callId = "call-zero-check")
        val zeroPubHex = ByteArray(32).toHex()
        val payload = "call-zero-check:$zeroPubHex".toByteArray(Charsets.UTF_8)
        val frame = ByteArray(1 + payload.size).apply {
            this[0] = DataChannelSessionCrypto.FRAME_HELLO
            System.arraycopy(payload, 0, this, 1, payload.size)
        }

        val result = dc.acceptRemoteHello(frame)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SecurityException)
        assertFalse(dc.isReady)
        dc.wipe()
    }

    @Test
    fun dataChannelCrypto_aadBindingRejectsMismatchedCallId() {
        val alice = DataChannelSessionCrypto(callId = "call-1")
        val bob = DataChannelSessionCrypto(callId = "call-1")
        val aliceHello = alice.buildHelloPacket()
        val bobHello = bob.buildHelloPacket()
        assertNotNull(aliceHello)
        assertNotNull(bobHello)

        assertTrue(alice.acceptRemoteHello(bobHello!!).isSuccess)
        assertTrue(bob.acceptRemoteHello(aliceHello!!).isSuccess)

        val ct = alice.encryptText("secret-note", aad = "call-1".toByteArray(Charsets.UTF_8))
        assertNotNull(ct)

        // Wrong AAD (different callId) must fail authentication.
        assertTrue(bob.decryptText(ct!!, aad = "call-2".toByteArray(Charsets.UTF_8)).isFailure)
        // Matching AAD must succeed.
        val ok = bob.decryptText(ct, aad = "call-1".toByteArray(Charsets.UTF_8))
        assertTrue(ok.isSuccess)
        assertEquals("secret-note", ok.getOrNull())

        alice.wipe()
        bob.wipe()
    }

    @Test
    fun qrPairingManager_enforcesSingleConsumptionAndApproval() {
        val manager = QrPairingManager()
        val token = manager.issueToken(
            contactId = "123456789012",
            ed25519PublicHex = "aa".repeat(32),
            fingerprintHex = "bb".repeat(32)
        )
        val payload = token.toQrPayload()

        // Without explicit approval, consumption must fail without burning the token.
        assertTrue(manager.consumeWithApproval(payload, userApproved = false).isFailure)
        // First approved consumption succeeds.
        assertTrue(manager.consumeWithApproval(payload, userApproved = true).isSuccess)
        // Replay consumption of the same token must fail.
        assertTrue(manager.consumeWithApproval(payload, userApproved = true).isFailure)
    }
}
