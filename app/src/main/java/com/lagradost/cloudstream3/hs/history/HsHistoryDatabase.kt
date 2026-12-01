package com.lagradost.cloudstream3.hs.history

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Dao
interface HsWatchHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: HsWatchHistory)

    @Query("SELECT * FROM hs_watch_history WHERE ownerId = :ownerId AND dirty = 1 ORDER BY watchedAt ASC")
    suspend fun dirty(ownerId: String): List<HsWatchHistory>

    @Query("SELECT * FROM hs_watch_history WHERE ownerId = :ownerId ORDER BY watchedAt DESC")
    suspend fun all(ownerId: String): List<HsWatchHistory>

    @Query("SELECT * FROM hs_watch_history WHERE ownerId = :ownerId ORDER BY watchedAt ASC")
    suspend fun allAsc(ownerId: String): List<HsWatchHistory>

    @Query("SELECT * FROM hs_watch_history WHERE ownerId = :ownerId AND stableKey = :key LIMIT 1")
    suspend fun find(ownerId: String, key: String): HsWatchHistory?

    @Query("SELECT * FROM hs_watch_history WHERE ownerId = :ownerId AND legacyChannelId = :legacyChannelId ORDER BY watchedAt DESC LIMIT 1")
    suspend fun findByLegacyChannelId(ownerId: String, legacyChannelId: String): HsWatchHistory?

    @Query("UPDATE hs_watch_history SET dirty = 0 WHERE ownerId = :ownerId AND stableKey = :key AND watchedAt = :watchedAt")
    suspend fun markSynced(ownerId: String, key: String, watchedAt: Long)

    @Query("DELETE FROM hs_watch_history WHERE ownerId = :ownerId AND stableKey LIKE '%|%|%|%'")
    suspend fun deleteOld4PartKeys(ownerId: String)

    @Query("DELETE FROM hs_watch_history WHERE ownerId = :ownerId AND stableKey = :key")
    suspend fun deleteByStableKey(ownerId: String, key: String)

    @Query("SELECT * FROM hs_watch_history WHERE ownerId = :ownerId AND parentId = :parentId")
    suspend fun byParentId(ownerId: String, parentId: Int): List<HsWatchHistory>

    @Query("DELETE FROM hs_watch_history WHERE ownerId = :ownerId AND parentId = :parentId")
    suspend fun deleteByParentId(ownerId: String, parentId: Int)

    @Query("DELETE FROM hs_watch_history WHERE ownerId = :ownerId AND mediaId = :mediaId")
    suspend fun deleteByMediaId(ownerId: String, mediaId: String)

    @Query("DELETE FROM hs_watch_history WHERE ownerId = :ownerId")
    suspend fun deleteAll(ownerId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDeletion(item: HsHistoryDeletion)

    @Query("SELECT * FROM hs_history_deletions WHERE ownerId = :ownerId ORDER BY deletedAt ASC")
    suspend fun pendingDeletions(ownerId: String): List<HsHistoryDeletion>

    @Query("DELETE FROM hs_history_deletions WHERE ownerId = :ownerId AND operationKey = :operationKey AND deletedAt = :deletedAt")
    suspend fun acknowledgeDeletion(ownerId: String, operationKey: String, deletedAt: Long)
}

@Database(
    entities = [HsWatchHistory::class, HsHistoryDeletion::class],
    version = 3,
    exportSchema = true,
)
abstract class HsHistoryDatabase : RoomDatabase() {
    abstract fun history(): HsWatchHistoryDao

    companion object {
        @Volatile private var instance: HsHistoryDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS hs_watch_history_v2 (
                        ownerId TEXT NOT NULL,
                        stableKey TEXT NOT NULL,
                        schemaVersion INTEGER NOT NULL,
                        providerId TEXT NOT NULL,
                        mediaId TEXT NOT NULL,
                        episodeId TEXT NOT NULL,
                        legacyChannelId TEXT,
                        dubStatus TEXT NOT NULL,
                        season INTEGER,
                        episode INTEGER,
                        parentId INTEGER,
                        legacyEpisodeId INTEGER,
                        title TEXT NOT NULL,
                        poster TEXT,
                        mediaUrl TEXT,
                        tvType TEXT NOT NULL,
                        streamUrl TEXT,
                        positionMs INTEGER NOT NULL,
                        durationMs INTEGER NOT NULL,
                        watchedAt INTEGER NOT NULL,
                        isCompleted INTEGER NOT NULL,
                        dirty INTEGER NOT NULL,
                        PRIMARY KEY(ownerId, stableKey)
                    )
                    """.trimIndent()
                )
                database.execSQL(
                    """
                    INSERT INTO hs_watch_history_v2 (
                        ownerId, stableKey, schemaVersion, providerId, mediaId, episodeId,
                        legacyChannelId, dubStatus, season, episode, parentId, legacyEpisodeId,
                        title, poster, mediaUrl, tvType, streamUrl, positionMs, durationMs,
                        watchedAt, isCompleted, dirty
                    )
                    SELECT
                        'app-default', stableKey, schemaVersion, providerId, mediaId, episodeId,
                        legacyChannelId, dubStatus, season, episode, parentId, legacyEpisodeId,
                        title, poster, NULL, 'TvSeries', streamUrl, positionMs, durationMs,
                        watchedAt, isCompleted, dirty
                    FROM hs_watch_history
                    """.trimIndent()
                )
                database.execSQL("DROP TABLE hs_watch_history")
                database.execSQL("ALTER TABLE hs_watch_history_v2 RENAME TO hs_watch_history")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS hs_history_deletions (
                        ownerId TEXT NOT NULL,
                        operationKey TEXT NOT NULL,
                        stableKey TEXT,
                        parentId INTEGER,
                        clearAll INTEGER NOT NULL,
                        deletedAt INTEGER NOT NULL,
                        PRIMARY KEY(ownerId, operationKey)
                    )
                    """.trimIndent()
                )
            }
        }

        fun get(context: Context): HsHistoryDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                HsHistoryDatabase::class.java,
                "hs-stream-history.db"
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build().also { instance = it }
        }
    }
}
