package com.example.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface LocalAccountDao {
    @Query("SELECT * FROM local_account LIMIT 1")
    fun observeAccount(): Flow<LocalAccountEntity?>

    @Query("SELECT * FROM local_account LIMIT 1")
    suspend fun getAccount(): LocalAccountEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveAccount(account: LocalAccountEntity)

    @Query("DELETE FROM local_account")
    suspend fun clearAccount()
}

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts ORDER BY displayName ASC")
    fun observeAllContacts(): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts ORDER BY displayName ASC")
    suspend fun getAllContactsSnapshot(): List<ContactEntity>

    @Query("SELECT * FROM contacts WHERE contactId = :id LIMIT 1")
    suspend fun getById(id: String): ContactEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(contact: ContactEntity)

    @Query("DELETE FROM contacts WHERE contactId = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM contacts")
    suspend fun deleteAll()
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE peerContactId = :peerId ORDER BY timestamp ASC")
    fun observeMessagesForPeer(peerId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages ORDER BY timestamp DESC")
    fun observeAllMessages(): Flow<List<MessageEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(message: MessageEntity)

    @Query("UPDATE messages SET deliveryStatus = :status WHERE id = :id")
    suspend fun updateStatus(id: String, status: String)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM messages WHERE peerContactId = :peerId")
    suspend fun deleteForPeer(peerId: String)

    @Query("DELETE FROM messages")
    suspend fun deleteAll()
}

@Dao
interface CallRecordDao {
    @Query("SELECT * FROM call_records ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<CallRecordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: CallRecordEntity)

    @Query("DELETE FROM call_records WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM call_records")
    suspend fun deleteAll()
}

@Dao
interface FileTransferDao {
    @Query("SELECT * FROM file_transfers ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<FileTransferEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: FileTransferEntity)

    @Query("DELETE FROM file_transfers WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM file_transfers")
    suspend fun deleteAll()
}

@Dao
interface ContactRequestDao {
    @Query("SELECT * FROM contact_requests ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ContactRequestEntity>>

    @Query("SELECT * FROM contact_requests WHERE peerContactId = :peerId LIMIT 1")
    suspend fun getByPeerId(peerId: String): ContactRequestEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(request: ContactRequestEntity)

    @Query("DELETE FROM contact_requests WHERE peerContactId = :peerId")
    suspend fun deleteForPeer(peerId: String)

    @Query("DELETE FROM contact_requests")
    suspend fun deleteAll()
}

@Dao
interface CommunicationRequestDao {
    @Query("SELECT * FROM communication_requests ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<CommunicationRequestEntity>>

    @Query("SELECT * FROM communication_requests WHERE requestId = :requestId LIMIT 1")
    suspend fun getById(requestId: String): CommunicationRequestEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(request: CommunicationRequestEntity)

    @Query("UPDATE communication_requests SET status = :status, updatedAt = :updatedAt WHERE requestId = :requestId")
    suspend fun updateStatus(requestId: String, status: String, updatedAt: Long)

    @Query("DELETE FROM communication_requests")
    suspend fun deleteAll()
}

@Dao
interface PendingSyncEventDao {
    @Query("SELECT * FROM sync_outbox ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<PendingSyncEventEntity>>

    @Query("SELECT * FROM sync_outbox WHERE nextRetryAt <= :nowMillis ORDER BY createdAt ASC LIMIT 50")
    suspend fun getDueEvents(nowMillis: Long): List<PendingSyncEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(event: PendingSyncEventEntity)

    @Query("DELETE FROM sync_outbox WHERE eventId = :eventId")
    suspend fun deleteById(eventId: String)

    @Query("DELETE FROM sync_outbox")
    suspend fun deleteAll()
}

@Dao
interface DeviceSyncStateDao {
    @Query("SELECT * FROM device_sync_state WHERE id = 1 LIMIT 1")
    fun observeState(): Flow<DeviceSyncStateEntity?>

    @Query("SELECT * FROM device_sync_state WHERE id = 1 LIMIT 1")
    suspend fun getState(): DeviceSyncStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: DeviceSyncStateEntity)

    @Query("DELETE FROM device_sync_state")
    suspend fun clear()
}
