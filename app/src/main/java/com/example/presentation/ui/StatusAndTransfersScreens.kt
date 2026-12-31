package com.example.presentation.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.FormatUtils
import com.example.domain.AccountProfile
import com.example.domain.FileTransferItem
import com.example.domain.TransferStatus
import com.example.notifications.NotificationHelper
import com.example.security.KeystoreCapabilities
import com.example.signaling.HealthCheckResult
import com.example.signaling.SignalingAuthState
import com.example.ui.theme.LocalSemanticColors
import com.example.ui.theme.TabularMonoStyle
import com.example.webrtc.ConnectionDiagnosticsState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatusDiagnosticsScreen(
    account: AccountProfile,
    diagnostics: ConnectionDiagnosticsState,
    signalingUrl: String,
    lastHealthCheck: HealthCheckResult?,
    keystoreCapabilities: KeystoreCapabilities,
    keyEpoch: Long,
    onShowQrPairing: () -> Unit,
    onOpenTransfers: () -> Unit,
    onCheckHealth: () -> Unit,
    onReconnectSignaling: () -> Unit,
    onIceRestart: () -> Unit,
    onShowNotice: (String) -> Unit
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
                        DiagnosticRow("Render WebSocket", signalingUrl.ifBlank { "Unconfigured" })
                        DiagnosticRow(stringResource(R.string.status_signaling_state), diagnostics.signalingState.name)
                        DiagnosticRow(stringResource(R.string.status_auth_state), diagnostics.authState.name)
                        lastHealthCheck?.let { hc ->
                            DiagnosticRow("Health (/health)", hc.message)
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
                        DiagnosticRow(stringResource(R.string.status_peer_state), diagnostics.peerConnectionState)
                        DiagnosticRow(stringResource(R.string.status_ice_gathering), diagnostics.iceGatheringState)
                        DiagnosticRow(stringResource(R.string.status_ice_connection), diagnostics.iceConnectionState)
                        DiagnosticRow(stringResource(R.string.status_data_channel), diagnostics.dataChannelState)
                        DiagnosticRow(stringResource(R.string.status_candidate_pair), diagnostics.selectedCandidatePairType)
                        DiagnosticRow(stringResource(R.string.status_nat_mode), stringResource(R.string.status_nat_stun_only))
                        DiagnosticRow("Network transport", diagnostics.activeNetworkType)
                        DiagnosticRow("ICE restart count", diagnostics.iceRestartCount.toString())
                        DiagnosticRow(
                            stringResource(R.string.status_fcm_state),
                            if (NotificationHelper.isFcmConfigured()) "Configured"
                            else stringResource(R.string.status_fcm_unconfigured)
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Text(
                            text = stringResource(R.string.status_failure_reason),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = diagnostics.lastDiagnosticMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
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
                        DiagnosticRow(stringResource(R.string.status_keystore_state), keystoreCapabilities.storageLabel)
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
private fun DiagnosticRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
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
