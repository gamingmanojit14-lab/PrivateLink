package com.example.presentation.ui

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.core.FormatUtils
import com.example.domain.CallMediaType
import com.example.domain.ChatMessage
import com.example.security.PairPipelineKey
import com.example.ui.theme.LocalSemanticColors
import com.example.domain.ConversationSummary
import com.example.domain.DeliveryStatus
import com.example.domain.MessageType
import com.example.domain.PeerContact
import com.example.ui.theme.TabularMonoStyle
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatsListScreen(
    conversations: List<ConversationSummary>,
    signalingConfigured: Boolean,
    onOpenChat: (PeerContact) -> Unit,
    onNewChatClick: () -> Unit,
    onOpenStatus: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(conversations, query) {
        if (query.isBlank()) conversations
        else conversations.filter {
            it.contact.displayName.contains(query, ignoreCase = true) ||
                it.contact.contactId.contains(FormatUtils.normalizeContactId(query)) ||
                (it.lastMessage?.body?.contains(query, ignoreCase = true) == true)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.chats_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onNewChatClick,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.testTag("new_chat_fab")
            ) {
                Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.chats_new_chat))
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
            if (!signalingConfigured) {
                item {
                    SignalingGateBanner(onOpenDiagnostics = onOpenStatus)
                }
            }
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.chats_search_hint)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("chats_search_input")
                )
            }
            if (filtered.isEmpty()) {
                item {
                    EmptyStateView(
                        icon = Icons.Outlined.ChatBubbleOutline,
                        title = stringResource(R.string.chats_empty_title),
                        body = stringResource(R.string.chats_empty_body),
                        actionLabel = stringResource(R.string.contacts_add),
                        onAction = onNewChatClick
                    )
                }
            } else {
                items(filtered, key = { it.contact.contactId }) { summary ->
                    ConversationRow(
                        summary = summary,
                        onClick = { onOpenChat(summary.contact) }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                }
            }
        }
    }
}

