package com.example

import com.example.security.DataChannelSessionCrypto
import com.example.webrtc.PrivateLinkWebRtcEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebRtcAndDataChannelTest {

    @Test
    fun dataChannelCrypto_x25519HandshakeAndPingPongRoundTrip() {
        val callId = "call-unit-test-001"
        val peerA = DataChannelSessionCrypto(callId)
        val peerB = DataChannelSessionCrypto(callId)

        val helloA = peerA.buildHelloPacket()
        val helloB = peerB.buildHelloPacket()
        assertNotNull(helloA)
        assertNotNull(helloB)

        assertTrue(peerA.acceptRemoteHello(helloB!!).isSuccess)
        assertTrue(peerB.acceptRemoteHello(helloA!!).isSuccess)
        assertTrue(peerA.isReady)
        assertTrue(peerB.isReady)

        // Encrypted PING from A -> B
        val pingPayload = "${DataChannelSessionCrypto.PING_PREFIX}abc12345"
        val encryptedPing = peerA.encryptText(pingPayload)
        assertNotNull(encryptedPing)
        val decryptedPing = peerB.decryptText(encryptedPing!!)
        assertTrue(decryptedPing.isSuccess)
        assertEquals(pingPayload, decryptedPing.getOrNull())

        // Encrypted PONG from B -> A
        val pongPayload = "${DataChannelSessionCrypto.PONG_PREFIX}abc12345"
        val encryptedPong = peerB.encryptText(pongPayload)
        assertNotNull(encryptedPong)
        val decryptedPong = peerA.decryptText(encryptedPong!!)
        assertTrue(decryptedPong.isSuccess)
        assertEquals(pongPayload, decryptedPong.getOrNull())

        peerA.wipe()
        peerB.wipe()
        assertFalse(peerA.isReady)
        assertFalse(peerB.isReady)
    }

    @Test
    fun dataChannelCrypto_rejectsWrongCallIdAndReplay() {
        val peerA = DataChannelSessionCrypto("call-alpha")
        val peerB = DataChannelSessionCrypto("call-beta")
        val helloB = peerB.buildHelloPacket()!!
        val mismatchResult = peerA.acceptRemoteHello(helloB)
        assertTrue(mismatchResult.isFailure)
        assertFalse(peerA.isReady)

        // Replay check on valid session (build both hellos before accepting, since accept wipes local ephemeral key)
        val validPeerA = DataChannelSessionCrypto("call-shared")
        val validPeerB = DataChannelSessionCrypto("call-shared")
        val validHelloA = validPeerA.buildHelloPacket()!!
        val validHelloB = validPeerB.buildHelloPacket()!!
        assertTrue(validPeerA.acceptRemoteHello(validHelloB).isSuccess)
        assertTrue(validPeerB.acceptRemoteHello(validHelloA).isSuccess)

        val wire = validPeerA.encryptText("hello direct p2p")!!
        assertEquals("hello direct p2p", validPeerB.decryptText(wire).getOrNull())
        val replay = validPeerB.decryptText(wire)
        assertTrue("Replayed ciphertext must be rejected", replay.isFailure)

        peerA.wipe()
        peerB.wipe()
        validPeerA.wipe()
        validPeerB.wipe()
    }

    @Test
    fun parseCandidateType_identifiesHostSrflxPrflxRelayAndUnknown() {
        assertEquals(
            "host",
            PrivateLinkWebRtcEngine.parseCandidateType(
                "candidate:1 1 udp 2122260223 192.168.1.25 54321 typ host generation 0"
            )
        )
        assertEquals(
            "srflx",
            PrivateLinkWebRtcEngine.parseCandidateType(
                "candidate:2 1 udp 1686052607 203.0.113.10 61234 typ srflx raddr 192.168.1.25 rport 54321"
            )
        )
        assertEquals(
            "prflx",
            PrivateLinkWebRtcEngine.parseCandidateType(
                "candidate:3 1 udp 1853824767 198.51.100.7 45000 typ prflx raddr 192.168.1.25 rport 54321"
            )
        )
        assertEquals(
            "relay",
            PrivateLinkWebRtcEngine.parseCandidateType(
                "candidate:4 1 udp 41885439 192.0.2.99 55555 typ relay raddr 203.0.113.10 rport 61234"
            )
        )
        assertEquals("unknown", PrivateLinkWebRtcEngine.parseCandidateType("malformed-candidate"))
    }

    @Test
    fun stunOnlyIceServers_containNoTurnRelays() {
        val servers = PrivateLinkWebRtcEngine.STUN_ONLY_ICE_SERVERS
        assertTrue(servers.isNotEmpty())
        servers.forEach { server ->
            server.urls.forEach { url ->
                val lower = url.lowercase()
                assertTrue("Expected stun: server but found $url", lower.startsWith("stun:"))
                assertFalse("TURN server strictly forbidden: $url", lower.startsWith("turn:"))
                assertFalse("TURNS server strictly forbidden: $url", lower.startsWith("turns:"))
            }
        }
    }
}
