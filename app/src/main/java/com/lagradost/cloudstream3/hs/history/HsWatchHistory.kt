package com.lagradost.cloudstream3.hs.history

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "hs_watch_history")
data class HsWatchHistory(
    @PrimaryKey val stableKey: String,
    val schemaVersion: Int = 2,
    val providerId: String,
    val mediaId: String,
    val episodeId: String,
    val legacyChannelId: String?,
    val dubStatus: String,
    val season: Int?,
    val episode: Int?,
    val parentId: Int?,
    val legacyEpisodeId: Int?,
    val title: String,
    val poster: String?,
    val streamUrl: String?,
    val positionMs: Long,
    val durationMs: Long,
    val watchedAt: Long,
    val isCompleted: Boolean,
    val dirty: Boolean,
)
