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
 * - Verifies actual selected candidate pair (`host` / `srflx`) before marking Direct P2P Verified.
 * - Handles network handoffs (Wi-Fi <-> Mobile Data) by triggering ICE restarts.
 * - Uses standard WebRTC DTLS-SRTP for media streams and AES-256-GCM framing on DataChannel.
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

    val eglBase: EglBase? = runCatching { EglBase.create() }.getOrNull()
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null

    fun initializeFactoryIfNeeded() {
        if (peerConnectionFactory != null) return
        runCatching {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            val eglCtx = eglBase?.eglBaseContext
            peerConnectionFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglCtx, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglCtx))
                .createPeerConnectionFactory()
            updateNetworkType()
            registerNetworkHandoffObserver()
        }.onFailure { err ->
            _diagnostics.value = _diagnostics.value.copy(
                lastDiagnosticMessage = "WebRTC init deferred: ${err.message ?: "native runtime unavailable"}"
            )
        }
    }

    fun updateSignalingStatus(
        signalingState: SignalingConnectionState,
        authState: SignalingAuthState,
        error: String?
    ) {
        _diagnostics.value = _diagnostics.value.copy(
            signalingState = signalingState,
            authState = authState,
            lastDiagnosticMessage = error ?: _diagnostics.value.lastDiagnosticMessage
        )
    }

    /** Creates a STUN-only PeerConnection and opens the ordered encrypted DataChannel. */
    fun createPeerConnection(isInitiator: Boolean): PeerConnection? {
        initializeFactoryIfNeeded()
        val factory = peerConnectionFactory ?: return null
        closePeerConnection()

        val rtcConfig = PeerConnection.RTCConfiguration(STUN_ONLY_ICE_SERVERS).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                val stateName = state?.name ?: "UNKNOWN"
                val failedMessage = when (state) {
                    PeerConnection.IceConnectionState.FAILED ->
                        "Direct P2P failed. Likely Symmetric NAT or strict firewall blocking UDP (TURN relays are disabled)."
                    PeerConnection.IceConnectionState.DISCONNECTED ->
                        "ICE disconnected. Waiting for recovery or ICE restart."
                    else -> _diagnostics.value.lastDiagnosticMessage
                }
                _diagnostics.value = _diagnostics.value.copy(
                    iceConnectionState = stateName,
                    directP2pVerified = if (state == PeerConnection.IceConnectionState.FAILED ||
                        state == PeerConnection.IceConnectionState.CLOSED
                    ) false else _diagnostics.value.directP2pVerified,
                    lastDiagnosticMessage = failedMessage
                )
                if (state == PeerConnection.IceConnectionState.CONNECTED ||
                    state == PeerConnection.IceConnectionState.COMPLETED
                ) {
                    inspectSelectedCandidatePair()
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                _diagnostics.value = _diagnostics.value.copy(
                    peerConnectionState = newState?.name ?: "UNKNOWN"
                )
                if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                    inspectSelectedCandidatePair()
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                _diagnostics.value = _diagnostics.value.copy(
                    iceGatheringState = state?.name ?: "UNKNOWN"
                )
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

        peerConnection = pc
        if (pc != null && isInitiator) {
            val init = DataChannel.Init().apply { ordered = true }
            val dc = pc.createDataChannel("privatelink-e2ee-v1", init)
            bindDataChannel(dc)
        }
        return pc
    }

    private fun bindDataChannel(dc: DataChannel) {
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                _diagnostics.value = _diagnostics.value.copy(
                    dataChannelState = dc.state()?.name ?: "UNKNOWN"
                )
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                buffer ?: return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                onDataChannelBytes(bytes)
            }
        })
        _diagnostics.value = _diagnostics.value.copy(
            dataChannelState = dc.state()?.name ?: "CONNECTING"
        )
    }

    fun dataChannelBufferedAmount(): Long = dataChannel?.bufferedAmount() ?: 0L

    fun sendBinaryFrame(frameBytes: ByteArray): Boolean {
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        return dc.send(DataChannel.Buffer(ByteBuffer.wrap(frameBytes), true))
    }

    /**
     * Inspects WebRTC RTCStatsReport to verify that the selected candidate pair uses
     * strictly `host` or `srflx` (never `relay`) before setting Direct P2P Verified = true.
     */
    fun inspectSelectedCandidatePair() {
        val pc = peerConnection ?: return
        pc.getStats { report ->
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
            _diagnostics.value = _diagnostics.value.copy(
                localCandidateType = localType,
                remoteCandidateType = remoteType,
                selectedCandidatePairType = pairLabel,
                rttMs = rttMs,
                directP2pVerified = isDirect && !isRelayRejected,
                lastDiagnosticMessage = msg
            )
        }
    }

    fun createOffer(onCreated: (SessionDescription) -> Unit, onError: (String) -> Unit = {}) {
        val pc = peerConnection ?: run {
            onError("PeerConnection not initialized")
            return
        }
        val constraints = MediaConstraints()
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    pc.setLocalDescription(NoopSdpObserver, it)
                    _diagnostics.value = _diagnostics.value.copy(
                        lastDiagnosticMessage = "SDP offer created and set locally."
                    )
                    onCreated(it)
                }
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(err: String?) {
                val msg = err ?: "Offer creation failed"
                _diagnostics.value = _diagnostics.value.copy(lastDiagnosticMessage = msg)
                onError(msg)
            }
            override fun onSetFailure(err: String?) = Unit
        }, constraints)
    }

    fun createAnswer(onCreated: (SessionDescription) -> Unit, onError: (String) -> Unit = {}) {
        val pc = peerConnection ?: run {
            onError("PeerConnection not initialized")
            return
        }
        pc.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    pc.setLocalDescription(NoopSdpObserver, it)
                    _diagnostics.value = _diagnostics.value.copy(
                        lastDiagnosticMessage = "SDP answer created and set locally."
                    )
                    onCreated(it)
                }
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(err: String?) {
                val msg = err ?: "Answer creation failed"
                _diagnostics.value = _diagnostics.value.copy(lastDiagnosticMessage = msg)
                onError(msg)
            }
            override fun onSetFailure(err: String?) = Unit
        }, MediaConstraints())
    }

    fun setRemoteDescription(
        type: SessionDescription.Type,
        sdp: String,
        onSet: () -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val pc = peerConnection ?: run {
            onError("PeerConnection not initialized")
            return
        }
        val desc = SessionDescription(type, sdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) = Unit
            override fun onSetSuccess() {
                _diagnostics.value = _diagnostics.value.copy(
                    lastDiagnosticMessage = "Remote ${type.name} applied."
                )
                onSet()
            }
            override fun onCreateFailure(p0: String?) = Unit
            override fun onSetFailure(err: String?) {
                val msg = err ?: "Failed to set remote ${type.name}"
                _diagnostics.value = _diagnostics.value.copy(lastDiagnosticMessage = msg)
                onError(msg)
            }
        }, desc)
    }

    fun addRemoteIceCandidate(sdpMid: String, sdpMLineIndex: Int, candidate: String) {
        if (candidate.contains(" typ relay ")) return // Strict pure P2P invariant
        val pc = peerConnection ?: return
        runCatching {
            pc.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
        }
    }

    /** Triggers an ICE restart for Wi-Fi <-> Mobile Data handoff or transient drop recovery. */
    fun requestIceRestart(onOfferCreated: (SessionDescription) -> Unit = {}) {
        val count = _diagnostics.value.iceRestartCount + 1
        val pc = peerConnection
        if (pc == null) {
            _diagnostics.value = _diagnostics.value.copy(
                iceRestartCount = count,
                lastDiagnosticMessage = "ICE restart queued (#$count). Start a direct peer call first."
            )
            return
        }
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    pc.setLocalDescription(NoopSdpObserver, it)
                    _diagnostics.value = _diagnostics.value.copy(
                        iceRestartCount = count,
                        lastDiagnosticMessage = "ICE restart offer generated (#$count)."
                    )
                    onOfferCreated(it)
                }
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(err: String?) {
                _diagnostics.value = _diagnostics.value.copy(
                    lastDiagnosticMessage = "ICE restart failed: $err"
                )
            }
            override fun onSetFailure(err: String?) = Unit
        }, constraints)
    }

    private fun registerNetworkHandoffObserver() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = _diagnostics.value.activeNetworkType
                val current = resolveActiveNetworkType(cm)
                _diagnostics.value = _diagnostics.value.copy(activeNetworkType = current)
                if (previous != "Unknown" && previous != current && peerConnection != null) {
                    requestIceRestart()
                }
            }

            override fun onLost(network: Network) {
                _diagnostics.value = _diagnostics.value.copy(activeNetworkType = resolveActiveNetworkType(cm))
            }
        }
        activeNetworkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun updateNetworkType() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        _diagnostics.value = _diagnostics.value.copy(activeNetworkType = resolveActiveNetworkType(cm))
    }

    private fun resolveActiveNetworkType(cm: ConnectivityManager): String {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "Offline"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Other"
        }
    }

    fun closePeerConnection() {
        runCatching { dataChannel?.close() }
        dataChannel = null
        runCatching { peerConnection?.close() }
        peerConnection = null
        _diagnostics.value = _diagnostics.value.copy(
            peerConnectionState = "CLOSED",
            iceConnectionState = "CLOSED",
            dataChannelState = "CLOSED",
            directP2pVerified = false
        )
    }

    fun release() {
        closePeerConnection()
        activeNetworkCallback?.let { cb ->
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        activeNetworkCallback = null
        runCatching { peerConnectionFactory?.dispose() }
        peerConnectionFactory = null
        runCatching { eglBase?.release() }
    }

    private object NoopSdpObserver : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(p0: String?) = Unit
        override fun onSetFailure(p0: String?) = Unit
    }
}
