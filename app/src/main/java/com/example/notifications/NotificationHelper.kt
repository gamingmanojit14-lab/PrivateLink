package com.example.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R

object NotificationHelper {
    const val CHANNEL_CALLS = "privatelink_calls_v1"
    const val CHANNEL_MESSAGES = "privatelink_messages_v1"
    const val CHANNEL_TRANSFERS = "privatelink_transfers_v1"
    const val CHANNEL_SCREEN_SHARE = "privatelink_screenshare_v1"

    const val NOTIF_ID_CALL_SERVICE = 1001
    const val NOTIF_ID_SCREEN_SHARE = 1002
    const val NOTIF_ID_INCOMING_CALL = 1003

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channels = listOf(
            NotificationChannel(
                CHANNEL_CALLS,
                "P2P Calls",
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "Incoming and active peer-to-peer calls" },
            NotificationChannel(
                CHANNEL_MESSAGES,
                "Encrypted Messages",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Direct P2P message alerts" },
            NotificationChannel(
                CHANNEL_TRANSFERS,
                "P2P File Transfers",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Chunked AES-256-GCM file transfer progress" },
            NotificationChannel(
                CHANNEL_SCREEN_SHARE,
                "Screen Sharing",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Active MediaProjection screen share session" }
        )
        channels.forEach { nm.createNotificationChannel(it) }
    }

    fun buildActiveCallNotification(context: Context, peerName: String) =
        NotificationCompat.Builder(context, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(peerName)
            .setContentText("Direct P2P call active (DTLS-SRTP)")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(openAppIntent(context))
            .build()

    fun buildScreenShareNotification(context: Context) =
        NotificationCompat.Builder(context, CHANNEL_SCREEN_SHARE)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("PrivateLink Screen Share")
            .setContentText("Streaming display directly over WebRTC P2P")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent(context))
            .build()

    fun buildIncomingCallFullScreenNotification(context: Context, peerName: String) =
        NotificationCompat.Builder(context, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Incoming P2P call")
            .setContentText(peerName)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setFullScreenIntent(openAppIntent(context), true)
            .build()

    private fun openAppIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Honest status check: payload-free FCM wakeup requires google-services.json FCM keys. */
    fun isFcmConfigured(): Boolean = false
}
