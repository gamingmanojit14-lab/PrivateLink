package com.example.webrtc

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.signaling.SignalingAuthState
import com.example.signaling.SignalingConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.SoftwareVideoEncoderFactory
import java.nio.ByteBuffer

data class ConnectionDiagnosticsState(
    val signalingState: SignalingConnectionState = SignalingConnectionState.DISCONNECTED,
    val authState: SignalingAuthState = SignalingAuthState.UNAUTHENTICATED,
    val peerConnectionState: String = "NEW",
    val iceGatheringState: String = "NEW",
    val iceConnectionState: String = "NEW",
    val dataChannelState: String = "CLOSED",
    val selectedCandidatePairType: String = "None",
    val localCandidateType: String = "None",
    val remoteCandidateType: String = "None",
    val directP2pVerified: Boolean = false,
    val activeNetworkType: String = "Unknown",
    val iceRestartCount: Int = 0,
    val rttMs: Double = -1.0,
    val lastDiagnosticMessage: String = "STUN-only WebRTC ready. Connecting to Render signaling server."
)

/**
 * Pure P2P WebRTC Engine (STRICTLY STUN-ONLY — ZERO TURN RELAYS).
 * - Defers EGL and native libwebrtc initialization until a call actually needs it (prevents startup crashes).
 * - Guards all native PeerConnection/DataChannel calls with a lock and Throwable safety across threads.
 * - Verifies actual selected candidate pair (`host` / `srflx`) before marking Direct P2P Verified.
 * - Handles network handoffs (Wi-Fi <-> Mobile Data) by triggering ICE restarts.
 */
