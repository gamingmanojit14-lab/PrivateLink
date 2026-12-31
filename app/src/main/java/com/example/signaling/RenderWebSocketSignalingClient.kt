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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Single-connection OkHttp WebSocket client bound strictly to the Render Signaling Server protocol.
 *
 * Root-cause fixes implemented:
 * 1. Generation-guarded WebSocketListener: stale onClosed/onFailure callbacks from superseded
 *    sockets can NEVER overwrite the live socket's CONNECTED/AUTHENTICATED state or stop its heartbeat.
 * 2. Synchronized single-socket manager: duplicate connect() calls while CONNECTING/CONNECTED
 *    reuse the existing managed socket instead of tearing it down mid-handshake.
 * 3. Distinct RECONNECTING state during temporary exponential-backoff reconnects (with jitter).
 * 4. Proper close-code echoing in onClosing and full close-code/reason/timestamp telemetry.
 * 5. Safe secret-free lifecycle ring buffer for diagnostics (never logs private keys or signatures).
 */
class RenderWebSocketSignalingClient(
    initialConfig: SignalingConfig = SignalingConfig(
        serverUrl = SignalingEndpoints.RENDER_WS_URL,
        healthUrl = SignalingEndpoints.RENDER_HEALTH_URL
    )
) : SignalingClient {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val socketLock = Any()

    // RFC 6455 Ping/Pong every 20s keeps Render/proxy idle timeouts open cleanly.
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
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

    private val _telemetry = MutableStateFlow(SignalingTelemetry())
    override val telemetry: StateFlow<SignalingTelemetry> = _telemetry.asStateFlow()

    private val _events = MutableSharedFlow<SignalingEvent>(extraBufferCapacity = 64)
    override val events: Flow<SignalingEvent> = _events.asSharedFlow()

    private var activeWebSocket: WebSocket? = null
    private val activeGeneration = AtomicLong(0L)
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private val manuallyClosed = AtomicBoolean(false)
    private val isForeground = AtomicBoolean(true)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var cachedUserId: String = ""
    private var cachedSpkiBase64: String = ""
    private var cachedSigner: (suspend (ByteArray) -> ByteArray?)? = null
    private val seenEventIds = LinkedHashSet<String>()

    override suspend fun checkHealth(): HealthCheckResult = withContext(Dispatchers.IO) {
        val url = _config.value.healthUrl
        if (!url.startsWith("https://")) {
            return@withContext HealthCheckResult(false, 0, 0L, "Insecure or invalid health URL (HTTPS required)").also {
                _lastHealthCheck.value = it
            }
        }
        val started = System.currentTimeMillis()
        runCatching {
            val req = Request.Builder().url(url).get().build()
            healthClient.newCall(req).execute().use { resp ->
                val latency = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                val bodyPreview = resp.body?.string()?.trim()?.take(160).orEmpty()
                val msg = if (resp.isSuccessful) {
                    buildString {
                        append("HTTP ${resp.code} OK (${latency}ms)")
                        if (bodyPreview.isNotBlank()) append(" · $bodyPreview")
                    }
                } else {
                    "HTTP ${resp.code} (${latency}ms)"
                }
                HealthCheckResult(
                    healthy = resp.isSuccessful,
                    httpCode = resp.code,
                    latencyMs = latency,
                    message = msg,
                    checkedAtMillis = System.currentTimeMillis()
                ).also {
                    _lastHealthCheck.value = it
                    logEvent("health -> HTTP ${resp.code} (${latency}ms)")
                }
            }
        }.getOrElse { err ->
            val latency = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            HealthCheckResult(
                healthy = false,
                httpCode = 0,
                latencyMs = latency,
                message = "Failed (${err.javaClass.simpleName}): ${err.message ?: "network error"}",
                checkedAtMillis = System.currentTimeMillis()
            ).also {
                _lastHealthCheck.value = it
                logEvent("health -> FAIL ${err.javaClass.simpleName}")
            }
        }
    }

    override suspend fun connect(
        userId: String,
        ed25519SpkiBase64: String,
        challengeSigner: suspend (ByteArray) -> ByteArray?
    ) {
        val wsUrl = _config.value.serverUrl.trim()
        if (!wsUrl.startsWith("wss://")) {
            _connectionState.value = SignalingConnectionState.UNCONFIGURED
            _lastError.value = "Insecure WebSocket URL rejected (WSS/TLS required)."
            return
        }

        val cleanUserId = userId.trim()
        val cleanSpki = ed25519SpkiBase64.trim()
        val shouldOpen: Boolean
        val shouldSendAuthOnly: Boolean

        synchronized(socketLock) {
            val sameIdentity = cachedUserId == cleanUserId && cachedSpkiBase64 == cleanSpki
            cachedUserId = cleanUserId
            cachedSpkiBase64 = cleanSpki
            cachedSigner = challengeSigner
            manuallyClosed.set(false)

            when {
                sameIdentity && activeWebSocket != null &&
                    _connectionState.value == SignalingConnectionState.CONNECTED &&
                    _authState.value == SignalingAuthState.AUTHENTICATED -> {
                    // Single-connection guarantee: reuse live authenticated socket.
                    shouldOpen = false
                    shouldSendAuthOnly = false
                }

                sameIdentity && activeWebSocket != null &&
                    _connectionState.value == SignalingConnectionState.CONNECTED &&
                    (_authState.value == SignalingAuthState.CHALLENGE_RECEIVED ||
                        _authState.value == SignalingAuthState.SIGNED_AND_SENT) -> {
                    // Auth handshake already in flight — do not disrupt.
                    shouldOpen = false
                    shouldSendAuthOnly = false
                }

                sameIdentity && activeWebSocket != null &&
                    _connectionState.value == SignalingConnectionState.CONNECTING -> {
                    // Socket creation already in flight — prevent duplicate connection.
                    shouldOpen = false
                    shouldSendAuthOnly = false
                }

                sameIdentity && activeWebSocket != null &&
                    _connectionState.value == SignalingConnectionState.CONNECTED &&
                    (_authState.value == SignalingAuthState.UNAUTHENTICATED ||
                        _authState.value == SignalingAuthState.FAILED) -> {
                    // Live socket exists but needs auth only (avoid unnecessary teardown).
                    shouldOpen = false
                    shouldSendAuthOnly = true
                }

                else -> {
                    shouldOpen = true
                    shouldSendAuthOnly = false
                }
            }
        }

        if (shouldSendAuthOnly) {
            logEvent("re-sending auth_start on existing socket")
            sendAuthStart(activeGeneration.get())
            return
        }
        if (shouldOpen) {
            openSocket(wsUrl, isReconnect = false)
        }
    }

    override suspend fun forceReconnect() {
        val wsUrl = _config.value.serverUrl.trim()
        if (cachedUserId.isBlank() || cachedSpkiBase64.isBlank()) return
        manuallyClosed.set(false)
        logEvent("manual reconnect requested")
        openSocket(wsUrl, isReconnect = true)
    }

    override suspend fun setForeground(inForeground: Boolean) {
        val changed = isForeground.getAndSet(inForeground) != inForeground
        updateTelemetry { it.copy(isAppInForeground = inForeground) }
        if (!changed) return

        if (inForeground) {
            logEvent("app -> foreground")
            // Immediately retry if socket dropped while backgrounded; leave healthy socket untouched.
            val state = _connectionState.value
            if (!manuallyClosed.get() && cachedUserId.isNotBlank() &&
                (state == SignalingConnectionState.DISCONNECTED ||
                    state == SignalingConnectionState.ERROR ||
                    state == SignalingConnectionState.RECONNECTING)
            ) {
                synchronized(socketLock) {
                    reconnectJob?.cancel()
                    reconnectJob = null
                }
                openSocket(_config.value.serverUrl.trim(), isReconnect = true)
            } else if (state == SignalingConnectionState.CONNECTED &&
                _authState.value == SignalingAuthState.AUTHENTICATED
            ) {
                startHeartbeatLoop(activeGeneration.get())
                sendPresence()
            }
        } else {
            logEvent("app -> background (keeping socket managed)")
            // Keep socket connected so calls remain reachable, just slow presence pings to save battery.
            if (_connectionState.value == SignalingConnectionState.CONNECTED &&
                _authState.value == SignalingAuthState.AUTHENTICATED
            ) {
                startHeartbeatLoop(activeGeneration.get())
            }
        }
    }

    private fun openSocket(wsUrl: String, isReconnect: Boolean) {
        val myGen: Long
        val previousSocket: WebSocket?
        synchronized(socketLock) {
            reconnectJob?.cancel()
            reconnectJob = null
            stopHeartbeatLocked()

            myGen = activeGeneration.incrementAndGet()
            previousSocket = activeWebSocket
            activeWebSocket = null

            _connectionState.value = if (isReconnect) {
                SignalingConnectionState.RECONNECTING
            } else {
                SignalingConnectionState.CONNECTING
            }
            _authState.value = SignalingAuthState.UNAUTHENTICATED
            if (!isReconnect) _lastError.value = null
            updateTelemetry {
                it.copy(
                    activeSocketGeneration = myGen,
                    totalReconnectCount = if (isReconnect) it.totalReconnectCount + 1 else it.totalReconnectCount
                )
            }
        }

        // Close superseded socket outside lock so its callbacks cannot deadlock.
        // Its stale generation id guarantees onClosed/onFailure will be ignored.
        previousSocket?.let { old ->
            runCatching { old.close(1000, "superseded") }
        }

        logEvent("ws#${myGen} opening (${if (isReconnect) "reconnect" else "initial"})")

        val request = Request.Builder().url(wsUrl).build()
        val newSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(socketLock) {
                    if (myGen != activeGeneration.get() || (activeWebSocket != null && activeWebSocket !== webSocket)) {
                        // Stale socket opened after being superseded — close quietly.
                        runCatching { webSocket.close(1000, "stale_open") }
                        return
                    }
                    activeWebSocket = webSocket
                    _connectionState.value = SignalingConnectionState.CONNECTED
                    _lastError.value = null
                    updateTelemetry {
                        it.copy(
                            lastConnectedAtMillis = System.currentTimeMillis(),
                            reconnectAttempt = 0,
                            lastExceptionSummary = null
                        )
                    }
                }
                logEvent("ws#${myGen} open (HTTP ${response.code})")
                sendAuthStart(myGen)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentSocket(myGen, webSocket)) return
                handleIncomingJson(myGen, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrentSocket(myGen, webSocket)) {
                    runCatching { webSocket.close(code, reason) }
                    return
                }
                logEvent("ws#${myGen} closing ($code${if (reason.isNotBlank()) ": $reason" else ""})")
                updateTelemetry {
                    it.copy(
                        lastCloseCode = code,
                        lastCloseReason = reason.ifBlank { "Server closed without reason" }
                    )
                }
                runCatching { webSocket.close(code, reason) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val shouldReconnect: Boolean
                synchronized(socketLock) {
                    if (myGen != activeGeneration.get() || (activeWebSocket != null && activeWebSocket !== webSocket)) {
                        // CRITICAL FIX: Ignore stale socket callbacks so they cannot flip live state!
                        return
                    }
                    stopHeartbeatLocked()
                    activeWebSocket = null
                    _authState.value = SignalingAuthState.UNAUTHENTICATED
                    val now = System.currentTimeMillis()
                    val cleanReason = reason.ifBlank { "No reason provided" }
                    updateTelemetry {
                        it.copy(
                            lastDisconnectAtMillis = now,
                            lastCloseCode = code,
                            lastCloseReason = cleanReason
                        )
                    }
                    shouldReconnect = !manuallyClosed.get()
                    _connectionState.value = if (shouldReconnect) {
                        SignalingConnectionState.RECONNECTING
                    } else {
                        SignalingConnectionState.DISCONNECTED
                    }
                    if (shouldReconnect) {
                        _lastError.value = "Closed ($code: $cleanReason). Reconnecting…"
                    }
                }
                logEvent("ws#${myGen} closed ($code)")
                if (shouldReconnect) {
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val shouldReconnect: Boolean
                val errSummary = "${t.javaClass.simpleName}: ${t.message ?: "connection failure"}" +
                    if (response != null) " (HTTP ${response.code})" else ""
                synchronized(socketLock) {
                    if (myGen != activeGeneration.get() || (activeWebSocket != null && activeWebSocket !== webSocket)) {
                        // CRITICAL FIX: Ignore stale socket failure callbacks!
                        return
                    }
                    stopHeartbeatLocked()
                    activeWebSocket = null
                    _authState.value = SignalingAuthState.UNAUTHENTICATED
                    val now = System.currentTimeMillis()
                    updateTelemetry {
                        it.copy(
                            lastDisconnectAtMillis = now,
                            lastCloseCode = response?.code ?: -1,
                            lastCloseReason = errSummary,
                            lastExceptionSummary = errSummary
                        )
                    }
                    shouldReconnect = !manuallyClosed.get()
                    _connectionState.value = if (shouldReconnect) {
                        SignalingConnectionState.RECONNECTING
                    } else {
                        SignalingConnectionState.ERROR
                    }
                    _lastError.value = errSummary
                }
                logEvent("ws#${myGen} failure (${t.javaClass.simpleName})")
                if (shouldReconnect) {
                    scheduleReconnect()
                }
            }
        })

        synchronized(socketLock) {
            if (myGen == activeGeneration.get()) {
                activeWebSocket = newSocket
            } else {
                runCatching { newSocket.close(1000, "cancelled_before_bind") }
            }
        }
    }

    private fun isCurrentSocket(gen: Long, ws: WebSocket): Boolean = synchronized(socketLock) {
        gen == activeGeneration.get() && (activeWebSocket === ws || activeWebSocket == null)
    }

    private fun sendAuthStart(gen: Long) {
        if (cachedUserId.isBlank() || cachedSpkiBase64.isBlank()) return
        val json = JSONObject()
            .put("type", "auth_start")
            .put("userId", cachedUserId)
            .put("contactId", cachedUserId)
            .put("publicKey", cachedSpkiBase64)
        val sent = sendJson(json, expectedGen = gen)
        if (sent) logEvent("ws#${gen} -> auth_start")
    }

    private fun isDuplicateEvent(eventId: String): Boolean {
        if (eventId.isBlank()) return false
        synchronized(seenEventIds) {
            if (seenEventIds.contains(eventId)) return true
            if (seenEventIds.size >= 512) {
                val it = seenEventIds.iterator()
                if (it.hasNext()) { it.next(); it.remove() }
            }
            seenEventIds.add(eventId)
            return false
        }
    }

    private fun handleIncomingJson(gen: Long, raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrElse {
            _lastError.value = "Malformed JSON from signaling server."
            scope.launch { _events.emit(SignalingEvent.ProtocolError("Malformed JSON")) }
            return
        }
        val eventId = obj.optString("eventId", "")
        val type = obj.optString("type", "")
        if (type != "ack" && type != "heartbeat_ack" && eventId.isNotBlank() && isDuplicateEvent(eventId)) {
            logEvent("ws#${gen} ignored duplicate event=$type")
            return
        }
        when (type) {
            "register_ok" -> {
                val cid = obj.optString("contactId", obj.optString("userId", cachedUserId))
                val fp = obj.optString("fingerprintHex", "")
                val ver = obj.optLong("version", 1L)
                val created = obj.optBoolean("created", false)
                logEvent("ws#${gen} <- register_ok id=${cid.takeLast(4)} created=$created")
                scope.launch { _events.emit(SignalingEvent.RegisterOk(cid, fp, ver, created)) }
            }

            "auth_challenge" -> {
                val challengeB64 = obj.optString("challenge", "")
                val nonceId = obj.optString("nonceId", "")
                if (challengeB64.isBlank()) {
                    _authState.value = SignalingAuthState.FAILED
                    _lastError.value = "Empty auth_challenge from server."
                    return
                }
                _authState.value = SignalingAuthState.CHALLENGE_RECEIVED
                logEvent("ws#${gen} <- auth_challenge${if (nonceId.isNotBlank()) " (nonce)" else ""}")
                scope.launch {
                    _events.emit(SignalingEvent.AuthChallenge(challengeB64, nonceId))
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
                        if (gen != activeGeneration.get()) return@launch
                        val sigB64 = CryptoEngine.encodeBase64(sigBytes)
                        val proof = if (nonceId.isNotBlank()) {
                            JSONObject()
                                .put("type", "authenticate")
                                .put("nonceId", nonceId)
                                .put("signature", sigB64)
                        } else {
                            JSONObject()
                                .put("type", "auth_proof")
                                .put("signature", sigB64)
                        }
                        sendJson(proof, expectedGen = gen)
                        _authState.value = SignalingAuthState.SIGNED_AND_SENT
                        logEvent("ws#${gen} -> ${if (nonceId.isNotBlank()) "authenticate(signed)" else "auth_proof"}")
                    }.onFailure { err ->
                        if (gen == activeGeneration.get()) {
                            _authState.value = SignalingAuthState.FAILED
                            _lastError.value = "Auth proof failed: ${err.message}"
                        }
                    }
                }
            }

            "auth_ok" -> {
                if (gen != activeGeneration.get()) return
                val uid = obj.optString("contactId", obj.optString("userId", cachedUserId))
                val online = obj.optBoolean("online", true)
                _authState.value = SignalingAuthState.AUTHENTICATED
                _lastError.value = null
                logEvent("ws#${gen} <- auth_ok (online=$online)")
                startHeartbeatLoop(gen)
                scope.launch { _events.emit(SignalingEvent.AuthOk(uid, online)) }
            }

            "auth_error" -> {
                if (gen != activeGeneration.get()) return
                val msg = obj.optString("message", "Authentication failed")
                val code = obj.optString("code", "auth_error")
                _authState.value = SignalingAuthState.FAILED
                _lastError.value = msg
                logEvent("ws#${gen} <- auth_error ($code)")
                scope.launch { _events.emit(SignalingEvent.ProtocolError(msg, code)) }
            }

            "heartbeat_ack" -> Unit

            "ack" -> {
                val action = obj.optString("action", "")
                val dup = obj.optBoolean("duplicate", false)
                scope.launch { _events.emit(SignalingEvent.EventAck(eventId, action, dup)) }
            }

            "lookup_result", "lookup_contact_result" -> {
                val uid = obj.optString("contactId", obj.optString("userId", ""))
                val online = obj.optBoolean("online", false)
                val exists = obj.optBoolean("exists", true)
                val pub = obj.optString("publicKey", "")
                val fp = obj.optString("fingerprintHex", "")
                val name = obj.optString("displayName", "")
                if (uid.isNotBlank()) {
                    scope.launch {
                        _events.emit(SignalingEvent.LookupResult(uid, online, exists, pub, fp, name))
                    }
                }
            }

            "contact_request" -> {
                val from = obj.optString("fromContactId", obj.optString("from", ""))
                if (from.isNotBlank()) {
                    logEvent("ws#${gen} <- contact_request from=${from.takeLast(4)}")
                    scope.launch {
                        _events.emit(
                            SignalingEvent.ContactRequestReceived(
                                fromContactId = from,
                                displayName = obj.optString("displayName", from),
                                publicKeyBase64 = obj.optString("publicKey", ""),
                                fingerprintHex = obj.optString("fingerprintHex", ""),
                                version = obj.optLong("version", 1L)
                            )
                        )
                    }
                }
            }

            "contact_response" -> {
                val peerId = obj.optString("peerContactId", obj.optString("from", ""))
                if (peerId.isNotBlank()) {
                    logEvent("ws#${gen} <- contact_response peer=${peerId.takeLast(4)} status=${obj.optString("status")}")
                    scope.launch {
                        _events.emit(
                            SignalingEvent.ContactResponseReceived(
                                peerContactId = peerId,
                                status = obj.optString("status", "REJECTED"),
                                publicKeyBase64 = obj.optString("publicKey", ""),
                                fingerprintHex = obj.optString("fingerprintHex", ""),
                                keyMismatch = obj.optBoolean("keyMismatch", false),
                                version = obj.optLong("version", 1L)
                            )
                        )
                    }
                }
            }

            "sync_snapshot" -> {
                val ver = obj.optLong("syncVersion", 0L)
                val restored = obj.optInt("restoredCount", 0)
                val conflicts = obj.optJSONArray("conflicts")?.length() ?: 0
                val contactsJson = obj.optJSONArray("contacts")?.toString() ?: "[]"
                val reqsJson = obj.optJSONArray("communicationRequests")?.toString() ?: "[]"
                logEvent("ws#${gen} <- sync_snapshot v=$ver restored=$restored conflicts=$conflicts")
                scope.launch {
                    _events.emit(
                        SignalingEvent.SyncSnapshotReceived(ver, restored, conflicts, contactsJson, reqsJson)
                    )
                }
            }

            "communication_request" -> {
                val reqId = obj.optString("requestId", "")
                val from = obj.optString("fromContactId", obj.optString("from", "")).filter { it.isDigit() }
                val reqType = obj.optString("requestType", "").lowercase(Locale.US)
                val expiresAt = obj.optLong("expiresAt", 0L)
                val validType = reqType == "chat" || reqType == "audio" || reqType == "video" || reqType == "media_transfer"
                if (reqId.isNotBlank() && from.length == 12 && validType && expiresAt > System.currentTimeMillis()) {
                    logEvent("ws#${gen} <- communication_request type=$reqType")
                    scope.launch {
                        _events.emit(
                            SignalingEvent.CommunicationRequestReceived(
                                requestId = reqId,
                                fromContactId = from,
                                fromDisplayName = obj.optString("fromDisplayName", from).take(80),
                                fromPublicKeyBase64 = obj.optString("fromPublicKey", ""),
                                requestType = reqType,
                                expiresAt = expiresAt,
                                version = obj.optLong("version", 1L)
                            )
                        )
                    }
                } else {
                    logEvent("ws#${gen} dropped malformed/expired communication_request")
                }
            }

            "communication_response" -> {
                val reqId = obj.optString("requestId", "")
                if (reqId.isNotBlank()) {
                    logEvent("ws#${gen} <- communication_response status=${obj.optString("status")}")
                    scope.launch {
                        _events.emit(
                            SignalingEvent.CommunicationResponseReceived(
                                requestId = reqId,
                                peerContactId = obj.optString("peerContactId", ""),
                                requestType = obj.optString("requestType", ""),
                                status = obj.optString("status", "REJECTED"),
                                sessionId = obj.optString("sessionId", "").ifBlank { null },
                                version = obj.optLong("version", 1L)
                            )
                        )
                    }
                }
            }

            "signal" -> {
                val from = obj.optString("fromContactId", obj.optString("from", ""))
                val reqId = obj.optString("requestId", "")
                val kind = obj.optString("kind", "").lowercase(Locale.US)
                val payload = obj.optJSONObject("payload") ?: JSONObject()
                when (kind) {
                    "sdp_offer" -> {
                        val sdp = payload.optString("sdp", "")
                        if (sdp.isNotBlank()) {
                            scope.launch { _events.emit(SignalingEvent.SdpOffer(from, reqId, sdp)) }
                        }
                    }
                    "sdp_answer" -> {
                        val sdp = payload.optString("sdp", "")
                        if (sdp.isNotBlank()) {
                            scope.launch { _events.emit(SignalingEvent.SdpAnswer(from, reqId, sdp)) }
                        }
                    }
                    "ice_candidate" -> {
                        val candidate = payload.optString("candidate", "")
                        if (candidate.isNotBlank() && !candidate.contains(" typ relay ")) {
                            scope.launch {
                                _events.emit(
                                    SignalingEvent.IceCandidateRelay(
                                        fromUserId = from,
                                        callId = reqId,
                                        sdpMid = payload.optString("sdpMid", "0"),
                                        sdpMLineIndex = payload.optInt("sdpMLineIndex", 0),
                                        candidate = candidate
                                    )
                                )
                            }
                        }
                    }
                    "hangup" -> scope.launch {
                        _events.emit(SignalingEvent.CallControl(CallControlEvent.HANGUP, from, reqId))
                    }
                    "cancel" -> scope.launch {
                        _events.emit(SignalingEvent.CallControl(CallControlEvent.CANCEL, from, reqId))
                    }
                }
            }

            "presence" -> {
                val uid = obj.optString("userId", cachedUserId)
                val online = obj.optBoolean("online", true)
                scope.launch { _events.emit(SignalingEvent.PresenceUpdate(uid, online)) }
            }

            "incoming_call" -> {
                val callId = obj.optString("callId", "")
                val from = obj.optString("from", "").filter { it.isDigit() }
                val mode = obj.optString("mode", "audio")
                val callerKey = obj.optString("callerPublicKey", "")
                if (callId.isNotBlank() && from.length == 12) {
                    logEvent("ws#${gen} <- incoming_call ($mode)")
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
                logEvent("ws#${gen} <- $type")
                scope.launch { _events.emit(SignalingEvent.CallControl(control, from, callId)) }
            }

            "sdp_offer" -> {
                val from = obj.optString("from", obj.optString("userId", ""))
                val callId = obj.optString("callId", "")
                val sdp = obj.optJSONObject("description")?.optString("sdp", "").orEmpty()
                if (sdp.isNotBlank()) {
                    logEvent("ws#${gen} <- sdp_offer")
                    scope.launch { _events.emit(SignalingEvent.SdpOffer(from, callId, sdp)) }
                }
            }

            "sdp_answer" -> {
                val from = obj.optString("from", obj.optString("userId", ""))
                val callId = obj.optString("callId", "")
                val sdp = obj.optJSONObject("description")?.optString("sdp", "").orEmpty()
                if (sdp.isNotBlank()) {
                    logEvent("ws#${gen} <- sdp_answer")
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
                val code = obj.optString("code", "")
                val message = obj.optString("message", obj.optString("error", "Signaling error"))
                _lastError.value = message
                logEvent("ws#${gen} <- error ($code): ${message.take(60)}")
                if (code != "unknown_event" && _authState.value != SignalingAuthState.AUTHENTICATED) {
                    _authState.value = SignalingAuthState.FAILED
                }
                scope.launch { _events.emit(SignalingEvent.ProtocolError(message, code)) }
            }

            else -> Unit
        }
    }

    override suspend fun disconnect() {
        val oldSocket: WebSocket?
        synchronized(socketLock) {
            manuallyClosed.set(true)
            activeGeneration.incrementAndGet()
            reconnectJob?.cancel()
            reconnectJob = null
            stopHeartbeatLocked()
            oldSocket = activeWebSocket
            activeWebSocket = null
            _authState.value = SignalingAuthState.UNAUTHENTICATED
            _connectionState.value = SignalingConnectionState.DISCONNECTED
            updateTelemetry {
                it.copy(
                    lastDisconnectAtMillis = System.currentTimeMillis(),
                    lastCloseCode = 1000,
                    lastCloseReason = "Client signed out / disconnected"
                )
            }
        }
        oldSocket?.let { runCatching { it.close(1000, "client_disconnect") } }
        logEvent("client disconnected cleanly")
    }

    override suspend fun sendPresence() {
        sendJson(JSONObject().put("type", "presence"))
    }

    override suspend fun lookupUser(userId: String) {
        val clean = userId.filter { it.isDigit() }
        if (clean.length != 12) return
        sendJson(JSONObject().put("type", "lookup").put("userId", clean))
    }

    override suspend fun sendCallInvite(toUserId: String, callId: String, mode: String) {
        val cleanTo = toUserId.filter { it.isDigit() }
        val normalizedMode = if (mode.equals("video", ignoreCase = true) ||
            mode.equals("screen_share", ignoreCase = true)
        ) "video" else "audio"
        val sent = sendJson(
            JSONObject()
                .put("type", "call_invite")
                .put("to", cleanTo)
                .put("callId", callId)
                .put("mode", normalizedMode)
        )
        logEvent(if (sent) "-> call_invite to=${cleanTo.takeLast(4)} mode=$normalizedMode id=$callId" else "FAIL -> call_invite (socket closed)")
    }

    override suspend fun sendCallControl(control: CallControlEvent, toUserId: String, callId: String) {
        val cleanTo = toUserId.filter { it.isDigit() }
        val sent = sendJson(
            JSONObject()
                .put("type", control.wireName)
                .put("to", cleanTo)
                .put("callId", callId)
        )
        logEvent(if (sent) "-> ${control.wireName} to=${cleanTo.takeLast(4)} id=$callId" else "FAIL -> ${control.wireName} (socket closed)")
    }

    override suspend fun sendSdpOffer(toUserId: String, callId: String, sdp: String) {
        val cleanTo = toUserId.filter { it.isDigit() }
        val description = JSONObject().put("type", "offer").put("sdp", sdp)
        val sent = sendJson(
            JSONObject()
                .put("type", "sdp_offer")
                .put("to", cleanTo)
                .put("callId", callId)
                .put("description", description)
        )
        logEvent(if (sent) "-> sdp_offer (${sdp.length}B) to=${cleanTo.takeLast(4)} id=$callId" else "FAIL -> sdp_offer (socket closed)")
    }

    override suspend fun sendSdpAnswer(toUserId: String, callId: String, sdp: String) {
        val cleanTo = toUserId.filter { it.isDigit() }
        val description = JSONObject().put("type", "answer").put("sdp", sdp)
        val sent = sendJson(
            JSONObject()
                .put("type", "sdp_answer")
                .put("to", cleanTo)
                .put("callId", callId)
                .put("description", description)
        )
        logEvent(if (sent) "-> sdp_answer (${sdp.length}B) to=${cleanTo.takeLast(4)} id=$callId" else "FAIL -> sdp_answer (socket closed)")
    }

    override suspend fun sendIceCandidate(
        toUserId: String,
        callId: String,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String
    ) {
        if (candidate.contains(" typ relay ")) {
            logEvent("BLOCKED relay ICE candidate (pure P2P)")
            return // Pure P2P guard
        }
        val cleanTo = toUserId.filter { it.isDigit() }
        val candObj = JSONObject()
            .put("candidate", candidate)
            .put("sdpMid", sdpMid)
            .put("sdpMLineIndex", sdpMLineIndex)
        val sent = sendJson(
            JSONObject()
                .put("type", "ice_candidate")
                .put("to", cleanTo)
                .put("callId", callId)
                .put("candidate", candObj)
        )
        if (!sent) {
            logEvent("FAIL -> ice_candidate (socket closed) id=$callId")
        }
    }

    override suspend fun sendRawJson(rawJson: String): Boolean {
        if (_authState.value != SignalingAuthState.AUTHENTICATED) return false
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        return sendJson(obj)
    }

    override suspend fun sendContactRequest(toContactId: String, displayName: String, eventId: String): Boolean {
        if (_authState.value != SignalingAuthState.AUTHENTICATED) return false
        val cleanTo = toContactId.filter { it.isDigit() }
        if (cleanTo.length != 12) return false
        val sent = sendJson(
            JSONObject()
                .put("type", "contact_request")
                .put("eventId", eventId)
                .put("toContactId", cleanTo)
                .put("displayName", displayName.take(80))
        )
        logEvent(if (sent) "-> contact_request to=${cleanTo.takeLast(4)}" else "FAIL -> contact_request (queued)")
        return sent
    }

    override suspend fun sendContactResponse(peerContactId: String, accept: Boolean, eventId: String): Boolean {
        if (_authState.value != SignalingAuthState.AUTHENTICATED) return false
        val cleanTo = peerContactId.filter { it.isDigit() }
        if (cleanTo.length != 12) return false
        val sent = sendJson(
            JSONObject()
                .put("type", "contact_response")
                .put("eventId", eventId)
                .put("peerContactId", cleanTo)
                .put("accept", accept)
        )
        logEvent(if (sent) "-> contact_response peer=${cleanTo.takeLast(4)} accept=$accept" else "FAIL -> contact_response (queued)")
        return sent
    }

    override suspend fun sendSyncRequest(lastSyncVersion: Long, localContacts: JSONArray, eventId: String): Boolean {
        if (_authState.value != SignalingAuthState.AUTHENTICATED) return false
        val sent = sendJson(
            JSONObject()
                .put("type", "sync_request")
                .put("eventId", eventId)
                .put("lastSyncVersion", lastSyncVersion)
                .put("localContacts", localContacts)
        )
        logEvent(if (sent) "-> sync_request from v=$lastSyncVersion (${localContacts.length()} local)" else "FAIL -> sync_request")
        return sent
    }

    override suspend fun sendCommunicationRequest(
        requestId: String,
        toContactId: String,
        requestType: String,
        eventId: String
    ): Boolean {
        if (_authState.value != SignalingAuthState.AUTHENTICATED) return false
        val cleanTo = toContactId.filter { it.isDigit() }
        if (cleanTo.length != 12) return false
        val sent = sendJson(
            JSONObject()
                .put("type", "communication_request")
                .put("eventId", eventId)
                .put("requestId", requestId)
                .put("toContactId", cleanTo)
                .put("requestType", requestType)
        )
        logEvent(if (sent) "-> communication_request ($requestType) to=${cleanTo.takeLast(4)}" else "FAIL -> communication_request")
        return sent
    }

    override suspend fun sendCommunicationResponse(requestId: String, accept: Boolean, eventId: String): Boolean {
        if (_authState.value != SignalingAuthState.AUTHENTICATED) return false
        val sent = sendJson(
            JSONObject()
                .put("type", "communication_response")
                .put("eventId", eventId)
                .put("requestId", requestId)
                .put("accept", accept)
        )
        logEvent(if (sent) "-> communication_response id=$requestId accept=$accept" else "FAIL -> communication_response")
        return sent
    }

    override suspend fun sendSignalEnvelope(
        requestId: String,
        toContactId: String,
        kind: String,
        payload: JSONObject,
        eventId: String
    ): Boolean {
        val cleanTo = toContactId.filter { it.isDigit() }
        if (cleanTo.length != 12) return false
        return sendJson(
            JSONObject()
                .put("type", "signal")
                .put("eventId", eventId)
                .put("requestId", requestId)
                .put("toContactId", cleanTo)
                .put("kind", kind)
                .put("payload", payload)
        )
    }

    private fun sendJson(payload: JSONObject, expectedGen: Long? = null): Boolean {
        val ws = synchronized(socketLock) {
            if (expectedGen != null && expectedGen != activeGeneration.get()) return false
            activeWebSocket
        } ?: return false
        return runCatching { ws.send(payload.toString()) }.getOrDefault(false)
    }

    private fun startHeartbeatLoop(gen: Long) {
        synchronized(socketLock) {
            stopHeartbeatLocked()
            val intervalMs = if (isForeground.get()) 25_000L else 55_000L
            heartbeatJob = scope.launch {
                while (isActive) {
                    delay(intervalMs)
                    val stillValid = synchronized(socketLock) {
                        gen == activeGeneration.get() &&
                            activeWebSocket != null &&
                            _authState.value == SignalingAuthState.AUTHENTICATED
                    }
                    if (!stillValid) break
                    sendJson(JSONObject().put("type", "heartbeat"), expectedGen = gen)
                }
            }
        }
    }

    private fun stopHeartbeatLocked() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun scheduleReconnect() {
        synchronized(socketLock) {
            if (manuallyClosed.get() || cachedUserId.isBlank()) return
            // Prevent duplicate reconnect jobs if one is already scheduled.
            if (reconnectJob?.isActive == true) return
            val nextAttempt = _telemetry.value.reconnectAttempt + 1
            val baseMs = (2_000L * (1L shl nextAttempt.coerceAtMost(4))).coerceAtMost(30_000L)
            val jitterMs = Random.nextLong(250L, 950L)
            val delayMs = baseMs + jitterMs

            updateTelemetry { it.copy(reconnectAttempt = nextAttempt) }
            logEvent("reconnect #$nextAttempt scheduled in ${delayMs / 1000.0}s")

            reconnectJob = scope.launch {
                delay(delayMs)
                synchronized(socketLock) { reconnectJob = null }
                if (!manuallyClosed.get() && cachedUserId.isNotBlank()) {
                    openSocket(_config.value.serverUrl.trim(), isReconnect = true)
                }
            }
        }
    }

    private fun updateTelemetry(transform: (SignalingTelemetry) -> SignalingTelemetry) {
        _telemetry.update(transform)
    }

    private fun logEvent(entry: String) {
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "[$stamp] $entry"
        updateTelemetry {
            it.copy(recentEvents = (listOf(line) + it.recentEvents).take(12))
        }
    }
}
