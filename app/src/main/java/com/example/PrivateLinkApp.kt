package com.example

import android.app.Application
import android.content.Context
import com.example.calling.CallAudioManager
import com.example.core.PreferencesStore
import com.example.data.PrivateLinkRepository
import com.example.database.PrivateLinkDatabase
import com.example.filetransfer.ChunkedFileTransferEngine
import com.example.notifications.NotificationHelper
import com.example.security.AndroidKeystoreVault
import com.example.security.QrPairingManager
import com.example.signaling.RenderWebSocketSignalingClient
import com.example.signaling.SignalingClient
import com.example.sync.SyncRecoveryWorker
import com.example.webrtc.PrivateLinkWebRtcEngine

class PrivateLinkContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val preferencesStore = PreferencesStore(appContext)
    val keystoreVault = AndroidKeystoreVault(appContext)
    val qrPairingManager = QrPairingManager()
    val database: PrivateLinkDatabase = PrivateLinkDatabase.getInstance(appContext)
    val repository = PrivateLinkRepository(
        accountDao = database.accountDao(),
        contactDao = database.contactDao(),
        messageDao = database.messageDao(),
        callRecordDao = database.callRecordDao(),
        fileTransferDao = database.fileTransferDao(),
        contactRequestDao = database.contactRequestDao(),
        communicationRequestDao = database.communicationRequestDao(),
        pendingSyncEventDao = database.pendingSyncEventDao(),
        deviceSyncStateDao = database.deviceSyncStateDao(),
        vault = keystoreVault
    )

    val signalingClient: SignalingClient = RenderWebSocketSignalingClient()
    val webRtcEngine = PrivateLinkWebRtcEngine(appContext)
    val callAudioManager = CallAudioManager(appContext)
    val fileTransferEngine = ChunkedFileTransferEngine()
}

class PrivateLinkApp : Application() {
    lateinit var container: PrivateLinkContainer
        private set

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        container = PrivateLinkContainer(this)
        SyncRecoveryWorker.schedulePeriodic(this)
    }
}
