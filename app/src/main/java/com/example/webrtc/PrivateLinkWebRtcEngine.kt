package com.example.webrtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
import com.example.signaling.SignalingAuthState
import com.example.signaling.SignalingConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.IceCandidateErrorEvent
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.SoftwareVideoEncoderFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ConnectionDiagnosticsState(
    val signalingState: SignalingConnectionState = SignalingConnectionState.DISCONNECTED,
    val authState: SignalingAuthState = SignalingAuthState.UNAUTHENTICATED,
    val remotePresenceState: String = "UNKNOWN",
    val callInviteState: String = "IDLE",
    val activeCallId: String = "None",
    val sdpOfferState: String = "NONE",
    val sdpAnswerState: String = "NONE",
    val peerConnectionState: String = "NEW",
    val iceGatheringState: String = "NEW",
    val iceConnectionState: String = "NEW",
    val dataChannelState: String = "CLOSED",
    val mediaTrackState: String = "IDLE",
    val selectedCandidatePairType: String = "None",
    val localCandidateType: String = "None",
    val remoteCandidateType: String = "None",
    val localCandidatesCount: Int = 0,
    val remoteCandidatesReceived: Int = 0,
    val remoteCandidatesApplied: Int = 0,
    val remoteCandidatesQueued: Int = 0,
    val relayCandidatesBlocked: Int = 0,
    val stunStatus: String = "Idle (STUN-only)",
    val lastIceError: String? = null,
    val dataChannelTestStatus: String = "Not tested",
    val e2eeDataChannelStatus: String = "Waiting for DataChannel",
    val directP2pVerified: Boolean = false,
    val activeNetworkType: String = "Unknown",
    val iceRestartCount: Int = 0,
    val rttMs: Double = -1.0,
    val lastDiagnosticMessage: String = "STUN-only WebRTC ready. Waiting for signaling.",
    val webrtcEvents: List<String> = emptyList()
)

data class PendingRemoteIceCandidate(
    val callId: String,
    val sdpMid: String,
    val sdpMLineIndex: Int,
    val candidate: String
)

/**
 * Pure P2P WebRTC Engine (STRICTLY STUN-ONLY — ZERO TURN RELAYS).
 *
 * Key fixes:
 * 1. Call-scoped remote ICE candidate queue: candidates arriving before PeerConnection creation
 *    or before setRemoteDescription() completes are buffered and drained in exact order.
 * 2. Real audio/video media tracks via JavaAudioDeviceModule + Camera2/Camera1 capturer (with
 *    permission checks, mute toggle, video toggle, and camera switching).
 * 3. Generation/callId guards prevent stale callbacks or duplicate PeerConnection instances.
 * 4. Full ICE/STUN error visibility via onIceCandidateError + candidate-pair directness check.
 * 5. Sends SDP offer/answer strictly after setLocalDescription() succeeds.
 * 6. Lazy EglBase creation avoids startup crashes while exposing EglBase.Context for video views.
 */
