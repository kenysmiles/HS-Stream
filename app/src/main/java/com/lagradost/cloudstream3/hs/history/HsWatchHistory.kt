package com.lagradost.cloudstream3.hs.history

import androidx.room.Entity

@Entity(
    tableName = "hs_watch_history",
    primaryKeys = ["ownerId", "stableKey"],
)
data class HsWatchHistory(
    val ownerId: String,
    val stableKey: String,
    val schemaVersion: Int = 3,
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
    val mediaUrl: String?,
    val tvType: String,
    val streamUrl: String?,
    val positionMs: Long,
    val durationMs: Long,
    val watchedAt: Long,
    val isCompleted: Boolean,
    val dirty: Boolean,
)

/** Durable outbox entry. A delete stays here until the account backend confirms it. */
@Entity(
    tableName = "hs_history_deletions",
    primaryKeys = ["ownerId", "operationKey"],
)
data class HsHistoryDeletion(
    val ownerId: String,
    val operationKey: String,
    val stableKey: String?,
    val parentId: Int?,
    val clearAll: Boolean,
    val deletedAt: Long,
)
