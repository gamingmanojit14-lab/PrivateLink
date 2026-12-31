package com.example.presentation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.PrivateLinkContainer
import com.example.core.AppLanguage
import com.example.core.FormatUtils
import com.example.core.FormatUtils.toHex
import com.example.core.ThemeMode
import com.example.core.UserPreferences
import com.example.domain.AccountProfile
import com.example.domain.CallDirection
import com.example.domain.CallMediaType
import com.example.domain.CallRecord
import com.example.domain.ChatMessage
import com.example.domain.ConversationSummary
import com.example.domain.DeliveryStatus
import com.example.domain.FileTransferItem
import com.example.domain.MessageType
import com.example.domain.PeerContact
import com.example.domain.TransferDirection
import com.example.domain.TransferStatus
import com.example.security.CryptoEngine
import com.example.security.DataChannelSessionCrypto
import com.example.security.KeystoreCapabilities
import com.example.security.LocalIdentityBundle
import com.example.security.PairPipelineKey
import com.example.security.PairingToken
import com.example.signaling.CallControlEvent
import com.example.signaling.HealthCheckResult
import com.example.signaling.SignalingAuthState
import com.example.signaling.SignalingConnectionState
import com.example.signaling.SignalingEvent
import com.example.signaling.SignalingTelemetry
import com.example.webrtc.ConnectionDiagnosticsState
import org.webrtc.EglBase
import org.webrtc.VideoTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.webrtc.SessionDescription
import java.util.UUID

sealed class ActiveCallUiState {
    data object Idle : ActiveCallUiState()

    data class Incoming(
        val callId: String,
        val fromContactId: String,
        val fromDisplayName: String,
        val callerPublicKeyBase64: String,
        val mediaType: CallMediaType
    ) : ActiveCallUiState()

    data class OutgoingOrActive(
        val callId: String,
        val peerContactId: String,
        val peerDisplayName: String,
        val mediaType: CallMediaType,
        val isInitiator: Boolean,
        val accepted: Boolean = false,
        val isMuted: Boolean = false,
        val isSpeakerOn: Boolean = false,
        val isBluetoothOn: Boolean = false,
        val isVideoEnabled: Boolean = true,
        val isFrontCamera: Boolean = true,
        val isScreenSharing: Boolean = false,
        val elapsedSeconds: Long = 0L,
        val statusNote: String = "Inviting peer via Render signaling…"
    ) : ActiveCallUiState()
}

data class OnboardingUiState(
    val pendingBundle: LocalIdentityBundle? = null,
    val error: String? = null,
    val isBusy: Boolean = false
)

