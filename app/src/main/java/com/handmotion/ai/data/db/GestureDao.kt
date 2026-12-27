package com.handmotion.ai.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** All library operations: list, create, update, duplicate, delete, export/import. */
@Dao
interface GestureDao {

    @Query("SELECT * FROM gestures ORDER BY updatedAt DESC, createdAt DESC")
    fun observeGestures(): Flow<List<GestureEntity>>

    @Query("SELECT * FROM gestures WHERE enabled = 1")
    suspend fun getEnabledGestures(): List<GestureEntity>

    @Query("SELECT * FROM gestures WHERE id = :id")
    suspend fun getGesture(id: Long): GestureEntity?

    @Query("SELECT * FROM gesture_samples WHERE gestureId = :gestureId ORDER BY id ASC")
    suspend fun getSamples(gestureId: Long): List<GestureSampleEntity>

    @Query("SELECT * FROM gesture_samples")
    suspend fun getAllSamples(): List<GestureSampleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGesture(g: GestureEntity): Long

    @Update
    suspend fun updateGesture(g: GestureEntity)

    @Delete
    suspend fun deleteGesture(g: GestureEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSample(s: GestureSampleEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSamples(samples: List<GestureSampleEntity>)

    @Query("DELETE FROM gesture_samples WHERE gestureId = :gestureId")
    suspend fun deleteSamplesFor(gestureId: Long)

    @Query("SELECT COUNT(*) FROM gesture_samples WHERE gestureId = :gestureId")
    suspend fun sampleCount(gestureId: Long): Int

    /** Gesture + all its samples in one transaction (used by duplicate / import). */
    @Transaction
    suspend fun insertGestureWithSamples(g: GestureEntity, samples: List<GestureSampleEntity>): Long {
        val id = insertGesture(g)
        insertSamples(samples.map { it.copy(gestureId = id) })
        return id
    }

    @Query("UPDATE gestures SET sampleCount = :count, updatedAt = :now WHERE id = :id")
    suspend fun updateSampleCount(id: Long, count: Int, now: Long = System.currentTimeMillis())

    @Query("UPDATE gestures SET enabled = :enabled, updatedAt = :now WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean, now: Long = System.currentTimeMillis())

    @Query("SELECT COUNT(*) FROM gestures")
    suspend fun gestureCount(): Int

    /** Used by the "duplicate" action: returns the id of the copy. */
    @Transaction
    suspend fun duplicate(id: Long, newName: String): Long? {
        val src = getGesture(id) ?: return null
        val samples = getSamples(id)
        return insertGestureWithSamples(
            src.copy(id = 0, name = newName, createdAt = System.currentTimeMillis(), updatedAt = 0),
            samples
        )
    }
}
