package com.example

import com.example.core.FormatUtils.toHex
import com.example.security.CryptoEngine
import com.example.security.DataChannelSessionCrypto
import com.example.security.PairPipelineKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairPipelineKeyTest {

    @Test
    fun derivePipelineCode_isIdenticalRegardlessOfPeerOrder() {
        val idA = "111222333444"
        val idB = "999888777666"
        val codeAB = PairPipelineKey.derivePipelineCode(idA, idB)
        val codeBA = PairPipelineKey.derivePipelineCode(idB, idA)

        assertEquals(codeAB, codeBA)
        assertTrue(codeAB.startsWith("PL-"))
        assertEquals(12, codeAB.length) // PL-XXXX-XXXX

        val ctxAB = PairPipelineKey.derivePipelineContext(idA, idB)
        val ctxBA = PairPipelineKey.derivePipelineContext(idB, idA)
        assertArrayEquals(ctxAB, ctxBA)
        assertEquals(32, ctxAB.size)
    }

    @Test
    fun deriveKeyBoundCode_matchesSymmetricallyWhenBothKeysKnown() {
        val kpA = CryptoEngine.generateEd25519KeyPair()
        val kpB = CryptoEngine.generateEd25519KeyPair()
        val idA = CryptoEngine.deriveContactIdFromEd25519Spki(kpA.publicKey)
        val idB = CryptoEngine.deriveContactIdFromEd25519Spki(kpB.publicKey)
        val hexA = kpA.publicKey.toHex()
        val hexB = kpB.publicKey.toHex()

        val pkAB = PairPipelineKey.deriveKeyBoundCode(idA, hexA, idB, hexB)
        val pkBA = PairPipelineKey.deriveKeyBoundCode(idB, hexB, idA, hexA)
        assertNotNull(pkAB)
        assertEquals(pkAB, pkBA)
        assertTrue(pkAB!!.startsWith("PK-"))

        assertNull(PairPipelineKey.deriveKeyBoundCode(idA, hexA, idB, ""))
    }

    @Test
    fun extractRawEd25519HexFromSpkiBase64_verifiesContactId() {
        val kp = CryptoEngine.generateEd25519KeyPair()
        val spkiB64 = CryptoEngine.ed25519PublicKeyToSpkiBase64(kp.publicKey)
        val id = CryptoEngine.deriveContactIdFromEd25519Spki(kp.publicKey)

        val extracted = PairPipelineKey.extractRawEd25519HexFromSpkiBase64(spkiB64, id)
        assertEquals(kp.publicKey.toHex(), extracted)

        val wrongId = if (id == "000000000000") "000000000001" else "000000000000"
        assertNull(PairPipelineKey.extractRawEd25519HexFromSpkiBase64(spkiB64, wrongId))
    }

    @Test
    fun shareableBundle_roundTripsContactIdAndPublicKey() {
        val kp = CryptoEngine.generateEd25519KeyPair()
        val id = CryptoEngine.deriveContactIdFromEd25519Spki(kp.publicKey)
        val hex = kp.publicKey.toHex()

        val bundle = PairPipelineKey.formatShareableKeyBundle(id, hex)
        val (parsedId, parsedHex) = PairPipelineKey.parseContactOrBundle(bundle)
        assertEquals(id, parsedId)
        assertEquals(hex, parsedHex)
    }

    @Test
    fun dataChannelSessionCrypto_sharedPipelineContextMatchesAndRejectsMismatch() {
        val idA = "123456789012"
        val idB = "987654321098"
        val idC = "555555555555"
        val callId = "call-pipeline-01"

        val peerA = DataChannelSessionCrypto(callId, PairPipelineKey.derivePipelineContext(idA, idB))
        val peerB = DataChannelSessionCrypto(callId, PairPipelineKey.derivePipelineContext(idB, idA))
        val helloA = peerA.buildHelloPacket()!!
        val helloB = peerB.buildHelloPacket()!!

        assertTrue(peerA.acceptRemoteHello(helloB).isSuccess)
        assertTrue(peerB.acceptRemoteHello(helloA).isSuccess)
        val wire = peerA.encryptText("shared pipeline ok")!!
        assertEquals("shared pipeline ok", peerB.decryptText(wire).getOrNull())

        // Wrong pipeline pair context must fail AES-GCM authentication
        val wrongA = DataChannelSessionCrypto(callId, PairPipelineKey.derivePipelineContext(idA, idB))
        val wrongC = DataChannelSessionCrypto(callId, PairPipelineKey.derivePipelineContext(idA, idC))
        val wHelloA = wrongA.buildHelloPacket()!!
        val wHelloC = wrongC.buildHelloPacket()!!
        assertTrue(wrongA.acceptRemoteHello(wHelloC).isSuccess)
        assertTrue(wrongC.acceptRemoteHello(wHelloA).isSuccess)
        val badWire = wrongA.encryptText("should not decrypt")!!
        assertTrue(wrongC.decryptText(badWire).isFailure)
        assertNotEquals(
            PairPipelineKey.derivePipelineCode(idA, idB),
            PairPipelineKey.derivePipelineCode(idA, idC)
        )
    }
}
