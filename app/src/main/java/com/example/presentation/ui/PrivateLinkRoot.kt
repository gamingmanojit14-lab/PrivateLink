package com.example.presentation.ui

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.AppLanguage
import com.example.core.ThemeMode
import com.example.domain.CallMediaType
import com.example.domain.PeerContact
import com.example.presentation.ActiveCallUiState
import com.example.presentation.PrivateLinkViewModel
import com.example.ui.theme.PrivateLinkTheme
import java.util.Locale

/**
 * Wraps the Activity context so [LocalContext.current] keeps the Activity wrapper chain intact
 * (required for permission launchers, pickers, dialogs, and PiP) while serving localized strings.
 */
private class LocalizedContextWrapper(
    base: Context,
    private val localized: Context
) : ContextWrapper(base) {
    override fun getResources(): Resources = localized.resources
    override fun getAssets(): AssetManager = localized.assets
}

private enum class MainTab(
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
) {
    CHATS(R.string.nav_chats, Icons.Rounded.ChatBubble, Icons.Outlined.ChatBubbleOutline, "nav_chats"),
    CALLS(R.string.nav_calls, Icons.Rounded.Call, Icons.Outlined.Call, "nav_calls"),
    CONTACTS(R.string.nav_contacts, Icons.Rounded.Contacts, Icons.Outlined.Contacts, "nav_contacts"),
    STATUS(R.string.nav_status, Icons.Rounded.Shield, Icons.Outlined.Shield, "nav_status"),
    SETTINGS(R.string.nav_settings, Icons.Rounded.Settings, Icons.Outlined.Settings, "nav_settings")
}

private sealed class SubScreen {
    data object None : SubScreen()
    data class ChatDetail(val contact: PeerContact) : SubScreen()
    data class ContactDetail(val contact: PeerContact) : SubScreen()
    data object FileTransfers : SubScreen()
}