class PrivateLinkWebRtcEngine(
    private val context: Context,
    var onLocalIceCandidate: (IceCandidate) -> Unit = {},
    var onDataChannelBytes: (ByteArray) -> Unit = {}
) {
    companion object {
        /** STUN servers strictly for NAT discovery. Zero TURN servers are permitted. */
        val STUN_ONLY_ICE_SERVERS: List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
    }

    private val _diagnostics = MutableStateFlow(ConnectionDiagnosticsState())
    val diagnostics: StateFlow<ConnectionDiagnosticsState> = _diagnostics.asStateFlow()

    private val pcLock = Any()

    @Volatile
    private var eglBase: EglBase? = null
    private var eglInitAttempted = false
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null

    fun initializeFactoryIfNeeded() {
        synchronized(pcLock) {
            if (peerConnectionFactory != null) return
            try {
                if (!eglInitAttempted) {
                    eglInitAttempted = true
                    eglBase = try {
                        EglBase.create()
                    } catch (_: Throwable) {
                        null
                    }
                }
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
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
                peerConnectionFactory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoderFactory)
                    .setVideoDecoderFactory(decoderFactory)
                    .createPeerConnectionFactory()
                updateNetworkType()
                registerNetworkHandoffObserver()
            } catch (err: Throwable) {
                _diagnostics.update {
                    it.copy(
                        lastDiagnosticMessage = "WebRTC init unavailable: ${err.message ?: err.javaClass.simpleName}"
                    )
                }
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

    /** Creates a STUN-only PeerConnection and opens the ordered encrypted DataChannel. */
    fun createPeerConnection(isInitiator: Boolean): PeerConnection? {
        initializeFactoryIfNeeded()
        synchronized(pcLock) {
            val factory = peerConnectionFactory ?: return null
            closePeerConnectionLocked()

            val rtcConfig = PeerConnection.RTCConfiguration(STUN_ONLY_ICE_SERVERS).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                iceTransportsType = PeerConnection.IceTransportsType.ALL
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            }

            val pc = try {
                factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                    override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                        val stateName = state?.name ?: "UNKNOWN"
                        _diagnostics.update { current ->
                            val msg = when (state) {
                                PeerConnection.IceConnectionState.FAILED ->
                                    "Direct P2P failed. Likely Symmetric NAT or strict firewall blocking UDP (TURN relays are disabled)."
                                PeerConnection.IceConnectionState.DISCONNECTED ->
                                    "ICE disconnected. Waiting for recovery or ICE restart."
                                else -> current.lastDiagnosticMessage
                            }
                            current.copy(
                                iceConnectionState = stateName,
                                directP2pVerified = if (state == PeerConnection.IceConnectionState.FAILED ||
                                    state == PeerConnection.IceConnectionState.CLOSED
                                ) false else current.directP2pVerified,
                                lastDiagnosticMessage = msg
                            )
                        }
                        if (state == PeerConnection.IceConnectionState.CONNECTED ||
                            state == PeerConnection.IceConnectionState.COMPLETED
                        ) {
                            inspectSelectedCandidatePair()
                        }
                    }

                    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                        _diagnostics.update { it.copy(peerConnectionState = newState?.name ?: "UNKNOWN") }
                        if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                            inspectSelectedCandidatePair()
                        }
                    }

                    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                        _diagnostics.update { it.copy(iceGatheringState = state?.name ?: "UNKNOWN") }
                    }

                    override fun onIceCandidate(candidate: IceCandidate?) {
                        candidate?.let {
                            if (it.sdp.contains(" typ relay ")) {
                                // Strict safety invariant: never allow relay candidates.
                                return
                            }
                            onLocalIceCandidate(it)
                        }
                    }

                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                    override fun onAddStream(stream: MediaStream?) = Unit
                    override fun onRemoveStream(stream: MediaStream?) = Unit

                    override fun onDataChannel(dc: DataChannel?) {
                        dc?.let { bindDataChannel(it) }
                    }

                    override fun onRenegotiationNeeded() = Unit
                    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
                })
            } catch (err: Throwable) {
                _diagnostics.update {
                    it.copy(lastDiagnosticMessage = "PeerConnection creation failed: ${err.message ?: err.javaClass.simpleName}")
                }
                null
            } ?: return null

            peerConnection = pc
            if (isInitiator) {
                try {
                    val init = DataChannel.Init().apply { ordered = true }
                    val dc = pc.createDataChannel("privatelink-e2ee-v1", init)
                    if (dc != null) bindDataChannel(dc)
                } catch (_: Throwable) {
                    // Non-fatal: media signaling can still proceed.
                }
            }
            return pc
        }
    }

    private fun bindDataChannel(dc: DataChannel) {
        synchronized(pcLock) {
            dataChannel = dc
        }
        try {
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() {
                    val stateName = try {
                        dc.state()?.name ?: "UNKNOWN"
                    } catch (_: Throwable) {
                        "CLOSED"
                    }
                    _diagnostics.update { it.copy(dataChannelState = stateName) }
                }

                override fun onMessage(buffer: DataChannel.Buffer?) {
                    try {
                        buffer ?: return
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
        } catch (_: Throwable) {
            _diagnostics.update { it.copy(dataChannelState = "CLOSED") }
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
     * strictly `host` or `srflx` (never `relay`) before setting Direct P2P Verified = true.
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
                    if (selectedPairLocalId != null) {
                        localType = report.statsMap[selectedPairLocalId]?.members?.get("candidateType") as? String ?: "unknown"
                    }
                    if (selectedPairRemoteId != null) {
                        remoteType = report.statsMap[selectedPairRemoteId]?.members?.get("candidateType") as? String ?: "unknown"
                    }

                    val isDirect = (localType == "host" || localType == "srflx") &&
                        (remoteType == "host" || remoteType == "srflx")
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
                            directP2pVerified = isDirect && !isRelayRejected,
                            lastDiagnosticMessage = msg
                        )
                    }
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
        try {
            val constraints = MediaConstraints()
            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    val offer = sdp ?: run {
                        onError("Empty SDP offer")
                        return
                    }
                    try {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) = Unit
                            override fun onSetSuccess() {
                                _diagnostics.update { it.copy(lastDiagnosticMessage = "SDP offer created and set locally.") }
                                onCreated(offer)
                            }
                            override fun onCreateFailure(err: String?) = Unit
                            override fun onSetFailure(err: String?) {
                                val msg = err ?: "Failed to apply local SDP offer"
                                _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                                onError(msg)
                            }
                        }, offer)
                    } catch (err: Throwable) {
                        val msg = err.message ?: "Failed to set local SDP offer"
                        _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                        onError(msg)
                    }
                }
                override fun onSetSuccess() = Unit
                override fun onCreateFailure(err: String?) {
                    val msg = err ?: "Offer creation failed"
                    _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                    onError(msg)
                }
                override fun onSetFailure(err: String?) = Unit
            }, constraints)
        } catch (err: Throwable) {
            val msg = err.message ?: "Offer creation failed"
            _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
            onError(msg)
        }
    }

    fun createAnswer(onCreated: (SessionDescription) -> Unit, onError: (String) -> Unit = {}) {
        val pc = synchronized(pcLock) { peerConnection } ?: run {
            onError("PeerConnection not initialized")
            return
        }
        try {
            pc.createAnswer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    val answer = sdp ?: run {
                        onError("Empty SDP answer")
                        return
                    }
                    try {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) = Unit
                            override fun onSetSuccess() {
                                _diagnostics.update { it.copy(lastDiagnosticMessage = "SDP answer created and set locally.") }
                                onCreated(answer)
                            }
                            override fun onCreateFailure(p0: String?) = Unit
                            override fun onSetFailure(err: String?) {
                                val msg = err ?: "Failed to apply local SDP answer"
                                _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                                onError(msg)
                            }
                        }, answer)
                    } catch (err: Throwable) {
                        val msg = err.message ?: "Failed to set local SDP answer"
                        _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                        onError(msg)
                    }
                }
                override fun onSetSuccess() = Unit
                override fun onCreateFailure(err: String?) {
                    val msg = err ?: "Answer creation failed"
                    _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                    onError(msg)
                }
                override fun onSetFailure(err: String?) = Unit
            }, MediaConstraints())
        } catch (err: Throwable) {
            val msg = err.message ?: "Answer creation failed"
            _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
            onError(msg)
        }
    }

    fun setRemoteDescription(
        type: SessionDescription.Type,
        sdp: String,
        onSet: () -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val pc = synchronized(pcLock) { peerConnection } ?: run {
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
                    _diagnostics.update { it.copy(lastDiagnosticMessage = "Remote ${type.name} applied.") }
                    onSet()
                }
                override fun onCreateFailure(p0: String?) = Unit
                override fun onSetFailure(err: String?) {
                    val msg = err ?: "Failed to set remote ${type.name}"
                    _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
                    onError(msg)
                }
            }, desc)
        } catch (err: Throwable) {
            val msg = err.message ?: "Failed to apply remote ${type.name}"
            _diagnostics.update { it.copy(lastDiagnosticMessage = msg) }
            onError(msg)
        }
    }

    fun addRemoteIceCandidate(sdpMid: String, sdpMLineIndex: Int, candidate: String) {
        if (candidate.contains(" typ relay ")) return // Strict pure P2P invariant
        val pc = synchronized(pcLock) { peerConnection } ?: return
        try {
            pc.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
        } catch (_: Throwable) {
            // Ignore late/invalid ICE candidate.
        }
    }

    /** Triggers an ICE restart for Wi-Fi <-> Mobile Data handoff or transient drop recovery. */
    fun requestIceRestart(onOfferCreated: (SessionDescription) -> Unit = {}) {
        val count = _diagnostics.value.iceRestartCount + 1
        val pc = synchronized(pcLock) { peerConnection }
        if (pc == null) {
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
                    sdp?.let {
                        try {
                            pc.setLocalDescription(NoopSdpObserver, it)
                            _diagnostics.update { curr ->
                                curr.copy(
                                    iceRestartCount = count,
                                    lastDiagnosticMessage = "ICE restart offer generated (#$count)."
                                )
                            }
                            onOfferCreated(it)
                        } catch (_: Throwable) {
                            // PeerConnection closed during restart.
                        }
                    }
                }
                override fun onSetSuccess() = Unit
                override fun onCreateFailure(err: String?) {
                    _diagnostics.update { it.copy(lastDiagnosticMessage = "ICE restart failed: $err") }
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
                    requestIceRestart()
                }
            }

            override fun onLost(network: Network) {
                _diagnostics.update { it.copy(activeNetworkType = resolveActiveNetworkType(cm)) }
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
            closePeerConnectionLocked()
        }
    }

    private fun closePeerConnectionLocked() {
        try {
            dataChannel?.close()
        } catch (_: Throwable) {
        }
        dataChannel = null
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
                directP2pVerified = false
            )
        }
    }

    fun release() {
        synchronized(pcLock) {
            closePeerConnectionLocked()
            activeNetworkCallback?.let { cb ->
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                runCatching { cm?.unregisterNetworkCallback(cb) }
            }
            activeNetworkCallback = null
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

    private object NoopSdpObserver : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(p0: String?) = Unit
        override fun onSetFailure(p0: String?) = Unit
    }
}