class PrivateLinkWebRtcEngine(
    private val context: Context,
    var onLocalIceCandidate: (callId: String, IceCandidate) -> Unit = { _, _ -> },
    var onDataChannelOpen: (callId: String) -> Unit = {},
    var onDataChannelBytes: (ByteArray) -> Unit = {},
    var onIceRestartOffer: (callId: String, SessionDescription) -> Unit = { _, _ -> }
) {
    companion object {
        /** Public STUN servers strictly for NAT discovery. Zero TURN servers are permitted. */
        val STUN_ONLY_ICE_SERVERS: List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer()
        )

        private const val LOCAL_AUDIO_TRACK_ID = "privatelink-audio-0"
        private const val LOCAL_VIDEO_TRACK_ID = "privatelink-video-0"
        private const val DATA_CHANNEL_LABEL = "privatelink-e2ee-v1"
        private const val MAX_QUEUED_CANDIDATES = 128

        fun parseCandidateType(candidateSdp: String): String {
            val marker = " typ "
            val idx = candidateSdp.indexOf(marker)
            if (idx < 0) return "unknown"
            return candidateSdp.substring(idx + marker.length).substringBefore(' ').trim().ifBlank { "unknown" }
        }
    }

    private val _diagnostics = MutableStateFlow(ConnectionDiagnosticsState())
    val diagnostics: StateFlow<ConnectionDiagnosticsState> = _diagnostics.asStateFlow()

    private val _localVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val localVideoTrack: StateFlow<VideoTrack?> = _localVideoTrack.asStateFlow()

    private val _remoteVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteVideoTrack: StateFlow<VideoTrack?> = _remoteVideoTrack.asStateFlow()

    private val pcLock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var eglBase: EglBase? = null
    private var eglInitAttempted = false
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null

    private var peerConnection: PeerConnection? = null
    private var activeCallId: String? = null
    private var hasRemoteDescription = false
    private var dataChannel: DataChannel? = null
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null

    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var localVideoEnabled = false
    private var isFrontCamera = true

    private val pendingRemoteCandidates = ArrayDeque<PendingRemoteIceCandidate>()
    private var pcGeneration = 0L

    fun getOrCreateEglBaseContext(): EglBase.Context? = synchronized(pcLock) {
        ensureEglInitializedLocked()
        eglBase?.eglBaseContext
    }

    private fun ensureEglInitializedLocked() {
        if (!eglInitAttempted) {
            eglInitAttempted = true
            eglBase = try {
                EglBase.create()
            } catch (err: Throwable) {
                logEvent("EglBase unavailable: ${err.javaClass.simpleName}")
                null
            }
        }
    }

    fun initializeFactoryIfNeeded() {
        synchronized(pcLock) {
            if (peerConnectionFactory != null) return
            try {
                ensureEglInitializedLocked()
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
                val adm = try {
                    JavaAudioDeviceModule.builder(context.applicationContext)
                        .createAudioDeviceModule()
                        .also { audioDeviceModule = it }
                } catch (err: Throwable) {
                    logEvent("JavaAudioDeviceModule fallback: ${err.javaClass.simpleName}")
                    null
                }
                val eglCtx = eglBase?.eglBaseContext
                val encoderFactory = if (eglCtx != null) {
                    try {
                        DefaultVideoEncoderFactory(eglCtx, true, true)
                    } catch (_: Throwable) {
                        SoftwareVideoEncoderFactory()
                    }
                } else {
                    SoftwareVideoEncoderFactory()
                }
                val decoderFactory = if (eglCtx != null) {
                    try {
                        DefaultVideoDecoderFactory(eglCtx)
                    } catch (_: Throwable) {
                        SoftwareVideoDecoderFactory()
                    }
                } else {
                    SoftwareVideoDecoderFactory()
                }
                val builder = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoderFactory)
                    .setVideoDecoderFactory(decoderFactory)
                if (adm != null) builder.setAudioDeviceModule(adm)
                peerConnectionFactory = builder.createPeerConnectionFactory()
                updateNetworkType()
                registerNetworkHandoffObserver()
                logEvent("PeerConnectionFactory ready (STUN-only, ${STUN_ONLY_ICE_SERVERS.size} STUN servers)")
            } catch (err: Throwable) {
                _diagnostics.update {
                    it.copy(lastDiagnosticMessage = "WebRTC init unavailable: ${err.message ?: err.javaClass.simpleName}")
                }
                logEvent("ERROR WebRTC init: ${err.javaClass.simpleName}")
            }
        }
    }

    fun updateSignalingStatus(
        signalingState: SignalingConnectionState,
        authState: SignalingAuthState,
        error: String?
    ) {
        _diagnostics.update {
            it.copy(
                signalingState = signalingState,
                authState = authState,
                lastDiagnosticMessage = error ?: it.lastDiagnosticMessage
            )
        }
    }

    fun updateRemotePresence(label: String) {
        _diagnostics.update { it.copy(remotePresenceState = label) }
    }

    fun updateCallInviteState(state: String, callId: String? = null, note: String? = null) {
        _diagnostics.update {
            it.copy(
                callInviteState = state,
                activeCallId = callId ?: it.activeCallId,
                lastDiagnosticMessage = note ?: it.lastDiagnosticMessage
            )
        }
        logEvent("call=$state${if (!callId.isNullOrBlank()) " id=$callId" else ""}")
    }

    fun updateSdpOfferState(state: String) {
        _diagnostics.update { it.copy(sdpOfferState = state) }
        logEvent("sdp_offer=$state")
    }

    fun updateSdpAnswerState(state: String) {
        _diagnostics.update { it.copy(sdpAnswerState = state) }
        logEvent("sdp_answer=$state")
    }

    fun updateDataChannelTestStatus(status: String) {
        _diagnostics.update { it.copy(dataChannelTestStatus = status) }
        logEvent("dc_test: $status")
    }

    fun updateE2eeStatus(status: String) {
        _diagnostics.update { it.copy(e2eeDataChannelStatus = status) }
        logEvent("e2ee: $status")
    }

    fun logDiagnosticEvent(message: String) {
        logEvent(message)
    }

    /**
     * Creates a single STUN-only PeerConnection bound to [callId].
     * Reuses an existing PeerConnection if already created for the exact same [callId].
     * Preserves queued remote ICE candidates belonging to [callId].
     */
    fun createPeerConnection(
        callId: String,
        isInitiator: Boolean,
        enableVideo: Boolean,
        startFrontCamera: Boolean = true
    ): PeerConnection? {
        initializeFactoryIfNeeded()
        synchronized(pcLock) {
            // Prevent duplicate PeerConnection instances for the same callId.
            if (peerConnection != null && activeCallId == callId) {
                logEvent("Reusing existing PeerConnection id=$callId")
                return peerConnection
            }

            // Close any previous call's PeerConnection, keeping queued candidates for THIS callId.
            closePeerConnectionLocked(clearQueuedForCallId = callId)
            activeCallId = callId
            hasRemoteDescription = false
            localVideoEnabled = enableVideo
            isFrontCamera = startFrontCamera
            val myGen = ++pcGeneration

            val factory = peerConnectionFactory ?: return null

            val rtcConfig = PeerConnection.RTCConfiguration(STUN_ONLY_ICE_SERVERS).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                iceTransportsType = PeerConnection.IceTransportsType.ALL
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            }

            val pc = try {
                factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                    override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                        if (!isCurrentGen(myGen)) return
                        logEvent("signalingChange=${state?.name ?: "UNKNOWN"}")
                    }

                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                        if (!isCurrentGen(myGen)) return
                        val stateName = state?.name ?: "UNKNOWN"
                        _diagnostics.update { current ->
                            val msg = when (state) {
                                PeerConnection.IceConnectionState.FAILED ->
                                    "Direct P2P failed (ICE FAILED). Likely Symmetric NAT or strict firewall blocking UDP (TURN disabled)."
                                PeerConnection.IceConnectionState.DISCONNECTED ->
                                    "ICE disconnected. Waiting for recovery or ICE restart."
                                PeerConnection.IceConnectionState.CONNECTED,
                                PeerConnection.IceConnectionState.COMPLETED ->
                                    "ICE $stateName · verifying selected candidate pair…"
                                else -> current.lastDiagnosticMessage
                            }
                            current.copy(
                                iceConnectionState = stateName,
                                directP2pVerified = if (state == PeerConnection.IceConnectionState.FAILED ||
                                    state == PeerConnection.IceConnectionState.CLOSED
                                ) false else current.directP2pVerified,
                                stunStatus = when (state) {
                                    PeerConnection.IceConnectionState.CHECKING -> "Checking STUN / connectivity…"
                                    PeerConnection.IceConnectionState.CONNECTED,
                                    PeerConnection.IceConnectionState.COMPLETED -> "Succeeded (checking pair)"
                                    PeerConnection.IceConnectionState.FAILED -> "Failed (no direct path)"
                                    else -> current.stunStatus
                                },
                                lastDiagnosticMessage = msg
                            )
                        }
                        logEvent("iceConnection=$stateName")
                        if (state == PeerConnection.IceConnectionState.CONNECTED ||
                            state == PeerConnection.IceConnectionState.COMPLETED
                        ) {
                            inspectSelectedCandidatePair()
                        }
                    }

                    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                        if (!isCurrentGen(myGen)) return
                        val stateName = newState?.name ?: "UNKNOWN"
                        _diagnostics.update {
                            it.copy(
                                peerConnectionState = stateName,
                                directP2pVerified = if (newState == PeerConnection.PeerConnectionState.FAILED ||
                                    newState == PeerConnection.PeerConnectionState.CLOSED
                                ) false else it.directP2pVerified
                            )
                        }
                        logEvent("peerConnection=$stateName")
                        if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                            inspectSelectedCandidatePair()
                        }
                    }

                    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                        if (!isCurrentGen(myGen)) return
                        val name = state?.name ?: "UNKNOWN"
                        _diagnostics.update { it.copy(iceGatheringState = name) }
                        logEvent("iceGathering=$name")
                    }

                    override fun onIceCandidate(candidate: IceCandidate?) {
                        if (!isCurrentGen(myGen) || candidate == null) return
                        val candType = parseCandidateType(candidate.sdp)
                        if (candType == "relay" || candidate.sdp.contains(" typ relay ")) {
                            _diagnostics.update { it.copy(relayCandidatesBlocked = it.relayCandidatesBlocked + 1) }
                            logEvent("BLOCKED local relay candidate")
                            return
                        }
                        _diagnostics.update {
                            it.copy(
                                localCandidatesCount = it.localCandidatesCount + 1,
                                localCandidateType = candType,
                                stunStatus = if (candType == "srflx") "STUN srflx gathered" else it.stunStatus
                            )
                        }
                        logEvent("local ICE #$candType mid=${candidate.sdpMid ?: "0"}")
                        onLocalIceCandidate(callId, candidate)
                    }

                    override fun onIceCandidateError(event: IceCandidateErrorEvent?) {
                        if (!isCurrentGen(myGen) || event == null) return
                        val summary = "ICE/STUN err ${event.errorCode}: ${event.errorText} (${event.url})"
                        _diagnostics.update {
                            it.copy(
                                lastIceError = summary,
                                stunStatus = "STUN error ${event.errorCode}"
                            )
                        }
                        logEvent(summary.take(120))
                    }

                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                    override fun onAddStream(stream: MediaStream?) = Unit
                    override fun onRemoveStream(stream: MediaStream?) = Unit

                    override fun onDataChannel(dc: DataChannel?) {
                        if (!isCurrentGen(myGen) || dc == null) return
                        logEvent("remote DataChannel received: ${dc.label()}")
                        bindDataChannel(myGen, callId, dc)
                    }

                    override fun onRenegotiationNeeded() = Unit

                    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                        if (!isCurrentGen(myGen)) return
                        val track = receiver?.track()
                        if (track is VideoTrack) {
                            _remoteVideoTrack.value = track
                            logEvent("remote video track attached")
                            refreshMediaTrackState()
                        } else if (track is AudioTrack) {
                            logEvent("remote audio track attached")
                            refreshMediaTrackState()
                        }
                    }

                    override fun onTrack(transceiver: RtpTransceiver?) {
                        if (!isCurrentGen(myGen)) return
                        val track = transceiver?.receiver?.track()
                        if (track is VideoTrack) {
                            _remoteVideoTrack.value = track
                            logEvent("remote video track (onTrack)")
                            refreshMediaTrackState()
                        } else if (track is AudioTrack) {
                            logEvent("remote audio track (onTrack)")
                            refreshMediaTrackState()
                        }
                    }
                })
            } catch (err: Throwable) {
                _diagnostics.update {
                    it.copy(lastDiagnosticMessage = "PeerConnection creation failed: ${err.message ?: err.javaClass.simpleName}")
                }
                logEvent("ERROR createPeerConnection: ${err.javaClass.simpleName}")
                null
            } ?: return null

            peerConnection = pc
            _diagnostics.update {
                it.copy(
                    activeCallId = callId,
                    peerConnectionState = "NEW",
                    iceGatheringState = "NEW",
                    iceConnectionState = "NEW",
                    dataChannelState = "CONNECTING",
                    selectedCandidatePairType = "None",
                    localCandidateType = "None",
                    remoteCandidateType = "None",
                    localCandidatesCount = 0,
                    remoteCandidatesReceived = pendingRemoteCandidates.count { c -> c.callId == callId },
                    remoteCandidatesApplied = 0,
                    remoteCandidatesQueued = pendingRemoteCandidates.count { c -> c.callId == callId },
                    relayCandidatesBlocked = 0,
                    lastIceError = null,
                    directP2pVerified = false,
                    stunStatus = "STUN ready (${STUN_ONLY_ICE_SERVERS.size} servers)",
                    dataChannelTestStatus = "Waiting for OPEN",
                    e2eeDataChannelStatus = "Waiting for DataChannel"
                )
            }

            attachLocalMediaTracksLocked(factory, pc, enableVideo, startFrontCamera)

            if (isInitiator) {
                try {
                    val init = DataChannel.Init().apply { ordered = true }
                    val dc = pc.createDataChannel(DATA_CHANNEL_LABEL, init)
                    if (dc != null) {
                        logEvent("local DataChannel created: $DATA_CHANNEL_LABEL")
                        bindDataChannel(myGen, callId, dc)
                    }
                } catch (err: Throwable) {
                    logEvent("ERROR createDataChannel: ${err.javaClass.simpleName}")
                }
            }

            logEvent("PeerConnection created id=$callId role=${if (isInitiator) "caller" else "callee"} video=$enableVideo")
            return pc
        }
    }

    private fun attachLocalMediaTracksLocked(
        factory: PeerConnectionFactory,
        pc: PeerConnection,
        enableVideo: Boolean,
        startFrontCamera: Boolean
    ) {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasCam = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val streamIds = listOf("privatelink-stream")

        if (hasMic) {
            try {
                val audioConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                }
                val aSrc = factory.createAudioSource(audioConstraints)
                val aTrack = factory.createAudioTrack(LOCAL_AUDIO_TRACK_ID, aSrc)
                aTrack.setEnabled(true)
                audioSource = aSrc
                audioTrack = aTrack
                pc.addTrack(aTrack, streamIds)
                logEvent("local audio track attached")
            } catch (err: Throwable) {
                logEvent("ERROR local audio track: ${err.javaClass.simpleName}")
            }
        } else {
            logEvent("WARN mic permission missing (audio track skipped)")
        }

        if (enableVideo && hasCam) {
            try {
                val capturer = createCameraCapturer(startFrontCamera)
                val eglCtx = eglBase?.eglBaseContext
                if (capturer != null && eglCtx != null) {
                    val helper = SurfaceTextureHelper.create("PrivateLinkCaptureThread", eglCtx)
                    val vSrc = factory.createVideoSource(capturer.isScreencast)
                    capturer.initialize(helper, context.applicationContext, vSrc.capturerObserver)
                    capturer.startCapture(640, 480, 24)
                    val vTrack = factory.createVideoTrack(LOCAL_VIDEO_TRACK_ID, vSrc)
                    vTrack.setEnabled(true)
                    videoCapturer = capturer
                    surfaceTextureHelper = helper
                    videoSource = vSrc
                    videoTrack = vTrack
                    _localVideoTrack.value = vTrack
                    pc.addTrack(vTrack, streamIds)
                    logEvent("local video track attached (640x480@24 front=$startFrontCamera)")
                } else {
                    logEvent("WARN camera capturer/EGL unavailable (audio+data only)")
                }
            } catch (err: Throwable) {
                logEvent("ERROR local video track: ${err.javaClass.simpleName}")
            }
        } else if (enableVideo) {
            logEvent("WARN camera permission missing (video track skipped)")
        }

        refreshMediaTrackState()
    }

    private fun createCameraCapturer(preferFront: Boolean): VideoCapturer? {
        val enumerator = if (Camera2Enumerator.isSupported(context)) {
            Camera2Enumerator(context)
        } else {
            Camera1Enumerator(false)
        }
        val names = enumerator.deviceNames
        val preferred = names.firstOrNull { if (preferFront) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it) }
            ?: names.firstOrNull()
            ?: return null
        return runCatching { enumerator.createCapturer(preferred, null) }.getOrNull()
    }

    fun setLocalAudioMuted(muted: Boolean) {
        synchronized(pcLock) {
            runCatching { audioTrack?.setEnabled(!muted) }
        }
        refreshMediaTrackState()
    }

    fun setLocalVideoEnabled(enabled: Boolean) {
        synchronized(pcLock) {
            localVideoEnabled = enabled
            runCatching { videoTrack?.setEnabled(enabled) }
        }
        refreshMediaTrackState()
    }

    fun switchCamera(onSwitched: (Boolean) -> Unit = {}) {
        val capturer = synchronized(pcLock) { videoCapturer as? CameraVideoCapturer } ?: return
        runCatching {
            capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFront: Boolean) {
                    synchronized(pcLock) { isFrontCamera = isFront }
                    logEvent("camera switched front=$isFront")
                    onSwitched(isFront)
                }

                override fun onCameraSwitchError(errorDescription: String?) {
                    logEvent("camera switch failed: ${errorDescription ?: "unknown"}")
                }
            })
        }
    }

    private fun refreshMediaTrackState() {
        val aLocal = audioTrack?.let { if (it.enabled()) "A:ON" else "A:MUTED" } ?: "A:OFF"
        val vLocal = videoTrack?.let { if (it.enabled()) "V:ON" else "V:OFF" } ?: "V:OFF"
        val vRemote = if (_remoteVideoTrack.value != null) "RV:ON" else "RV:NONE"
        _diagnostics.update { it.copy(mediaTrackState = "$aLocal · $vLocal · $vRemote") }
    }

    private fun bindDataChannel(gen: Long, callId: String, dc: DataChannel) {
        synchronized(pcLock) {
            if (!isCurrentGen(gen)) return
            dataChannel = dc
        }
        try {
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() {
                    if (!isCurrentGen(gen)) return
                    val stateName = try {
                        dc.state()?.name ?: "UNKNOWN"
                    } catch (_: Throwable) {
                        "CLOSED"
                    }
                    _diagnostics.update { it.copy(dataChannelState = stateName) }
                    logEvent("dataChannel=$stateName")
                    if (stateName == "OPEN") {
                        onDataChannelOpen(callId)
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer?) {
                    if (!isCurrentGen(gen) || buffer == null) return
                    try {
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        onDataChannelBytes(bytes)
                    } catch (_: Throwable) {
                        // Ignore malformed or closed buffer reads.
                    }
                }
            })
            val initial = try {
                dc.state()?.name ?: "CONNECTING"
            } catch (_: Throwable) {
                "CONNECTING"
            }
            _diagnostics.update { it.copy(dataChannelState = initial) }
            if (initial == "OPEN") {
                onDataChannelOpen(callId)
            }
        } catch (err: Throwable) {
            _diagnostics.update { it.copy(dataChannelState = "CLOSED") }
            logEvent("ERROR bindDataChannel: ${err.javaClass.simpleName}")
        }
    }

    fun dataChannelBufferedAmount(): Long = synchronized(pcLock) {
        try {
            dataChannel?.bufferedAmount() ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }

    fun sendBinaryFrame(frameBytes: ByteArray): Boolean = synchronized(pcLock) {
        val dc = dataChannel ?: return false
        return try {
            if (dc.state() != DataChannel.State.OPEN) false
            else dc.send(DataChannel.Buffer(ByteBuffer.wrap(frameBytes), true))
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Inspects WebRTC RTCStatsReport to verify that the selected candidate pair uses
     * strictly `host`, `srflx`, or `prflx` (never `relay`) before setting Direct P2P Verified = true.
     */
    fun inspectSelectedCandidatePair() {
        val pc = synchronized(pcLock) { peerConnection } ?: return
        try {
            pc.getStats { report ->
                try {
                    var localType = "None"
                    var remoteType = "None"
                    var rttMs = -1.0
                    var selectedPairLocalId: String? = null
                    var selectedPairRemoteId: String? = null

                    for (stat in report.statsMap.values) {
                        if (stat.type == "transport") {
                            val pairId = stat.members["selectedCandidatePairId"] as? String
                            val pair = pairId?.let { report.statsMap[it] }
                            if (pair != null) {
                                selectedPairLocalId = pair.members["localCandidateId"] as? String
                                selectedPairRemoteId = pair.members["remoteCandidateId"] as? String
                                val rttSec = (pair.members["currentRoundTripTime"] as? Number)?.toDouble()
                                if (rttSec != null) rttMs = rttSec * 1000.0
                                break
                            }
                        }
                    }
                    if (selectedPairLocalId == null) {
                        for (stat in report.statsMap.values) {
                            if (stat.type == "candidate-pair" &&
                                (stat.members["nominated"] == true || stat.members["state"] == "succeeded")
                            ) {
                                selectedPairLocalId = stat.members["localCandidateId"] as? String
                                selectedPairRemoteId = stat.members["remoteCandidateId"] as? String
                                val rttSec = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                                if (rttSec != null) rttMs = rttSec * 1000.0
                                break
                            }
                        }
                    }
                    if (selectedPairLocalId != null) {
                        localType = report.statsMap[selectedPairLocalId]?.members?.get("candidateType") as? String ?: "unknown"
                    }
                    if (selectedPairRemoteId != null) {
                        remoteType = report.statsMap[selectedPairRemoteId]?.members?.get("candidateType") as? String ?: "unknown"
                    }

                    val directTypes = setOf("host", "srflx", "prflx")
                    val isDirect = localType in directTypes && remoteType in directTypes
                    val isRelayRejected = localType == "relay" || remoteType == "relay"
                    val pairLabel = if (localType == "None") "None" else "$localType ↔ $remoteType"
                    val msg = when {
                        isRelayRejected -> "ERROR: Relay candidate detected and rejected by Pure P2P policy."
                        isDirect -> "Direct P2P verified ($pairLabel) · DTLS-SRTP active."
                        else -> "Waiting for ICE candidate-pair nomination."
                    }
                    _diagnostics.update {
                        it.copy(
                            localCandidateType = localType,
                            remoteCandidateType = remoteType,
                            selectedCandidatePairType = pairLabel,
                            rttMs = rttMs,
                            stunStatus = if (isDirect) "Direct ($pairLabel)" else it.stunStatus,
                            directP2pVerified = isDirect && !isRelayRejected,
                            lastDiagnosticMessage = msg
                        )
                    }
                    logEvent("pair=$pairLabel direct=${isDirect && !isRelayRejected} rtt=${if (rttMs >= 0) "${rttMs.toInt()}ms" else "n/a"}")
                } catch (_: Throwable) {
                    // Ignore stats parsing race on closed PeerConnection.
                }
            }
        } catch (_: Throwable) {
            // PeerConnection already closed.
        }
    }

    fun createOffer(onCreated: (SessionDescription) -> Unit, onError: (String) -> Unit = {}) {
        val pc = synchronized(pcLock) { peerConnection } ?: run {
            onError("PeerConnection not initialized")
            return
        }
        updateSdpOfferState("CREATING")
        try {
            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (localVideoEnabled) "true" else "false"))
            }
            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    val offer = sdp ?: run {
                        updateSdpOfferState("ERROR")
                        onError("Empty SDP offer")
                        return
                    }
                    updateSdpOfferState("CREATED")
                    try {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) = Unit
                            override fun onSetSuccess() {
                                updateSdpOfferState("LOCAL_SET")
                                _diagnostics.update { it.copy(lastDiagnosticMessage = "SDP offer created and set locally.") }
                                onCreated(offer)
                            }
                            override fun onCreateFailure(err: String?) = Unit
                            override fun onSetFailure(err: String?) {
                                val msg = err ?: "Failed to apply local SDP offer"
                                updateSdpOfferState("ERROR")
                                _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                                logEvent("ERROR setLocalDescription(offer): $msg")
                                onError(msg)
                            }
                        }, offer)
                    } catch (err: Throwable) {
                        val msg = err.message ?: "Failed to set local SDP offer"
                        updateSdpOfferState("ERROR")
                        _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                        onError(msg)
                    }
                }
                override fun onSetSuccess() = Unit
                override fun onCreateFailure(err: String?) {
                    val msg = err ?: "Offer creation failed"
                    updateSdpOfferState("ERROR")
                    _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                    logEvent("ERROR createOffer: $msg")
                    onError(msg)
                }
                override fun onSetFailure(err: String?) = Unit
            }, constraints)
        } catch (err: Throwable) {
            val msg = err.message ?: "Offer creation failed"
            updateSdpOfferState("ERROR")
            _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
            onError(msg)
        }
    }

    fun createAnswer(onCreated: (SessionDescription) -> Unit, onError: (String) -> Unit = {}) {
        val pc = synchronized(pcLock) { peerConnection } ?: run {
            onError("PeerConnection not initialized")
            return
        }
        updateSdpAnswerState("CREATING")
        try {
            pc.createAnswer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    val answer = sdp ?: run {
                        updateSdpAnswerState("ERROR")
                        onError("Empty SDP answer")
                        return
                    }
                    updateSdpAnswerState("CREATED")
                    try {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) = Unit
                            override fun onSetSuccess() {
                                updateSdpAnswerState("LOCAL_SET")
                                _diagnostics.update { it.copy(lastDiagnosticMessage = "SDP answer created and set locally.") }
                                onCreated(answer)
                            }
                            override fun onCreateFailure(p0: String?) = Unit
                            override fun onSetFailure(err: String?) {
                                val msg = err ?: "Failed to apply local SDP answer"
                                updateSdpAnswerState("ERROR")
                                _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                                logEvent("ERROR setLocalDescription(answer): $msg")
                                onError(msg)
                            }
                        }, answer)
                    } catch (err: Throwable) {
                        val msg = err.message ?: "Failed to set local SDP answer"
                        updateSdpAnswerState("ERROR")
                        _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                        onError(msg)
                    }
                }
                override fun onSetSuccess() = Unit
                override fun onCreateFailure(err: String?) {
                    val msg = err ?: "Answer creation failed"
                    updateSdpAnswerState("ERROR")
                    _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                    logEvent("ERROR createAnswer: $msg")
                    onError(msg)
                }
                override fun onSetFailure(err: String?) = Unit
            }, MediaConstraints())
        } catch (err: Throwable) {
            val msg = err.message ?: "Answer creation failed"
            updateSdpAnswerState("ERROR")
            _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
            onError(msg)
        }
    }

    fun setRemoteDescription(
        callId: String,
        type: SessionDescription.Type,
        sdp: String,
        onSet: () -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val pc = synchronized(pcLock) {
            if (activeCallId != null && activeCallId != callId) {
                onError("Call ID mismatch for remote ${type.name}")
                return
            }
            peerConnection
        } ?: run {
            onError("PeerConnection not initialized")
            return
        }
        if (sdp.isBlank()) {
            onError("Empty remote SDP")
            return
        }
        try {
            val desc = SessionDescription(type, sdp)
            pc.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) = Unit
                override fun onSetSuccess() {
                    if (type == SessionDescription.Type.OFFER) updateSdpOfferState("REMOTE_SET")
                    if (type == SessionDescription.Type.ANSWER) updateSdpAnswerState("REMOTE_SET")
                    _diagnostics.update { it.copy(lastDiagnosticMessage = "Remote ${type.name} applied.") }
                    drainPendingRemoteCandidates(callId)
                    onSet()
                }
                override fun onCreateFailure(p0: String?) = Unit
                override fun onSetFailure(err: String?) {
                    val msg = err ?: "Failed to set remote ${type.name}"
                    if (type == SessionDescription.Type.OFFER) updateSdpOfferState("ERROR")
                    if (type == SessionDescription.Type.ANSWER) updateSdpAnswerState("ERROR")
                    _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                    logEvent("ERROR setRemoteDescription(${type.name}): $msg")
                    onError(msg)
                }
            }, desc)
        } catch (err: Throwable) {
            val msg = err.message ?: "Failed to apply remote ${type.name}"
            _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
            onError(msg)
        }
    }

    /**
     * Adds a remote ICE candidate if the PeerConnection for [callId] has a remote description,
     * otherwise buffers it safely so zero early candidates are lost.
     */
    fun addOrQueueRemoteIceCandidate(
        callId: String,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String
    ) {
        if (candidate.isBlank()) return
        val candType = parseCandidateType(candidate)
        if (candType == "relay" || candidate.contains(" typ relay ")) {
            _diagnostics.update { it.copy(relayCandidatesBlocked = it.relayCandidatesBlocked + 1) }
            logEvent("BLOCKED remote relay candidate")
            return // Strict pure P2P invariant
        }

        val pcToApply: PeerConnection?
        synchronized(pcLock) {
            _diagnostics.update {
                it.copy(
                    remoteCandidatesReceived = it.remoteCandidatesReceived + 1,
                    remoteCandidateType = candType
                )
            }
            if (peerConnection != null && activeCallId == callId && hasRemoteDescription) {
                pcToApply = peerConnection
            } else {
                if (pendingRemoteCandidates.size >= MAX_QUEUED_CANDIDATES) {
                    pendingRemoteCandidates.removeFirst()
                }
                pendingRemoteCandidates.addLast(
                    PendingRemoteIceCandidate(callId, sdpMid, sdpMLineIndex, candidate)
                )
                val qSize = pendingRemoteCandidates.count { it.callId == callId }
                _diagnostics.update { it.copy(remoteCandidatesQueued = qSize) }
                logEvent("queued remote ICE #$candType (pending=$qSize)")
                pcToApply = null
            }
        }

        if (pcToApply != null) {
            applyIceCandidateSafely(pcToApply, sdpMid, sdpMLineIndex, candidate, candType)
        }
    }

    private fun drainPendingRemoteCandidates(callId: String) {
        val toApply = mutableListOf<PendingRemoteIceCandidate>()
        val pc: PeerConnection?
        synchronized(pcLock) {
            if (activeCallId != callId) return
            hasRemoteDescription = true
            pc = peerConnection
            val iterator = pendingRemoteCandidates.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.callId == callId) {
                    toApply.add(item)
                    iterator.remove()
                }
            }
            _diagnostics.update { it.copy(remoteCandidatesQueued = 0) }
        }
        if (pc != null && toApply.isNotEmpty()) {
            logEvent("draining ${toApply.size} queued remote ICE candidates")
            toApply.forEach { item ->
                applyIceCandidateSafely(pc, item.sdpMid, item.sdpMLineIndex, item.candidate, parseCandidateType(item.candidate))
            }
        }
    }

    private fun applyIceCandidateSafely(
        pc: PeerConnection,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String,
        candType: String
    ) {
        try {
            val ok = pc.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
            if (ok) {
                _diagnostics.update { it.copy(remoteCandidatesApplied = it.remoteCandidatesApplied + 1) }
                logEvent("applied remote ICE #$candType")
            } else {
                logEvent("WARN addIceCandidate returned false #$candType")
            }
        } catch (err: Throwable) {
            logEvent("ERROR addIceCandidate: ${err.javaClass.simpleName}")
        }
    }

    /** Triggers an ICE restart for Wi-Fi <-> Mobile Data handoff or transient drop recovery. */
    fun requestIceRestart(onOfferCreated: ((SessionDescription) -> Unit)? = null) {
        val count = _diagnostics.value.iceRestartCount + 1
        val pc: PeerConnection?
        val callId: String?
        synchronized(pcLock) {
            pc = peerConnection
            callId = activeCallId
        }
        if (pc == null || callId == null) {
            _diagnostics.update {
                it.copy(
                    iceRestartCount = count,
                    lastDiagnosticMessage = "ICE restart queued (#$count). Start a direct peer call first."
                )
            }
            return
        }
        try {
            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    sdp?.let { offer ->
                        try {
                            pc.setLocalDescription(object : SdpObserver {
                                override fun onCreateSuccess(p0: SessionDescription?) = Unit
                                override fun onSetSuccess() {
                                    _diagnostics.update { curr ->
                                        curr.copy(
                                            iceRestartCount = count,
                                            lastDiagnosticMessage = "ICE restart offer generated (#$count)."
                                        )
                                    }
                                    logEvent("ICE restart #$count offer ready")
                                    if (onOfferCreated != null) onOfferCreated(offer)
                                    else onIceRestartOffer(callId, offer)
                                }
                                override fun onCreateFailure(p0: String?) = Unit
                                override fun onSetFailure(err: String?) {
                                    logEvent("ERROR ICE restart setLocalDescription: $err")
                                }
                            }, offer)
                        } catch (_: Throwable) {
                            // PeerConnection closed during restart.
                        }
                    }
                }
                override fun onSetSuccess() = Unit
                override fun onCreateFailure(err: String?) {
                    _diagnostics.update { it.copy(lastDiagnosticMessage = "ICE restart failed: $err") }
                    logEvent("ERROR ICE restart createOffer: $err")
                }
                override fun onSetFailure(err: String?) = Unit
            }, constraints)
        } catch (err: Throwable) {
            _diagnostics.update { it.copy(lastDiagnosticMessage = "ICE restart failed: ${err.message}") }
        }
    }

    private fun registerNetworkHandoffObserver() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        if (activeNetworkCallback != null) return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = _diagnostics.value.activeNetworkType
                val current = resolveActiveNetworkType(cm)
                _diagnostics.update { it.copy(activeNetworkType = current) }
                if (previous != "Unknown" && previous != current && synchronized(pcLock) { peerConnection != null }) {
                    logEvent("network handoff $previous -> $current (ICE restart)")
                    requestIceRestart()
                }
            }

            override fun onLost(network: Network) {
                val current = resolveActiveNetworkType(cm)
                _diagnostics.update { it.copy(activeNetworkType = current) }
                logEvent("network lost -> $current")
            }
        }
        activeNetworkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun updateNetworkType() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        _diagnostics.update { it.copy(activeNetworkType = resolveActiveNetworkType(cm)) }
    }

    private fun resolveActiveNetworkType(cm: ConnectivityManager): String = try {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "Offline"
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Other"
        }
    } catch (_: Throwable) {
        "Unknown"
    }

    fun closePeerConnection() {
        synchronized(pcLock) {
            closePeerConnectionLocked(clearQueuedForCallId = null)
        }
    }

    private fun closePeerConnectionLocked(clearQueuedForCallId: String?) {
        pcGeneration++
        hasRemoteDescription = false
        activeCallId = null
        if (clearQueuedForCallId == null) {
            pendingRemoteCandidates.clear()
        } else {
            pendingRemoteCandidates.removeAll { it.callId != clearQueuedForCallId }
        }
        try {
            dataChannel?.close()
        } catch (_: Throwable) {
        }
        dataChannel = null
        try {
            (videoCapturer as? CameraVideoCapturer)?.stopCapture()
        } catch (_: Throwable) {
        }
        try {
            videoCapturer?.dispose()
        } catch (_: Throwable) {
        }
        videoCapturer = null
        try {
            videoTrack?.dispose()
        } catch (_: Throwable) {
        }
        videoTrack = null
        try {
            videoSource?.dispose()
        } catch (_: Throwable) {
        }
        videoSource = null
        try {
            surfaceTextureHelper?.dispose()
        } catch (_: Throwable) {
        }
        surfaceTextureHelper = null
        try {
            audioTrack?.dispose()
        } catch (_: Throwable) {
        }
        audioTrack = null
        try {
            audioSource?.dispose()
        } catch (_: Throwable) {
        }
        audioSource = null
        _localVideoTrack.value = null
        _remoteVideoTrack.value = null
        try {
            peerConnection?.close()
        } catch (_: Throwable) {
        }
        peerConnection = null
        _diagnostics.update {
            it.copy(
                peerConnectionState = "CLOSED",
                iceConnectionState = "CLOSED",
                dataChannelState = "CLOSED",
                mediaTrackState = "IDLE",
                remoteCandidatesQueued = if (clearQueuedForCallId == null) 0 else pendingRemoteCandidates.count { c -> c.callId == clearQueuedForCallId },
                directP2pVerified = false
            )
        }
    }

    fun release() {
        synchronized(pcLock) {
            closePeerConnectionLocked(clearQueuedForCallId = null)
            activeNetworkCallback?.let { cb ->
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                runCatching { cm?.unregisterNetworkCallback(cb) }
            }
            activeNetworkCallback = null
            try {
                audioDeviceModule?.release()
            } catch (_: Throwable) {
            }
            audioDeviceModule = null
            try {
                peerConnectionFactory?.dispose()
            } catch (_: Throwable) {
            }
            peerConnectionFactory = null
            try {
                eglBase?.release()
            } catch (_: Throwable) {
            }
            eglBase = null
            eglInitAttempted = false
        }
    }

    private fun isCurrentGen(gen: Long): Boolean = synchronized(pcLock) {
        gen == pcGeneration
    }

    private fun logEvent(entry: String) {
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "[$stamp] $entry"
        _diagnostics.update {
            it.copy(webrtcEvents = (listOf(line) + it.webrtcEvents).take(24))
        }
    }
}
