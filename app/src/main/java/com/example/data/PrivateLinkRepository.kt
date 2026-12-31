package com.example.data

import com.example.core.FormatUtils.hexToBytes
import com.example.core.FormatUtils.toHex
import com.example.database.CallRecordDao
import com.example.database.CallRecordEntity
import com.example.database.ContactDao
import com.example.database.ContactEntity
import com.example.database.FileTransferDao
import com.example.database.FileTransferEntity
import com.example.database.LocalAccountDao
import com.example.database.LocalAccountEntity
import com.example.database.MessageDao
import com.example.database.MessageEntity
import com.example.domain.AccountProfile
import com.example.domain.CallDirection
import com.example.domain.CallMediaType
import com.example.domain.CallRecord
import com.example.domain.ChatMessage
import com.example.domain.DeliveryStatus
import com.example.domain.FileTransferItem
import com.example.domain.MessageType
import com.example.domain.PeerContact
import com.example.domain.TransferDirection
import com.example.domain.TransferStatus
import com.example.security.AndroidKeystoreVault
import com.example.security.CryptoEngine
import com.example.security.LocalIdentityBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Local-only repository encrypting sensitive secrets and message bodies with
 * Android Keystore AES-256-GCM before persisting to Room.
 */
class PrivateLinkRepository(
    private val accountDao: LocalAccountDao,
    private val contactDao: ContactDao,
    private val messageDao: MessageDao,
    private val callRecordDao: CallRecordDao,
    private val fileTransferDao: FileTransferDao,
    private val vault: AndroidKeystoreVault
) {
    val activeAccount: Flow<AccountProfile?> = accountDao.observeAccount().map { entity ->
        entity?.let {
            AccountProfile(
                contactId = it.contactId,
                displayName = it.displayName,
                ed25519PublicHex = it.ed25519PublicHex,
                x25519PublicHex = it.x25519PublicHex,
                fingerprintHex = it.fingerprintHex,
                createdAt = it.createdAt
            )
        }
    }

    val contacts: Flow<List<PeerContact>> = contactDao.observeAllContacts().map { list ->
        list.map { it.toDomain() }
    }

    val allMessages: Flow<List<ChatMessage>> = messageDao.observeAllMessages().map { list ->
        list.map { it.toDomain() }
    }

    val callHistory: Flow<List<CallRecord>> = callRecordDao.observeAll().map { list ->
        list.map { it.toDomain() }
    }

    val fileTransfers: Flow<List<FileTransferItem>> = fileTransferDao.observeAll().map { list ->
        list.map { it.toDomain() }
    }

    fun observeMessagesForPeer(peerId: String): Flow<List<ChatMessage>> =
        messageDao.observeMessagesForPeer(peerId).map { list -> list.map { it.toDomain() } }

    suspend fun saveNewAccount(bundle: LocalIdentityBundle) = withContext(Dispatchers.IO) {
        val authVerifier = CryptoEngine.sha256(
            ("auth:" + bundle.contactId + ":" + bundle.authSecretHex).toByteArray(Charsets.UTF_8)
        ).toHex()
        val recoveryVerifier = CryptoEngine.sha256(
            ("recover:" + bundle.contactId + ":" + bundle.recoverySecretHex).toByteArray(Charsets.UTF_8)
        ).toHex()

        val entity = LocalAccountEntity(
            contactId = bundle.contactId,
            displayName = bundle.displayName,
            ed25519PublicHex = bundle.ed25519PublicHex,
            x25519PublicHex = bundle.x25519PublicHex,
            encryptedEd25519Private = vault.encryptString(bundle.ed25519PrivateHex, "ed_priv:${bundle.contactId}"),
            encryptedX25519Private = vault.encryptString(bundle.x25519PrivateHex, "x_priv:${bundle.contactId}"),
            encryptedAuthVerifier = vault.encryptString(authVerifier, "auth_v:${bundle.contactId}"),
            encryptedRecoveryVerifier = vault.encryptString(recoveryVerifier, "rec_v:${bundle.contactId}"),
            fingerprintHex = bundle.fingerprintHex,
            createdAt = bundle.createdAt
        )
        accountDao.saveAccount(entity)
    }

    /** Verifies Account Auth Secret locally using constant-time SHA-256 hash comparison. */
    suspend fun verifyAuthSecret(contactId: String, authSecretHex: String): Boolean =
        withContext(Dispatchers.IO) {
            val account = accountDao.getAccount() ?: return@withContext false
            if (account.contactId != contactId) return@withContext false
            val stored = vault.decryptString(account.encryptedAuthVerifier, "auth_v:${account.contactId}")
            val candidate = CryptoEngine.sha256(
                ("auth:$contactId:${authSecretHex.trim().lowercase()}").toByteArray(Charsets.UTF_8)
            ).toHex()
            CryptoEngine.constantTimeEquals(stored.toByteArray(), candidate.toByteArray())
        }

    /** Verifies Recovery Secret locally or creates a fresh device key bundle bound to recovered ID. */
    suspend fun recoverAccount(contactId: String, recoverySecretHex: String, displayName: String): Result<AccountProfile> =
        withContext(Dispatchers.IO) {
            val existing = accountDao.getAccount()
            if (existing != null && existing.contactId == contactId) {
                val stored = vault.decryptString(existing.encryptedRecoveryVerifier, "rec_v:${existing.contactId}")
                val candidate = CryptoEngine.sha256(
                    ("recover:$contactId:${recoverySecretHex.trim().lowercase()}").toByteArray(Charsets.UTF_8)
                ).toHex()
                if (!CryptoEngine.constantTimeEquals(stored.toByteArray(), candidate.toByteArray())) {
                    return@withContext Result.failure(SecurityException("Recovery secret does not match local verifier."))
                }
                return@withContext Result.success(
                    AccountProfile(
                        contactId = existing.contactId,
                        displayName = existing.displayName,
                        ed25519PublicHex = existing.ed25519PublicHex,
                        x25519PublicHex = existing.x25519PublicHex,
                        fingerprintHex = existing.fingerprintHex,
                        createdAt = existing.createdAt
                    )
                )
            }
            // Fresh device recovery: derive deterministic Ed25519 seed via HKDF from recovery secret + contactId
            val ikm = recoverySecretHex.trim().lowercase().hexToBytes()
            val edSeed = CryptoEngine.hkdfSha256(
                ikm = ikm,
                salt = contactId.toByteArray(Charsets.UTF_8),
                info = "privatelink-ed25519-recover-v1".toByteArray(Charsets.UTF_8),
                outputLength = 32
            )
            val edPub = CryptoEngine.deriveEd25519Public(edSeed)
            val derivedId = CryptoEngine.deriveContactIdFromEd25519Spki(edPub)
            val xKeys = CryptoEngine.generateX25519KeyPair()
            val fp = CryptoEngine.identityFingerprintHex(derivedId, edPub)
            val bundle = LocalIdentityBundle(
                contactId = derivedId,
                displayName = displayName.ifBlank { "Recovered Peer" },
                authSecretHex = CryptoEngine.generateRandomSecret(32).toHex(),
                recoverySecretHex = recoverySecretHex.trim().lowercase(),
                ed25519PublicHex = edPub.toHex(),
                ed25519PrivateHex = edSeed.toHex(),
                x25519PublicHex = xKeys.publicKey.toHex(),
                x25519PrivateHex = xKeys.privateKey.toHex(),
                fingerprintHex = fp,
                createdAt = System.currentTimeMillis()
            )
            saveNewAccount(bundle)
            Result.success(
                AccountProfile(
                    contactId = bundle.contactId,
                    displayName = bundle.displayName,
                    ed25519PublicHex = bundle.ed25519PublicHex,
                    x25519PublicHex = bundle.x25519PublicHex,
                    fingerprintHex = bundle.fingerprintHex,
                    createdAt = bundle.createdAt
                )
            )
        }

    /** Returns Pair(serverDerived12DigitUserId, base64DerSpkiEd25519PublicKey) for auth_start. */
    suspend fun getSignalingAuthIdentity(): Pair<String, String>? = withContext(Dispatchers.IO) {
        runCatching {
            val account = accountDao.getAccount() ?: return@runCatching null
            val rawPub = account.ed25519PublicHex.hexToBytes()
            val spkiB64 = CryptoEngine.ed25519PublicKeyToSpkiBase64(rawPub)
            val serverUserId = CryptoEngine.deriveContactIdFromEd25519Spki(rawPub)
            serverUserId to spkiB64
        }.getOrNull()
    }

    /** Signs an Ed25519 server challenge strictly on-device without exposing the private key. */
    suspend fun signAuthChallenge(challenge: ByteArray): ByteArray? = withContext(Dispatchers.IO) {
        val account = accountDao.getAccount() ?: return@withContext null
        val privHex = vault.decryptString(account.encryptedEd25519Private, "ed_priv:${account.contactId}")
        val privBytes = privHex.hexToBytes()
        try {
            CryptoEngine.ed25519Sign(privBytes, challenge)
        } finally {
            privBytes.fill(0)
        }
    }

    suspend fun upsertContact(contact: PeerContact) = withContext(Dispatchers.IO) {
        val fp = if (contact.fingerprintHex.isNotBlank()) {
            contact.fingerprintHex
        } else {
            val keyBytes = runCatching { contact.ed25519PublicHex.hexToBytes() }
                .getOrDefault(contact.contactId.toByteArray(Charsets.UTF_8))
            CryptoEngine.identityFingerprintHex(contact.contactId, keyBytes)
        }
        contactDao.upsert(
            ContactEntity(
                contactId = contact.contactId,
                displayName = contact.displayName.trim(),
                ed25519PublicHex = contact.ed25519PublicHex.trim(),
                x25519PublicHex = contact.x25519PublicHex.trim(),
                fingerprintHex = fp,
                encryptedPrivateNote = vault.encryptString(contact.privateNote, "note:${contact.contactId}"),
                isVerified = contact.isVerified,
                lastSeenAt = contact.lastSeenAt,
                createdAt = contact.createdAt
            )
        )
    }

    suspend fun deleteContact(contactId: String) = withContext(Dispatchers.IO) {
        contactDao.deleteById(contactId)
        messageDao.deleteForPeer(contactId)
    }

    suspend fun saveMessage(message: ChatMessage) = withContext(Dispatchers.IO) {
        messageDao.upsert(
            MessageEntity(
                id = message.id,
                peerContactId = message.peerContactId,
                isOutgoing = message.isOutgoing,
                messageType = message.type.name,
                encryptedBody = vault.encryptString(message.body, "msg:${message.id}"),
                attachmentName = message.attachmentName,
                attachmentUri = message.attachmentUri,
                attachmentSha256 = message.attachmentSha256,
                attachmentBytes = message.attachmentBytes,
                voiceDurationSec = message.voiceDurationSec,
                deliveryStatus = message.status.name,
                timestamp = message.timestamp
            )
        )
    }

    suspend fun updateMessageStatus(id: String, status: DeliveryStatus) = withContext(Dispatchers.IO) {
        messageDao.updateStatus(id, status.name)
    }

    suspend fun deleteMessage(id: String) = withContext(Dispatchers.IO) {
        messageDao.deleteById(id)
    }

    suspend fun recordCall(
        peerContactId: String,
        peerDisplayName: String,
        direction: CallDirection,
        mediaType: CallMediaType,
        durationSeconds: Long,
        directP2pVerified: Boolean,
        candidatePairType: String
    ) = withContext(Dispatchers.IO) {
        callRecordDao.insert(
            CallRecordEntity(
                id = UUID.randomUUID().toString(),
                peerContactId = peerContactId,
                peerDisplayName = peerDisplayName,
                direction = direction.name,
                mediaType = mediaType.name,
                durationSeconds = durationSeconds,
                timestamp = System.currentTimeMillis(),
                directP2pVerified = directP2pVerified,
                candidatePairType = candidatePairType
            )
        )
    }

    suspend fun deleteCallRecord(id: String) = withContext(Dispatchers.IO) {
        callRecordDao.deleteById(id)
    }

    suspend fun upsertTransfer(item: FileTransferItem) = withContext(Dispatchers.IO) {
        fileTransferDao.upsert(
            FileTransferEntity(
                id = item.id,
                peerContactId = item.peerContactId,
                fileName = item.fileName,
                totalBytes = item.totalBytes,
                transferredBytes = item.transferredBytes,
                speedBytesPerSec = item.speedBytesPerSec,
                direction = item.direction.name,
                status = item.status.name,
                sha256Expected = item.sha256Expected,
                sha256Verified = item.sha256Verified,
                updatedAt = item.updatedAt
            )
        )
    }

    suspend fun deleteTransfer(id: String) = withContext(Dispatchers.IO) {
        fileTransferDao.deleteById(id)
    }

    suspend fun wipeLocalAccount() = withContext(Dispatchers.IO) {
        messageDao.deleteAll()
        callRecordDao.deleteAll()
        fileTransferDao.deleteAll()
        contactDao.deleteAll()
        accountDao.clearAccount()
    }

    private fun ContactEntity.toDomain(): PeerContact = PeerContact(
        contactId = contactId,
        displayName = displayName,
        ed25519PublicHex = ed25519PublicHex,
        x25519PublicHex = x25519PublicHex,
        fingerprintHex = fingerprintHex,
        privateNote = runCatching { vault.decryptString(encryptedPrivateNote, "note:$contactId") }.getOrDefault(""),
        isVerified = isVerified,
        lastSeenAt = lastSeenAt,
        createdAt = createdAt
    )

    private fun MessageEntity.toDomain(): ChatMessage = ChatMessage(
        id = id,
        peerContactId = peerContactId,
        isOutgoing = isOutgoing,
        type = runCatching { MessageType.valueOf(messageType) }.getOrDefault(MessageType.TEXT),
        body = runCatching { vault.decryptString(encryptedBody, "msg:$id") }.getOrDefault("[Unable to decrypt]"),
        attachmentName = attachmentName,
        attachmentUri = attachmentUri,
        attachmentSha256 = attachmentSha256,
        attachmentBytes = attachmentBytes,
        voiceDurationSec = voiceDurationSec,
        status = runCatching { DeliveryStatus.valueOf(deliveryStatus) }.getOrDefault(DeliveryStatus.LOCAL_QUEUED),
        timestamp = timestamp,
        encryptedByAesGcm = encryptedBody.startsWith("enc:v1:")
    )

    private fun CallRecordEntity.toDomain(): CallRecord = CallRecord(
        id = id,
        peerContactId = peerContactId,
        peerDisplayName = peerDisplayName,
        direction = runCatching { CallDirection.valueOf(direction) }.getOrDefault(CallDirection.OUTGOING),
        mediaType = runCatching { CallMediaType.valueOf(mediaType) }.getOrDefault(CallMediaType.AUDIO),
        durationSeconds = durationSeconds,
        timestamp = timestamp,
        directP2pVerified = directP2pVerified,
        candidatePairType = candidatePairType
    )

    private fun FileTransferEntity.toDomain(): FileTransferItem = FileTransferItem(
        id = id,
        peerContactId = peerContactId,
        fileName = fileName,
        totalBytes = totalBytes,
        transferredBytes = transferredBytes,
        speedBytesPerSec = speedBytesPerSec,
        direction = runCatching { TransferDirection.valueOf(direction) }.getOrDefault(TransferDirection.OUTGOING),
        status = runCatching { TransferStatus.valueOf(status) }.getOrDefault(TransferStatus.PAUSED),
        sha256Expected = sha256Expected,
        sha256Verified = sha256Verified,
        updatedAt = updatedAt
    )
}