@Composable
fun PrivateLinkRoot(
    viewModel: PrivateLinkViewModel,
    onRequestPip: () -> Unit
) {
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val account by viewModel.activeAccount.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val callHistory by viewModel.callHistory.collectAsStateWithLifecycle()
    val fileTransfers by viewModel.fileTransfers.collectAsStateWithLifecycle()
    val diagnostics by viewModel.diagnostics.collectAsStateWithLifecycle()
    val onboardingState by viewModel.onboardingState.collectAsStateWithLifecycle()
    val activeCall by viewModel.activeCall.collectAsStateWithLifecycle()
    val pairingToken by viewModel.activePairingToken.collectAsStateWithLifecycle()
    val keyEpoch by viewModel.keyEpoch.collectAsStateWithLifecycle()
    val lastHealthCheck by viewModel.lastHealthCheck.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val localVideoTrack by viewModel.localVideoTrack.collectAsStateWithLifecycle()
    val remoteVideoTrack by viewModel.remoteVideoTrack.collectAsStateWithLifecycle()
    val contactRequests by viewModel.contactRequests.collectAsStateWithLifecycle()
    val syncStatus by viewModel.syncStatus.collectAsStateWithLifecycle()
    val incomingCommRequest by viewModel.incomingCommRequest.collectAsStateWithLifecycle()
    val notice by viewModel.transientNotice.collectAsStateWithLifecycle()

    val isDark = when (prefs.themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val isBengali = prefs.language == AppLanguage.BENGALI

    // Live in-app locale switching for English / Bengali (বাংলা) while preserving Activity Context.
    val baseContext = LocalContext.current
    val localizedContext = remember(baseContext, prefs.language) {
        val locale = Locale.forLanguageTag(prefs.language.code)
        Locale.setDefault(locale)
        val config = Configuration(baseContext.resources.configuration)
        config.setLocale(locale)
        val configCtx = baseContext.createConfigurationContext(config)
        LocalizedContextWrapper(baseContext, configCtx)
    }

    var pendingCallAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val callPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(baseContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            pendingCallAction?.invoke()
        } else {
            viewModel.showNotice("Microphone permission is required for P2P calls.")
        }
        pendingCallAction = null
    }

    fun runWithCallPermissions(mediaType: CallMediaType, action: () -> Unit) {
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(baseContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (mediaType == CallMediaType.VIDEO &&
                ContextCompat.checkSelfPermission(baseContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.CAMERA)
            }
        }
        if (needed.isEmpty()) {
            action()
        } else {
            pendingCallAction = action
            callPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(notice) {
        notice?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearNotice()
        }
    }

    CompositionLocalProvider(LocalContext provides localizedContext) {
        PrivateLinkTheme(darkTheme = isDark, isBengali = isBengali) {
            if (account == null) {
                OnboardingScreen(
                    state = onboardingState,
                    currentLanguage = prefs.language,
                    onToggleLanguage = viewModel::setLanguage,
                    onGenerateBundle = viewModel::generateAccountPreview,
                    onConfirmCreate = viewModel::confirmCreateAccount,
                    onSignIn = viewModel::signInWithSecret,
                    onRecover = viewModel::recoverAccount,
                    onApprovePairToken = viewModel::approvePairingTokenOnDevice,
                    onClearError = viewModel::clearOnboardingError
                )
            } else {
                val activeAcct = account!!
                var currentTab by remember { mutableStateOf(MainTab.CHATS) }
                var subScreen by remember { mutableStateOf<SubScreen>(SubScreen.None) }
                var showQrDialog by remember { mutableStateOf(false) }

                val callState = activeCall
                val commReq = incomingCommRequest
                if (commReq != null && callState is ActiveCallUiState.Idle) {
                    CommunicationRequestOverlay(
                        request = commReq,
                        onAccept = { viewModel.respondCommunicationRequest(commReq.requestId, accept = true) },
                        onReject = { viewModel.respondCommunicationRequest(commReq.requestId, accept = false) }
                    )
                } else if (callState is ActiveCallUiState.Incoming) {
                    IncomingCallOverlay(
                        call = callState,
                        onAccept = {
                            runWithCallPermissions(callState.mediaType) {
                                viewModel.acceptIncomingCall()
                            }
                        },
                        onReject = viewModel::rejectIncomingCall
                    )
                } else if (callState is ActiveCallUiState.OutgoingOrActive) {
                    ActiveCallOverlay(
                        call = callState,
                        diagnostics = diagnostics,
                        localVideoTrack = localVideoTrack,
                        remoteVideoTrack = remoteVideoTrack,
                        eglBaseContext = remember(viewModel) { viewModel.getOrCreateEglBaseContext() },
                        onToggleMute = viewModel::toggleCallMute,
                        onToggleSpeaker = viewModel::toggleCallSpeaker,
                        onToggleBluetooth = viewModel::toggleCallBluetooth,
                        onToggleVideo = viewModel::toggleCallVideo,
                        onFlipCamera = viewModel::flipCallCamera,
                        onToggleScreenShare = viewModel::toggleScreenShare,
                        onSendTestPing = viewModel::sendDataChannelTestPing,
                        onRequestPip = onRequestPip,
                        onEndCall = viewModel::endActiveCall
                    )
                } else {
                    when (val sub = subScreen) {
                        is SubScreen.ChatDetail -> {
                            val liveContact = contacts.firstOrNull { it.contactId == sub.contact.contactId } ?: sub.contact
                            val peerMessages by viewModel.messagesForPeer(liveContact.contactId)
                                .collectAsStateWithLifecycle(initialValue = emptyList())
                            ChatDetailScreen(
                                localContactId = activeAcct.contactId,
                                dataChannelState = diagnostics.dataChannelState,
                                contact = liveContact,
                                messages = peerMessages,
                                onBack = { subScreen = SubScreen.None },
                                onSendText = { viewModel.sendTextMessage(liveContact.contactId, it) },
                                onSendMedia = { uri, type ->
                                    viewModel.sendAttachment(baseContext, liveContact.contactId, uri, type)
                                },
                                onSaveVoiceNote = { path, dur ->
                                    viewModel.saveVoiceNote(liveContact.contactId, path, dur)
                                },
                                onDeleteMessage = viewModel::deleteMessage,
                                onStartCall = { type ->
                                    runWithCallPermissions(type) {
                                        viewModel.startCall(liveContact, type)
                                    }
                                },
                                onOpenContactDetails = { subScreen = SubScreen.ContactDetail(liveContact) },
                                onShowNotice = viewModel::showNotice
                            )
                        }

                        is SubScreen.ContactDetail -> {
                            val liveContact = contacts.firstOrNull { it.contactId == sub.contact.contactId } ?: sub.contact
                            ContactDetailScreen(
                                localAccount = activeAcct,
                                contact = liveContact,
                                onBack = { subScreen = SubScreen.None },
                                onOpenChat = { subScreen = SubScreen.ChatDetail(liveContact) },
                                onStartCall = { type ->
                                    runWithCallPermissions(type) {
                                        viewModel.startCall(liveContact, type)
                                    }
                                },
                                onToggleVerified = { viewModel.toggleContactVerified(liveContact) },
                                onSaveEdit = { id, name, pub, note, ver ->
                                    viewModel.saveContact(id, name, pub, note, ver)
                                },
                                onDelete = {
                                    viewModel.deleteContact(liveContact.contactId)
                                    subScreen = SubScreen.None
                                },
                                onShowNotice = viewModel::showNotice,
                                onSendContactRequest = {
                                    viewModel.sendContactRequest(liveContact.contactId, liveContact.displayName)
                                },
                                onDismissKeyMismatchWarning = {
                                    viewModel.dismissKeyMismatchWarning(liveContact)
                                }
                            )
                        }

                        SubScreen.FileTransfers -> {
                            FileTransfersScreen(
                                transfers = fileTransfers,
                                onBack = { subScreen = SubScreen.None },
                                onTogglePause = viewModel::toggleTransferPause,
                                onCancel = viewModel::cancelTransfer
                            )
                        }

                        SubScreen.None -> {
                            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                val useRail = maxWidth >= 600.dp
                                val signalingConfigured = prefs.signalingServerUrl.isNotBlank()

                                Scaffold(
                                    snackbarHost = { SnackbarHost(snackbarHostState) },
                                    bottomBar = {
                                        if (!useRail) {
                                            NavigationBar {
                                                MainTab.entries.forEach { tab ->
                                                    val selected = currentTab == tab
                                                    NavigationBarItem(
                                                        selected = selected,
                                                        onClick = { currentTab = tab },
                                                        icon = {
                                                            Icon(
                                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                                contentDescription = stringResource(tab.labelRes)
                                                            )
                                                        },
                                                        label = { Text(stringResource(tab.labelRes), maxLines = 1) },
                                                        modifier = Modifier.testTag(tab.tag)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                ) { innerPadding ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(innerPadding)
                                    ) {
                                        if (useRail) {
                                            NavigationRail(modifier = Modifier.fillMaxHeight()) {
                                                MainTab.entries.forEach { tab ->
                                                    val selected = currentTab == tab
                                                    NavigationRailItem(
                                                        selected = selected,
                                                        onClick = { currentTab = tab },
                                                        icon = {
                                                            Icon(
                                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                                contentDescription = stringResource(tab.labelRes)
                                                            )
                                                        },
                                                        label = { Text(stringResource(tab.labelRes), maxLines = 1) },
                                                        modifier = Modifier.testTag(tab.tag)
                                                    )
                                                }
                                            }
                                        }
                                        Box(modifier = Modifier.weight(1f)) {
                                            when (currentTab) {
                                                MainTab.CHATS -> ChatsListScreen(
                                                    conversations = conversations,
                                                    signalingConfigured = signalingConfigured,
                                                    onOpenChat = { subScreen = SubScreen.ChatDetail(it) },
                                                    onNewChatClick = { currentTab = MainTab.CONTACTS },
                                                    onOpenStatus = { currentTab = MainTab.STATUS }
                                                )

                                                MainTab.CALLS -> CallsScreen(
                                                    callHistory = callHistory,
                                                    signalingConfigured = signalingConfigured,
                                                    onDeleteRecord = viewModel::deleteCallRecord,
                                                    onOpenStatus = { currentTab = MainTab.STATUS }
                                                )

                                                MainTab.CONTACTS -> ContactsScreen(
                                                    localAccount = activeAcct,
                                                    contacts = contacts,
                                                    contactRequests = contactRequests,
                                                    onOpenContact = { subScreen = SubScreen.ContactDetail(it) },
                                                    onSaveContact = viewModel::saveContact,
                                                    onAcceptContactRequest = { viewModel.respondContactRequest(it, accept = true) },
                                                    onRejectContactRequest = { viewModel.respondContactRequest(it, accept = false) },
                                                    onRefreshPresence = viewModel::refreshAllContactsPresence
                                                )

                                                MainTab.STATUS -> StatusDiagnosticsScreen(
                                                    account = activeAcct,
                                                    diagnostics = diagnostics,
                                                    signalingUrl = viewModel.signalingServerUrl,
                                                    lastHealthCheck = lastHealthCheck,
                                                    telemetry = telemetry,
                                                    keystoreCapabilities = viewModel.keystoreCapabilities,
                                                    keyEpoch = keyEpoch,
                                                    onShowQrPairing = {
                                                        viewModel.issueNewPairingToken()
                                                        showQrDialog = true
                                                    },
                                                    onOpenTransfers = { subScreen = SubScreen.FileTransfers },
                                                    onCheckHealth = viewModel::checkServerHealth,
                                                    onReconnectSignaling = viewModel::forceReconnectSignaling,
                                                    onIceRestart = viewModel::triggerIceRestart,
                                                    onSendTestPing = viewModel::sendDataChannelTestPing,
                                                    onShowNotice = viewModel::showNotice,
                                                    syncStatus = syncStatus,
                                                    onSyncRecoverNow = { viewModel.triggerSyncAndRecovery(sendDirectly = false) }
                                                )

                                                MainTab.SETTINGS -> SettingsScreen(
                                                    preferences = prefs,
                                                    keyEpoch = keyEpoch,
                                                    onSelectLanguage = viewModel::setLanguage,
                                                    onSelectTheme = viewModel::setThemeMode,
                                                    onRotateKeys = viewModel::rotateSessionKeys,
                                                    onOpenQrPairing = {
                                                        viewModel.issueNewPairingToken()
                                                        showQrDialog = true
                                                    },
                                                    onClearLocalData = viewModel::lockAndClearLocalData
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (showQrDialog && pairingToken != null) {
                        QrPairingDialog(
                            token = pairingToken!!,
                            onRegenerate = { viewModel.issueNewPairingToken() },
                            onCopied = { viewModel.showNotice("Pairing token copied") },
                            onDismiss = { showQrDialog = false }
                        )
                    }
                }
            }
        }
    }
}
