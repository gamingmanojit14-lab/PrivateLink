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
import com.example.security.EncryptedFrame
import com.example.security.KeystoreCapabilities
import com.example.security.LocalIdentityBundle
import com.example.security.PairingToken
import com.example.security.SessionCipher
import com.example.signaling.CallControlEvent
import com.example.signaling.HealthCheckResult
import com.example.signaling.SignalingAuthState
import com.example.signaling.SignalingConnectionState
import com.example.signaling.SignalingEvent
import com.example.signaling.SignalingTelemetry
import com.example.webrtc.ConnectionDiagnosticsState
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
    val signalingState: StateFlow<SignalingConnectionState> = signaling.connectionState
    val authState: StateFlow<SignalingAuthState> = signaling.authState
    val lastHealthCheck: StateFlow<HealthCheckResult?> = signaling.lastHealthCheck
    val telemetry: StateFlow<SignalingTelemetry> = signaling.telemetry
    val signalingServerUrl: String get() = signaling.config.value.serverUrl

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

    private var activeSessionCipher: SessionCipher =
        SessionCipher(CryptoEngine.generateRandomSecret(32), "local-ratchet-v1")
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
        webrtc.onLocalIceCandidate = { ice ->
            val curr = _activeCall.value
            if (curr is ActiveCallUiState.OutgoingOrActive) {
                viewModelScope.launch {
                    signaling.sendIceCandidate(
                        toUserId = curr.peerContactId,
                        callId = curr.callId,
                        sdpMid = ice.sdpMid ?: "0",
                        sdpMLineIndex = ice.sdpMLineIndex,
                        candidate = ice.sdp
                    )
                }
            }
        }
        webrtc.onDataChannelBytes = { rawBytes ->
            val curr = _activeCall.value
            if (curr is ActiveCallUiState.OutgoingOrActive) {
                val peerId = curr.peerContactId
                runCatching {
                    val frame = EncryptedFrame.fromWireBytes(rawBytes)
                    val plaintext = activeSessionCipher.decrypt(frame)
                    val text = String(plaintext, Charsets.UTF_8)
                    viewModelScope.launch {
                        repo.saveMessage(
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                peerContactId = peerId,
                                isOutgoing = false,
                                type = MessageType.TEXT,
                                body = text,
                                status = DeliveryStatus.DELIVERED,
                                timestamp = System.currentTimeMillis(),
                                encryptedByAesGcm = true
                            )
                        )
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
                    }

                    is SignalingEvent.PresenceUpdate -> {
                        _onlinePresence.value = _onlinePresence.value + (event.userId to event.online)
                    }

                    is SignalingEvent.IncomingCall -> {
                        if (_activeCall.value !is ActiveCallUiState.Idle) {
                            signaling.sendCallControl(CallControlEvent.REJECT, event.fromUserId, event.callId)
                        } else {
                            val name = contacts.value.firstOrNull { it.contactId == event.fromUserId }?.displayName
                                ?: FormatUtils.formatContactId(event.fromUserId)
                            val media = if (event.mode.equals("video", ignoreCase = true)) {
                                CallMediaType.VIDEO
                            } else CallMediaType.AUDIO
                            _activeCall.value = ActiveCallUiState.Incoming(
                                callId = event.callId,
                                fromContactId = event.fromUserId,
                                fromDisplayName = name,
                                callerPublicKeyBase64 = event.callerPublicKeyBase64,
                                mediaType = media
                            )
                        }
                    }

                    is SignalingEvent.CallRinging -> {
                        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@collect
                        if (curr.callId == event.callId) {
                            _activeCall.value = curr.copy(statusNote = "Ringing peer…")
                        }
                    }

                    is SignalingEvent.CallUnavailable -> {
                        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@collect
                        if (curr.callId == event.callId || event.callId.isBlank()) {
                            _transientNotice.value = event.reason ?: "Peer is offline or unavailable."
                            cleanupCallState(recordCall = true, direction = CallDirection.OUTGOING)
                        }
                    }

                    is SignalingEvent.CallControl -> {
                        handleIncomingCallControl(event)
                    }

                    is SignalingEvent.SdpOffer -> {
                        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@collect
                        if (event.callId.isBlank() || curr.callId == event.callId) {
                            val pc = webrtc.createPeerConnection(isInitiator = false)
                            if (pc == null) {
                                _transientNotice.value = "Direct P2P WebRTC unavailable on this device."
                                return@collect
                            }
                            webrtc.setRemoteDescription(
                                type = SessionDescription.Type.OFFER,
                                sdp = event.sdp,
                                onSet = {
                                    webrtc.createAnswer(
                                        onCreated = { answer ->
                                            viewModelScope.launch {
                                                signaling.sendSdpAnswer(event.fromUserId.ifBlank { curr.peerContactId }, curr.callId, answer.description)
                                            }
                                        },
                                        onError = { msg -> _transientNotice.value = msg }
                                    )
                                },
                                onError = { msg -> _transientNotice.value = msg }
                            )
                        }
                    }

                    is SignalingEvent.SdpAnswer -> {
                        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return@collect
                        if (event.callId.isBlank() || curr.callId == event.callId) {
                            webrtc.setRemoteDescription(SessionDescription.Type.ANSWER, event.sdp)
                        }
                    }

                    is SignalingEvent.IceCandidateRelay -> {
                        webrtc.addRemoteIceCandidate(event.sdpMid, event.sdpMLineIndex, event.candidate)
                    }

                    is SignalingEvent.ProtocolError -> {
                        _transientNotice.value = "Signaling: ${event.reason}"
                    }
                }
            }
        }
    }

    private fun handleIncomingCallControl(event: SignalingEvent.CallControl) {
        when (event.control) {
            CallControlEvent.ACCEPT -> {
                val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
                if (curr.callId == event.callId || event.callId.isBlank()) {
                    callTimeoutJob?.cancel()
                    _activeCall.value = curr.copy(
                        accepted = true,
                        statusNote = "Accepted · Establishing direct STUN P2P…"
                    )
                    startCallTimer()
                    runCatching { audioManager.acquireCallAudioFocus() }
                    val pc = webrtc.createPeerConnection(isInitiator = true)
                    if (pc == null) {
                        _transientNotice.value = "Direct P2P WebRTC unavailable on this device."
                        cleanupCallState(recordCall = true, direction = CallDirection.OUTGOING)
                        return
                    }
                    webrtc.createOffer(
                        onCreated = { offer ->
                            viewModelScope.launch {
                                signaling.sendSdpOffer(curr.peerContactId, curr.callId, offer.description)
                            }
                        },
                        onError = { msg -> _transientNotice.value = msg }
                    )
                }
            }

            CallControlEvent.REJECT -> {
                _transientNotice.value = "Call declined by peer."
                cleanupCallState(recordCall = true, direction = CallDirection.OUTGOING)
            }

            CallControlEvent.CANCEL -> {
                _transientNotice.value = "Caller cancelled."
                val inc = _activeCall.value as? ActiveCallUiState.Incoming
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
        activeSessionCipher.rotateKey()
        _keyEpoch.value = activeSessionCipher.keyEpoch
        _transientNotice.value = "Session keys rotated (epoch #${activeSessionCipher.keyEpoch})"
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

            // Encrypt payload with SessionCipher for direct WebRTC DataChannel transmission ONLY
            val encryptedWire = activeSessionCipher.encrypt(
                clean.toByteArray(Charsets.UTF_8),
                aad = msgId.toByteArray(Charsets.UTF_8)
            ).toWireBytes()
            val sentDirect = webrtc.sendBinaryFrame(encryptedWire)
            if (sentDirect) {
                repo.updateMessageStatus(msgId, DeliveryStatus.SENT)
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
                _activeCall.value = curr.copy(statusNote = "Sending call_invite via Render…")
                signaling.sendCallInvite(contact.contactId, callId, mode)
            } else {
                _transientNotice.value = "Signaling server not authenticated yet. Check Status tab."
                cleanupCallState(recordCall = false, direction = CallDirection.OUTGOING)
            }
        }
        startOutgoingTimeout(contact.contactId, callId)
    }

    fun acceptIncomingCall() {
        val inc = _activeCall.value as? ActiveCallUiState.Incoming ?: return
        _activeCall.value = ActiveCallUiState.OutgoingOrActive(
            callId = inc.callId,
            peerContactId = inc.fromContactId,
            peerDisplayName = inc.fromDisplayName,
            mediaType = inc.mediaType,
            isInitiator = false,
            accepted = true,
            isVideoEnabled = inc.mediaType == CallMediaType.VIDEO,
            statusNote = "Accepted · Waiting for peer SDP offer…"
        )
        startCallTimer()
        runCatching { audioManager.acquireCallAudioFocus() }
        viewModelScope.launch {
            signaling.sendCallControl(CallControlEvent.ACCEPT, inc.fromContactId, inc.callId)
        }
    }

    fun rejectIncomingCall() {
        val inc = _activeCall.value as? ActiveCallUiState.Incoming ?: return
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
        _activeCall.value = curr.copy(isVideoEnabled = !curr.isVideoEnabled)
    }

    fun flipCallCamera() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        _activeCall.value = curr.copy(isFrontCamera = !curr.isFrontCamera)
    }

    fun toggleScreenShare() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        _activeCall.value = curr.copy(isScreenSharing = !curr.isScreenSharing)
    }

    fun endActiveCall() {
        val curr = _activeCall.value as? ActiveCallUiState.OutgoingOrActive ?: return
        val control = if (curr.isInitiator && !curr.accepted) CallControlEvent.CANCEL else CallControlEvent.HANGUP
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
        webrtc.requestIceRestart { offer ->
            if (curr != null) {
                viewModelScope.launch {
                    signaling.sendSdpOffer(curr.peerContactId, curr.callId, offer.description)
                }
            }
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
            activeSessionCipher.wipe()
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
        activeSessionCipher.wipe()
        webrtc.release()
        super.onCleared()
    }

    class Factory(private val container: PrivateLinkContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            PrivateLinkViewModel(container) as T
    }
}
