package com.example.domain

enum class MessageType { TEXT, VOICE, IMAGE, VIDEO, DOCUMENT }
enum class DeliveryStatus { LOCAL_QUEUED, SENDING, SENT, DELIVERED, READ, FAILED }
enum class CallDirection { INCOMING, OUTGOING, MISSED }
enum class CallMediaType { AUDIO, VIDEO, SCREEN_SHARE }
enum class TransferDirection { OUTGOING, INCOMING }
enum class TransferStatus { PAUSED, ACTIVE, VERIFYING, COMPLETED, CANCELLED, FAILED }

data class AccountProfile(
    val contactId: String,
    val displayName: String,
    val ed25519PublicHex: String,
    val x25519PublicHex: String,
    val fingerprintHex: String,
    val createdAt: Long
)

data class PeerContact(
    val contactId: String,
    val displayName: String,
    val ed25519PublicHex: String,
    val x25519PublicHex: String,
    val fingerprintHex: String,
    val privateNote: String,
    val isVerified: Boolean,
    val isOnline: Boolean = false,
    val lastSeenAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis()
)

data class ChatMessage(
    val id: String,
    val peerContactId: String,
    val isOutgoing: Boolean,
    val type: MessageType,
    val body: String,
    val attachmentName: String? = null,
    val attachmentUri: String? = null,
    val attachmentSha256: String? = null,
    val attachmentBytes: Long = 0L,
    val voiceDurationSec: Long = 0L,
    val status: DeliveryStatus,
    val timestamp: Long,
    val encryptedByAesGcm: Boolean = true
)

data class ConversationSummary(
    val contact: PeerContact,
    val lastMessage: ChatMessage?,
    val unreadCount: Int = 0
)

data class CallRecord(
    val id: String,
    val peerContactId: String,
    val peerDisplayName: String,
    val direction: CallDirection,
    val mediaType: CallMediaType,
    val durationSeconds: Long,
    val timestamp: Long,
    val directP2pVerified: Boolean,
    val candidatePairType: String
)

data class FileTransferItem(
    val id: String,
    val peerContactId: String,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val speedBytesPerSec: Long,
    val direction: TransferDirection,
    val status: TransferStatus,
    val sha256Expected: String,
    val sha256Verified: Boolean,
    val updatedAt: Long
) {
    val progress: Float
        get() = if (totalBytes <= 0L) 0f else (transferredBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}
