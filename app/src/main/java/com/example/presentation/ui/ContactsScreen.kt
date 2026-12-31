package com.example.presentation.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PersonAddAlt
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.FormatUtils
import com.example.domain.AccountProfile
import com.example.domain.CallMediaType
import com.example.domain.ContactRequestItem
import com.example.domain.PeerContact
import com.example.security.PairPipelineKey
import com.example.ui.theme.LocalSemanticColors
import com.example.ui.theme.TabularMonoStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsScreen(
    localAccount: AccountProfile,
    contacts: List<PeerContact>,
    contactRequests: List<ContactRequestItem> = emptyList(),
    onOpenContact: (PeerContact) -> Unit,
    onSaveContact: (String, String, String, String, Boolean) -> String?,
    onAcceptContactRequest: (String) -> Unit = {},
    onRejectContactRequest: (String) -> Unit = {},
    onRefreshPresence: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }

    val filtered = remember(contacts, query) {
        if (query.isBlank()) contacts
        else contacts.filter {
            it.displayName.contains(query, ignoreCase = true) ||
                it.contactId.contains(FormatUtils.normalizeContactId(query))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.contacts_title)) },
                actions = {
                    IconButton(
                        onClick = onRefreshPresence,
                        modifier = Modifier.testTag("refresh_presence_button")
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh online presence")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.testTag("add_contact_fab")
            ) {
                Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.contacts_add))
            }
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
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.contacts_search_hint)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("contacts_search_input")
                )
            }
            if (contactRequests.isNotEmpty()) {
                item {
                    Text(
                        text = "Pending Contact Requests (${contactRequests.size})",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                    )
                }
                items(contactRequests, key = { "req_${it.requestId}" }) { req ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(req.peerDisplayName, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = "${FormatUtils.formatContactId(req.peerContactId)} · " +
                                        if (req.isIncoming) "Incoming request" else "Awaiting acceptance",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (req.isIncoming) {
                                TextButton(
                                    onClick = { onRejectContactRequest(req.peerContactId) },
                                    modifier = Modifier.testTag("reject_contact_req_${req.peerContactId}")
                                ) {
                                    Text("Reject", color = MaterialTheme.colorScheme.error)
                                }
                                Button(
                                    onClick = { onAcceptContactRequest(req.peerContactId) },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.testTag("accept_contact_req_${req.peerContactId}")
                                ) {
                                    Text("Accept")
                                }
                            } else {
                                StatusPill(
                                    label = "Pending",
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
            if (filtered.isEmpty()) {
                item {
                    EmptyStateView(
                        icon = Icons.Outlined.PersonAddAlt,
                        title = stringResource(R.string.contacts_empty_title),
                        body = stringResource(R.string.contacts_empty_body),
                        actionLabel = stringResource(R.string.contacts_add),
                        onAction = { showAddDialog = true }
                    )
                }
            } else {
                items(filtered, key = { it.contactId }) { contact ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenContact(contact) }
                            .padding(vertical = 12.dp, horizontal = 4.dp)
                            .testTag("contact_row_${contact.contactId}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ContactAvatar(name = contact.displayName, size = 46.dp, verified = contact.isVerified)
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(contact.displayName, style = MaterialTheme.typography.titleMedium)
                                if (contact.isOnline) {
                                    Text(
                                        text = "● online",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = LocalSemanticColors.current.verified
                                    )
                                }
                            }
                            val pipelineCode = remember(localAccount.contactId, contact.contactId) {
                                PairPipelineKey.derivePipelineCode(localAccount.contactId, contact.contactId)
                            }
                            Text(
                                text = "${FormatUtils.formatContactId(contact.contactId)} · $pipelineCode",
                                style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val semantic = LocalSemanticColors.current
                        if (contact.keyMismatchWarning) {
                            StatusPill(
                                label = "Key Warning",
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            )
                        } else {
                            StatusPill(
                                label = stringResource(if (contact.isVerified) R.string.contact_verified else R.string.contact_unverified),
                                containerColor = if (contact.isVerified) semantic.verifiedContainer
                                else MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = if (contact.isVerified) semantic.verified
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                }
            }
        }
    }

    if (showAddDialog) {
        ContactEditorDialog(
            initial = null,
            localAccount = localAccount,
            onSave = { id, name, pub, note ->
                val err = onSaveContact(id, name, pub, note, false)
                if (err == null) showAddDialog = false
                err
            },
            onDismiss = { showAddDialog = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactDetailScreen(
    localAccount: AccountProfile,
    contact: PeerContact,
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    onStartCall: (CallMediaType) -> Unit,
    onToggleVerified: () -> Unit,
    onSaveEdit: (String, String, String, String, Boolean) -> String?,
    onDelete: () -> Unit,
    onShowNotice: (String) -> Unit,
    onSendContactRequest: () -> Unit = {},
    onDismissKeyMismatchWarning: () -> Unit = {}
) {
    BackHandler(onBack = onBack)
    val clipboard = LocalClipboardManager.current
    val semantic = LocalSemanticColors.current
    var showEdit by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.onboard_back))
                    }
                },
                title = { Text(contact.displayName) },
                actions = {
                    IconButton(onClick = { showEdit = true }) {
                        Icon(Icons.Outlined.Edit, contentDescription = stringResource(R.string.contacts_edit))
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = stringResource(R.string.contacts_delete))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            ContactAvatar(name = contact.displayName, size = 76.dp, verified = contact.isVerified)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(contact.displayName, style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = FormatUtils.formatContactId(contact.contactId),
                        style = TabularMonoStyle.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    IconButton(onClick = {
                        clipboard.setText(AnnotatedString(contact.contactId))
                        onShowNotice("Contact ID copied")
                    }) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.action_copy_id), modifier = Modifier.size(18.dp))
                    }
                }
            }

            // Quick Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onOpenChat,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Outlined.ChatBubbleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.nav_chats))
                }
                OutlinedButton(
                    onClick = { onStartCall(CallMediaType.AUDIO) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.Call, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.call_audio))
                }
                OutlinedButton(
                    onClick = { onStartCall(CallMediaType.VIDEO) },
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Outlined.Videocam, contentDescription = stringResource(R.string.call_video), modifier = Modifier.size(18.dp))
                }
            }

            if (contact.keyMismatchWarning) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Outlined.WarningAmber,
                                contentDescription = "Key mismatch warning",
                                tint = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = "Trusted Key Mismatch Warning",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                        Text(
                            text = "This peer presented a different Ed25519 public key than your pinned trusted key. PrivateLink preserved your original trusted key. Verify fingerprints in person before clearing.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        OutlinedButton(
                            onClick = onDismissKeyMismatchWarning,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.testTag("dismiss_key_mismatch_button")
                        ) {
                            Text("Verified fingerprint — Clear warning")
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onSendContactRequest,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("send_contact_request_button")
            ) {
                Icon(Icons.Outlined.PersonAddAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Send Mutual Contact Request via Server")
            }

            // Shared Pipeline Key Card (identical on both devices)
            val sharedCode = remember(localAccount.contactId, contact.contactId) {
                PairPipelineKey.derivePipelineCode(localAccount.contactId, contact.contactId)
            }
            val keyBoundCode = remember(
                localAccount.contactId,
                localAccount.ed25519PublicHex,
                contact.contactId,
                contact.ed25519PublicHex
            ) {
                PairPipelineKey.deriveKeyBoundCode(
                    localAccount.contactId,
                    localAccount.ed25519PublicHex,
                    contact.contactId,
                    contact.ed25519PublicHex
                )
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Shared Pipeline Key",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = sharedCode,
                        style = TabularMonoStyle.copy(
                            fontSize = MaterialTheme.typography.titleMedium.fontSize,
                            fontWeight = FontWeight.Bold
                        ),
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    if (keyBoundCode != null) {
                        Text(
                            text = "Key-bound: $keyBoundCode (Ed25519 synced)",
                            style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = semantic.verified
                        )
                    } else {
                        Text(
                            text = "Peer Ed25519 key syncs automatically on call invite or paste share bundle.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            val bundle = PairPipelineKey.formatShareableKeyBundle(
                                localAccount.contactId,
                                localAccount.ed25519PublicHex
                            )
                            clipboard.setText(AnnotatedString(bundle))
                            onShowNotice("Your ID + Public Key bundle copied")
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.testTag("copy_share_bundle_button")
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy my ID + Public Key")
                    }
                }
            }

            // QR Fingerprint Verification Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.contact_fingerprint),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                    )
                    QrBitmapBox(
                        payload = "privatelink://fp?id=${contact.contactId}&sha256=${contact.fingerprintHex}",
                        size = 180.dp
                    )
                    Text(
                        text = FormatUtils.formatFingerprintGrouped(contact.fingerprintHex),
                        style = TabularMonoStyle,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = onToggleVerified,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("verify_fingerprint_button")
                    ) {
                        Icon(
                            Icons.Outlined.VerifiedUser,
                            contentDescription = null,
                            tint = if (contact.isVerified) semantic.verified else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(
                                if (contact.isVerified) R.string.contact_verified else R.string.contact_mark_verified
                            )
                        )
                    }
                }
            }

            if (contact.privateNote.isNotBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            stringResource(R.string.contact_notes),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(contact.privateNote, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }

    if (showEdit) {
        ContactEditorDialog(
            initial = contact,
            localAccount = localAccount,
            onSave = { id, name, pub, note ->
                val err = onSaveEdit(id, name, pub, note, contact.isVerified)
                if (err == null) showEdit = false
                err
            },
            onDismiss = { showEdit = false }
        )
    }
}

