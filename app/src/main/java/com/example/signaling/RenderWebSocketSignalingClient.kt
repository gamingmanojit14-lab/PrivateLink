package com.example.signaling

import com.example.core.SignalingEndpoints
import com.example.security.CryptoEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real OkHttp WebSocket client bound strictly to the user's Render Signaling Server protocol.
 *
 * Endpoints:
 * - WebSocket: wss://private-server-bh2t.onrender.com
 * - Health:    https://private-server-bh2t.onrender.com/health
 *
 * Security invariants:
 * - Ed25519 challenge-response authentication ONLY (private keys and secrets are NEVER sent).
 * - Automatically re-authenticates on every reconnect (server directory is in-memory only).
 * - Never relays chat, voice notes, files, or media through WebSocket.
 */
class RenderWebSocketSignalingClient(
    initialConfig: SignalingConfig = SignalingConfig(
        serverUrl = SignalingEndpoints.RENDER_WS_URL,
        healthUrl = SignalingEndpoints.RENDER_HEALTH_URL
    )
) : SignalingClient {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Required for long-lived WebSocket
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val healthClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _config = MutableStateFlow(initialConfig)
    override val config: StateFlow<SignalingConfig> = _config.asStateFlow()

    private val _connectionState = MutableStateFlow(SignalingConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<SignalingConnectionState> = _connectionState.asStateFlow()

    private val _authState = MutableStateFlow(SignalingAuthState.UNAUTHENTICATED)
    override val authState: StateFlow<SignalingAuthState> = _authState.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _lastHealthCheck = MutableStateFlow<HealthCheckResult?>(null)
    override val lastHealthCheck: StateFlow<HealthCheckResult?> = _lastHealthCheck.asStateFlow()

    private val _events = MutableSharedFlow<SignalingEvent>(extraBufferCapacity = 64)
    override val events: Flow<SignalingEvent> = _events.asSharedFlow()

    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private val manuallyClosed = AtomicBoolean(false)
    private val reconnectAttempt = AtomicInteger(0)

    private var cachedUserId: String = ""
    private var cachedSpkiBase64: String = ""
    private var cachedSigner: (suspend (ByteArray) -> ByteArray?)? = null

    override suspend fun checkHealth(): HealthCheckResult = withContext(Dispatchers.IO) {
        val url = _config.value.healthUrl
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            return@withContext HealthCheckResult(false, 0, 0L, "Invalid health URL").also {
                _lastHealthCheck.value = it
            }
        }
        val started = System.currentTimeMillis()
        runCatching {
            val req = Request.Builder().url(url).get().build()
            healthClient.newCall(req).execute().use { resp ->
                val latency = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                val bodyPreview = resp.body?.string()?.take(120).orEmpty()
                val result = HealthCheckResult(
                    healthy = resp.isSuccessful,
                    httpCode = resp.code,
                    latencyMs = latency,
                    message = if (resp.isSuccessful) {
                        "HTTP ${resp.code} OK (${latency}ms)" + if (bodyPreview.isNotBlank()) " · $bodyPreview" else ""
                    } else {
                        "HTTP ${resp.code} (${latency}ms)"
                    }
                )
                _lastHealthCheck.value = result
                result
            }
        }.getOrElse { err ->
            val latency = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            HealthCheckResult(
                healthy = false,
                httpCode = 0,
                latencyMs = latency,
                message = "Health check failed: ${err.message ?: "network error"}"
            ).also { _lastHealthCheck.value = it }
        }
    }

    override suspend fun connect(
        userId: String,
        ed25519SpkiBase64: String,
        challengeSigner: suspend (ByteArray) -> ByteArray?
    ) {
        val wsUrl = _config.value.serverUrl.trim()
        if (!wsUrl.startsWith("wss://") && !wsUrl.startsWith("ws://")) {
            _connectionState.value = SignalingConnectionState.UNCONFIGURED
            _lastError.value = "Invalid WebSocket URL scheme."
            return
        }
        cachedUserId = userId.trim()
        cachedSpkiBase64 = ed25519SpkiBase64.trim()
        cachedSigner = challengeSigner
        manuallyClosed.set(false)
        reconnectJob?.cancel()
        openSocket(wsUrl)
    }

    private fun openSocket(wsUrl: String) {
        closeSocketOnly()
        _connectionState.value = SignalingConnectionState.CONNECTING
        _authState.value = SignalingAuthState.UNAUTHENTICATED
        _lastError.value = null

        val request = Request.Builder().url(wsUrl).build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt.set(0)
                _connectionState.value = SignalingConnectionState.CONNECTED
                _lastError.value = null
                sendAuthStart()
                startHeartbeatLoop()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingJson(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                stopHeartbeat()
                _authState.value = SignalingAuthState.UNAUTHENTICATED
                _connectionState.value = SignalingConnectionState.DISCONNECTED
                if (!manuallyClosed.get()) {
                    _lastError.value = "Disconnected ($code${if (reason.isNotBlank()) ": $reason" else ""}). Reconnecting…"
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                stopHeartbeat()
                _authState.value = SignalingAuthState.UNAUTHENTICATED
                _connectionState.value = SignalingConnectionState.ERROR
                _lastError.value = "WebSocket error: ${t.message ?: "connection failed"}"
                if (!manuallyClosed.get()) {
                    scheduleReconnect()
                }
            }
        })
    }

    private fun sendAuthStart() {
        if (cachedUserId.isBlank() || cachedSpkiBase64.isBlank()) return
        val json = JSONObject()
            .put("type", "auth_start")
            .put("userId", cachedUserId)
            .put("publicKey", cachedSpkiBase64)
        sendJson(json)
    }

    private fun handleIncomingJson(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrElse {
            _lastError.value = "Malformed JSON from signaling server."
            scope.launch { _events.emit(SignalingEvent.ProtocolError("Malformed JSON")) }
            return
        }
        val type = obj.optString("type", "")
        when (type) {
            "auth_challenge" -> {
                val challengeB64 = obj.optString("challenge", "")
                if (challengeB64.isBlank()) {
                    _authState.value = SignalingAuthState.FAILED
                    _lastError.value = "Empty auth_challenge from server."
                    return
                }
                _authState.value = SignalingAuthState.CHALLENGE_RECEIVED
                scope.launch {
                    _events.emit(SignalingEvent.AuthChallenge(challengeB64))
                    val signer = cachedSigner
                    if (signer == null) {
                        _authState.value = SignalingAuthState.FAILED
                        _lastError.value = "No Ed25519 signer configured."
                        return@launch
                    }
                    runCatching {
                        val challengeBytes = CryptoEngine.decodeBase64(challengeB64)
                        val sigBytes = signer(challengeBytes)
                            ?: error("Ed25519 signing failed on device.")
                        val sigB64 = CryptoEngine.encodeBase64(sigBytes)
                        val proof = JSONObject()
                            .put("type", "auth_proof")
                            .put("signature", sigB64)
                        sendJson(proof)
                        _authState.value = SignalingAuthState.SIGNED_AND_SENT
                    }.onFailure { err ->
                        _authState.value = SignalingAuthState.FAILED
                        _lastError.value = "Auth proof failed: ${err.message}"
                    }
                }
            }

            "auth_ok" -> {
                val uid = obj.optString("userId", cachedUserId)
                val online = obj.optBoolean("online", true)
                _authState.value = SignalingAuthState.AUTHENTICATED
                _lastError.value = null
                scope.launch { _events.emit(SignalingEvent.AuthOk(uid, online)) }
            }

            "lookup_result" -> {
                val uid = obj.optString("userId", "")
                val online = obj.optBoolean("online", false)
                if (uid.isNotBlank()) {
                    scope.launch { _events.emit(SignalingEvent.LookupResult(uid, online)) }
                }
            }

            "presence" -> {
                val uid = obj.optString("userId", cachedUserId)
                val online = obj.optBoolean("online", true)
                scope.launch { _events.emit(SignalingEvent.PresenceUpdate(uid, online)) }
            }

            "incoming_call" -> {
                val callId = obj.optString("callId", "")
                val from = obj.optString("from", "")
                val mode = obj.optString("mode", "audio")
                val callerKey = obj.optString("callerPublicKey", "")
                if (callId.isNotBlank() && from.isNotBlank()) {
                    scope.launch {
                        _events.emit(SignalingEvent.IncomingCall(callId, from, mode, callerKey))
                    }
                }
            }

            "call_ringing" -> {
                val callId = obj.optString("callId", "")
                val from = obj.optString("from", obj.optString("to", "")).ifBlank { null }
                scope.launch { _events.emit(SignalingEvent.CallRinging(callId, from)) }
            }

            "call_unavailable" -> {
                val callId = obj.optString("callId", "")
                val reason = obj.optString("reason", "Peer is offline or unreachable.").ifBlank { null }
                scope.launch { _events.emit(SignalingEvent.CallUnavailable(callId, reason)) }
            }

            "call_accept", "call_reject", "call_cancel", "hangup" -> {
                val control = CallControlEvent.fromWireName(type) ?: return
                val from = obj.optString("from", obj.optString("userId", ""))
                val callId = obj.optString("callId", "")
                scope.launch { _events.emit(SignalingEvent.CallControl(control, from, callId)) }
            }

            "sdp_offer" -> {
                val from = obj.optString("from", obj.optString("userId", ""))
                val callId = obj.optString("callId", "")
                val desc = obj.optJSONObject("description")
                val sdp = desc?.optString("sdp", "").orEmpty()
                if (sdp.isNotBlank()) {
                    scope.launch { _events.emit(SignalingEvent.SdpOffer(from, callId, sdp)) }
                }
            }

            "sdp_answer" -> {
                val from = obj.optString("from", obj.optString("userId", ""))
                val callId = obj.optString("callId", "")
                val desc = obj.optJSONObject("description")
                val sdp = desc?.optString("sdp", "").orEmpty()
                if (sdp.isNotBlank()) {
                    scope.launch { _events.emit(SignalingEvent.SdpAnswer(from, callId, sdp)) }
                }
            }

            "ice_candidate" -> {
                val from = obj.optString("from", obj.optString("userId", ""))
                val callId = obj.optString("callId", "")
                val candObj = obj.optJSONObject("candidate")
                val candidate = candObj?.optString("candidate", "").orEmpty()
                val sdpMid = candObj?.optString("sdpMid", "0").orEmpty()
                val sdpMLineIndex = candObj?.optInt("sdpMLineIndex", 0) ?: 0
                if (candidate.isNotBlank() && !candidate.contains(" typ relay ")) {
                    scope.launch {
                        _events.emit(
                            SignalingEvent.IceCandidateRelay(from, callId, sdpMid, sdpMLineIndex, candidate)
                        )
                    }
                }
            }

            "error" -> {
                val message = obj.optString("message", obj.optString("error", "Signaling error"))
                _lastError.value = message
                if (_authState.value != SignalingAuthState.AUTHENTICATED) {
                    _authState.value = SignalingAuthState.FAILED
                }
                scope.launch { _events.emit(SignalingEvent.ProtocolError(message)) }
            }

            else -> {
                // Ignore unknown forward-compatible server messages without crashing
            }
        }
    }

    override suspend fun disconnect() {
        manuallyClosed.set(true)
        reconnectJob?.cancel()
        stopHeartbeat()
        closeSocketOnly()
        _authState.value = SignalingAuthState.UNAUTHENTICATED
        _connectionState.value = SignalingConnectionState.DISCONNECTED
    }

    override suspend fun sendPresence() {
        sendJson(JSONObject().put("type", "presence"))
    }

    override suspend fun lookupUser(userId: String) {
        val clean = userId.filter { it.isDigit() }
        if (clean.length != 12) return
        sendJson(
            JSONObject()
                .put("type", "lookup")
                .put("userId", clean)
        )
    }

    override suspend fun sendCallInvite(toUserId: String, callId: String, mode: String) {
        val normalizedMode = if (mode.equals("video", ignoreCase = true) ||
            mode.equals("screen_share", ignoreCase = true)
        ) "video" else "audio"
        sendJson(
            JSONObject()
                .put("type", "call_invite")
                .put("to", toUserId.filter { it.isDigit() })
                .put("callId", callId)
                .put("mode", normalizedMode)
        )
    }

    override suspend fun sendCallControl(control: CallControlEvent, toUserId: String, callId: String) {
        sendJson(
            JSONObject()
                .put("type", control.wireName)
                .put("to", toUserId.filter { it.isDigit() })
                .put("callId", callId)
        )
    }

    override suspend fun sendSdpOffer(toUserId: String, callId: String, sdp: String) {
        val description = JSONObject()
            .put("type", "offer")
            .put("sdp", sdp)
        sendJson(
            JSONObject()
                .put("type", "sdp_offer")
                .put("to", toUserId.filter { it.isDigit() })
                .put("callId", callId)
                .put("description", description)
        )
    }

    override suspend fun sendSdpAnswer(toUserId: String, callId: String, sdp: String) {
        val description = JSONObject()
            .put("type", "answer")
            .put("sdp", sdp)
        sendJson(
            JSONObject()
                .put("type", "sdp_answer")
                .put("to", toUserId.filter { it.isDigit() })
                .put("callId", callId)
                .put("description", description)
        )
    }

    override suspend fun sendIceCandidate(
        toUserId: String,
        callId: String,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String
    ) {
        // Strict Pure P2P guard: never relay TURN candidates
        if (candidate.contains(" typ relay ")) return
        val candObj = JSONObject()
            .put("candidate", candidate)
            .put("sdpMid", sdpMid)
            .put("sdpMLineIndex", sdpMLineIndex)
        sendJson(
            JSONObject()
                .put("type", "ice_candidate")
                .put("to", toUserId.filter { it.isDigit() })
                .put("callId", callId)
                .put("candidate", candObj)
        )
    }

    private fun sendJson(payload: JSONObject): Boolean {
        val ws = webSocket ?: return false
        return ws.send(payload.toString())
    }

    private fun startHeartbeatLoop() {
        stopHeartbeat()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(25_000L)
                if (_authState.value == SignalingAuthState.AUTHENTICATED) {
                    sendPresence()
                }
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        val attempt = reconnectAttempt.incrementAndGet()
        val backoffMs = (2_000L * (1L shl attempt.coerceAtMost(4))).coerceAtMost(30_000L)
        reconnectJob = scope.launch {
            delay(backoffMs)
            if (!manuallyClosed.get() && cachedUserId.isNotBlank()) {
                openSocket(_config.value.serverUrl.trim())
            }
        }
    }

    private fun closeSocketOnly() {
        runCatching { webSocket?.close(1000, "client_reconnect") }
        webSocket = null
    }
}
