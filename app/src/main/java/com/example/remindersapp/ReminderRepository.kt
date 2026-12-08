package com.example.remindersapp

import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

fun ReminderEntity.toDomain(): Reminder {
    return Reminder(
        id = this.id,
        title = this.title,
        category = this.category,
        priority = try { Priority.valueOf(this.priority) } catch (e: Exception) { Priority.MEDIUM },
        status = if (this.isCompleted) ReminderStatus.Completed else ReminderStatus.Pending,
        description = this.description
    )
}

interface ReminderRepository {
    fun getRemindersFlow(userId: String): Flow<List<Reminder>>
    suspend fun getReminderById(id: Int, userId: String): Reminder?
    suspend fun saveReminder(reminder: Reminder, userId: String)
    suspend fun toggleCompleted(id: Int, userId: String)
    suspend fun deleteReminder(id: Int, userId: String)
    suspend fun syncWithFirestore(userId: String): Result<String>
}

class FirebaseOfflineFirstRepository(
    private val dao: ReminderDao,
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) : ReminderRepository {

    companion object {
        val categories = listOf("Trabajo", "Personal", "Estudios", "Salud")
    }

    private val syncMutex = Mutex()

    private fun userRemindersCollection(userId: String) =
        firestore.collection("users").document(userId).collection("reminders")

    override fun getRemindersFlow(userId: String): Flow<List<Reminder>> {
        return dao.getRemindersByUserFlow(userId).map { list -> list.map { it.toDomain() } }
    }

    override suspend fun getReminderById(id: Int, userId: String): Reminder? {
        return dao.getReminderById(id, userId)?.toDomain()
    }

    override suspend fun saveReminder(reminder: Reminder, userId: String) {
        val entity = ReminderEntity(
            userId = userId,
            title = reminder.title,
            description = reminder.description,
            category = reminder.category,
            priority = reminder.priority.name,
            isCompleted = reminder.status is ReminderStatus.Completed,
            syncStatus = SyncStatus.PENDING_CREATE.name
        )
        dao.insertReminder(entity)
        syncWithFirestore(userId)
    }

    override suspend fun toggleCompleted(id: Int, userId: String) {
        val current = dao.getReminderById(id, userId) ?: return
        val updated = current.copy(
            isCompleted = !current.isCompleted,
            syncStatus = if (current.remoteId != null) SyncStatus.PENDING_UPDATE.name else SyncStatus.PENDING_CREATE.name
        )
        dao.updateReminder(updated)
        syncWithFirestore(userId)
    }

    override suspend fun deleteReminder(id: Int, userId: String) {
        val current = dao.getReminderById(id, userId) ?: return
        if (current.remoteId == null) {
            dao.deleteReminder(current)
        } else {
            dao.updateReminder(current.copy(syncStatus = SyncStatus.PENDING_DELETE.name))
            syncWithFirestore(userId)
        }
    }

    override suspend fun syncWithFirestore(userId: String): Result<String> = syncMutex.withLock {
        return try {
            withTimeout(4000L) {
                val collection = userRemindersCollection(userId)

                val unsynced = dao.getUnsyncedReminders(userId)
                for (item in unsynced) {
                    when (item.syncStatus) {
                        SyncStatus.PENDING_CREATE.name -> {
                            val docRef = collection.document()
                            val data = hashMapOf(
                                "title" to item.title,
                                "description" to (item.description ?: ""),
                                "category" to item.category,
                                "priority" to item.priority,
                                "isCompleted" to item.isCompleted,
                                "createdAt" to item.createdAt
                            )
                            docRef.set(data).await()
                            dao.updateReminder(item.copy(remoteId = docRef.id, syncStatus = SyncStatus.SYNCED.name))
                        }
                        SyncStatus.PENDING_UPDATE.name -> {
                            val rId = item.remoteId ?: continue
                            collection.document(rId).update(
                                mapOf(
                                    "title" to item.title,
                                    "description" to (item.description ?: ""),
                                    "isCompleted" to item.isCompleted
                                )
                            ).await()
                            dao.updateReminder(item.copy(syncStatus = SyncStatus.SYNCED.name))
                        }
                        SyncStatus.PENDING_DELETE.name -> {
                            val rId = item.remoteId
                            if (rId != null) collection.document(rId).delete().await()
                            dao.deleteReminder(item)
                        }
                    }
                }

                val snapshot = collection.get(Source.SERVER).await()
                for (doc in snapshot.documents) {
                    val existing = dao.getReminderByRemoteId(doc.id, userId)
                    if (existing == null) {
                        val entity = ReminderEntity(
                            userId = userId,
                            remoteId = doc.id,
                            title = doc.getString("title") ?: "Sin título",
                            description = doc.getString("description")?.ifEmpty { null },
                            category = doc.getString("category") ?: "Personal",
                            priority = doc.getString("priority") ?: Priority.MEDIUM.name,
                            isCompleted = doc.getBoolean("isCompleted") ?: false,
                            createdAt = doc.getLong("createdAt") ?: System.currentTimeMillis(),
                            syncStatus = SyncStatus.SYNCED.name
                        )
                        dao.insertReminder(entity)
                    }
                }
            }
            Result.success("Sincronizado con Cloud Firestore")
        } catch (e: Exception) {
            Result.failure(Exception("Modo Offline activo: cambios guardados localmente"))
        }
    }
}