class PrivateLinkViewModel(
    private val container: PrivateLinkContainer
) : ViewModel() {

    private val repo = container.repository
    private val prefs = container.preferencesStore
    private val signaling = container.signalingClient
    private val webrtc = container.webRtcEngine
    private val audioManager = container.callAudioManager

    val preferences: StateFlow<UserPreferences> = prefs.preferencesFlow.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences()
    )

    val activeAccount: StateFlow<AccountProfile?> = repo.activeAccount.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), null
    )

    private val _onlinePresence = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val onlinePresence: StateFlow<Map<String, Boolean>> = _onlinePresence.asStateFlow()

    val contacts: StateFlow<List<PeerContact>> = combine(
        repo.contacts,
        _onlinePresence
    ) { list, presence ->
        list.map { contact ->
            contact.copy(isOnline = presence[contact.contactId] == true)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val callHistory: StateFlow<List<CallRecord>> = repo.callHistory.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList()
    )

    val fileTransfers: StateFlow<List<FileTransferItem>> = repo.fileTransfers.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList()
    )

    val conversations: StateFlow<List<ConversationSummary>> = combine(
        contacts,
        repo.allMessages
    ) { peers, messages ->
        val byPeer = messages.groupBy { it.peerContactId }
        peers.map { peer ->
            val last = byPeer[peer.contactId]?.maxByOrNull { it.timestamp }
            ConversationSummary(contact = peer, lastMessage = last, unreadCount = 0)
        }.sortedByDescending { it.lastMessage?.timestamp ?: it.contact.createdAt }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val diagnostics: StateFlow<ConnectionDiagnosticsState> = webrtc.diagnostics
    val localVideoTrack: StateFlow<VideoTrack?> = webrtc.localVideoTrack
    val remoteVideoTrack: StateFlow<VideoTrack?> = webrtc.remoteVideoTrack
    val signalingState: StateFlow<SignalingConnectionState> = signaling.connectionState
    val authState: StateFlow<SignalingAuthState> = signaling.authState
    val lastHealthCheck: StateFlow<HealthCheckResult?> = signaling.lastHealthCheck
    val telemetry: StateFlow<SignalingTelemetry> = signaling.telemetry
    val signalingServerUrl: String get() = signaling.config.value.serverUrl

    fun getOrCreateEglBaseContext(): EglBase.Context? = webrtc.getOrCreateEglBaseContext()

    val keystoreCapabilities: KeystoreCapabilities = container.keystoreVault.capabilities()

    private val _onboardingState = MutableStateFlow(OnboardingUiState())
    val onboardingState: StateFlow<OnboardingUiState> = _onboardingState.asStateFlow()

    private val _activeCall = MutableStateFlow<ActiveCallUiState>(ActiveCallUiState.Idle)
    val activeCall: StateFlow<ActiveCallUiState> = _activeCall.asStateFlow()

    private val _activePairingToken = MutableStateFlow<PairingToken?>(null)
    val activePairingToken: StateFlow<PairingToken?> = _activePairingToken.asStateFlow()

    private val _keyEpoch = MutableStateFlow(1L)
    val keyEpoch: StateFlow<Long> = _keyEpoch.asStateFlow()

    private val _transientNotice = MutableStateFlow<String?>(null)
    val transientNotice: StateFlow<String?> = _transientNotice.asStateFlow()

    private var dcCrypto: DataChannelSessionCrypto? = null
    private var pendingIncomingOffer: Triple<String, String, String>? = null // callId, fromUserId, sdp
    private var pendingTestPingId: String? = null
    @Volatile
    private var helloSentForCallId: String? = null
    private var callTimerJob: Job? = null
    private var callTimeoutJob: Job? = null
    private var connectedForUserId: String? = null
    private var hasShownInitialAuthNotice = false

    init {
        bindWebRtcCallbacks()
        observeSignalingStatus()
        observeSignalingEvents()
        observeAccountForAutoConnect()
    }

    private fun bindWebRtcCallbacks() {
        webrtc.onLocalIceCandidate = { callId, ice ->
            val curr = _activeCall.value
            if (curr is ActiveCallUiState.OutgoingOrActive && curr.callId == callId) {
                viewModelScope.launch {
                    signaling.sendIceCandidate(
                        toUserId = curr.peerContactId,
                        callId = callId,
                        sdpMid = ice.sdpMid ?: "0",
                        sdpMLineIndex = ice.sdpMLineIndex,
                        candidate = ice.sdp
                    )
                }
            }
        }
        webrtc.onIceRestartOffer = { callId, offer ->
            val curr = _activeCall.value
            if (curr is ActiveCallUiState.OutgoingOrActive && curr.callId == callId) {
                viewModelScope.launch {
                    signaling.sendSdpOffer(curr.peerContactId, callId, offer.description)
                }
            }
        }
        webrtc.onDataChannelOpen = { callId ->
            val curr = _activeCall.value
            val peerId = (curr as? ActiveCallUiState.OutgoingOrActive)?.peerContactId.orEmpty()
            val session = dcCrypto?.takeIf { it.callId == callId }
                ?: newSessionCrypto(callId, peerId).also { dcCrypto = it }
            if (helloSentForCallId != callId) {
                val hello = session.buildHelloPacket()
                if (hello != null && webrtc.sendBinaryFrame(hello)) {
                    helloSentForCallId = callId
                    webrtc.updateE2eeStatus("Exchanging X25519 keys…")
                }
            }
            if (curr is ActiveCallUiState.OutgoingOrActive && curr.callId == callId) {
                val note = if (session.isReady) "Direct P2P active · E2EE DataChannel ready"
                else "DataChannel OPEN · Negotiating X25519…"
                _activeCall.value = curr.copy(statusNote = note)
            }
        }
        webrtc.onDataChannelBytes = { rawBytes ->
            handleIncomingDataChannelFrame(rawBytes)
        }
    }

    private fun newSessionCrypto(callId: String, peerContactId: String): DataChannelSessionCrypto {
        val localId = activeAccount.value?.contactId.orEmpty()
        val pairCtx = if (FormatUtils.isValidContactId(localId) && FormatUtils.isValidContactId(peerContactId)) {
            val code = PairPipelineKey.derivePipelineCode(localId, peerContactId)
            webrtc.logDiagnosticEvent("Bound DataChannel to shared pipeline $code")
            PairPipelineKey.derivePipelineContext(localId, peerContactId)
        } else null
        return DataChannelSessionCrypto(callId = callId, pairContext = pairCtx)
    }

    private fun handleIncomingDataChannelFrame(rawBytes: ByteArray) {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        if (rawBytes.isEmpty()) return
        val session = dcCrypto?.takeIf { it.callId == curr.callId }
            ?: newSessionCrypto(curr.callId, curr.peerContactId).also { dcCrypto = it }

        when (rawBytes[0]) {
            DataChannelSessionCrypto.FRAME_HELLO -> {
                // Build local hello BEFORE acceptRemoteHello wipes the ephemeral X25519 keypair.
                val pendingLocalHello = if (helloSentForCallId != curr.callId) {
                    session.buildHelloPacket()
                } else null
                val res = session.acceptRemoteHello(rawBytes)
                res.onSuccess {
                    if (pendingLocalHello != null && webrtc.sendBinaryFrame(pendingLocalHello)) {
                        helloSentForCallId = curr.callId
                    }
                    _keyEpoch.value = session.keyEpoch
                    webrtc.updateE2eeStatus("X25519 + AES-256-GCM Ready")
                    val latest = _activeCall.value as? ActiveCallUiState.OutgoingOrActive
                    if (latest != null && latest.callId == curr.callId) {
                        _activeCall.value = latest.copy(statusNote = "Direct P2P active · E2EE DataChannel ready")
                    }
                }.onFailure { err ->
                    webrtc.updateE2eeStatus("Handshake error: ${err.message}")
                }
            }

            DataChannelSessionCrypto.FRAME_CIPHERTEXT -> {
                session.decryptText(rawBytes).onSuccess { text ->
                    when {
                        text.startsWith(DataChannelSessionCrypto.PING_PREFIX) -> {
                            val pingId = text.removePrefix(DataChannelSessionCrypto.PING_PREFIX)
                            val pongWire = session.encryptText(DataChannelSessionCrypto.PONG_PREFIX + pingId)
                            val replied = pongWire != null && webrtc.sendBinaryFrame(pongWire)
                            webrtc.updateDataChannelTestStatus(
                                if (replied) "Verified (received ping $pingId & sent ACK)"
                                else "Received ping $pingId (ACK send failed)"
                            )
                            _transientNotice.value = "Direct P2P ping received from peer!"
                        }

                        text.startsWith(DataChannelSessionCrypto.PONG_PREFIX) -> {
                            val pongId = text.removePrefix(DataChannelSessionCrypto.PONG_PREFIX)
                            val matched = pendingTestPingId == pongId
                            webrtc.updateDataChannelTestStatus(
                                if (matched) "Verified! Round-trip ACK received ($pongId)"
                                else "ACK received ($pongId)"
                            )
                            pendingTestPingId = null
                            _transientNotice.value = "Direct P2P DataChannel verified (A ↔ B)!"
                        }

                        else -> {
                            viewModelScope.launch {
                                repo.saveMessage(
                                    ChatMessage(
                                        id = UUID.randomUUID().toString(),
                                        peerContactId = curr.peerContactId,
                                        isOutgoing = false,
                                        type = MessageType.TEXT,
                                        body = text,
                                        status = DeliveryStatus.DELIVERED,
                                        timestamp = System.currentTimeMillis(),
                                        encryptedByAesGcm = true
                                    )
                                )
                            }
                        }
                    }
                }.onFailure {
                    _transientNotice.value = "Rejected undecryptable or replayed DataChannel frame."
                }
            }
        }
    }

    private fun observeSignalingStatus() {
        viewModelScope.launch {
            combine(
                signaling.connectionState,
                signaling.authState,
                signaling.lastError
            ) { conn, auth, err -> Triple(conn, auth, err) }
                .collect { (conn, auth, err) ->
                    webrtc.updateSignalingStatus(conn, auth, err)
                }
        }
    }

    private fun observeAccountForAutoConnect() {
        viewModelScope.launch {
            activeAccount.collect { acct ->
                if (acct != null && connectedForUserId != acct.contactId) {
                    connectSignaling()
                } else if (acct == null && connectedForUserId != null) {
                    connectedForUserId = null
                    signaling.disconnect()
                }
            }
        }
    }

    private fun observeSignalingEvents() {
        viewModelScope.launch {
            signaling.events.collect { event ->
                when (event) {
                    is SignalingEvent.AuthChallenge -> Unit

                    is SignalingEvent.AuthOk -> {
                        _onlinePresence.value = _onlinePresence.value + (event.userId to event.online)
                        if (!hasShownInitialAuthNotice) {
                            hasShownInitialAuthNotice = true
                            _transientNotice.value = "Authenticated with signaling server (Ed25519)"
                        }
                        refreshAllContactsPresence()
                    }

                    is SignalingEvent.LookupResult -> {
                        _onlinePresence.value = _onlinePresence.value + (event.userId to event.online)
                        val active = _activeCall.value
                        val activePeer = when (active) {
                            is ActiveCallUiState.OutgoingOrActive -> active.peerContactId
                            is ActiveCallUiState.Incoming -> active.fromContactId
                            else -> null
                        }
                        if (activePeer == null || activePeer == event.userId) {
                            webrtc.updateRemotePresence("${event.userId.takeLast(4)}: ${if (event.online) "ONLINE" else "OFFLINE"}")
                        }
                    }

                    is SignalingEvent.PresenceUpdate -> {
                        _onlinePresence.value = _onlinePresence.value + (event.userId to event.online)
                        val active = _activeCall.value
                        val activePeer = when (active) {
                            is ActiveCallUiState.OutgoingOrActive -> active.peerContactId
                            is ActiveCallUiState.Incoming -> active.fromContactId
                            else -> null
                        }
                        if (activePeer == event.userId) {
                            webrtc.updateRemotePresence("${event.userId.takeLast(4)}: ${if (event.online) "ONLINE" else "OFFLINE"}")
                        }
                    }

                    is SignalingEvent.IncomingCall -> {
                        val current = _activeCall.value
                        val currentCallId = when (current) {
                            is ActiveCallUiState.Incoming -> current.callId
                            is ActiveCallUiState.OutgoingOrActive -> current.callId
                            ActiveCallUiState.Idle -> null
                        }
                        when {
                            currentCallId == event.callId -> {
                                // Duplicate invite for the exact same call — ignore safely without rejecting!
                                webrtc.logDiagnosticEvent("Ignored duplicate incoming_call id=${event.callId}")
                            }

                            current !is ActiveCallUiState.Idle -> {
                                // Genuine simultaneous call while busy — reject the new one.
                                webrtc.logDiagnosticEvent("Busy: rejecting simultaneous call id=${event.callId}")
                                signaling.sendCallControl(CallControlEvent.REJECT, event.fromUserId, event.callId)
                            }

                            else -> {
                                val existingContact = contacts.value.firstOrNull { it.contactId == event.fromUserId }
                                val name = existingContact?.displayName
                                    ?: FormatUtils.formatContactId(event.fromUserId)
                                // Auto-sync verified caller Ed25519 public key into local contact so both devices
                                // show the matching key-bound pipeline code (PK-XXXX-XXXX).
                                val syncedEdHex = event.callerPublicKeyBase64?.let { b64 ->
                                    PairPipelineKey.extractRawEd25519HexFromSpkiBase64(b64, event.fromUserId)
                                }
                                if (existingContact != null && syncedEdHex != null && existingContact.ed25519PublicHex != syncedEdHex) {
                                    viewModelScope.launch {
                                        val rawBytes = syncedEdHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                                        val fp = CryptoEngine.identityFingerprintHex(existingContact.contactId, rawBytes)
                                        repo.upsertContact(
                                            existingContact.copy(
                                                ed25519PublicHex = syncedEdHex,
                                                fingerprintHex = fp
                                            )
                                        )
                                        webrtc.logDiagnosticEvent("Synced verified Ed25519 key for peer ${existingContact.contactId.takeLast(4)}")
                                    }
                                }
                                val media = if (event.mode.equals("video", ignoreCase = true)) {
                                    CallMediaType.VIDEO
                                } else CallMediaType.AUDIO
                                webrtc.updateCallInviteState("INCOMING", event.callId, "Incoming ${media.name} call")
                                webrtc.updateRemotePresence("${event.fromUserId.takeLast(4)}: ONLINE")
                                _activeCall.value = ActiveCallUiState.Incoming(
                                    callId = event.callId,
                                    fromContactId = event.fromUserId,
                                    fromDisplayName = name,
                                    callerPublicKeyBase64 = event.callerPublicKeyBase64,
                                    mediaType = media
                                )
                            }
                        }
                    }

                    is SignalingEvent.CallRinging -> {
                        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@collect
                        if (curr.callId == event.callId) {
                            webrtc.updateCallInviteState("RINGING", curr.callId, "Ringing peer…")
                            _activeCall.value = curr.copy(statusNote = "Ringing peer…")
                        }
                    }

                    is SignalingEvent.CallUnavailable -> {
                        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@collect
                        if (curr.callId == event.callId || event.callId.isBlank()) {
                            webrtc.updateCallInviteState("UNAVAILABLE", curr.callId, event.reason ?: "Peer offline")
                            _transientNotice.value = event.reason ?: "Peer is offline or unavailable."
                            cleanupCallState(recordCall = true, direction = CallDirection.OUTGOING)
                        }
                    }

                    is SignalingEvent.CallControl -> {
                        handleIncomingCallControl(event)
                    }

                    is SignalingEvent.SdpOffer -> {
                        when (val curr = _activeCall.value) {
                            is ActiveCallUiState.Incoming -> {
                                if (event.callId.isBlank() || curr.callId == event.callId) {
                                    pendingIncomingOffer = Triple(curr.callId, event.fromUserId.ifBlank { curr.fromContactId }, event.sdp)
                                    webrtc.updateSdpOfferState("RECEIVED (queued)")
                                }
                            }

                            is ActiveCallUiState.OutgoingOrActive -> {
                                if (event.callId.isNotBlank() && curr.callId != event.callId) {
                                    webrtc.logDiagnosticEvent("Ignored stale sdp_offer id=${event.callId}")
                                    return@collect
                                }
                                webrtc.updateSdpOfferState("RECEIVED")
                                applyOfferAndSendAnswer(
                                    callId = curr.callId,
                                    peerContactId = event.fromUserId.ifBlank { curr.peerContactId },
                                    sdp = event.sdp,
                                    enableVideo = curr.mediaType == CallMediaType.VIDEO
                                )
                            }

                            ActiveCallUiState.Idle -> {
                                webrtc.logDiagnosticEvent("Ignored unexpected sdp_offer (no active call)")
                            }
                        }
                    }

                    is SignalingEvent.SdpAnswer -> {
                        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@collect
                        if (event.callId.isNotBlank() && curr.callId != event.callId) {
                            webrtc.logDiagnosticEvent("Ignored stale sdp_answer id=${event.callId}")
                            return@collect
                        }
                        webrtc.updateSdpAnswerState("RECEIVED")
                        webrtc.setRemoteDescription(
                            callId = curr.callId,
                            type = SessionDescription.Type.ANSWER,
                            sdp = event.sdp,
                            onSet = {
                                _activeCall.value = curr.copy(statusNote = "SDP exchanged · Checking STUN ICE candidates…")
                            },
                            onError = { msg -> _transientNotice.value = msg }
                        )
                    }

                    is SignalingEvent.IceCandidateRelay -> {
                        val curr = _activeCall.value
                        val expectedCallId = when (curr) {
                            is ActiveCallUiState.OutgoingOrActive -> curr.callId
                            is ActiveCallUiState.Incoming -> curr.callId
                            ActiveCallUiState.Idle -> null
                        }
                        if (expectedCallId == null) {
                            webrtc.logDiagnosticEvent("Ignored ICE candidate (idle)")
                            return@collect
                        }
                        val targetCallId = event.callId.ifBlank { expectedCallId }
                        if (targetCallId != expectedCallId) {
                            webrtc.logDiagnosticEvent("Ignored stale ICE id=$targetCallId")
                            return@collect
                        }
                        webrtc.addOrQueueRemoteIceCandidate(
                            callId = expectedCallId,
                            sdpMid = event.sdpMid.ifBlank { "0" },
                            sdpMLineIndex = event.sdpMLineIndex,
                            candidate = event.candidate
                        )
                    }

                    is SignalingEvent.ProtocolError -> {
                        webrtc.logDiagnosticEvent("Signaling error: ${event.reason}")
                        _transientNotice.value = "Signaling: ${event.reason}"
                    }
                }
            }
        }
    }

    private fun applyOfferAndSendAnswer(
        callId: String,
        peerContactId: String,
        sdp: String,
        enableVideo: Boolean
    ) {
        val pc = webrtc.createPeerConnection(
            callId = callId,
            isInitiator = false,
            enableVideo = enableVideo
        )
        if (pc == null) {
            webrtc.updateSdpOfferState("ERROR")
            _transientNotice.value = "Direct P2P WebRTC unavailable on this device."
            return
        }
        webrtc.setRemoteDescription(
            callId = callId,
            type = SessionDescription.Type.OFFER,
            sdp = sdp,
            onSet = {
                webrtc.createAnswer(
                    onCreated = { answer ->
                        viewModelScope.launch {
                            signaling.sendSdpAnswer(peerContactId, callId, answer.description)
                            webrtc.updateSdpAnswerState("SENT")
                        }
                    },
                    onError = { msg -> _transientNotice.value = msg }
                )
            },
            onError = { msg -> _transientNotice.value = msg }
        )
    }

    private fun handleIncomingCallControl(event: SignalingEvent.CallControl) {
        val curr = _activeCall.value
        val activeCallId = when (curr) {
            is ActiveCallUiState.OutgoingOrActive -> curr.callId
            is ActiveCallUiState.Incoming -> curr.callId
            ActiveCallUiState.Idle -> null
        }
        if (event.callId.isNotBlank() && activeCallId != null && event.callId != activeCallId) {
            webrtc.logDiagnosticEvent("Ignored stale ${event.control.wireName} id=${event.callId}")
            return
        }
        when (event.control) {
            CallControlEvent.ACCEPT -> {
                val active = curr as? ActiveCallUiState.OutgoingOrActive ?: return
                if (!active.accepted) {
                    callTimeoutJob?.cancel()
                    webrtc.updateCallInviteState("ACCEPTED", active.callId, "Accepted · Creating SDP Offer…")
                    dcCrypto?.wipe()
                    dcCrypto = newSessionCrypto(active.callId, active.peerContactId)
                    _activeCall.value = active.copy(
                        accepted = true,
                        statusNote = "Accepted · Establishing direct STUN P2P…"
                    )
                    startCallTimer()
                    runCatching { audioManager.acquireCallAudioFocus() }
                    val pc = webrtc.createPeerConnection(
                        callId = active.callId,
                        isInitiator = true,
                        enableVideo = active.mediaType == CallMediaType.VIDEO,
                        startFrontCamera = active.isFrontCamera
                    )
                    if (pc == null) {
                        _transientNotice.value = "Direct P2P WebRTC unavailable on this device."
                        cleanupCallState(recordCall = true, direction = CallDirection.OUTGOING)
                        return
                    }
                    webrtc.createOffer(
                        onCreated = { offer ->
                            viewModelScope.launch {
                                signaling.sendSdpOffer(active.peerContactId, active.callId, offer.description)
                                webrtc.updateSdpOfferState("SENT")
                            }
                        },
                        onError = { msg -> _transientNotice.value = msg }
                    )
                }
            }

            CallControlEvent.REJECT -> {
                if (curr is ActiveCallUiState.Idle) return
                webrtc.updateCallInviteState("REJECTED", activeCallId, "Call declined by peer.")
                _transientNotice.value = "Call declined by peer."
                cleanupCallState(recordCall = true, direction = CallDirection.OUTGOING)
            }

            CallControlEvent.CANCEL -> {
                if (curr is ActiveCallUiState.Idle) return
                webrtc.updateCallInviteState("CANCELLED", activeCallId, "Caller cancelled.")
                _transientNotice.value = "Caller cancelled."
                val inc = curr as? ActiveCallUiState.Incoming
                if (inc != null) {
                    viewModelScope.launch {
                        repo.recordCall(
                            peerContactId = inc.fromContactId,
                            peerDisplayName = inc.fromDisplayName,
                            direction = CallDirection.MISSED,
                            mediaType = inc.mediaType,
                            durationSeconds = 0L,
                            directP2pVerified = false,
                            candidatePairType = "None"
                        )
                    }
                }
                cleanupCallState(recordCall = false, direction = CallDirection.MISSED)
            }

            CallControlEvent.HANGUP -> {
                if (curr is ActiveCallUiState.Idle) return
                webrtc.updateCallInviteState("ENDED", activeCallId, "Peer ended the call.")
                _transientNotice.value = "Peer ended the call."
                cleanupCallState(recordCall = true, direction = CallDirection.INCOMING)
            }
        }
    }

    fun connectSignaling() {
        viewModelScope.launch {
            val authIdentity = repo.getSignalingAuthIdentity() ?: return@launch
            val (serverUserId, spkiBase64) = authIdentity
            connectedForUserId = activeAccount.value?.contactId ?: serverUserId
            signaling.connect(
                userId = serverUserId,
                ed25519SpkiBase64 = spkiBase64,
                challengeSigner = { challengeBytes -> repo.signAuthChallenge(challengeBytes) }
            )
        }
    }

    fun forceReconnectSignaling() {
        viewModelScope.launch {
            val hasCachedIdentity = connectedForUserId != null
            if (!hasCachedIdentity) {
                connectSignaling()
            } else {
                signaling.forceReconnect()
            }
        }
    }

    fun onAppForegroundChanged(inForeground: Boolean) {
        viewModelScope.launch {
            signaling.setForeground(inForeground)
        }
    }

    fun checkServerHealth() {
        viewModelScope.launch {
            val res = signaling.checkHealth()
            _transientNotice.value = res.message
        }
    }

    fun refreshContactPresence(contactId: String) {
        viewModelScope.launch {
            signaling.lookupUser(contactId)
        }
    }

    fun refreshAllContactsPresence() {
        viewModelScope.launch {
            contacts.value.forEach { signaling.lookupUser(it.contactId) }
        }
    }

    fun clearNotice() {
        _transientNotice.value = null
    }

    fun showNotice(message: String) {
        _transientNotice.value = message
    }

    fun clearOnboardingError() {
        _onboardingState.value = _onboardingState.value.copy(error = null)
    }

    fun generateAccountPreview(displayName: String) {
        val clean = displayName.trim()
        if (clean.isEmpty()) {
            _onboardingState.value = _onboardingState.value.copy(error = "Enter a display name.")
            return
        }
        val bundle = LocalIdentityBundle.generate(displayName = clean)
        _onboardingState.value = OnboardingUiState(pendingBundle = bundle, error = null)
    }

    fun confirmCreateAccount() {
        val bundle = _onboardingState.value.pendingBundle ?: return
        viewModelScope.launch {
            _onboardingState.value = _onboardingState.value.copy(isBusy = true)
            runCatching {
                repo.saveNewAccount(bundle)
            }.onSuccess {
                _onboardingState.value = OnboardingUiState()
            }.onFailure { err ->
                _onboardingState.value = _onboardingState.value.copy(
                    isBusy = false,
                    error = err.message ?: "Failed to create encrypted local account."
                )
            }
        }
    }

    fun signInWithSecret(contactIdInput: String, authSecretHex: String) {
        val id = FormatUtils.normalizeContactId(contactIdInput)
        if (!FormatUtils.isValidContactId(id)) {
            _onboardingState.value = _onboardingState.value.copy(error = "Enter a valid 12-digit Contact ID.")
            return
        }
        if (authSecretHex.trim().length < 32) {
            _onboardingState.value = _onboardingState.value.copy(error = "Enter a valid secret key (minimum 32 hex chars).")
            return
        }
        viewModelScope.launch {
            val existing = activeAccount.value
            if (existing == null) {
                _onboardingState.value = _onboardingState.value.copy(
                    error = "No local account exists on this device yet. Use Create or Recover account."
                )
                return@launch
            }
            val ok = repo.verifyAuthSecret(id, authSecretHex)
            if (ok) {
                _onboardingState.value = OnboardingUiState()
                _transientNotice.value = "Ed25519 identity unlocked locally."
            } else {
                _onboardingState.value = _onboardingState.value.copy(error = "Secret key verification failed.")
            }
        }
    }

    fun recoverAccount(contactIdInput: String, recoverySecretHex: String, displayName: String) {
        val id = FormatUtils.normalizeContactId(contactIdInput)
        if (!FormatUtils.isValidContactId(id)) {
            _onboardingState.value = _onboardingState.value.copy(error = "Enter a valid 12-digit Contact ID.")
            return
        }
        val cleanSecret = recoverySecretHex.trim().lowercase().replace(" ", "")
        if (cleanSecret.length < 32 || cleanSecret.length % 2 != 0 || !cleanSecret.all { it in '0'..'9' || it in 'a'..'f' }) {
            _onboardingState.value = _onboardingState.value.copy(error = "Enter a valid even-length hex Recovery Secret (min 32 chars).")
            return
        }
        viewModelScope.launch {
            _onboardingState.value = _onboardingState.value.copy(isBusy = true)
            val result = repo.recoverAccount(id, cleanSecret, displayName.trim())
            result.onSuccess {
                _onboardingState.value = OnboardingUiState()
                _transientNotice.value = "Local identity restored via HKDF-SHA-256."
            }.onFailure { err ->
                _onboardingState.value = _onboardingState.value.copy(
                    isBusy = false,
                    error = err.message ?: "Account recovery failed."
                )
            }
        }
    }

    fun approvePairingTokenOnDevice(tokenInput: String) {
        val res = container.qrPairingManager.consumeWithApproval(tokenInput, userApproved = true)
        res.onSuccess {
            _transientNotice.value = "Pairing token approved and consumed (one-time use)."
        }.onFailure { err ->
            _onboardingState.value = _onboardingState.value.copy(
                error = err.message ?: "Pairing token is invalid, expired, or already used."
            )
        }
    }

    fun issueNewPairingToken() {
        val acct = activeAccount.value ?: return
        val token = container.qrPairingManager.issueToken(
            contactId = acct.contactId,
            ed25519PublicHex = acct.ed25519PublicHex,
            fingerprintHex = acct.fingerprintHex
        )
        _activePairingToken.value = token
    }

    fun rotateSessionKeys() {
        val crypto = dcCrypto
        if (crypto != null && crypto.isReady) {
            crypto.rotateKey()
            _keyEpoch.value = crypto.keyEpoch
            webrtc.logDiagnosticEvent("Rotated DataChannel AES-256-GCM key to epoch #${crypto.keyEpoch}")
            _transientNotice.value = "Session keys rotated (epoch #${crypto.keyEpoch})"
        } else {
            _keyEpoch.value += 1L
            _transientNotice.value = "Session key epoch bumped (#${_keyEpoch.value}). Takes effect on active P2P DataChannel."
        }
    }

    fun messagesForPeer(peerId: String): Flow<List<ChatMessage>> = repo.observeMessagesForPeer(peerId)

    fun saveContact(
        contactIdInput: String,
        displayName: String,
        ed25519PublicHex: String,
        privateNote: String,
        isVerified: Boolean
    ): String? {
        val id = FormatUtils.normalizeContactId(contactIdInput)
        if (!FormatUtils.isValidContactId(id)) return "Enter a valid 12-digit Contact ID."
        if (displayName.trim().isEmpty()) return "Enter a display name."
        viewModelScope.launch {
            val cleanEd = ed25519PublicHex.trim().lowercase().replace(" ", "")
            val fpSource = runCatching {
                if (cleanEd.length == 64) cleanEd.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                else id.toByteArray(Charsets.UTF_8)
            }.getOrDefault(id.toByteArray(Charsets.UTF_8))
            val fp = CryptoEngine.identityFingerprintHex(id, fpSource)
            repo.upsertContact(
                PeerContact(
                    contactId = id,
                    displayName = displayName.trim(),
                    ed25519PublicHex = cleanEd,
                    x25519PublicHex = "",
                    fingerprintHex = fp,
                    privateNote = privateNote.trim(),
                    isVerified = isVerified
                )
            )
            signaling.lookupUser(id)
        }
        return null
    }

    fun toggleContactVerified(contact: PeerContact) {
        viewModelScope.launch {
            repo.upsertContact(contact.copy(isVerified = !contact.isVerified))
        }
    }

    fun deleteContact(contactId: String) {
        viewModelScope.launch { repo.deleteContact(contactId) }
    }

    fun sendTextMessage(peerContactId: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            val msgId = UUID.randomUUID().toString()
            val msg = ChatMessage(
                id = msgId,
                peerContactId = peerContactId,
                isOutgoing = true,
                type = MessageType.TEXT,
                body = clean,
                status = DeliveryStatus.LOCAL_QUEUED,
                timestamp = System.currentTimeMillis(),
                encryptedByAesGcm = true
            )
            repo.saveMessage(msg)

            // Encrypt payload with X25519+HKDF-derived SessionCipher strictly for direct WebRTC DataChannel
            val crypto = dcCrypto
            val encryptedWire = if (crypto != null && crypto.isReady) {
                crypto.encryptText(clean, aad = null)
            } else null

            val sentDirect = if (encryptedWire != null) {
                webrtc.sendBinaryFrame(encryptedWire)
            } else false

            if (sentDirect) {
                repo.updateMessageStatus(msgId, DeliveryStatus.SENT)
                webrtc.logDiagnosticEvent("Sent E2EE chat frame (${encryptedWire?.size ?: 0} B) over DataChannel")
            } else {
                val reason = when {
                    diagnostics.value.dataChannelState != "OPEN" -> "DataChannel not open; queued locally (Pure P2P)."
                    else -> "Completing X25519 E2EE handshake; queued locally."
                }
                _transientNotice.value = reason
            }
        }
    }

    fun sendAttachment(context: Context, peerContactId: String, uri: Uri, type: MessageType) {
        viewModelScope.launch(Dispatchers.IO) {
            val meta = resolveUriMetadata(context, uri)
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull() ?: ByteArray(0)
            val sha = CryptoEngine.sha256(bytes).toHex()
            val msgId = UUID.randomUUID().toString()
            val transferId = UUID.randomUUID().toString()

            val msg = ChatMessage(
                id = msgId,
                peerContactId = peerContactId,
                isOutgoing = true,
                type = type,
                body = meta.first,
                attachmentName = meta.first,
                attachmentUri = uri.toString(),
                attachmentSha256 = sha,
                attachmentBytes = bytes.size.toLong().coerceAtLeast(meta.second),
                status = DeliveryStatus.LOCAL_QUEUED,
                timestamp = System.currentTimeMillis(),
                encryptedByAesGcm = true
            )
            repo.saveMessage(msg)

            val transfer = FileTransferItem(
                id = transferId,
                peerContactId = peerContactId,
                fileName = meta.first,
                totalBytes = bytes.size.toLong().coerceAtLeast(meta.second),
                transferredBytes = 0L,
                speedBytesPerSec = 0L,
                direction = TransferDirection.OUTGOING,
                status = if (bytes.isNotEmpty()) TransferStatus.PAUSED else TransferStatus.FAILED,
                sha256Expected = sha,
                sha256Verified = false,
                updatedAt = System.currentTimeMillis()
            )
            repo.upsertTransfer(transfer)
            withContext(Dispatchers.Main) {
                _transientNotice.value = "Queued locally with SHA-256 hash. Sends strictly over P2P DataChannel."
            }
        }
    }

    fun saveVoiceNote(peerContactId: String, filePath: String, durationSeconds: Long) {
        viewModelScope.launch {
            val msg = ChatMessage(
                id = UUID.randomUUID().toString(),
                peerContactId = peerContactId,
                isOutgoing = true,
                type = MessageType.VOICE,
                body = "Voice note (${FormatUtils.formatDuration(durationSeconds)})",
                attachmentName = filePath.substringAfterLast('/'),
                attachmentUri = filePath,
                voiceDurationSec = durationSeconds,
                status = DeliveryStatus.LOCAL_QUEUED,
                timestamp = System.currentTimeMillis(),
                encryptedByAesGcm = true
            )
            repo.saveMessage(msg)
        }
    }

    fun deleteMessage(id: String) {
        viewModelScope.launch { repo.deleteMessage(id) }
    }

    fun deleteCallRecord(id: String) {
        viewModelScope.launch { repo.deleteCallRecord(id) }
    }

    fun toggleTransferPause(item: FileTransferItem) {
        viewModelScope.launch {
            if (item.status == TransferStatus.ACTIVE) {
                container.fileTransferEngine.pause(item.id)
                repo.upsertTransfer(item.copy(status = TransferStatus.PAUSED, updatedAt = System.currentTimeMillis()))
            } else if (item.status == TransferStatus.PAUSED) {
                container.fileTransferEngine.resume(item.id)
                repo.upsertTransfer(
                    item.copy(
                        status = if (diagnostics.value.dataChannelState == "OPEN") TransferStatus.ACTIVE else TransferStatus.PAUSED,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                if (diagnostics.value.dataChannelState != "OPEN") {
                    _transientNotice.value = "Direct P2P DataChannel is closed. Establish peer call first."
                }
            }
        }
    }

    fun cancelTransfer(item: FileTransferItem) {
        container.fileTransferEngine.cancel(item.id)
        viewModelScope.launch {
            repo.upsertTransfer(item.copy(status = TransferStatus.CANCELLED, updatedAt = System.currentTimeMillis()))
        }
    }

    fun startCall(contact: PeerContact, mediaType: CallMediaType) {
        val callId = "call-${UUID.randomUUID().toString().take(12)}"
        val mode = if (mediaType == CallMediaType.AUDIO) "audio" else "video"
        val isAuthed = authState.value == SignalingAuthState.AUTHENTICATED
        pendingIncomingOffer = null
        pendingTestPingId = null
        dcCrypto?.wipe()
        dcCrypto = newSessionCrypto(callId, contact.contactId)
        webrtc.updateCallInviteState("INVITING", callId, "Checking peer presence & sending call_invite…")
        _activeCall.value = ActiveCallUiState.OutgoingOrActive(
            callId = callId,
            peerContactId = contact.contactId,
            peerDisplayName = contact.displayName,
            mediaType = mediaType,
            isInitiator = true,
            accepted = false,
            isVideoEnabled = mediaType == CallMediaType.VIDEO,
            isScreenSharing = mediaType == CallMediaType.SCREEN_SHARE,
            statusNote = if (isAuthed) "Sending call_invite via Render…"
            else "Authenticating with Render signaling server…"
        )
        viewModelScope.launch {
            val connState = signaling.connectionState.value
            if (connState == SignalingConnectionState.DISCONNECTED || connState == SignalingConnectionState.ERROR) {
                connectSignaling()
            }
            var waitedMs = 0L
            while (authState.value != SignalingAuthState.AUTHENTICATED && waitedMs < 12_000L) {
                val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@launch
                if (curr.callId != callId) return@launch
                delay(250L)
                waitedMs += 250L
            }
            val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@launch
            if (curr.callId != callId) return@launch
            if (authState.value == SignalingAuthState.AUTHENTICATED) {
                signaling.lookupUser(contact.contactId)
                _activeCall.value = curr.copy(statusNote = "Sending call_invite via Render…")
                signaling.sendCallInvite(contact.contactId, callId, mode)
                webrtc.updateCallInviteState("INVITE_SENT", callId, "Waiting for peer ring / accept…")
            } else {
                webrtc.updateCallInviteState("FAILED", callId, "Signaling not authenticated.")
                _transientNotice.value = "Signaling server not authenticated yet. Check Status tab."
                cleanupCallState(recordCall = false, direction = CallDirection.OUTGOING)
            }
        }
        startOutgoingTimeout(contact.contactId, callId)
    }

    fun acceptIncomingCall() {
        val inc = _activeCall.value as? ActiveCallUiState.Incoming ?: return
        val enableVideo = inc.mediaType == CallMediaType.VIDEO
        dcCrypto?.wipe()
        dcCrypto = newSessionCrypto(inc.callId, inc.fromContactId)
        pendingTestPingId = null
        webrtc.updateCallInviteState("ACCEPTED", inc.callId, "Accepted · Preparing WebRTC peer…")
        _activeCall.value = ActiveCallUiState.OutgoingOrActive(
            callId = inc.callId,
            peerContactId = inc.fromContactId,
            peerDisplayName = inc.fromDisplayName,
            mediaType = inc.mediaType,
            isInitiator = false,
            accepted = true,
            isVideoEnabled = enableVideo,
            statusNote = "Accepted · Waiting for peer SDP offer…"
        )
        startCallTimer()
        runCatching { audioManager.acquireCallAudioFocus() }

        // Pre-create PeerConnection so queued/early remote ICE candidates and SDP offer attach immediately.
        val pc = webrtc.createPeerConnection(
            callId = inc.callId,
            isInitiator = false,
            enableVideo = enableVideo
        )
        if (pc == null) {
            webrtc.updateCallInviteState("FAILED", inc.callId, "WebRTC unavailable on device.")
            _transientNotice.value = "Direct P2P WebRTC unavailable on this device."
            cleanupCallState(recordCall = false, direction = CallDirection.INCOMING)
            return
        }

        viewModelScope.launch {
            signaling.sendCallControl(CallControlEvent.ACCEPT, inc.fromContactId, inc.callId)
        }

        // If the caller's SDP offer already arrived before Accept was tapped, process it right away.
        val buffered = pendingIncomingOffer
        if (buffered != null && buffered.first == inc.callId) {
            pendingIncomingOffer = null
            webrtc.logDiagnosticEvent("Consuming buffered sdp_offer for callId=${inc.callId}")
            applyOfferAndSendAnswer(
                callId = buffered.first,
                peerContactId = buffered.second,
                sdp = buffered.third,
                enableVideo = enableVideo
            )
        }
    }

    fun rejectIncomingCall() {
        val inc = _activeCall.value as? ActiveCallUiState.Incoming ?: return
        webrtc.updateCallInviteState("REJECTED", inc.callId, "Call rejected locally.")
        viewModelScope.launch {
            signaling.sendCallControl(CallControlEvent.REJECT, inc.fromContactId, inc.callId)
        }
        cleanupCallState(recordCall = false, direction = CallDirection.MISSED)
    }

    private fun startOutgoingTimeout(peerId: String, callId: String) {
        callTimeoutJob?.cancel()
        callTimeoutJob = viewModelScope.launch {
            delay(35_000L)
            val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@launch
            if (curr.callId == callId && !curr.accepted) {
                webrtc.updateCallInviteState("TIMEOUT", callId, "Call timed out (no answer).")
                signaling.sendCallControl(CallControlEvent.CANCEL, peerId, callId)
                _transientNotice.value = "Call timed out (no answer)."
                cleanupCallState(recordCall = true, direction = CallDirection.OUTGOING)
            }
        }
    }

    private fun startCallTimer() {
        callTimerJob?.cancel()
        callTimerJob = viewModelScope.launch {
            while (true) {
                delay(1000L)
                val curr = _activeCall.value
                if (curr is ActiveCallUiState.OutgoingOrActive) {
                    _activeCall.value = curr.copy(elapsedSeconds = curr.elapsedSeconds + 1L)
                } else break
            }
        }
    }

    fun toggleCallMute() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        val next = !curr.isMuted
        runCatching { audioManager.setMuted(next) }
        webrtc.setLocalAudioMuted(next)
        _activeCall.value = curr.copy(isMuted = next)
    }

    fun toggleCallSpeaker() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        val next = !curr.isSpeakerOn
        runCatching { audioManager.setSpeakerphone(next) }
        _activeCall.value = curr.copy(isSpeakerOn = next, isBluetoothOn = if (next) false else curr.isBluetoothOn)
    }

    fun toggleCallBluetooth() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        val next = !curr.isBluetoothOn
        runCatching { audioManager.setBluetoothRouting(next) }
        _activeCall.value = curr.copy(isBluetoothOn = next, isSpeakerOn = if (next) false else curr.isSpeakerOn)
    }

    fun toggleCallVideo() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        val next = !curr.isVideoEnabled
        webrtc.setLocalVideoEnabled(next)
        _activeCall.value = curr.copy(isVideoEnabled = next)
    }

    fun flipCallCamera() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        webrtc.switchCamera { isFrontNow ->
            val latest = _activeCall.value as? ActiveCallUiState.OutgoingOrActive
            if (latest != null && latest.callId == curr.callId) {
                _activeCall.value = latest.copy(isFrontCamera = isFrontNow)
            }
        }
    }

    fun toggleScreenShare() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        _activeCall.value = curr.copy(isScreenSharing = !curr.isScreenSharing)
    }

    fun endActiveCall() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        val control = if (curr.isInitiator && !curr.accepted) CallControlEvent.CANCEL else CallControlEvent.HANGUP
        webrtc.updateCallInviteState("ENDED", curr.callId, "Call ended locally.")
        viewModelScope.launch {
            signaling.sendCallControl(control, curr.peerContactId, curr.callId)
        }
        cleanupCallState(recordCall = true, direction = if (curr.isInitiator) CallDirection.OUTGOING else CallDirection.INCOMING)
    }

    private fun cleanupCallState(recordCall: Boolean, direction: CallDirection) {
        callTimerJob?.cancel()
        callTimerJob = null
        callTimeoutJob?.cancel()
        callTimeoutJob = null
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive
        _activeCall.value = ActiveCallUiState.Idle
        pendingIncomingOffer = null
        pendingTestPingId = null
        helloSentForCallId = null
        dcCrypto?.wipe()
        dcCrypto = null
        runCatching { audioManager.release() }
        webrtc.closePeerConnection()
        if (recordCall && curr != null) {
            viewModelScope.launch {
                repo.recordCall(
                    peerContactId = curr.peerContactId,
                    peerDisplayName = curr.peerDisplayName,
                    direction = direction,
                    mediaType = if (curr.isScreenSharing) CallMediaType.SCREEN_SHARE else curr.mediaType,
                    durationSeconds = curr.elapsedSeconds,
                    directP2pVerified = diagnostics.value.directP2pVerified,
                    candidatePairType = diagnostics.value.selectedCandidatePairType
                )
            }
        }
    }

    fun triggerIceRestart() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive
        if (curr == null) {
            _transientNotice.value = "No active call to restart ICE."
            return
        }
        webrtc.requestIceRestart { offer ->
            viewModelScope.launch {
                signaling.sendSdpOffer(curr.peerContactId, curr.callId, offer.description)
                webrtc.updateSdpOfferState("RESTART_SENT")
            }
        }
    }

    /**
     * Sends an end-to-end encrypted PING directly over the WebRTC DataChannel (never via Render).
     * Peer auto-replies with encrypted PONG; Status UI updates with verified round-trip status.
     */
    fun sendDataChannelTestPing() {
        if (diagnostics.value.dataChannelState != "OPEN") {
            webrtc.updateDataChannelTestStatus("FAILED (DataChannel closed)")
            _transientNotice.value = "DataChannel is not open. Accept a direct P2P call first."
            return
        }
        val crypto = dcCrypto
        if (crypto == null || !crypto.isReady) {
            webrtc.updateDataChannelTestStatus("WAITING (X25519 handshake pending)")
            _transientNotice.value = "E2EE key agreement still in progress on DataChannel."
            return
        }
        val pingId = UUID.randomUUID().toString().take(8)
        val encrypted = crypto.encryptText("${DataChannelSessionCrypto.PING_PREFIX}$pingId")
        val sent = encrypted != null && webrtc.sendBinaryFrame(encrypted)
        if (sent) {
            pendingTestPingId = pingId
            webrtc.updateDataChannelTestStatus("PING sent (#$pingId)… awaiting PONG")
            webrtc.logDiagnosticEvent("Sent E2EE DataChannel PING #$pingId")
            _transientNotice.value = "Sent P2P DataChannel test PING #$pingId"
        } else {
            webrtc.updateDataChannelTestStatus("FAILED (send returned false)")
            _transientNotice.value = "Failed to send DataChannel test frame."
        }
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch { prefs.setLanguage(language) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { prefs.setThemeMode(mode) }
    }

    fun lockAndClearLocalData() {
        viewModelScope.launch {
            connectedForUserId = null
            hasShownInitialAuthNotice = false
            signaling.disconnect()
            pendingIncomingOffer = null
            pendingTestPingId = null
            dcCrypto?.wipe()
            dcCrypto = null
            webrtc.closePeerConnection()
            repo.wipeLocalAccount()
        }
    }

    private fun resolveUriMetadata(context: Context, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment ?: "attachment"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }

    override fun onCleared() {
        callTimerJob?.cancel()
        callTimeoutJob?.cancel()
        dcCrypto?.wipe()
        dcCrypto = null
        webrtc.release()
        super.onCleared()
    }

    class Factory(private val container: PrivateLinkContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            PrivateLinkViewModel(container) as T
    }
}
