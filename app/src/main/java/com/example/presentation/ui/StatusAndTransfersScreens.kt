package com.example.presentation.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.FormatUtils
import com.example.domain.AccountProfile
import com.example.domain.FileTransferItem
import com.example.domain.SyncRecoveryStatus
import com.example.domain.TransferStatus
import com.example.notifications.NotificationHelper
import com.example.security.KeystoreCapabilities
import com.example.signaling.HealthCheckResult
import com.example.signaling.SignalingAuthState
import com.example.signaling.SignalingConnectionState
import com.example.signaling.SignalingTelemetry
import com.example.ui.theme.LocalSemanticColors
import com.example.ui.theme.TabularMonoStyle
import com.example.webrtc.ConnectionDiagnosticsState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatusDiagnosticsScreen(
    account: AccountProfile,
    diagnostics: ConnectionDiagnosticsState,
    signalingUrl: String,
    lastHealthCheck: HealthCheckResult?,
    telemetry: SignalingTelemetry,
    keystoreCapabilities: KeystoreCapabilities,
    keyEpoch: Long,
    onShowQrPairing: () -> Unit,
    onOpenTransfers: () -> Unit,
    onCheckHealth: () -> Unit,
    onReconnectSignaling: () -> Unit,
    onIceRestart: () -> Unit,
    onSendTestPing: () -> Unit,
    onShowNotice: (String) -> Unit,
    syncStatus: SyncRecoveryStatus = SyncRecoveryStatus(),
    onSyncRecoverNow: () -> Unit = {}
) {
    val clipboard = LocalClipboardManager.current
    val semantic = LocalSemanticColors.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.status_title)) },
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Identity card
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = stringResource(R.string.status_my_identity),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = account.displayName,
                                    style = MaterialTheme.typography.titleLarge
                                )
                            }
                            StatusPill(
                                label = stringResource(
                                    if (diagnostics.directP2pVerified) R.string.status_p2p_badge
                                    else R.string.status_p2p_not_verified
                                ),
                                containerColor = if (diagnostics.directP2pVerified) semantic.verifiedContainer
                                else MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = if (diagnostics.directP2pVerified) semantic.verified
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = FormatUtils.formatContactId(account.contactId),
                                style = TabularMonoStyle.copy(
                                    fontSize = MaterialTheme.typography.titleMedium.fontSize,
                                    fontWeight = FontWeight.SemiBold
                                )
                            )
                            IconButton(onClick = {
                                clipboard.setText(AnnotatedString(account.contactId))
                                onShowNotice("12-digit Contact ID copied")
                            }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.action_copy_id))
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = onShowQrPairing,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("status_show_qr_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Outlined.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.status_qr_cta), maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = onOpenTransfers,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("status_transfers_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Outlined.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.status_transfers_cta), maxLines = 1)
                            }
                        }
                    }
                }
            }

            // Self-Recovery & Sync Status Card
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Self-Recovery & Sync",
                                style = MaterialTheme.typography.titleMedium
                            )
                            StatusPill(
                                label = syncStatus.lastRecoveryState.take(18),
                                containerColor = if (syncStatus.keyConflictsCount > 0) {
                                    MaterialTheme.colorScheme.errorContainer
                                } else if (syncStatus.lastRecoveryState.startsWith("SYNCED")) {
                                    semantic.verifiedContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                contentColor = if (syncStatus.keyConflictsCount > 0) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else if (syncStatus.lastRecoveryState.startsWith("SYNCED")) {
                                    semantic.verified
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        DiagnosticRow(
                            "Device ID",
                            syncStatus.deviceId.takeIf { it.isNotBlank() }?.take(18)?.plus("…") ?: "Pending"
                        )
                        DiagnosticRow("Sync Version", "v${syncStatus.lastSyncVersion}")
                        DiagnosticRow(
                            "Last Successful Sync",
                            if (syncStatus.lastSyncAtMillis > 0L) formatClockTime(syncStatus.lastSyncAtMillis) else "Not yet synced"
                        )
                        DiagnosticRow("Pending Outbox Queue", syncStatus.pendingOutboxCount.toString())
                        DiagnosticRow("Restored Contacts", syncStatus.restoredContactsCount.toString())
                        DiagnosticRow("Key Conflicts", syncStatus.keyConflictsCount.toString())
                        Button(
                            onClick = onSyncRecoverNow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("sync_recover_now_button"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Sync & Recover Now")
                        }
                    }
                }
            }

            // Live Connection Diagnostics Table
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.status_diagnostics),
                                style = MaterialTheme.typography.titleMedium
                            )
                            IconButton(
                                onClick = onIceRestart,
                                modifier = Modifier.testTag("ice_restart_button")
                            ) {
                                Icon(Icons.Outlined.Refresh, contentDescription = stringResource(R.string.status_ice_restart))
                            }
                        }
                        val wsPalette = when (diagnostics.signalingState) {
                            SignalingConnectionState.CONNECTED -> semantic.verifiedContainer to semantic.verified
                            SignalingConnectionState.CONNECTING,
                            SignalingConnectionState.RECONNECTING -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
                            SignalingConnectionState.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                            else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        val authPalette = when (diagnostics.authState) {
                            SignalingAuthState.AUTHENTICATED -> semantic.verifiedContainer to semantic.verified
                            SignalingAuthState.CHALLENGE_RECEIVED,
                            SignalingAuthState.SIGNED_AND_SENT -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
                            SignalingAuthState.FAILED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                            else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        val p2pPalette = if (diagnostics.directP2pVerified) {
                            semantic.verifiedContainer to semantic.verified
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
                        }

                        // Separate top-level status indicators: WebSocket, Auth, and Direct P2P
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StateBadgeTile(
                                title = "WebSocket",
                                value = diagnostics.signalingState.name,
                                containerColor = wsPalette.first,
                                contentColor = wsPalette.second,
                                modifier = Modifier.weight(1f)
                            )
                            StateBadgeTile(
                                title = "Auth",
                                value = when (diagnostics.authState) {
                                    SignalingAuthState.AUTHENTICATED -> "AUTHED"
                                    SignalingAuthState.CHALLENGE_RECEIVED -> "CHALLENGE"
                                    SignalingAuthState.SIGNED_AND_SENT -> "VERIFYING"
                                    SignalingAuthState.FAILED -> "FAILED"
                                    SignalingAuthState.UNAUTHENTICATED -> "UNAUTHED"
                                },
                                containerColor = authPalette.first,
                                contentColor = authPalette.second,
                                modifier = Modifier.weight(1f)
                            )
                            StateBadgeTile(
                                title = "Direct P2P",
                                value = if (diagnostics.directP2pVerified) "VERIFIED"
                                else diagnostics.peerConnectionState.uppercase(Locale.US).take(10),
                                containerColor = p2pPalette.first,
                                contentColor = p2pPalette.second,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        // Second status row: Remote Presence, Call Invite, DataChannel
                        val dcPalette = when (diagnostics.dataChannelState) {
                            "OPEN" -> semantic.verifiedContainer to semantic.verified
                            "CONNECTING" -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
                            else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        val presencePalette = when {
                            diagnostics.remotePresenceState.startsWith("ONLINE") -> semantic.verifiedContainer to semantic.verified
                            diagnostics.remotePresenceState.startsWith("OFFLINE") -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                            else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StateBadgeTile(
                                title = "Peer",
                                value = diagnostics.remotePresenceState.substringBefore(' ').take(8),
                                containerColor = presencePalette.first,
                                contentColor = presencePalette.second,
                                modifier = Modifier.weight(1f)
                            )
                            StateBadgeTile(
                                title = "Invite",
                                value = diagnostics.callInviteState.take(10),
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            StateBadgeTile(
                                title = "DataCh",
                                value = diagnostics.dataChannelState.take(10),
                                containerColor = dcPalette.first,
                                contentColor = dcPalette.second,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        DiagnosticBlockRow(
                            label = "Render WebSocket URL",
                            value = signalingUrl.ifBlank { "Unconfigured" },
                            singleLineScrollable = true
                        )
                        lastHealthCheck?.let { hc ->
                            DiagnosticBlockRow(
                                label = "Health (/health) · ${formatClockTime(hc.checkedAtMillis)}",
                                value = hc.message
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onCheckHealth,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("check_health_button"),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("Check /health", maxLines = 1)
                            }
                            Button(
                                onClick = onReconnectSignaling,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("reconnect_signaling_button"),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    text = if (diagnostics.authState == SignalingAuthState.AUTHENTICATED) "Re-auth" else "Reconnect",
                                    maxLines = 1
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        DiagnosticRow("Last connected", formatClockTime(telemetry.lastConnectedAtMillis))
                        DiagnosticRow("Last disconnect", formatClockTime(telemetry.lastDisconnectAtMillis))
                        DiagnosticRow(
                            "Last close code",
                            when (val code = telemetry.lastCloseCode) {
                                null -> "None"
                                -1 -> "N/A (transport failure)"
                                else -> code.toString()
                            }
                        )
                        DiagnosticRow(
                            "Reconnects",
                            "${telemetry.totalReconnectCount} total (attempt #${telemetry.reconnectAttempt})"
                        )
                        DiagnosticRow(
                            "App lifecycle",
                            if (telemetry.isAppInForeground) "Foreground" else "Background"
                        )
                        DiagnosticRow("Socket generation", "#${telemetry.activeSocketGeneration}")

                        telemetry.lastCloseReason?.takeIf { it.isNotBlank() }?.let { reason ->
                            DiagnosticBlockRow("Last close reason", reason)
                        }
                        telemetry.lastExceptionSummary?.takeIf { it.isNotBlank() }?.let { exc ->
                            DiagnosticBlockRow("Last exception", exc)
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        DiagnosticRow("Active call ID", diagnostics.activeCallId)
                        DiagnosticRow("Remote presence", diagnostics.remotePresenceState)
                        DiagnosticRow("Call invite state", diagnostics.callInviteState)
                        DiagnosticRow("SDP Offer state", diagnostics.sdpOfferState)
                        DiagnosticRow("SDP Answer state", diagnostics.sdpAnswerState)
                        DiagnosticRow(stringResource(R.string.status_ice_gathering), diagnostics.iceGatheringState)
                        DiagnosticRow(stringResource(R.string.status_ice_connection), diagnostics.iceConnectionState)
                        DiagnosticRow(stringResource(R.string.status_peer_state), diagnostics.peerConnectionState)
                        DiagnosticRow(stringResource(R.string.status_data_channel), diagnostics.dataChannelState)
                        DiagnosticRow("E2EE DataChannel", diagnostics.e2eeDataChannelStatus)
                        DiagnosticRow("Media tracks", diagnostics.mediaTrackState)
                        DiagnosticRow(
                            "Local ICE candidates",
                            "${diagnostics.localCandidatesCount} (last: ${diagnostics.localCandidateType})"
                        )
                        DiagnosticRow(
                            "Remote ICE (app/recv)",
                            "${diagnostics.remoteCandidatesApplied}/${diagnostics.remoteCandidatesReceived} (queued: ${diagnostics.remoteCandidatesQueued})"
                        )
                        DiagnosticRow("Blocked relay cands", diagnostics.relayCandidatesBlocked.toString())
                        DiagnosticRow(stringResource(R.string.status_candidate_pair), diagnostics.selectedCandidatePairType)
                        DiagnosticRow(
                            "RTT",
                            if (diagnostics.rttMs >= 0.0) String.format(Locale.US, "%.1f ms", diagnostics.rttMs) else "N/A"
                        )
                        DiagnosticRow("STUN status", diagnostics.stunStatus)
                        DiagnosticRow(stringResource(R.string.status_nat_mode), stringResource(R.string.status_nat_stun_only))
                        DiagnosticRow("Network transport", diagnostics.activeNetworkType)
                        DiagnosticRow("ICE restart count", diagnostics.iceRestartCount.toString())
                        DiagnosticRow("DataChannel test", diagnostics.dataChannelTestStatus)
                        DiagnosticRow(
                            stringResource(R.string.status_fcm_state),
                            if (NotificationHelper.isFcmConfigured()) "Configured"
                            else stringResource(R.string.status_fcm_unconfigured)
                        )
                        diagnostics.lastIceError?.takeIf { it.isNotBlank() }?.let { err ->
                            DiagnosticBlockRow("Last ICE / STUN error", err)
                        }

                        OutlinedButton(
                            onClick = onSendTestPing,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("status_send_p2p_test_button"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Send P2P Test (Encrypted DataChannel PING)")
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        DiagnosticBlockRow(
                            label = stringResource(R.string.status_failure_reason),
                            value = diagnostics.lastDiagnosticMessage
                        )

                        if (diagnostics.webrtcEvents.isNotEmpty()) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "WebRTC / ICE / DataChannel log (no secrets)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 72.dp, max = 180.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .verticalScroll(rememberScrollState())
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        diagnostics.webrtcEvents.forEach { entry ->
                                            Text(
                                                text = entry,
                                                style = TabularMonoStyle.copy(
                                                    fontSize = MaterialTheme.typography.labelSmall.fontSize
                                                ),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (telemetry.recentEvents.isNotEmpty()) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "Recent WebSocket log (no secrets)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 64.dp, max = 160.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .verticalScroll(rememberScrollState())
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        telemetry.recentEvents.forEach { entry ->
                                            Text(
                                                text = entry,
                                                style = TabularMonoStyle.copy(
                                                    fontSize = MaterialTheme.typography.labelSmall.fontSize
                                                ),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Security Posture Summary
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Outlined.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.status_security_summary),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                        DiagnosticBlockRow(stringResource(R.string.status_keystore_state), keystoreCapabilities.storageLabel)
                        DiagnosticRow("Identity signing", "Ed25519 (RFC 8032)")
                        DiagnosticRow("Key agreement", "X25519 (RFC 7748)")
                        DiagnosticRow("Session KDF", "HKDF-SHA-256 (epoch #$keyEpoch)")
                        DiagnosticRow("Payload & Room DB", "AES-256-GCM (unique nonces)")
                        DiagnosticRow("Media encryption", "WebRTC DTLS-SRTP")
                    }
                }
            }
        }
    }
}

@Composable
private fun StateBadgeTile(
    title: String,
    value: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(color = containerColor, shape = RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = TabularMonoStyle.copy(
                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                fontWeight = FontWeight.Bold
            ),
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.46f)
        )
        Text(
            text = value,
            style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.54f)
        )
    }
}

@Composable
private fun DiagnosticBlockRow(
    label: String,
    value: String,
    singleLineScrollable: Boolean = false
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        ) {
            val textMod = if (singleLineScrollable) {
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            } else {
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            }
            Text(
                text = value,
                style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (singleLineScrollable) 1 else Int.MAX_VALUE,
                modifier = textMod
            )
        }
    }
}

@Composable
private fun formatClockTime(epochMillis: Long?): String {
    if (epochMillis == null || epochMillis <= 0L) return "None"
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    return fmt.format(Date(epochMillis))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileTransfersScreen(
    transfers: List<FileTransferItem>,
    onBack: () -> Unit,
    onTogglePause: (FileTransferItem) -> Unit,
    onCancel: (FileTransferItem) -> Unit
) {
    BackHandler(onBack = onBack)
    val semantic = LocalSemanticColors.current

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.onboard_back))
                    }
                },
                title = { Text(stringResource(R.string.transfer_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text(
                    text = stringResource(R.string.transfer_encrypted_chunk),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (transfers.isEmpty()) {
                item {
                    EmptyStateView(
                        icon = Icons.Outlined.FolderZip,
                        title = stringResource(R.string.transfer_title),
                        body = stringResource(R.string.transfer_empty)
                    )
                }
            } else {
                items(transfers, key = { it.id }) { item ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(item.fileName, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                StatusPill(
                                    label = item.status.name,
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            LinearProgressIndicator(
                                progress = { item.progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${FormatUtils.formatBytes(item.transferredBytes)} / ${FormatUtils.formatBytes(item.totalBytes)}",
                                    style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "${FormatUtils.formatBytes(item.speedBytesPerSec)}/s",
                                    style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (item.sha256Expected.isNotBlank()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (item.sha256Verified) {
                                        Icon(
                                            Icons.Outlined.VerifiedUser,
                                            contentDescription = null,
                                            tint = semantic.verified,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(
                                        text = "SHA-256: ${item.sha256Expected.take(16)}…",
                                        style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                        color = if (item.sha256Verified) semantic.verified
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            if (item.status == TransferStatus.ACTIVE || item.status == TransferStatus.PAUSED) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { onTogglePause(item) }) {
                                        Icon(
                                            if (item.status == TransferStatus.ACTIVE) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            stringResource(
                                                if (item.status == TransferStatus.ACTIVE) R.string.transfer_pause
                                                else R.string.transfer_resume
                                            )
                                        )
                                    }
                                    OutlinedButton(onClick = { onCancel(item) }) {
                                        Icon(Icons.Rounded.Cancel, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.transfer_cancel))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
