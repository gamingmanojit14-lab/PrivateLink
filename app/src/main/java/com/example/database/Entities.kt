package com.example.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "local_account")
data class LocalAccountEntity(
    @PrimaryKey val contactId: String,
    val displayName: String,
    val ed25519PublicHex: String,
    val x25519PublicHex: String,
    val encryptedEd25519Private: String,   // AES-256-GCM Keystore-wrapped
    val encryptedX25519Private: String,    // AES-256-GCM Keystore-wrapped
    val encryptedAuthVerifier: String,     // AES-256-GCM wrapped SHA-256 hash (never raw secret)
    val encryptedRecoveryVerifier: String, // AES-256-GCM wrapped SHA-256 hash (never raw secret)
    val fingerprintHex: String,
    val createdAt: Long
)

@Entity(tableName = "contacts")
data class ContactEntity(
    @PrimaryKey val contactId: String,
    val displayName: String,
    val ed25519PublicHex: String,
    val x25519PublicHex: String,
    val fingerprintHex: String,
    val encryptedPrivateNote: String,
    val isVerified: Boolean,
    val lastSeenAt: Long,
    val createdAt: Long
)

@Entity(
    tableName = "messages",
    indices = [Index(value = ["peerContactId", "timestamp"])]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val peerContactId: String,
    val isOutgoing: Boolean,
    val messageType: String,
    val encryptedBody: String,             // AES-256-GCM Keystore-wrapped at rest
    val attachmentName: String?,
    val attachmentUri: String?,
    val attachmentSha256: String?,
    val attachmentBytes: Long,
    val voiceDurationSec: Long,
    val deliveryStatus: String,
    val timestamp: Long
)

@Entity(
    tableName = "call_records",
    indices = [Index(value = ["timestamp"])]
)
data class CallRecordEntity(
    @PrimaryKey val id: String,
    val peerContactId: String,
    val peerDisplayName: String,
    val direction: String,
    val mediaType: String,
    val durationSeconds: Long,
    val timestamp: Long,
    val directP2pVerified: Boolean,
    val candidatePairType: String
)

@Entity(
    tableName = "file_transfers",
    indices = [Index(value = ["updatedAt"])]
)
data class FileTransferEntity(
    @PrimaryKey val id: String,
    val peerContactId: String,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val speedBytesPerSec: Long,
    val direction: String,
    val status: String,
    val sha256Expected: String,
    val sha256Verified: Boolean,
    val updatedAt: Long
)
