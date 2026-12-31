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
import com.example.data.RemoteSyncContactRecord
import com.example.domain.AccountProfile
import com.example.domain.CallDirection
import com.example.domain.CallMediaType
import com.example.domain.CallRecord
import com.example.domain.ChatMessage
import com.example.domain.CommunicationRequestItem
import com.example.domain.CommunicationRequestStatus
import com.example.domain.CommunicationRequestType
import com.example.domain.ContactRelationshipStatus
import com.example.domain.ContactRequestItem
import com.example.domain.ConversationSummary
import com.example.domain.DeliveryStatus
import com.example.domain.FileTransferItem
import com.example.domain.MessageType
import com.example.domain.PeerContact
import com.example.domain.SyncRecoveryStatus
import com.example.domain.TransferDirection
import com.example.domain.TransferStatus
import com.example.sync.SyncRecoveryWorker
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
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

    val contactRequests: StateFlow<List<ContactRequestItem>> = repo.contactRequests.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList()
    )

    val communicationRequests: StateFlow<List<CommunicationRequestItem>> = repo.communicationRequests.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList()
    )

    val syncStatus: StateFlow<SyncRecoveryStatus> = repo.syncStatus.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), SyncRecoveryStatus()
    )

    private val _incomingCommRequest = MutableStateFlow<CommunicationRequestItem?>(null)
    val incomingCommRequest: StateFlow<CommunicationRequestItem?> = _incomingCommRequest.asStateFlow()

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
                val callAad = curr.callId.toByteArray(Charsets.UTF_8)
                session.decryptText(rawBytes, aad = callAad).onSuccess { text ->
                    when {
                        text.startsWith(DataChannelSessionCrypto.PING_PREFIX) -> {
                            val pingId = text.removePrefix(DataChannelSessionCrypto.PING_PREFIX)
                            val pongWire = session.encryptText(
                                DataChannelSessionCrypto.PONG_PREFIX + pingId,
                                aad = callAad
                            )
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

                    is SignalingEvent.RegisterOk -> {
                        _onlinePresence.value = _onlinePresence.value + (event.contactId to true)
                        webrtc.logDiagnosticEvent("Registered Contact ID ${event.contactId.takeLast(4)} (v${event.version})")
                    }

                    is SignalingEvent.AuthOk -> {
                        _onlinePresence.value = _onlinePresence.value + (event.userId to event.online)
                        if (!hasShownInitialAuthNotice) {
                            hasShownInitialAuthNotice = true
                            _transientNotice.value = "Authenticated with signaling server (Ed25519)"
                        }
                        refreshAllContactsPresence()
                        // Step 5-10 of self-recovery workflow: sync snapshot & flush queued outbox events
                        triggerSyncAndRecovery(sendDirectly = true)
                        flushPendingOutbox()
                    }

                    is SignalingEvent.LookupResult -> {
                        _onlinePresence.value = _onlinePresence.value + (event.userId to event.online)
                        if (event.publicKeyBase64.isNotBlank()) {
                            val edHex = PairPipelineKey.extractRawEd25519HexFromSpkiBase64(event.publicKeyBase64, event.userId)
                            if (edHex != null && contacts.value.any { it.contactId == event.userId }) {
                                viewModelScope.launch {
                                    val trust = repo.upsertContactWithTrustCheck(
                                        contactId = event.userId,
                                        displayName = event.displayName.ifBlank { event.userId },
                                        incomingEd25519Hex = edHex,
                                        incomingFingerprintHex = event.fingerprintHex
                                    )
                                    if (trust.keyMismatchDetected) {
                                        _transientNotice.value = "Security warning: ${event.userId.takeLast(4)} presented a different public key!"
                                    }
                                }
                            }
                        }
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

                    is SignalingEvent.ContactRequestReceived -> {
                        val edHex = PairPipelineKey.extractRawEd25519HexFromSpkiBase64(event.publicKeyBase64, event.fromContactId).orEmpty()
                        val item = ContactRequestItem(
                            requestId = "creq-${event.fromContactId}",
                            peerContactId = event.fromContactId,
                            peerDisplayName = event.displayName.ifBlank { FormatUtils.formatContactId(event.fromContactId) },
                            peerEd25519SpkiBase64 = event.publicKeyBase64,
                            peerEd25519Hex = edHex,
                            peerFingerprintHex = event.fingerprintHex,
                            isIncoming = true,
                            status = ContactRelationshipStatus.PENDING_IN,
                            version = event.version,
                            updatedAt = System.currentTimeMillis()
                        )
                        viewModelScope.launch {
                            repo.upsertContactRequest(item)
                        }
                        _transientNotice.value = "New contact request from ${item.peerDisplayName}"
                    }

                    is SignalingEvent.ContactResponseReceived -> {
                        val relStatus = runCatching {
                            ContactRelationshipStatus.valueOf(event.status.uppercase())
                        }.getOrDefault(ContactRelationshipStatus.ACCEPTED)
                        val edHex = PairPipelineKey.extractRawEd25519HexFromSpkiBase64(event.publicKeyBase64, event.peerContactId).orEmpty()
                        viewModelScope.launch {
                            if (relStatus == ContactRelationshipStatus.ACCEPTED || event.publicKeyBase64.isNotBlank()) {
                                val trust = repo.upsertContactWithTrustCheck(
                                    contactId = event.peerContactId,
                                    displayName = FormatUtils.formatContactId(event.peerContactId),
                                    incomingEd25519Hex = edHex,
                                    incomingFingerprintHex = event.fingerprintHex,
                                    status = relStatus,
                                    version = event.version
                                )
                                if (trust.keyMismatchDetected || event.keyMismatch) {
                                    _transientNotice.value = "Security warning: Public key mismatch for ${event.peerContactId.takeLast(4)}. Original trusted key preserved."
                                } else if (relStatus == ContactRelationshipStatus.ACCEPTED) {
                                    _transientNotice.value = "Contact request accepted by ${event.peerContactId.takeLast(4)}"
                                }
                            } else if (relStatus == ContactRelationshipStatus.REJECTED) {
                                _transientNotice.value = "Contact request rejected by ${event.peerContactId.takeLast(4)}"
                            }
                            if (relStatus == ContactRelationshipStatus.ACCEPTED || relStatus == ContactRelationshipStatus.REJECTED) {
                                repo.removeContactRequest(event.peerContactId)
                            }
                        }
                    }

                    is SignalingEvent.SyncSnapshotReceived -> {
                        viewModelScope.launch {
                            val deviceId = prefs.getOrCreateDeviceId()
                            val remoteContacts = parseSyncContactsJson(event.contactsJson)
                            val conflicts = repo.applySyncSnapshot(
                                deviceId = deviceId,
                                syncVersion = event.syncVersion,
                                restoredOnServerCount = event.restoredCount,
                                serverConflictsCount = event.conflictsCount,
                                remoteContacts = remoteContacts
                            )
                            prefs.updateSyncCheckpoint(event.syncVersion, System.currentTimeMillis())
                            parseAndStoreSyncCommRequests(event.communicationRequestsJson)
                            if (conflicts > 0) {
                                _transientNotice.value = "Sync complete with $conflicts key conflict warning(s). Trusted keys kept."
                            } else if (event.restoredCount > 0) {
                                _transientNotice.value = "Recovery complete: restored ${event.restoredCount} record(s) to server."
                            }
                        }
                    }

                    is SignalingEvent.CommunicationRequestReceived -> {
                        val now = System.currentTimeMillis()
                        if (event.expiresAt <= now) {
                            webrtc.logDiagnosticEvent("Dropped expired communication_request id=${event.requestId}")
                            return@collect
                        }
                        val reqType = CommunicationRequestType.fromWireName(event.requestType)
                        val knownName = contacts.value.firstOrNull { it.contactId == event.fromContactId }?.displayName
                            ?: event.fromDisplayName.ifBlank { FormatUtils.formatContactId(event.fromContactId) }
                        val item = CommunicationRequestItem(
                            requestId = event.requestId,
                            peerContactId = event.fromContactId,
                            peerDisplayName = knownName,
                            type = reqType,
                            isIncoming = true,
                            status = CommunicationRequestStatus.PENDING,
                            expiresAt = event.expiresAt,
                            version = event.version,
                            updatedAt = now
                        )
                        viewModelScope.launch {
                            repo.upsertCommunicationRequest(item)
                        }
                        // Strict permission gate: DO NOT activate mic, camera, chat, or WebRTC yet!
                        _incomingCommRequest.value = item
                        _transientNotice.value = "Incoming ${reqType.wireName} permission request from $knownName"
                    }

                    is SignalingEvent.CommunicationResponseReceived -> {
                        val status = runCatching {
                            CommunicationRequestStatus.valueOf(event.status.uppercase())
                        }.getOrDefault(CommunicationRequestStatus.REJECTED)
                        viewModelScope.launch {
                            val localReq = repo.getCommunicationRequest(event.requestId)
                            repo.updateCommunicationRequestStatus(event.requestId, status)
                            if (_incomingCommRequest.value?.requestId == event.requestId &&
                                status != CommunicationRequestStatus.PENDING
                            ) {
                                _incomingCommRequest.value = null
                            }
                            when (status) {
                                CommunicationRequestStatus.ACCEPTED -> {
                                    // Guard against unsolicited/spoofed responses opening mic/camera:
                                    // only start a call for a matching local outgoing PENDING request.
                                    if (localReq != null &&
                                        !localReq.isIncoming &&
                                        localReq.status == CommunicationRequestStatus.PENDING &&
                                        (event.peerContactId.isBlank() || event.peerContactId == localReq.peerContactId)
                                    ) {
                                        _transientNotice.value = "Peer accepted ${localReq.type.wireName} request."
                                        val contact = contacts.value.firstOrNull { it.contactId == localReq.peerContactId }
                                        if (contact != null && (localReq.type == CommunicationRequestType.AUDIO || localReq.type == CommunicationRequestType.VIDEO)) {
                                            val media = if (localReq.type == CommunicationRequestType.VIDEO) CallMediaType.VIDEO else CallMediaType.AUDIO
                                            startCall(contact, media)
                                        }
                                    } else {
                                        webrtc.logDiagnosticEvent("Ignored unsolicited communication_response id=${event.requestId}")
                                    }
                                }
                                CommunicationRequestStatus.REJECTED ->
                                    _transientNotice.value = "Peer rejected your ${event.requestType} request."
                                CommunicationRequestStatus.EXPIRED ->
                                    _transientNotice.value = "Communication request expired."
                                else -> Unit
                            }
                        }
                    }

                    is SignalingEvent.EventAck -> {
                        viewModelScope.launch {
                            repo.removeOutboxEvent(event.eventId)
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
                                // Pin/verify caller Ed25519 public key — NEVER silently overwrite an existing trusted key!
                                val syncedEdHex = PairPipelineKey.extractRawEd25519HexFromSpkiBase64(
                                    event.callerPublicKeyBase64,
                                    event.fromUserId
                                )
                                if (existingContact != null && syncedEdHex != null) {
                                    viewModelScope.launch {
                                        val trust = repo.upsertContactWithTrustCheck(
                                            contactId = existingContact.contactId,
                                            displayName = existingContact.displayName,
                                            incomingEd25519Hex = syncedEdHex
                                        )
                                        if (trust.keyMismatchDetected) {
                                            _transientNotice.value = "Security warning: Caller ${existingContact.displayName} presented a different key!"
                                            webrtc.logDiagnosticEvent("KEY MISMATCH preserved trusted key for ${existingContact.contactId.takeLast(4)}")
                                        } else {
                                            webrtc.logDiagnosticEvent("Verified Ed25519 key for peer ${existingContact.contactId.takeLast(4)}")
                                        }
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
                        webrtc.logDiagnosticEvent("Signaling error (${event.code}): ${event.reason}")
                        if (event.code != "unknown_event") {
                            _transientNotice.value = "Signaling: ${event.reason}"
                        }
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
            if (inForeground && signaling.authState.value != SignalingAuthState.AUTHENTICATED) {
                SyncRecoveryWorker.enqueueImmediate(container.appContext)
            }
        }
    }

    fun triggerSyncAndRecovery(sendDirectly: Boolean = false) {
        viewModelScope.launch {
            val deviceId = prefs.getOrCreateDeviceId()
            val prefsNow = preferences.first()
            if (!sendDirectly && signaling.authState.value != SignalingAuthState.AUTHENTICATED) {
                repo.updateSyncState(deviceId = deviceId, lastRecoveryState = "SCHEDULED_WORKMANAGER")
                SyncRecoveryWorker.enqueueImmediate(container.appContext)
                _transientNotice.value = "Sync queued. Reconnecting to signaling server…"
                connectSignaling()
                return@launch
            }
            repo.updateSyncState(deviceId = deviceId, lastRecoveryState = "SYNCING")
            val localContacts = repo.getContactsSnapshot()
            val arr = JSONArray()
            localContacts.forEach { c ->
                val spkiB64 = runCatching {
                    if (c.ed25519PublicHex.length == 64) {
                        val raw = c.ed25519PublicHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                        CryptoEngine.ed25519PublicKeyToSpkiBase64(raw)
                    } else ""
                }.getOrDefault("")
                arr.put(
                    JSONObject()
                        .put("contactId", c.contactId)
                        .put("displayName", c.displayName)
                        .put("ed25519SpkiBase64", spkiB64)
                        .put("fingerprintHex", c.fingerprintHex)
                        .put("status", c.relationshipStatus.name)
                )
            }
            val eventId = "sync-${UUID.randomUUID()}"
            val sent = signaling.sendSyncRequest(prefsNow.lastSyncVersion, arr, eventId)
            if (!sent) {
                repo.updateSyncState(deviceId = deviceId, lastRecoveryState = "OFFLINE_PRESERVED_LOCAL")
                SyncRecoveryWorker.enqueueImmediate(container.appContext)
            }
        }
    }

    private fun flushPendingOutbox() {
        viewModelScope.launch {
            val due = repo.getDueOutboxEvents()
            due.forEach { item ->
                val sent = signaling.sendRawJson(item.payloadJson)
                if (!sent) {
                    repo.markOutboxRetry(item)
                }
            }
        }
    }

    fun sendContactRequest(targetContactId: String, displayName: String) {
        viewModelScope.launch {
            val cleanId = targetContactId.filter { it.isDigit() }
            if (cleanId.length != 12) {
                _transientNotice.value = "Contact ID must be exactly 12 digits."
                return@launch
            }
            val eventId = "creq-${UUID.randomUUID()}"
            val req = ContactRequestItem(
                requestId = eventId,
                peerContactId = cleanId,
                peerDisplayName = displayName.ifBlank { FormatUtils.formatContactId(cleanId) },
                peerEd25519SpkiBase64 = "",
                peerEd25519Hex = "",
                peerFingerprintHex = "",
                isIncoming = false,
                status = ContactRelationshipStatus.PENDING_OUT
            )
            repo.upsertContactRequest(req)
            val sent = signaling.sendContactRequest(cleanId, displayName, eventId)
            if (!sent) {
                val payload = JSONObject()
                    .put("type", "contact_request")
                    .put("eventId", eventId)
                    .put("toContactId", cleanId)
                    .put("displayName", displayName)
                    .toString()
                repo.enqueueOutboxEvent(eventId, "contact_request", payload)
                SyncRecoveryWorker.enqueueImmediate(container.appContext)
                _transientNotice.value = "Contact request queued for delivery when online."
            } else {
                _transientNotice.value = "Contact request sent to ${FormatUtils.formatContactId(cleanId)}"
            }
        }
    }

    fun respondContactRequest(peerContactId: String, accept: Boolean) {
        viewModelScope.launch {
            val req = contactRequests.value.firstOrNull { it.peerContactId == peerContactId }
            val eventId = "cresp-${UUID.randomUUID()}"
            if (accept && req != null) {
                val trust = repo.upsertContactWithTrustCheck(
                    contactId = req.peerContactId,
                    displayName = req.peerDisplayName,
                    incomingEd25519Hex = req.peerEd25519Hex,
                    incomingFingerprintHex = req.peerFingerprintHex,
                    status = ContactRelationshipStatus.ACCEPTED,
                    version = req.version
                )
                if (trust.keyMismatchDetected) {
                    _transientNotice.value = "Key mismatch detected! Original trusted key preserved."
                }
            }
            val sent = signaling.sendContactResponse(peerContactId, accept, eventId)
            if (!sent) {
                val payload = JSONObject()
                    .put("type", "contact_response")
                    .put("eventId", eventId)
                    .put("peerContactId", peerContactId)
                    .put("accept", accept)
                    .toString()
                repo.enqueueOutboxEvent(eventId, "contact_response", payload)
                SyncRecoveryWorker.enqueueImmediate(container.appContext)
            }
            repo.removeContactRequest(peerContactId)
            _transientNotice.value = if (accept) "Contact request accepted." else "Contact request rejected."
        }
    }

    fun sendCommunicationRequest(contact: PeerContact, type: CommunicationRequestType) {
        viewModelScope.launch {
            val requestId = "comm-${UUID.randomUUID()}"
            val eventId = "ev-$requestId"
            val expiresAt = System.currentTimeMillis() + 60_000L
            val item = CommunicationRequestItem(
                requestId = requestId,
                peerContactId = contact.contactId,
                peerDisplayName = contact.displayName,
                type = type,
                isIncoming = false,
                status = CommunicationRequestStatus.PENDING,
                expiresAt = expiresAt
            )
            repo.upsertCommunicationRequest(item)
            val sent = signaling.sendCommunicationRequest(requestId, contact.contactId, type.wireName, eventId)
            if (!sent) {
                val payload = JSONObject()
                    .put("type", "communication_request")
                    .put("eventId", eventId)
                    .put("requestId", requestId)
                    .put("toContactId", contact.contactId)
                    .put("requestType", type.wireName)
                    .toString()
                repo.enqueueOutboxEvent(eventId, "communication_request", payload)
                SyncRecoveryWorker.enqueueImmediate(container.appContext)
                _transientNotice.value = "Permission request queued (waiting for server)."
            } else {
                _transientNotice.value = "Sent ${type.wireName} permission request to ${contact.displayName}"
            }
        }
    }

    fun respondCommunicationRequest(requestId: String, accept: Boolean) {
        viewModelScope.launch {
            val item = _incomingCommRequest.value?.takeIf { it.requestId == requestId }
                ?: repo.getCommunicationRequest(requestId)
                ?: return@launch
            if (!item.isIncoming) {
                webrtc.logDiagnosticEvent("Ignored respond attempt for outgoing request id=$requestId")
                return@launch
            }
            if (accept && item.expiresAt <= System.currentTimeMillis()) {
                repo.updateCommunicationRequestStatus(requestId, CommunicationRequestStatus.EXPIRED)
                _incomingCommRequest.value = null
                _transientNotice.value = "Request expired and cannot be accepted."
                return@launch
            }
            val newStatus = if (accept) CommunicationRequestStatus.ACCEPTED else CommunicationRequestStatus.REJECTED
            repo.updateCommunicationRequestStatus(requestId, newStatus)
            if (_incomingCommRequest.value?.requestId == requestId) {
                _incomingCommRequest.value = null
            }
            val eventId = "cresp-${UUID.randomUUID()}"
            val sent = signaling.sendCommunicationResponse(requestId, accept, eventId)
            if (!sent) {
                val payload = JSONObject()
                    .put("type", "communication_response")
                    .put("eventId", eventId)
                    .put("requestId", requestId)
                    .put("accept", accept)
                    .toString()
                repo.enqueueOutboxEvent(eventId, "communication_response", payload)
                SyncRecoveryWorker.enqueueImmediate(container.appContext)
            }
            _transientNotice.value = if (accept) {
                "Accepted ${item.type.wireName} permission from ${item.peerDisplayName}"
            } else {
                "Rejected ${item.type.wireName} permission from ${item.peerDisplayName}"
            }
        }
    }

    fun dismissKeyMismatchWarning(contact: PeerContact) {
        viewModelScope.launch {
            repo.upsertContact(contact.copy(keyMismatchWarning = false, isVerified = true))
            _transientNotice.value = "Verified and cleared warning for ${contact.displayName}."
        }
    }

    private fun parseSyncContactsJson(json: String): List<RemoteSyncContactRecord> {
        val out = mutableListOf<RemoteSyncContactRecord>()
        runCatching {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("contactId").ifBlank { continue }
                val spki = obj.optString("ed25519SpkiBase64")
                val edHex = if (spki.isNotBlank()) {
                    PairPipelineKey.extractRawEd25519HexFromSpkiBase64(spki, id).orEmpty()
                } else {
                    obj.optString("ed25519Hex")
                }
                val status = runCatching {
                    ContactRelationshipStatus.valueOf(obj.optString("status", "ACCEPTED").uppercase())
                }.getOrDefault(ContactRelationshipStatus.ACCEPTED)
                out.add(
                    RemoteSyncContactRecord(
                        contactId = id,
                        displayName = obj.optString("displayName", id),
                        ed25519Hex = edHex,
                        x25519PublicHex = obj.optString("x25519PublicHex"),
                        fingerprintHex = obj.optString("fingerprintHex"),
                        status = status,
                        keyMismatch = obj.optBoolean("keyMismatch", false),
                        version = obj.optLong("version", 1L),
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
                    )
                )
            }
        }
        return out
    }

    private suspend fun parseAndStoreSyncCommRequests(json: String) {
        runCatching {
            val myId = activeAccount.value?.contactId.orEmpty()
            val arr = JSONArray(json)
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val reqId = obj.optString("requestId").ifBlank { continue }
                val expiresAt = obj.optLong("expiresAt", 0L)
                val status = runCatching {
                    CommunicationRequestStatus.valueOf(obj.optString("status", "PENDING").uppercase())
                }.getOrDefault(CommunicationRequestStatus.PENDING)
                val fromId = obj.optString("fromContactId")
                val toId = obj.optString("toContactId")
                val isIncoming = toId == myId
                val peerId = if (isIncoming) fromId else toId
                val item = CommunicationRequestItem(
                    requestId = reqId,
                    peerContactId = peerId,
                    peerDisplayName = FormatUtils.formatContactId(peerId),
                    type = CommunicationRequestType.fromWireName(obj.optString("requestType")),
                    isIncoming = isIncoming,
                    status = if (status == CommunicationRequestStatus.PENDING && expiresAt <= now) {
                        CommunicationRequestStatus.EXPIRED
                    } else status,
                    expiresAt = expiresAt,
                    version = obj.optLong("version", 1L),
                    updatedAt = obj.optLong("updatedAt", now)
                )
                repo.upsertCommunicationRequest(item)
            }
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
        val cleanEd = ed25519PublicHex.trim().lowercase().replace(" ", "")
        if (cleanEd.isNotEmpty() && (cleanEd.length != 64 || !cleanEd.all { it in '0'..'9' || it in 'a'..'f' })) {
            return "Ed25519 public key must be empty or exactly 64 hex characters."
        }
        viewModelScope.launch {
            val existing = contacts.value.firstOrNull { it.contactId == id }
            if (existing != null && cleanEd.isNotEmpty() && existing.ed25519PublicHex.length == 64 &&
                existing.ed25519PublicHex.lowercase() != cleanEd
            ) {
                // Never silently replace a pinned trusted key — flag warning for explicit verification
                val trust = repo.upsertContactWithTrustCheck(
                    contactId = id,
                    displayName = displayName.trim(),
                    incomingEd25519Hex = cleanEd
                )
                if (trust.keyMismatchDetected) {
                    _transientNotice.value = "Security warning: Public key differs from pinned key. Original key preserved."
                }
            } else {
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
                        x25519PublicHex = existing?.x25519PublicHex.orEmpty(),
                        fingerprintHex = fp,
                        privateNote = privateNote.trim(),
                        isVerified = isVerified,
                        relationshipStatus = existing?.relationshipStatus ?: ContactRelationshipStatus.ACCEPTED,
                        keyMismatchWarning = existing?.keyMismatchWarning ?: false,
                        version = existing?.version ?: 1L
                    )
                )
            }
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
                crypto.encryptText(clean, aad = crypto.callId.toByteArray(Charsets.UTF_8))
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
            // Sanitize display filename against path traversal characters
            val safeName = meta.first
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace("..", "")
                .ifBlank { "attachment" }
                .take(120)

            // Stream file through SHA-256 with a small 8 KB buffer (prevents OOM crashes on large media!)
            var totalBytes = 0L
            val sha = runCatching {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        digest.update(buf, 0, read)
                        totalBytes += read
                    }
                    digest.digest().toHex()
                } ?: ""
            }.getOrDefault("")
            val resolvedBytes = totalBytes.coerceAtLeast(meta.second)
            val msgId = UUID.randomUUID().toString()
            val transferId = UUID.randomUUID().toString()

            val msg = ChatMessage(
                id = msgId,
                peerContactId = peerContactId,
                isOutgoing = true,
                type = type,
                body = safeName,
                attachmentName = safeName,
                attachmentUri = uri.toString(),
                attachmentSha256 = sha,
                attachmentBytes = resolvedBytes,
                status = DeliveryStatus.LOCAL_QUEUED,
                timestamp = System.currentTimeMillis(),
                encryptedByAesGcm = true
            )
            repo.saveMessage(msg)

            val transfer = FileTransferItem(
                id = transferId,
                peerContactId = peerContactId,
                fileName = safeName,
                totalBytes = resolvedBytes,
                transferredBytes = 0L,
                speedBytesPerSec = 0L,
                direction = TransferDirection.OUTGOING,
                status = if (sha.isNotEmpty() && resolvedBytes > 0L) TransferStatus.PAUSED else TransferStatus.FAILED,
                sha256Expected = sha,
                sha256Verified = false,
                updatedAt = System.currentTimeMillis()
            )
            repo.upsertTransfer(transfer)
            withContext(Dispatchers.Main) {
                _transientNotice.value = if (sha.isNotEmpty()) {
                    "Queued locally with SHA-256 hash. Sends strictly over P2P DataChannel."
                } else {
                    "Could not read selected file."
                }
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
        val encrypted = crypto.encryptText(
            "${DataChannelSessionCrypto.PING_PREFIX}$pingId",
            aad = crypto.callId.toByteArray(Charsets.UTF_8)
        )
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
            helloSentForCallId = null
            _incomingCommRequest.value = null
            _onlinePresence.value = emptyMap()
            _activeCall.value = ActiveCallUiState.Idle
            signaling.disconnect()
            pendingIncomingOffer = null
            pendingTestPingId = null
            dcCrypto?.wipe()
            dcCrypto = null
            webrtc.closePeerConnection()
            prefs.resetSyncCheckpoint()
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
