package com.lagradost.cloudstream3.hs.history

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

@Dao
interface HsWatchHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: HsWatchHistory)

    @Query("SELECT * FROM hs_watch_history WHERE dirty = 1 ORDER BY watchedAt ASC")
    suspend fun dirty(): List<HsWatchHistory>

    @Query("SELECT * FROM hs_watch_history")
    suspend fun all(): List<HsWatchHistory>

    @Query("SELECT * FROM hs_watch_history WHERE stableKey = :key LIMIT 1")
    suspend fun find(key: String): HsWatchHistory?

    @Query("SELECT * FROM hs_watch_history WHERE legacyChannelId = :legacyChannelId ORDER BY watchedAt DESC LIMIT 1")
    suspend fun findByLegacyChannelId(legacyChannelId: String): HsWatchHistory?

    @Query("UPDATE hs_watch_history SET dirty = 0 WHERE stableKey = :key AND watchedAt = :watchedAt")
    suspend fun markSynced(key: String, watchedAt: Long)
}

@Database(entities = [HsWatchHistory::class], version = 1, exportSchema = true)
abstract class HsHistoryDatabase : RoomDatabase() {
    abstract fun history(): HsWatchHistoryDao

    companion object {
        @Volatile private var instance: HsHistoryDatabase? = null

        fun get(context: Context): HsHistoryDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                HsHistoryDatabase::class.java,
                "hs-stream-history.db"
            ).build().also { instance = it }
        }
    }
}
