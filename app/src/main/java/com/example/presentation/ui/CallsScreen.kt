package com.example.presentation.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PresentToAll
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.core.FormatUtils
import com.example.domain.CallDirection
import com.example.domain.CallMediaType
import com.example.domain.CallRecord
import com.example.domain.CommunicationRequestItem
import com.example.presentation.ActiveCallUiState
import com.example.ui.theme.LocalSemanticColors
import com.example.ui.theme.TabularMonoStyle
import com.example.webrtc.ConnectionDiagnosticsState
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallsScreen(
    callHistory: List<CallRecord>,
    signalingConfigured: Boolean,
    onDeleteRecord: (String) -> Unit,
    onOpenStatus: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.calls_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!signalingConfigured) {
                item { SignalingGateBanner(onOpenDiagnostics = onOpenStatus) }
            }
            if (callHistory.isEmpty()) {
                item {
                    EmptyStateView(
                        icon = Icons.Outlined.Call,
                        title = stringResource(R.string.calls_empty_title),
                        body = stringResource(R.string.calls_empty_body)
                    )
                }
            } else {
                items(callHistory, key = { it.id }) { record ->
                    CallHistoryRow(record = record, onDelete = { onDeleteRecord(record.id) })
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                }
            }
        }
    }
}

@Composable
private fun CallHistoryRow(record: CallRecord, onDelete: () -> Unit) {
    val semantic = LocalSemanticColors.current
    val dirIcon = when (record.direction) {
        CallDirection.INCOMING -> Icons.AutoMirrored.Rounded.CallReceived
        CallDirection.OUTGOING -> Icons.AutoMirrored.Rounded.CallMade
        CallDirection.MISSED -> Icons.AutoMirrored.Rounded.CallMissed
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ContactAvatar(name = record.peerDisplayName, size = 44.dp, verified = record.directP2pVerified)
        Column(modifier = Modifier.weight(1f)) {
            Text(record.peerDisplayName, style = MaterialTheme.typography.titleMedium)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = dirIcon,
                    contentDescription = record.direction.name,
                    modifier = Modifier.size(14.dp),
                    tint = if (record.direction == CallDirection.MISSED) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "${record.mediaType.name} · ${FormatUtils.formatDuration(record.durationSeconds)}",
                    style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (record.directP2pVerified) {
                Text(
                    text = "Direct P2P (${record.candidatePairType})",
                    style = MaterialTheme.typography.labelSmall,
                    color = semantic.verified
                )
            }
        }
        IconButton(onClick = onDelete) {
            Icon(
                Icons.Rounded.DeleteOutline,
                contentDescription = stringResource(R.string.action_delete),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun CommunicationRequestOverlay(
    request: CommunicationRequestItem,
    onAccept: () -> Unit,
    onReject: () -> Unit
) {
    BackHandler(onBack = onReject)
    val label = request.type.wireName.replace('_', ' ').replaceFirstChar { it.uppercase() }
    val remainingSec = ((request.expiresAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xCC0D1716))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp)
                )
                Text(
                    text = "$label Permission Request",
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "${request.peerDisplayName} (${FormatUtils.formatContactId(request.peerContactId)}) is requesting permission to start a direct P2P $label session.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = if (remainingSec > 0L) {
                        "No microphone, camera, chat, or media transfer starts until you accept. Expires in ${remainingSec}s."
                    } else {
                        "This request has expired and can no longer be accepted."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (remainingSec > 0L) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = onReject,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("comm_request_reject_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(if (remainingSec > 0L) "Reject" else "Dismiss", color = MaterialTheme.colorScheme.error)
                    }
                    Button(
                        onClick = onAccept,
                        enabled = remainingSec > 0L,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("comm_request_accept_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Accept")
                    }
                }
            }
        }
    }
}

