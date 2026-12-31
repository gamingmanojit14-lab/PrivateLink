package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.PrivateLinkRepository
import com.example.data.RemoteSyncContactRecord
import com.example.database.PrivateLinkDatabase
import com.example.domain.CommunicationRequestItem
import com.example.domain.CommunicationRequestStatus
import com.example.domain.CommunicationRequestType
import com.example.domain.ContactRelationshipStatus
import com.example.security.AndroidKeystoreVault
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SelfRecoveryAndPermissionTest {

    private lateinit var context: Context
    private lateinit var db: PrivateLinkDatabase
    private lateinit var repo: PrivateLinkRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, PrivateLinkDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = PrivateLinkRepository(
            accountDao = db.accountDao(),
            contactDao = db.contactDao(),
            messageDao = db.messageDao(),
            callRecordDao = db.callRecordDao(),
            fileTransferDao = db.fileTransferDao(),
            contactRequestDao = db.contactRequestDao(),
            communicationRequestDao = db.communicationRequestDao(),
            pendingSyncEventDao = db.pendingSyncEventDao(),
            deviceSyncStateDao = db.deviceSyncStateDao(),
            vault = object : AndroidKeystoreVault(context) {
                private val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                override fun encryptString(value: String, aad: String): String {
                    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
                    cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                    val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
                    val ivAndCt = cipher.iv + ct
                    return "enc:v1:" + android.util.Base64.encodeToString(ivAndCt, android.util.Base64.NO_WRAP)
                }

                override fun decryptString(encoded: String, aad: String): String {
                    if (!encoded.startsWith("enc:v1:")) return encoded
                    val raw = android.util.Base64.decode(encoded.removePrefix("enc:v1:"), android.util.Base64.NO_WRAP)
                    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        javax.crypto.Cipher.DECRYPT_MODE,
                        key,
                        javax.crypto.spec.GCMParameterSpec(128, raw.copyOfRange(0, 12))
                    )
                    cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                    return String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
                }
            }
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun migration1To2_preservesExistingAccountContactsAndMessages() {
        val dbFile: File = context.getDatabasePath("migration_test_v1.db")
        if (dbFile.exists()) dbFile.delete()
        dbFile.parentFile?.mkdirs()

        val rawV1 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        rawV1.version = 1
        rawV1.execSQL(
            """
            CREATE TABLE local_account (
                contactId TEXT NOT NULL PRIMARY KEY,
                displayName TEXT NOT NULL,
                ed25519PublicHex TEXT NOT NULL,
                x25519PublicHex TEXT NOT NULL,
                encryptedEd25519Private TEXT NOT NULL,
                encryptedX25519Private TEXT NOT NULL,
                encryptedAuthVerifier TEXT NOT NULL,
                encryptedRecoveryVerifier TEXT NOT NULL,
                fingerprintHex TEXT NOT NULL,
                createdAt INTEGER NOT NULL
            )
            """.trimIndent()
        )
        rawV1.execSQL(
            """
            CREATE TABLE contacts (
                contactId TEXT NOT NULL PRIMARY KEY,
                displayName TEXT NOT NULL,
                ed25519PublicHex TEXT NOT NULL,
                x25519PublicHex TEXT NOT NULL,
                fingerprintHex TEXT NOT NULL,
                encryptedPrivateNote TEXT NOT NULL,
                isVerified INTEGER NOT NULL,
                lastSeenAt INTEGER NOT NULL,
                createdAt INTEGER NOT NULL
            )
            """.trimIndent()
        )
        rawV1.execSQL(
            """
            CREATE TABLE messages (
                id TEXT NOT NULL PRIMARY KEY,
                peerContactId TEXT NOT NULL,
                isOutgoing INTEGER NOT NULL,
                messageType TEXT NOT NULL,
                encryptedBody TEXT NOT NULL,
                attachmentName TEXT,
                attachmentUri TEXT,
                attachmentSha256 TEXT,
                attachmentBytes INTEGER NOT NULL,
                voiceDurationSec INTEGER NOT NULL,
                deliveryStatus TEXT NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
        rawV1.execSQL("CREATE INDEX index_messages_peerContactId_timestamp ON messages(peerContactId, timestamp)")
        rawV1.execSQL(
            """
            CREATE TABLE call_records (
                id TEXT NOT NULL PRIMARY KEY,
                peerContactId TEXT NOT NULL,
                peerDisplayName TEXT NOT NULL,
                direction TEXT NOT NULL,
                mediaType TEXT NOT NULL,
                durationSeconds INTEGER NOT NULL,
                timestamp INTEGER NOT NULL,
                directP2pVerified INTEGER NOT NULL,
                candidatePairType TEXT NOT NULL
            )
            """.trimIndent()
        )
        rawV1.execSQL("CREATE INDEX index_call_records_timestamp ON call_records(timestamp)")
        rawV1.execSQL(
            """
            CREATE TABLE file_transfers (
                id TEXT NOT NULL PRIMARY KEY,
                peerContactId TEXT NOT NULL,
                fileName TEXT NOT NULL,
                totalBytes INTEGER NOT NULL,
                transferredBytes INTEGER NOT NULL,
                speedBytesPerSec INTEGER NOT NULL,
                direction TEXT NOT NULL,
                status TEXT NOT NULL,
                sha256Expected TEXT NOT NULL,
                sha256Verified INTEGER NOT NULL,
                updatedAt INTEGER NOT NULL
            )
            """.trimIndent()
        )
        rawV1.execSQL("CREATE INDEX index_file_transfers_updatedAt ON file_transfers(updatedAt)")

        rawV1.execSQL(
            "INSERT INTO local_account VALUES ('123456789012', 'Alice', 'aa', 'bb', 'enc1', 'enc2', 'enc3', 'enc4', 'fp1', 1000)"
        )
        rawV1.execSQL(
            "INSERT INTO contacts VALUES ('987654321098', 'Bob', '1111111111111111111111111111111111111111111111111111111111111111', '', 'fpBob', '', 1, 2000, 1500)"
        )
        rawV1.execSQL(
            "INSERT INTO messages VALUES ('msg-1', '987654321098', 1, 'TEXT', 'cipher', NULL, NULL, NULL, 0, 0, 'SENT', 3000)"
        )
        rawV1.close()

        val migrated = Room.databaseBuilder(context, PrivateLinkDatabase::class.java, dbFile.name)
            .addMigrations(PrivateLinkDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .build()

        runBlocking {
            val account = migrated.accountDao().getAccount()
            assertNotNull(account)
            assertEquals("123456789012", account?.contactId)

            val bob = migrated.contactDao().getById("987654321098")
            assertNotNull(bob)
            assertEquals("ACCEPTED", bob?.relationshipStatus)
            assertFalse(bob?.keyMismatchWarning ?: true)
            assertEquals(1L, bob?.version)
        }
        migrated.close()
        dbFile.delete()
    }

    @Test
    fun trustCheck_preservesPinnedKeyAndFlagsMismatch() = runBlocking {
        val trustedKey = "a".repeat(64)
        val attackerKey = "b".repeat(64)

        val first = repo.upsertContactWithTrustCheck(
            contactId = "555566667777",
            displayName = "Trusted Peer",
            incomingEd25519Hex = trustedKey,
            incomingFingerprintHex = "FP-TRUSTED",
            version = 1L
        )
        assertFalse(first.keyMismatchDetected)

        val mismatch = repo.upsertContactWithTrustCheck(
            contactId = "555566667777",
            displayName = "Trusted Peer",
            incomingEd25519Hex = attackerKey,
            incomingFingerprintHex = "FP-EVIL",
            version = 2L
        )
        assertTrue(mismatch.preservedTrustedKey)
        assertTrue(mismatch.keyMismatchDetected)

        val saved = db.contactDao().getById("555566667777")
        assertNotNull(saved)
        assertEquals(trustedKey, saved?.ed25519PublicHex)
        assertEquals("FP-TRUSTED", saved?.fingerprintHex)
        assertTrue(saved?.keyMismatchWarning == true)
        assertEquals(2L, saved?.version)
    }

    @Test
    fun applySyncSnapshot_countsConflictsAndUpdatesCheckpoint() = runBlocking {
        val trustedKey = "c".repeat(64)
        val conflictingKey = "d".repeat(64)

        repo.upsertContactWithTrustCheck(
            contactId = "111122223333",
            displayName = "Charlie",
            incomingEd25519Hex = trustedKey,
            version = 1L
        )

        val conflicts = repo.applySyncSnapshot(
            deviceId = "dev-test-1",
            syncVersion = 9L,
            restoredOnServerCount = 2,
            serverConflictsCount = 0,
            remoteContacts = listOf(
                RemoteSyncContactRecord(
                    contactId = "111122223333",
                    displayName = "Charlie",
                    ed25519Hex = conflictingKey,
                    x25519PublicHex = "",
                    fingerprintHex = "FP-NEW",
                    status = ContactRelationshipStatus.ACCEPTED,
                    keyMismatch = false,
                    version = 3L,
                    updatedAt = 5000L
                )
            )
        )
        assertEquals(1, conflicts)
        assertEquals(trustedKey, db.contactDao().getById("111122223333")?.ed25519PublicHex)

        val state = db.deviceSyncStateDao().getState()
        assertNotNull(state)
        assertEquals("dev-test-1", state?.deviceId)
        assertEquals(9L, state?.lastSyncVersion)
        assertEquals(2, state?.restoredContactsCount)
        assertEquals(1, state?.keyConflictsCount)
        assertEquals("SYNCED_WITH_KEY_WARNING", state?.lastRecoveryState)
    }

    @Test
    fun outboxQueue_schedulesRetryBackoffAndRemovesOnAck() = runBlocking {
        repo.enqueueOutboxEvent("ev-1", "contact_request", """{"type":"contact_request"}""")
        val dueNow = repo.getDueOutboxEvents(System.currentTimeMillis())
        assertEquals(1, dueNow.size)

        repo.markOutboxRetry(dueNow.first())
        val dueImmediatelyAfter = repo.getDueOutboxEvents(System.currentTimeMillis())
        assertEquals(0, dueImmediatelyAfter.size)

        repo.removeOutboxEvent("ev-1")
        assertEquals(0, repo.getDueOutboxEvents(System.currentTimeMillis() + 600_000L).size)
    }

    @Test
    fun communicationRequest_marksExpiredCorrectly() = runBlocking {
        val expiredReq = CommunicationRequestItem(
            requestId = "comm-expired",
            peerContactId = "222233334444",
            peerDisplayName = "Dana",
            type = CommunicationRequestType.VIDEO,
            isIncoming = true,
            status = CommunicationRequestStatus.PENDING,
            expiresAt = System.currentTimeMillis() - 10_000L
        )
        repo.upsertCommunicationRequest(expiredReq)
        val stored = repo.getCommunicationRequest("comm-expired")
        assertNotNull(stored)
        assertTrue((stored?.expiresAt ?: 0L) <= System.currentTimeMillis())

        repo.updateCommunicationRequestStatus("comm-expired", CommunicationRequestStatus.EXPIRED)
        assertEquals(
            CommunicationRequestStatus.EXPIRED,
            repo.getCommunicationRequest("comm-expired")?.status
        )
    }
}
