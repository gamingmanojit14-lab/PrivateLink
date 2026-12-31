package com.example.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        LocalAccountEntity::class,
        ContactEntity::class,
        MessageEntity::class,
        CallRecordEntity::class,
        FileTransferEntity::class,
        ContactRequestEntity::class,
        CommunicationRequestEntity::class,
        PendingSyncEventEntity::class,
        DeviceSyncStateEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class PrivateLinkDatabase : RoomDatabase() {
    abstract fun accountDao(): LocalAccountDao
    abstract fun contactDao(): ContactDao
    abstract fun messageDao(): MessageDao
    abstract fun callRecordDao(): CallRecordDao
    abstract fun fileTransferDao(): FileTransferDao
    abstract fun contactRequestDao(): ContactRequestDao
    abstract fun communicationRequestDao(): CommunicationRequestDao
    abstract fun pendingSyncEventDao(): PendingSyncEventDao
    abstract fun deviceSyncStateDao(): DeviceSyncStateDao

    companion object {
        private const val DB_NAME = "privatelink_local_encrypted.db"

        /**
         * Preserves ALL existing local user identities, private keys, contacts, and encrypted
         * messages when upgrading from schema v1 -> v2 (no destructive migration!).
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE contacts ADD COLUMN relationshipStatus TEXT NOT NULL DEFAULT 'ACCEPTED'")
                db.execSQL("ALTER TABLE contacts ADD COLUMN keyMismatchWarning INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE contacts ADD COLUMN version INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE contacts ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS contact_requests (
                        requestId TEXT NOT NULL PRIMARY KEY,
                        peerContactId TEXT NOT NULL,
                        peerDisplayName TEXT NOT NULL,
                        peerEd25519SpkiBase64 TEXT NOT NULL,
                        peerEd25519Hex TEXT NOT NULL,
                        peerFingerprintHex TEXT NOT NULL,
                        isIncoming INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        version INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_contact_requests_peerContactId ON contact_requests(peerContactId)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS communication_requests (
                        requestId TEXT NOT NULL PRIMARY KEY,
                        peerContactId TEXT NOT NULL,
                        peerDisplayName TEXT NOT NULL,
                        requestType TEXT NOT NULL,
                        isIncoming INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        expiresAt INTEGER NOT NULL,
                        version INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_communication_requests_peerContactId_status ON communication_requests(peerContactId, status)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS sync_outbox (
                        eventId TEXT NOT NULL PRIMARY KEY,
                        eventType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        retryCount INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL,
                        nextRetryAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_sync_outbox_nextRetryAt ON sync_outbox(nextRetryAt)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS device_sync_state (
                        id INTEGER NOT NULL PRIMARY KEY,
                        deviceId TEXT NOT NULL,
                        lastSyncVersion INTEGER NOT NULL,
                        lastSyncAt INTEGER NOT NULL,
                        lastRecoveryState TEXT NOT NULL,
                        restoredContactsCount INTEGER NOT NULL,
                        keyConflictsCount INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        @Volatile
        private var instance: PrivateLinkDatabase? = null

        fun getInstance(context: Context): PrivateLinkDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PrivateLinkDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
    }
}
