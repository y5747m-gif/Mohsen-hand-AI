package com.handmotion.ai.data

import android.content.Context
import com.handmotion.ai.data.db.GestureSequenceEntity
import com.handmotion.ai.data.db.HandMotionDatabase
import kotlinx.coroutines.flow.Flow

/** CRUD for gesture sequences (multi-gesture commands). */
class SequenceRepository(context: Context) {

    private val dao = HandMotionDatabase.get(context).sequenceDao()

    fun observeSequences(): Flow<List<GestureSequenceEntity>> = dao.observeSequences()

    suspend fun getSequence(id: Long): GestureSequenceEntity? = dao.getSequence(id)

    suspend fun getEnabledSequences(): List<GestureSequenceEntity> = dao.getEnabledSequences()

    suspend fun save(s: GestureSequenceEntity): Long {
        return if (s.id == 0L) dao.insertSequence(s) else {
            dao.updateSequence(s.copy(updatedAt = System.currentTimeMillis()))
            s.id
        }
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) = dao.setEnabled(id, enabled)

    suspend fun delete(s: GestureSequenceEntity) = dao.deleteSequence(s)

    suspend fun duplicate(id: Long, newName: String): Long? = dao.duplicate(id, newName)
}
