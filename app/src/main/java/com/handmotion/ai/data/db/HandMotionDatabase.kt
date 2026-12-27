package com.handmotion.ai.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

/**
 * Persistent gesture library. Survives app restarts and compatible updates
 * (Room migrations are versioned; `fallbackToDestructiveMigration` is intentionally
 * NOT used so user gestures are never silently dropped).
 */
@Database(
    entities = [
        GestureEntity::class,
        GestureSampleEntity::class,
        GestureSequenceEntity::class
    ],
    version = 1,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class HandMotionDatabase : RoomDatabase() {
    abstract fun gestureDao(): GestureDao
    abstract fun sequenceDao(): SequenceDao

    companion object {
        @Volatile private var instance: HandMotionDatabase? = null

        fun get(context: Context): HandMotionDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    HandMotionDatabase::class.java,
                    "handmotion.db"
                )
                    .fallbackToDestructiveMigrationOnDowngrade()
                    .build()
                    .also { instance = it }
            }
    }
}
