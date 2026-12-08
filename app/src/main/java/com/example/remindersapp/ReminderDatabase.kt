package com.example.remindersapp

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow

enum class SyncStatus { SYNCED, PENDING_CREATE, PENDING_UPDATE, PENDING_DELETE }

@Entity(tableName = "reminders")
data class ReminderEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val userId: String, // Aislamiento de datos por cuenta autenticada
    val remoteId: String? = null, // ID del documento en Firestore
    val title: String,
    val description: String?,
    val category: String,
    val priority: String,
    val isCompleted: Boolean,
    val createdAt: Long = System.currentTimeMillis(),
    val syncStatus: String = SyncStatus.SYNCED.name
)

@Dao
interface ReminderDao {
    @Query("SELECT * FROM reminders WHERE userId = :userId AND syncStatus != 'PENDING_DELETE' ORDER BY id DESC")
    fun getRemindersByUserFlow(userId: String): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders WHERE id = :id AND userId = :userId")
    suspend fun getReminderById(id: Int, userId: String): ReminderEntity?

    @Query("SELECT * FROM reminders WHERE remoteId = :remoteId AND userId = :userId LIMIT 1")
    suspend fun getReminderByRemoteId(remoteId: String, userId: String): ReminderEntity?

    @Query("SELECT * FROM reminders WHERE userId = :userId AND syncStatus != 'SYNCED'")
    suspend fun getUnsyncedReminders(userId: String): List<ReminderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReminder(reminder: ReminderEntity): Long

    @Update
    suspend fun updateReminder(reminder: ReminderEntity)

    @Delete
    suspend fun deleteReminder(reminder: ReminderEntity)
}

@Database(entities = [ReminderEntity::class], version = 2, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun reminderDao(): ReminderDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "reminders_local_database"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