@Composable
fun ContactEditorDialog(
    initial: PeerContact?,
    localAccount: AccountProfile,
    onSave: (String, String, String, String) -> String?,
    onDismiss: () -> Unit
) {
    var contactId by remember { mutableStateOf(initial?.contactId.orEmpty()) }
    var name by remember { mutableStateOf(initial?.displayName.orEmpty()) }
    var pubKey by remember { mutableStateOf(initial?.ed25519PublicHex.orEmpty()) }
    var note by remember { mutableStateOf(initial?.privateNote.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }

    val normalizedPeerId = FormatUtils.normalizeContactId(contactId)
    val previewPipelineCode = remember(localAccount.contactId, normalizedPeerId) {
        if (FormatUtils.isValidContactId(normalizedPeerId)) {
            PairPipelineKey.derivePipelineCode(localAccount.contactId, normalizedPeerId)
        } else null
    }
    val previewKeyBound = remember(localAccount.contactId, localAccount.ed25519PublicHex, normalizedPeerId, pubKey) {
        if (FormatUtils.isValidContactId(normalizedPeerId)) {
            PairPipelineKey.deriveKeyBoundCode(
                localAccount.contactId,
                localAccount.ed25519PublicHex,
                normalizedPeerId,
                pubKey
            )
        } else null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (initial == null) R.string.contacts_add else R.string.contacts_edit))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = contactId,
                    onValueChange = { raw ->
                        if (initial == null) {
                            val (parsedId, parsedPub) = PairPipelineKey.parseContactOrBundle(raw)
                            if (raw.trim().startsWith("privatelink://peer", ignoreCase = true) && parsedId.isNotEmpty()) {
                                contactId = parsedId
                                if (parsedPub.length == 64) pubKey = parsedPub
                            } else {
                                contactId = raw
                            }
                        }
                    },
                    enabled = initial == null,
                    label = { Text(stringResource(R.string.contact_id_label)) },
                    placeholder = { Text("12-digit ID or paste share bundle") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    singleLine = true,
                    modifier = Modifier.testTag("contact_id_input")
                )
                if (previewPipelineCode != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(
                                text = "Shared Pipeline Key: $previewPipelineCode",
                                style = TabularMonoStyle.copy(
                                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = if (previewKeyBound != null) "Key-bound: $previewKeyBound"
                                else "Both phones show this exact same pipeline code.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.contact_name_label)) },
                    singleLine = true,
                    modifier = Modifier.testTag("contact_name_input")
                )
                OutlinedTextField(
                    value = pubKey,
                    onValueChange = { pubKey = it },
                    label = { Text(stringResource(R.string.contact_pubkey_label)) },
                    maxLines = 2
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text(stringResource(R.string.contact_notes)) },
                    maxLines = 2
                )
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { error = onSave(contactId, name, pubKey, note) },
                modifier = Modifier.testTag("save_contact_button")
            ) {
                Text(stringResource(R.string.contact_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
