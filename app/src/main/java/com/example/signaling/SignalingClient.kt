package com.example.signaling

import com.example.core.SignalingEndpoints
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class SignalingConfig(
    val serverUrl: String = SignalingEndpoints.RENDER_WS_URL,
    val healthUrl: String = SignalingEndpoints.RENDER_HEALTH_URL
) {
    val isConfigured: Boolean
        get() = serverUrl.isNotBlank() && (serverUrl.startsWith("wss://") || serverUrl.startsWith("ws://"))
}

enum class SignalingConnectionState {
    UNCONFIGURED,
    DISCONNECTED,
    CONNECTING,
    RECONNECTING,
    CONNECTED,
    ERROR
}

enum class SignalingAuthState {
    UNAUTHENTICATED,
    CHALLENGE_RECEIVED,
    SIGNED_AND_SENT,
    AUTHENTICATED,
    FAILED
}

data class SignalingTelemetry(
    val lastConnectedAtMillis: Long? = null,
    val lastDisconnectAtMillis: Long? = null,
    val lastCloseCode: Int? = null,
    val lastCloseReason: String? = null,
    val lastExceptionSummary: String? = null,
    val reconnectAttempt: Int = 0,
    val totalReconnectCount: Int = 0,
    val activeSocketGeneration: Long = 0L,
    val isAppInForeground: Boolean = true,
    val recentEvents: List<String> = emptyList()
)

enum class CallControlEvent(val wireName: String) {
    ACCEPT("call_accept"),
    REJECT("call_reject"),
    CANCEL("call_cancel"),
    HANGUP("hangup");

    companion object {
        fun fromWireName(name: String): CallControlEvent? =
            entries.firstOrNull { it.wireName == name }
    }
}

sealed class SignalingEvent {
    data class AuthChallenge(val challengeBase64: String) : SignalingEvent()
    data class AuthOk(val userId: String, val online: Boolean) : SignalingEvent()
    data class LookupResult(val userId: String, val online: Boolean) : SignalingEvent()
    data class PresenceUpdate(val userId: String, val online: Boolean) : SignalingEvent()
    data class IncomingCall(
        val callId: String,
        val fromUserId: String,
        val mode: String,
        val callerPublicKeyBase64: String
    ) : SignalingEvent()
    data class CallRinging(val callId: String, val fromUserId: String?) : SignalingEvent()
    data class CallUnavailable(val callId: String, val reason: String?) : SignalingEvent()
    data class CallControl(
        val control: CallControlEvent,
        val fromUserId: String,
        val callId: String
    ) : SignalingEvent()
    data class SdpOffer(
        val fromUserId: String,
        val callId: String,
        val sdp: String
    ) : SignalingEvent()
    data class SdpAnswer(
        val fromUserId: String,
        val callId: String,
        val sdp: String
    ) : SignalingEvent()
    data class IceCandidateRelay(
        val fromUserId: String,
        val callId: String,
        val sdpMid: String,
        val sdpMLineIndex: Int,
        val candidate: String
    ) : SignalingEvent()
    data class ProtocolError(val reason: String) : SignalingEvent()
}

data class HealthCheckResult(
    val healthy: Boolean,
    val httpCode: Int,
    val latencyMs: Long,
    val message: String,
    val checkedAtMillis: Long = System.currentTimeMillis()
)

/**
 * Abstract, testable signaling contract strictly matching the Render Signaling Server protocol.
 * Strictly permits: Ed25519 auth, lookup, presence, call signaling, SDP & ICE relay.
 * Strictly prohibits: media relay, chat message relay, file relay, or cloud storage.
 */
interface SignalingClient {
    val config: StateFlow<SignalingConfig>
    val connectionState: StateFlow<SignalingConnectionState>
    val authState: StateFlow<SignalingAuthState>
    val lastError: StateFlow<String?>
    val lastHealthCheck: StateFlow<HealthCheckResult?>
    val telemetry: StateFlow<SignalingTelemetry>
    val events: Flow<SignalingEvent>

    suspend fun checkHealth(): HealthCheckResult
    suspend fun connect(userId: String, ed25519SpkiBase64: String, challengeSigner: suspend (ByteArray) -> ByteArray?)
    suspend fun forceReconnect()
    suspend fun setForeground(inForeground: Boolean)
    suspend fun disconnect()
    suspend fun sendPresence()
    suspend fun lookupUser(userId: String)
    suspend fun sendCallInvite(toUserId: String, callId: String, mode: String)
    suspend fun sendCallControl(control: CallControlEvent, toUserId: String, callId: String)
    suspend fun sendSdpOffer(toUserId: String, callId: String, sdp: String)
    suspend fun sendSdpAnswer(toUserId: String, callId: String, sdp: String)
    suspend fun sendIceCandidate(
        toUserId: String,
        callId: String,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String
    )
}

/**
 * Fallback no-op client used when signaling endpoint is empty/unconfigured (e.g. unit tests).
 */
class UnconfiguredSignalingClient : SignalingClient {
    private val _config = MutableStateFlow(SignalingConfig(serverUrl = "", healthUrl = ""))
    override val config: StateFlow<SignalingConfig> = _config.asStateFlow()

    private val _connectionState = MutableStateFlow(SignalingConnectionState.UNCONFIGURED)
    override val connectionState: StateFlow<SignalingConnectionState> = _connectionState.asStateFlow()

    private val _authState = MutableStateFlow(SignalingAuthState.UNAUTHENTICATED)
    override val authState: StateFlow<SignalingAuthState> = _authState.asStateFlow()

    private val _lastError = MutableStateFlow<String?>("Signaling URL not configured.")
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _lastHealthCheck = MutableStateFlow<HealthCheckResult?>(null)
    override val lastHealthCheck: StateFlow<HealthCheckResult?> = _lastHealthCheck.asStateFlow()

    private val _telemetry = MutableStateFlow(SignalingTelemetry())
    override val telemetry: StateFlow<SignalingTelemetry> = _telemetry.asStateFlow()

    private val _events = MutableSharedFlow<SignalingEvent>(extraBufferCapacity = 16)
    override val events: Flow<SignalingEvent> = _events.asSharedFlow()

    override suspend fun checkHealth(): HealthCheckResult =
        HealthCheckResult(healthy = false, httpCode = 0, latencyMs = 0L, message = "Unconfigured")

    override suspend fun connect(
        userId: String,
        ed25519SpkiBase64: String,
        challengeSigner: suspend (ByteArray) -> ByteArray?
    ) = Unit

    override suspend fun forceReconnect() = Unit
    override suspend fun setForeground(inForeground: Boolean) = Unit
    override suspend fun disconnect() = Unit
    override suspend fun sendPresence() = Unit
    override suspend fun lookupUser(userId: String) = Unit
    override suspend fun sendCallInvite(toUserId: String, callId: String, mode: String) = Unit
    override suspend fun sendCallControl(control: CallControlEvent, toUserId: String, callId: String) = Unit
    override suspend fun sendSdpOffer(toUserId: String, callId: String, sdp: String) = Unit
    override suspend fun sendSdpAnswer(toUserId: String, callId: String, sdp: String) = Unit
    override suspend fun sendIceCandidate(
        toUserId: String,
        callId: String,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String
    ) = Unit
}