@Composable
fun IncomingCallOverlay(
    call: ActiveCallUiState.Incoming,
    onAccept: () -> Unit,
    onReject: () -> Unit
) {
    BackHandler(onBack = onReject)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0E1716))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 32.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color.White.copy(alpha = 0.1f)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = Color(0xFF8CD9CF),
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = stringResource(R.string.call_incoming_title) + " · " + call.mediaType.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(112.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1A4340)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = call.fromDisplayName.take(2).uppercase(),
                        style = MaterialTheme.typography.headlineMedium,
                        color = Color(0xFFCDE9E4)
                    )
                }
                Spacer(Modifier.height(20.dp))
                Text(
                    text = call.fromDisplayName,
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = FormatUtils.formatContactId(call.fromContactId),
                    style = TabularMonoStyle,
                    color = Color.White.copy(alpha = 0.7f)
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.call_nat_notice),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFF5D88B),
                    textAlign = TextAlign.Center
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(
                        onClick = onReject,
                        shape = CircleShape,
                        color = Color(0xFFBA1A1A),
                        modifier = Modifier
                            .size(68.dp)
                            .testTag("incoming_reject_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.CallEnd,
                                contentDescription = stringResource(R.string.call_decline),
                                tint = Color.White,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.call_decline), color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(
                        onClick = onAccept,
                        shape = CircleShape,
                        color = Color(0xFF1A7A49),
                        modifier = Modifier
                            .size(68.dp)
                            .testTag("incoming_accept_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Outlined.Call,
                                contentDescription = stringResource(R.string.call_accept),
                                tint = Color.White,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.call_accept), color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
fun ActiveCallOverlay(
    call: ActiveCallUiState.OutgoingOrActive,
    diagnostics: ConnectionDiagnosticsState,
    localVideoTrack: VideoTrack?,
    remoteVideoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context?,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onToggleBluetooth: () -> Unit,
    onToggleVideo: () -> Unit,
    onFlipCamera: () -> Unit,
    onToggleScreenShare: () -> Unit,
    onSendTestPing: () -> Unit,
    onRequestPip: () -> Unit,
    onEndCall: () -> Unit
) {
    BackHandler(onBack = onRequestPip)
    var showStats by remember { mutableStateOf(false) }
    val showRemoteVideo = call.mediaType == CallMediaType.VIDEO && remoteVideoTrack != null && eglBaseContext != null
    val showLocalPreview = call.mediaType == CallMediaType.VIDEO && call.isVideoEnabled && localVideoTrack != null && eglBaseContext != null

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0E1716))
    ) {
        // Real WebRTC remote video renderer (full-bleed behind call chrome)
        if (showRemoteVideo) {
            WebRtcVideoView(
                track = remoteVideoTrack!!,
                eglBaseContext = eglBaseContext!!,
                mirror = false,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.28f))
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color.White.copy(alpha = 0.14f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Outlined.Lock,
                            contentDescription = null,
                            tint = Color(0xFF8CD9CF),
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = stringResource(R.string.call_direct_dtls),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.92f)
                        )
                    }
                }
                Row {
                    IconButton(onClick = { showStats = !showStats }) {
                        Icon(
                            Icons.Outlined.Analytics,
                            contentDescription = stringResource(R.string.call_stats),
                            tint = Color.White
                        )
                    }
                    IconButton(onClick = onRequestPip) {
                        Icon(
                            Icons.Rounded.PictureInPictureAlt,
                            contentDescription = stringResource(R.string.call_pip),
                            tint = Color.White
                        )
                    }
                }
            }

            // Local camera self-view (top right) for real video calls
            if (showLocalPreview) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    Surface(
                        modifier = Modifier
                            .size(width = 96.dp, height = 132.dp)
                            .clip(RoundedCornerShape(14.dp)),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
                        color = Color.Black
                    ) {
                        WebRtcVideoView(
                            track = localVideoTrack!!,
                            eglBaseContext = eglBaseContext!!,
                            mirror = call.isFrontCamera,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }

            // Center Peer Identity & Timer (or compact overlay when video is playing)
            Column(
                modifier = Modifier.weight(1f, fill = false),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (!showRemoteVideo) {
                    Box(
                        modifier = Modifier
                            .size(104.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF1A4340)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = call.peerDisplayName.take(2).uppercase(),
                            style = MaterialTheme.typography.headlineMedium,
                            color = Color(0xFFCDE9E4)
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                }
                Text(
                    text = call.peerDisplayName,
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = FormatUtils.formatContactId(call.peerContactId),
                    style = TabularMonoStyle,
                    color = Color.White.copy(alpha = 0.72f)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = FormatUtils.formatDuration(call.elapsedSeconds),
                    style = TabularMonoStyle.copy(
                        fontSize = MaterialTheme.typography.titleLarge.fontSize,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = Color(0xFF8CD9CF)
                )
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF3A2D0B).copy(alpha = 0.9f),
                    border = BorderStroke(1.dp, Color(0xFFE8C470).copy(alpha = 0.35f))
                ) {
                    Text(
                        text = if (call.isScreenSharing) "Screen Share (MediaProjection) · ${call.statusNote}"
                        else call.statusNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFF5D88B),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }

                AnimatedVisibility(visible = showStats) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp),
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xCC0D1615),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
                    ) {
                        Column(
                            modifier = Modifier
                                .padding(12.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            CallStatLine("WebSocket / Auth", "${diagnostics.signalingState.name} / ${diagnostics.authState.name}")
                            CallStatLine("Call Invite", diagnostics.callInviteState)
                            CallStatLine("SDP Offer / Ans", "${diagnostics.sdpOfferState} / ${diagnostics.sdpAnswerState}")
                            CallStatLine("ICE Gath / Conn", "${diagnostics.iceGatheringState} / ${diagnostics.iceConnectionState}")
                            CallStatLine("PeerConnection", diagnostics.peerConnectionState)
                            CallStatLine("DataChannel", diagnostics.dataChannelState)
                            CallStatLine("E2EE Channel", diagnostics.e2eeDataChannelStatus)
                            CallStatLine("Media Tracks", diagnostics.mediaTrackState)
                            CallStatLine(
                                "ICE Candidates",
                                "L:${diagnostics.localCandidatesCount} R:${diagnostics.remoteCandidatesApplied}/${diagnostics.remoteCandidatesReceived} (Q:${diagnostics.remoteCandidatesQueued})"
                            )
                            CallStatLine("Candidate Pair", diagnostics.selectedCandidatePairType)
                            CallStatLine("STUN", diagnostics.stunStatus)
                            CallStatLine("DC Test", diagnostics.dataChannelTestStatus)
                            diagnostics.lastIceError?.let { err ->
                                CallStatLine("ICE Error", err.take(48))
                            }
                            Spacer(Modifier.height(6.dp))
                            OutlinedButton(
                                onClick = onSendTestPing,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("call_send_p2p_test_button"),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, Color(0xFF8CD9CF).copy(alpha = 0.6f))
                            ) {
                                Text("Send P2P Test", color = Color(0xFF8CD9CF))
                            }
                        }
                    }
                }
            }

            // Bottom Control Grid
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    CallControlButton(
                        icon = if (call.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        label = stringResource(if (call.isMuted) R.string.call_unmute else R.string.call_mute),
                        active = call.isMuted,
                        onClick = onToggleMute,
                        tag = "call_mute_button"
                    )
                    CallControlButton(
                        icon = Icons.Rounded.VolumeUp,
                        label = stringResource(R.string.call_speaker),
                        active = call.isSpeakerOn,
                        onClick = onToggleSpeaker,
                        tag = "call_speaker_button"
                    )
                    CallControlButton(
                        icon = Icons.Rounded.BluetoothAudio,
                        label = stringResource(R.string.call_bluetooth),
                        active = call.isBluetoothOn,
                        onClick = onToggleBluetooth,
                        tag = "call_bt_button"
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    CallControlButton(
                        icon = if (call.isVideoEnabled) Icons.Outlined.Videocam else Icons.Outlined.VideocamOff,
                        label = stringResource(R.string.call_toggle_video),
                        active = call.isVideoEnabled && call.mediaType == CallMediaType.VIDEO,
                        onClick = onToggleVideo,
                        tag = "call_video_toggle"
                    )
                    CallControlButton(
                        icon = Icons.Rounded.Cameraswitch,
                        label = stringResource(R.string.call_switch_camera),
                        active = !call.isFrontCamera,
                        onClick = onFlipCamera,
                        tag = "call_flip_camera"
                    )
                    CallControlButton(
                        icon = Icons.Outlined.PresentToAll,
                        label = stringResource(R.string.call_screen_share),
                        active = call.isScreenSharing,
                        onClick = onToggleScreenShare,
                        tag = "call_screen_share_button"
                    )
                }
                Spacer(Modifier.height(4.dp))
                Surface(
                    onClick = onEndCall,
                    shape = CircleShape,
                    color = Color(0xFFBA1A1A),
                    modifier = Modifier
                        .size(64.dp)
                        .testTag("call_end_button")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.CallEnd,
                            contentDescription = stringResource(R.string.call_end),
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CallControlButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    tag: String
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = if (active) Color(0xFFCDE9E4) else Color.White.copy(alpha = 0.14f),
            modifier = Modifier
                .size(54.dp)
                .testTag(tag)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (active) Color(0xFF0A2E2B) else Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.8f)
        )
    }
}

@Composable
private fun CallStatLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.65f))
        Text(value, style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize), color = Color.White)
    }
}

@Composable
private fun WebRtcVideoView(
    track: VideoTrack,
    eglBaseContext: EglBase.Context,
    mirror: Boolean,
    modifier: Modifier = Modifier
) {
    var rendererRef by remember { mutableStateOf<SurfaceViewRenderer?>(null) }

    DisposableEffect(track, eglBaseContext, rendererRef) {
        val view = rendererRef
        if (view != null) {
            runCatching { track.addSink(view) }
        }
        onDispose {
            val r = rendererRef
            if (r != null) {
                runCatching { track.removeSink(r) }
            }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceViewRenderer(ctx).apply {
                runCatching {
                    init(eglBaseContext, null)
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                    setEnableHardwareScaler(true)
                    setMirror(mirror)
                }
                rendererRef = this
            }
        },
        update = { view ->
            runCatching { view.setMirror(mirror) }
        },
        onRelease = { view ->
            runCatching {
                track.removeSink(view)
                view.release()
            }
            rendererRef = null
        }
    )
}

