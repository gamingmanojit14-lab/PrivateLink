package com.example.domain

enum class MessageType { TEXT, VOICE, IMAGE, VIDEO, DOCUMENT }
enum class DeliveryStatus { LOCAL_QUEUED, SENDING, SENT, DELIVERED, READ, FAILED }
enum class CallDirection { INCOMING, OUTGOING, MISSED }
enum class CallMediaType { AUDIO, VIDEO, SCREEN_SHARE }
enum class TransferDirection { OUTGOING, INCOMING }
enum class TransferStatus { PAUSED, ACTIVE, VERIFYING, COMPLETED, CANCELLED, FAILED }

enum class ContactRelationshipStatus {
    LOCAL_ONLY,
    PENDING_OUT,
    PENDING_IN,
    ACCEPTED,
    REJECTED,
    BLOCKED
}

enum class CommunicationRequestType(val wireName: String) {
    CHAT("chat"),
    AUDIO("audio"),
    VIDEO("video"),
    MEDIA_TRANSFER("media_transfer");

    companion object {
        fun fromWireName(raw: String?): CommunicationRequestType =
            entries.firstOrNull { it.wireName.equals(raw, ignoreCase = true) } ?: AUDIO
    }
}

enum class CommunicationRequestStatus {
    PENDING,
    ACCEPTED,
    REJECTED,
    EXPIRED,
    ENDED
}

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
    val createdAt: Long = System.currentTimeMillis(),
    val relationshipStatus: ContactRelationshipStatus = ContactRelationshipStatus.ACCEPTED,
    val keyMismatchWarning: Boolean = false,
    val version: Long = 1L,
    val updatedAt: Long = createdAt
)

data class ContactRequestItem(
    val requestId: String,
    val peerContactId: String,
    val peerDisplayName: String,
    val peerEd25519SpkiBase64: String,
    val peerEd25519Hex: String,
    val peerFingerprintHex: String,
    val isIncoming: Boolean,
    val status: ContactRelationshipStatus,
    val version: Long = 1L,
    val updatedAt: Long = System.currentTimeMillis()
)

data class CommunicationRequestItem(
    val requestId: String,
    val peerContactId: String,
    val peerDisplayName: String,
    val type: CommunicationRequestType,
    val isIncoming: Boolean,
    val status: CommunicationRequestStatus,
    val expiresAt: Long,
    val version: Long = 1L,
    val updatedAt: Long = System.currentTimeMillis()
)

data class SyncRecoveryStatus(
    val deviceId: String = "",
    val lastSyncVersion: Long = 0L,
    val lastSyncAtMillis: Long = 0L,
    val lastRecoveryState: String = "IDLE",
    val restoredContactsCount: Int = 0,
    val pendingOutboxCount: Int = 0,
    val keyConflictsCount: Int = 0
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
