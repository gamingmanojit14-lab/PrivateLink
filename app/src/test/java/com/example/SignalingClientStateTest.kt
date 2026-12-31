package com.example

import com.example.signaling.RenderWebSocketSignalingClient
import com.example.signaling.SignalingConfig
import com.example.signaling.SignalingConnectionState
import com.example.signaling.SignalingTelemetry
import com.example.signaling.UnconfiguredSignalingClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalingClientStateTest {

    @Test
    fun reconnectingStateIsDistinctFromDisconnectedAndError() {
        assertNotEquals(SignalingConnectionState.RECONNECTING, SignalingConnectionState.DISCONNECTED)
        assertNotEquals(SignalingConnectionState.RECONNECTING, SignalingConnectionState.ERROR)
        assertNotEquals(SignalingConnectionState.RECONNECTING, SignalingConnectionState.CONNECTED)
    }

    @Test
    fun telemetryDefaultsAreCleanAndEmpty() {
        val telemetry = SignalingTelemetry()
        assertNull(telemetry.lastConnectedAtMillis)
        assertNull(telemetry.lastDisconnectAtMillis)
        assertNull(telemetry.lastCloseCode)
        assertNull(telemetry.lastCloseReason)
        assertNull(telemetry.lastExceptionSummary)
        assertEquals(0, telemetry.reconnectAttempt)
        assertEquals(0, telemetry.totalReconnectCount)
        assertEquals(0L, telemetry.activeSocketGeneration)
        assertTrue(telemetry.isAppInForeground)
        assertTrue(telemetry.recentEvents.isEmpty())
    }

    @Test
    fun unconfiguredClientSupportsLifecycleAndReconnectContract() = runBlocking {
        val client = UnconfiguredSignalingClient()
        assertEquals(SignalingConnectionState.UNCONFIGURED, client.connectionState.value)
        client.setForeground(false)
        client.setForeground(true)
        client.forceReconnect()
        assertEquals(SignalingConnectionState.UNCONFIGURED, client.connectionState.value)
    }

    @Test
    fun renderClientGuardsInvalidUrlAndDoesNotLogSecrets() = runBlocking {
        val client = RenderWebSocketSignalingClient(
            SignalingConfig(serverUrl = "https://not-a-websocket.example", healthUrl = "ftp://invalid")
        )
        val secretMarker = "SUPER_SECRET_PRIVATE_KEY_DO_NOT_LOG"
        client.connect(
            userId = "012345678901",
            ed25519SpkiBase64 = secretMarker,
            challengeSigner = { null }
        )
        assertEquals(SignalingConnectionState.UNCONFIGURED, client.connectionState.value)
        val health = client.checkHealth()
        assertFalse(health.healthy)
        assertTrue(client.telemetry.value.recentEvents.none { it.contains(secretMarker) })

        client.setForeground(false)
        assertFalse(client.telemetry.value.isAppInForeground)
        client.setForeground(true)
        assertTrue(client.telemetry.value.isAppInForeground)
    }
}
