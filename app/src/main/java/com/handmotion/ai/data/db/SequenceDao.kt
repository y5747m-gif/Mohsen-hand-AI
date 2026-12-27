package com.handmotion.ai.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SequenceDao {

    @Query("SELECT * FROM gesture_sequences ORDER BY updatedAt DESC, createdAt DESC")
    fun observeSequences(): Flow<List<GestureSequenceEntity>>

    @Query("SELECT * FROM gesture_sequences WHERE enabled = 1")
    suspend fun getEnabledSequences(): List<GestureSequenceEntity>

    @Query("SELECT * FROM gesture_sequences WHERE id = :id")
    suspend fun getSequence(id: Long): GestureSequenceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSequence(s: GestureSequenceEntity): Long

    @Update
    suspend fun updateSequence(s: GestureSequenceEntity)

    @Delete
    suspend fun deleteSequence(s: GestureSequenceEntity)

    @Query("UPDATE gesture_sequences SET enabled = :enabled, updatedAt = :now WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean, now: Long = System.currentTimeMillis())

    @Transaction
    suspend fun duplicate(id: Long, newName: String): Long? {
        val src = getSequence(id) ?: return null
        return insertSequence(
            src.copy(
                id = 0,
                name = newName,
                createdAt = System.currentTimeMillis(),
                updatedAt = 0
            )
        )
    }
}