@Composable
private fun ConversationRow(summary: ConversationSummary, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 4.dp)
            .testTag("conversation_row_${summary.contact.contactId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ContactAvatar(name = summary.contact.displayName, size = 48.dp, verified = summary.contact.isVerified)
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = summary.contact.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                summary.lastMessage?.let {
                    Text(
                        text = FormatUtils.formatTimestampShort(it.timestamp),
                        style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = summary.lastMessage?.body ?: FormatUtils.formatContactId(summary.contact.contactId),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatDetailScreen(
    localContactId: String,
    dataChannelState: String,
    contact: PeerContact,
    messages: List<ChatMessage>,
    onBack: () -> Unit,
    onSendText: (String) -> Unit,
    onSendMedia: (android.net.Uri, MessageType) -> Unit,
    onSaveVoiceNote: (String, Long) -> Unit,
    onDeleteMessage: (String) -> Unit,
    onStartCall: (CallMediaType) -> Unit,
    onOpenContactDetails: () -> Unit,
    onShowNotice: (String) -> Unit
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var draft by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    var isRecording by remember { mutableStateOf(false) }
    var recordingStartMs by remember { mutableLongStateOf(0L) }
    var activeVoiceFile by remember { mutableStateOf<File?>(null) }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }

    val copiedMsg = stringResource(R.string.chat_copied)
    val micNeededMsg = stringResource(R.string.perm_mic_needed)

    DisposableEffect(Unit) {
        onDispose {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            val mime = context.contentResolver.getType(uri).orEmpty()
            val type = if (mime.startsWith("video/")) MessageType.VIDEO else MessageType.IMAGE
            onSendMedia(uri, type)
        }
    }

    val docPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onSendMedia(uri, MessageType.DOCUMENT)
    }

    val startRecording = {
        var createdFile: File? = null
        var createdRecorder: MediaRecorder? = null
        runCatching {
            val file = File(context.cacheDir, "voice_${System.currentTimeMillis()}.m4a")
            createdFile = file
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context)
            else @Suppress("DEPRECATION") MediaRecorder()
            createdRecorder = r
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            activeVoiceFile = file
            recordingStartMs = System.currentTimeMillis()
            isRecording = true
        }.onFailure {
            runCatching { createdRecorder?.release() }
            runCatching { createdFile?.delete() }
            recorder = null
            activeVoiceFile = null
            isRecording = false
            onShowNotice("Microphone recording unavailable on this device.")
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording() else onShowNotice(micNeededMsg)
    }

    val filteredMessages = remember(messages, searchQuery) {
        if (searchQuery.isBlank()) messages
        else messages.filter { it.body.contains(searchQuery, ignoreCase = true) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.onboard_back))
                    }
                },
                title = {
                    Column(modifier = Modifier.clickable(onClick = onOpenContactDetails)) {
                        Text(contact.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                        Text(
                            text = FormatUtils.formatContactId(contact.contactId),
                            style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { searchOpen = !searchOpen }) {
                        Icon(Icons.Outlined.Search, contentDescription = stringResource(R.string.chats_search_hint))
                    }
                    IconButton(
                        onClick = { onStartCall(CallMediaType.AUDIO) },
                        modifier = Modifier.testTag("chat_audio_call_button")
                    ) {
                        Icon(Icons.Rounded.Call, contentDescription = stringResource(R.string.call_audio))
                    }
                    IconButton(
                        onClick = { onStartCall(CallMediaType.VIDEO) },
                        modifier = Modifier.testTag("chat_video_call_button")
                    ) {
                        Icon(Icons.Outlined.Videocam, contentDescription = stringResource(R.string.call_video))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
        ) {
            if (searchOpen) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(stringResource(R.string.chats_search_hint)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            // Shared Pipeline status & quick Connect bar
            val pipelineCode = remember(localContactId, contact.contactId) {
                PairPipelineKey.derivePipelineCode(localContactId, contact.contactId)
            }
            val dcOpen = dataChannelState == "OPEN"
            val semantic = LocalSemanticColors.current
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                shape = RoundedCornerShape(12.dp),
                color = if (dcOpen) semantic.verifiedContainer
                else MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(
                    1.dp,
                    if (dcOpen) semantic.verified.copy(alpha = 0.4f)
                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            Icons.Outlined.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = if (dcOpen) semantic.verified
                            else MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(6.dp))
                        Column {
                            Text(
                                text = "Pipeline: $pipelineCode",
                                style = TabularMonoStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = if (dcOpen) semantic.verified
                                else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (dcOpen) "Direct P2P DataChannel OPEN"
                                else stringResource(R.string.chat_p2p_only_note),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (!dcOpen) {
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { onStartCall(CallMediaType.AUDIO) },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("chat_connect_pipeline_button")
                        ) {
                            Text("Connect", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filteredMessages, key = { it.id }) { msg ->
                    var menuOpen by remember { mutableStateOf(false) }
                    val alignment = if (msg.isOutgoing) Alignment.CenterEnd else Alignment.CenterStart
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = alignment) {
                        Surface(
                            shape = RoundedCornerShape(
                                topStart = 16.dp,
                                topEnd = 16.dp,
                                bottomStart = if (msg.isOutgoing) 16.dp else 4.dp,
                                bottomEnd = if (msg.isOutgoing) 4.dp else 16.dp
                            ),
                            color = if (msg.isOutgoing) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerLowest,
                            border = if (msg.isOutgoing) null
                            else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                            modifier = Modifier
                                .widthIn(max = 300.dp)
                                .combinedClickable(
                                    onClick = {},
                                    onLongClick = { menuOpen = true }
                                )
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                if (msg.type != MessageType.TEXT) {
                                    Text(
                                        text = msg.type.name,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(Modifier.height(2.dp))
                                }
                                Text(
                                    text = msg.body,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (msg.isOutgoing) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurface
                                )
                                msg.attachmentSha256?.take(12)?.let { shortHash ->
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = "SHA-256: $shortHash…",
                                        style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = FormatUtils.formatTimestampShort(msg.timestamp),
                                        style = TabularMonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (msg.isOutgoing) {
                                        val icon = when (msg.status) {
                                            DeliveryStatus.LOCAL_QUEUED -> Icons.Rounded.Schedule
                                            DeliveryStatus.SENT -> Icons.Rounded.Done
                                            else -> Icons.Rounded.DoneAll
                                        }
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = msg.status.name,
                                            modifier = Modifier.size(14.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }
                        }

                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_copy)) },
                                leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null) },
                                onClick = {
                                    clipboard.setText(AnnotatedString(msg.body))
                                    menuOpen = false
                                    onShowNotice(copiedMsg)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_delete)) },
                                leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    onDeleteMessage(msg.id)
                                }
                            )
                        }
                    }
                }
            }

            // Composer bar
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 2.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        }
                    ) {
                        Icon(
                            Icons.Outlined.PhotoLibrary,
                            contentDescription = stringResource(R.string.chat_attach_media)
                        )
                    }
                    IconButton(
                        onClick = { docPicker.launch(arrayOf("*/*")) }
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.InsertDriveFile,
                            contentDescription = stringResource(R.string.chat_attach_file)
                        )
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = { Text(stringResource(R.string.chat_message_hint)) },
                        maxLines = 4,
                        shape = RoundedCornerShape(22.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("chat_message_input")
                    )
                    if (draft.isNotBlank()) {
                        IconButton(
                            onClick = {
                                onSendText(draft)
                                draft = ""
                            },
                            modifier = Modifier.testTag("chat_send_button")
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.Send,
                                contentDescription = stringResource(R.string.chat_send),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    } else {
                        IconButton(
                            onClick = {
                                if (isRecording) {
                                    runCatching { recorder?.stop() }
                                    runCatching { recorder?.release() }
                                    recorder = null
                                    val duration = ((System.currentTimeMillis() - recordingStartMs) / 1000L).coerceAtLeast(1L)
                                    activeVoiceFile?.let { onSaveVoiceNote(it.absolutePath, duration) }
                                    isRecording = false
                                } else {
                                    val granted = ContextCompat.checkSelfPermission(
                                        context, Manifest.permission.RECORD_AUDIO
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (granted) startRecording()
                                    else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                            modifier = Modifier.testTag("chat_voice_button")
                        ) {
                            Icon(
                                imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Outlined.Mic,
                                contentDescription = if (isRecording) stringResource(R.string.chat_stop_voice)
                                else stringResource(R.string.chat_record_voice),
                                tint = if (isRecording) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}
