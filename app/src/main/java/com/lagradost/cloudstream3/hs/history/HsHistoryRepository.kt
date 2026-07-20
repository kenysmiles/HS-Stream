package com.lagradost.cloudstream3.hs.history

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object HsHistoryRepository {
    private const val LOCAL_WRITE_INTERVAL_MS = 5_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastLocalWrite = ConcurrentHashMap<String, Long>()
    private lateinit var dao: HsWatchHistoryDao
    private val firestore by lazy { FirebaseFirestore.getInstance() }

    fun init(context: Context) {
        dao = HsHistoryDatabase.get(context).history()
        FirebaseAuth.getInstance().addAuthStateListener {
            mergeFromCloud()
            flushToCloud()
        }
    }

    fun record(meta: ResultEpisode, positionMs: Long, durationMs: Long) {
        if (!::dao.isInitialized || durationMs < 30_000L || positionMs !in 0..durationMs) return
        val payload = runCatching { JSONObject(meta.data) }.getOrNull()
        val providerId = payload?.optString("providerId")?.takeIf(String::isNotBlank) ?: meta.apiName
        val mediaId = payload?.optString("mediaId")?.takeIf(String::isNotBlank)
            ?: meta.parentId.toString()
        val episodeId = payload?.optString("episodeId")?.takeIf(String::isNotBlank)
            ?: meta.id.toString()
        val legacyChannelId = payload?.optString("legacyChannelId")?.takeIf(String::isNotBlank)
        val dubStatus = payload?.optString("dubStatus")?.takeIf(String::isNotBlank) ?: "none"
        val stableKey = listOf(providerId, mediaId, episodeId, dubStatus).joinToString("|")
        val now = System.currentTimeMillis()
        val last = lastLocalWrite[stableKey] ?: 0L
        if (now - last < LOCAL_WRITE_INTERVAL_MS) return
        lastLocalWrite[stableKey] = now

        val item = HsWatchHistory(
            stableKey = stableKey,
            providerId = providerId,
            mediaId = mediaId,
            episodeId = episodeId,
            legacyChannelId = legacyChannelId,
            dubStatus = dubStatus,
            season = meta.seasonIndex ?: meta.season,
            episode = meta.episode,
            parentId = meta.parentId,
            legacyEpisodeId = meta.id,
            title = meta.headerName.ifBlank { meta.name.orEmpty() },
            poster = meta.poster,
            streamUrl = payload?.optString("streamUrl")?.takeIf(String::isNotBlank),
            positionMs = positionMs,
            durationMs = durationMs,
            watchedAt = now,
            isCompleted = positionMs * 100L / durationMs >= 95L,
            dirty = true
        )
        scope.launch { dao.upsert(item) }
    }

    /**
     * Resolves both schema-v2 history and the Flutter history schema. The callback is only
     * invoked after the real media duration is known, so a stale position can never be shown
     * or applied against an unknown timeline.
     */
    fun resolveResume(meta: ResultEpisode, durationMs: Long, callback: (Long?) -> Unit) {
        if (!::dao.isInitialized || durationMs < 30_000L) {
            callback(null)
            return
        }
        val identity = identity(meta)
        scope.launch {
            val exact = dao.find(identity.stableKey)
            val item = exact ?: identity.legacyChannelId?.let { dao.findByLegacyChannelId(it) }
            val position = item?.positionMs?.takeIf {
                !item.isCompleted && it > 0L && it < durationMs && it * 100L / durationMs < 95L
            }
            if (position != null) {
                DataStoreHelper.setViewPos(meta.id, position, durationMs)
                DataStoreHelper.setLastWatched(
                    meta.parentId,
                    meta.id,
                    meta.episode,
                    meta.seasonIndex ?: meta.season,
                    updateTime = item.watchedAt
                )
            }
            callback(position)
        }
    }

    fun identityKey(meta: ResultEpisode): String = identity(meta).stableKey

    fun flushToCloud() {
        if (!::dao.isInitialized) return
        val ownerUid = HsAuthManager.currentHistoryOwnerUid() ?: return
        scope.launch {
            dao.dirty().forEach { item ->
                val document = firestore.collection("users").document(ownerUid)
                    .collection("watch_history").document(documentId(item.stableKey))
                document.set(item.toFirestore(), SetOptions.merge())
                    .addOnSuccessListener {
                        scope.launch { dao.markSynced(item.stableKey, item.watchedAt) }
                    }
            }
        }
    }

    fun mergeFromCloud() {
        if (!::dao.isInitialized) return
        val ownerUid = HsAuthManager.currentHistoryOwnerUid() ?: return
        firestore.collection("users").document(ownerUid).collection("watch_history").get()
            .addOnSuccessListener { snapshot ->
                scope.launch {
                    snapshot.documents.forEach { doc ->
                        val provider = doc.getString("providerId") ?: "legacy"
                        val media = doc.getString("mediaId")
                            ?: doc.get("channelId")?.toString()
                            ?: doc.id
                        val episode = doc.getString("episodeId")
                            ?: doc.get("channelId")?.toString()
                            ?: doc.id
                        val legacyChannelId = doc.getString("legacyChannelId")
                            ?: doc.get("channelId")?.toString()
                        val dub = doc.getString("dubStatus") ?: "none"
                        val stableKey = if (provider == "legacy") "legacy|${doc.id}" else
                            listOf(provider, media, episode, dub).joinToString("|")
                        val watchedAt = (doc.get("watchedAt") as? Number)?.toLong() ?: 0L
                        val local = dao.find(stableKey)
                        if (local == null || watchedAt > local.watchedAt) {
                            val positionMs = ((doc.get("positionMs") ?: doc.get("positionSeconds")) as? Number)
                                ?.toLong()?.let { if (doc.contains("positionMs")) it else it * 1000L } ?: 0L
                            val durationMs = ((doc.get("durationMs") ?: doc.get("durationSeconds")) as? Number)
                                ?.toLong()?.let { if (doc.contains("durationMs")) it else it * 1000L } ?: 0L
                            val merged = HsWatchHistory(
                                stableKey = stableKey,
                                schemaVersion = (doc.get("schemaVersion") as? Number)?.toInt() ?: 1,
                                providerId = provider,
                                mediaId = media,
                                episodeId = episode,
                                legacyChannelId = legacyChannelId,
                                dubStatus = dub,
                                season = (doc.get("season") as? Number)?.toInt(),
                                episode = (doc.get("episode") as? Number)?.toInt(),
                                parentId = (doc.get("parentId") as? Number)?.toInt(),
                                legacyEpisodeId = (doc.get("legacyEpisodeId") as? Number)?.toInt(),
                                title = doc.getString("channelName") ?: doc.getString("title") ?: "",
                                poster = doc.getString("logo") ?: doc.getString("poster"),
                                streamUrl = doc.getString("streamUrl"),
                                positionMs = positionMs,
                                durationMs = durationMs,
                                watchedAt = watchedAt,
                                isCompleted = doc.getBoolean("isCompleted") ?: false,
                                dirty = false
                            )
                            dao.upsert(merged)
                            if (merged.legacyEpisodeId != null && merged.durationMs >= 30_000L) {
                                DataStoreHelper.setViewPos(
                                    merged.legacyEpisodeId,
                                    merged.positionMs.coerceIn(0L, merged.durationMs),
                                    merged.durationMs
                                )
                            }
                            if (merged.parentId != null) {
                                DataStoreHelper.setLastWatched(
                                    merged.parentId,
                                    merged.legacyEpisodeId,
                                    merged.episode,
                                    merged.season,
                                    updateTime = merged.watchedAt
                                )
                            }
                        }
                    }
                }
            }
    }

    private fun HsWatchHistory.toFirestore(): Map<String, Any?> = mapOf(
        "schemaVersion" to schemaVersion,
        "providerId" to providerId,
        "mediaId" to mediaId,
        "episodeId" to episodeId,
        "legacyChannelId" to legacyChannelId,
        "dubStatus" to dubStatus,
        "season" to season,
        "episode" to episode,
        "parentId" to parentId,
        "legacyEpisodeId" to legacyEpisodeId,
        "title" to title,
        "poster" to poster,
        "positionMs" to positionMs,
        "durationMs" to durationMs,
        "watchedAt" to watchedAt,
        "isCompleted" to isCompleted,
        // Legacy fields remain readable by the Flutter release.
        "channelId" to (legacyChannelId ?: episodeId),
        "channelName" to title,
        "groupTitle" to title,
        "logo" to poster,
        "positionSeconds" to positionMs / 1000L,
        "durationSeconds" to durationMs / 1000L,
        "streamUrl" to streamUrl,
    )

    private fun documentId(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private data class EpisodeIdentity(
        val stableKey: String,
        val legacyChannelId: String?,
    )

    private fun identity(meta: ResultEpisode): EpisodeIdentity {
        val payload = runCatching { JSONObject(meta.data) }.getOrNull()
        val providerId = payload?.optString("providerId")?.takeIf(String::isNotBlank) ?: meta.apiName
        val mediaId = payload?.optString("mediaId")?.takeIf(String::isNotBlank)
            ?: meta.parentId.toString()
        val episodeId = payload?.optString("episodeId")?.takeIf(String::isNotBlank)
            ?: meta.id.toString()
        val dubStatus = payload?.optString("dubStatus")?.takeIf(String::isNotBlank) ?: "none"
        return EpisodeIdentity(
            stableKey = listOf(providerId, mediaId, episodeId, dubStatus).joinToString("|"),
            legacyChannelId = payload?.optString("legacyChannelId")?.takeIf(String::isNotBlank),
        )
    }
}
