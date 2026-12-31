package com.example.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        LocalAccountEntity::class,
        ContactEntity::class,
        MessageEntity::class,
        CallRecordEntity::class,
        FileTransferEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class PrivateLinkDatabase : RoomDatabase() {
    abstract fun accountDao(): LocalAccountDao
    abstract fun contactDao(): ContactDao
    abstract fun messageDao(): MessageDao
    abstract fun callRecordDao(): CallRecordDao
    abstract fun fileTransferDao(): FileTransferDao

    companion object {
        private const val DB_NAME = "privatelink_local_encrypted.db"

        @Volatile
        private var instance: PrivateLinkDatabase? = null

        fun getInstance(context: Context): PrivateLinkDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PrivateLinkDatabase::class.java,
                    DB_NAME
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
    }
}
