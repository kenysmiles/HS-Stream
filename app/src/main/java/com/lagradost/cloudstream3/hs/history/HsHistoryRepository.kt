package com.lagradost.cloudstream3.hs.history

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object HsHistoryRepository {
    private const val DEFAULT_OWNER = "app-default"
    private const val PREFS = "hs_history_repository"
    private const val ACTIVE_OWNER = "active_owner"
    private const val IMPORTED_DEFAULT_PREFIX = "imported_default_"
    private const val LOCAL_WRITE_INTERVAL_MS = 5_000L
    private const val AUTO_FLUSH_INTERVAL_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ownerMutex = Mutex()
    private val lastLocalWrite = ConcurrentHashMap<String, Long>()
    private var lastCloudFlush = 0L
    private lateinit var appContext: Context
    private lateinit var dao: HsWatchHistoryDao
    private val firestore by lazy { FirebaseFirestore.getInstance() }

    fun init(context: Context) {
        appContext = context.applicationContext
        dao = HsHistoryDatabase.get(appContext).history()
        FirebaseAuth.getInstance().addAuthStateListener { onAccountChanged() }
        onAccountChanged()
    }

    /** Called after sign-in, sign-out, or a TV pairing changes the effective history owner. */
    fun onAccountChanged() {
        if (!::dao.isInitialized) return
        scope.launch {
            synchronizeOwner()
            mergeFromCloud()
            flushToCloud()
        }
    }

    /** Every regular provider and installed plugin participates in account history. */
    fun handles(meta: ResultEpisode): Boolean = meta.apiName.isNotBlank()

    fun recordImmediate(meta: ResultEpisode, positionMs: Long, durationMs: Long) {
        record(meta, positionMs, durationMs, forceImmediate = true)
    }

    fun record(meta: ResultEpisode, positionMs: Long, durationMs: Long, forceImmediate: Boolean = false) {
        if (!handles(meta) || !::dao.isInitialized || durationMs < 30_000L || positionMs !in 0..durationMs) return
        val ownerId = currentOwnerId()
        val identity = identity(meta)
        val writeKey = "$ownerId|${identity.stableKey}"
        val now = System.currentTimeMillis()
        val last = lastLocalWrite[writeKey] ?: 0L
        if (!forceImmediate && now - last < LOCAL_WRITE_INTERVAL_MS) return
        lastLocalWrite[writeKey] = now

        val payload = runCatching { JSONObject(meta.data) }.getOrNull()
        val header = getKey<DownloadObjects.DownloadHeaderCached>(
            DOWNLOAD_HEADER_CACHE,
            meta.parentId.toString(),
        )
        val item = HsWatchHistory(
            ownerId = ownerId,
            stableKey = identity.stableKey,
            providerId = identity.providerId,
            mediaId = identity.mediaId,
            episodeId = identity.episodeId,
            legacyChannelId = identity.legacyChannelId,
            dubStatus = identity.dubStatus,
            season = meta.seasonIndex ?: meta.season,
            episode = meta.episode,
            parentId = meta.parentId,
            legacyEpisodeId = meta.id,
            title = meta.headerName.ifBlank { meta.name.orEmpty() },
            poster = meta.poster ?: header?.poster,
            mediaUrl = header?.url,
            tvType = (header?.type ?: meta.tvType).name,
            streamUrl = payload?.optString("streamUrl")?.takeIf(String::isNotBlank),
            positionMs = positionMs,
            durationMs = durationMs,
            watchedAt = now,
            isCompleted = positionMs * 100L / durationMs >= 95L,
            dirty = true,
        )
        scope.launch {
            dao.upsert(item)
            if (forceImmediate || now - lastCloudFlush >= AUTO_FLUSH_INTERVAL_MS) {
                lastCloudFlush = now
                flushToCloud()
            }
        }
    }

    fun deleteHistoryByParentId(parentId: Int?) {
        if (parentId == null || !::dao.isInitialized) return
        val ownerId = currentOwnerId()
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials()
        scope.launch {
            dao.deleteByParentId(ownerId, parentId)
            dao.deleteByParentId(DEFAULT_OWNER, parentId)
            when {
                supabaseOwner == ownerId -> HsSupabaseClient.deleteHistory(parentId = parentId)
                device != null -> HsSupabaseClient.deleteHistoryForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    parentId = parentId,
                )
            }
            rebuildResumeCache(ownerId)
        }
    }

    fun deleteHistoryByStableKey(stableKey: String?) {
        if (stableKey.isNullOrEmpty() || !::dao.isInitialized) return
        val ownerId = currentOwnerId()
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials()
        scope.launch {
            dao.deleteByStableKey(ownerId, stableKey)
            dao.deleteByStableKey(DEFAULT_OWNER, stableKey)
            when {
                supabaseOwner == ownerId -> HsSupabaseClient.deleteHistory(stableKey = stableKey)
                device != null -> HsSupabaseClient.deleteHistoryForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    stableKey = stableKey,
                )
            }
            rebuildResumeCache(ownerId)
        }
    }

    fun deleteAllHistory() {
        if (!::dao.isInitialized) return
        val ownerId = currentOwnerId()
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials()
        scope.launch {
            dao.deleteAll(ownerId)
            dao.deleteAll(DEFAULT_OWNER)
            when {
                supabaseOwner == ownerId -> HsSupabaseClient.deleteHistory(clearAll = true)
                device != null -> HsSupabaseClient.deleteHistoryForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    clearAll = true,
                )
            }
            rebuildResumeCache(ownerId)
        }
    }

    fun resolveResume(meta: ResultEpisode, durationMs: Long, callback: (Long?) -> Unit) {
        if (!::dao.isInitialized || durationMs < 30_000L) {
            callback(null)
            return
        }
        val ownerId = currentOwnerId()
        val identity = identity(meta)
        scope.launch {
            val exact = dao.find(ownerId, identity.stableKey)
            val item = exact ?: identity.legacyChannelId?.let {
                dao.findByLegacyChannelId(ownerId, it)
            }
            val position = item?.positionMs?.takeIf {
                !item.isCompleted && it > 0L && it < durationMs && it * 100L / durationMs < 95L
            }
            if (position != null) restoreResumeItem(item, meta.id, durationMs)
            callback(position)
        }
    }

    fun identityKey(meta: ResultEpisode): String = identity(meta).stableKey

    fun flushToCloud() {
        if (!::dao.isInitialized) return
        val ownerId = currentOwnerId().takeUnless { it == DEFAULT_OWNER } ?: return
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials()
        scope.launch {
            dao.dirty(ownerId).forEach { item ->
                val uploaded = when {
                    supabaseOwner == ownerId -> HsSupabaseClient.upsertHistory(item.toSupabase(ownerId))
                    device != null -> HsSupabaseClient.upsertHistoryForDevice(
                        device.deviceId,
                        device.deviceSecret,
                        item.toSupabase(ownerId),
                    )
                    else -> false
                }
                if (uploaded) {
                    dao.markSynced(ownerId, item.stableKey, item.watchedAt)
                } else if (device == null) {
                    uploadToFirestore(ownerId, item, markSynced = supabaseOwner == null)
                }
            }
        }
    }

    fun mergeFromCloud() {
        if (!::dao.isInitialized) return
        val ownerId = currentOwnerId().takeUnless { it == DEFAULT_OWNER } ?: return
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials()
        if (supabaseOwner == ownerId) {
            scope.launch {
                val rows = HsSupabaseClient.fetchHistory()
                if (rows == null) {
                    mergeFromFirestore(ownerId)
                } else {
                    val cloudKeys = HashSet<String>()
                    for (index in 0 until rows.length()) {
                        rows.optJSONObject(index)?.toHistory(ownerId)?.let { history ->
                            cloudKeys.add(history.stableKey)
                            mergeHistory(ownerId, history)
                        }
                    }
                    // Remove local items that were deleted on Cloud from another device
                    dao.all(ownerId).forEach { local ->
                        if (!local.dirty && local.stableKey !in cloudKeys) {
                            dao.deleteByStableKey(ownerId, local.stableKey)
                        }
                    }
                    rebuildResumeCache(ownerId)
                    // Older HS Stream releases stored history in Firestore. Read it as well so
                    // existing account history is promoted to Supabase instead of disappearing.
                    mergeFromFirestore(ownerId, promoteToSupabase = true)
                }
            }
        } else if (device != null) {
            scope.launch {
                val rows = HsSupabaseClient.fetchHistoryForDevice(
                    device.deviceId,
                    device.deviceSecret,
                )
                if (rows == null) {
                    // Compatibility for devices paired by older Firestore-based releases.
                    mergeFromFirestore(ownerId)
                } else {
                    val cloudKeys = HashSet<String>()
                    for (index in 0 until rows.length()) {
                        rows.optJSONObject(index)?.toHistory(ownerId)?.let { history ->
                            cloudKeys.add(history.stableKey)
                            mergeHistory(ownerId, history)
                        }
                    }
                    // Remove local items that were deleted on Cloud from another device
                    dao.all(ownerId).forEach { local ->
                        if (!local.dirty && local.stableKey !in cloudKeys) {
                            dao.deleteByStableKey(ownerId, local.stableKey)
                        }
                    }
                    rebuildResumeCache(ownerId)
                }
            }
        } else {
            mergeFromFirestore(ownerId)
        }
    }

    private suspend fun synchronizeOwner() = ownerMutex.withLock {
        val preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previousOwner = preferences.getString(ACTIVE_OWNER, DEFAULT_OWNER) ?: DEFAULT_OWNER
        val newOwner = currentOwnerId()
        if (previousOwner == DEFAULT_OWNER && newOwner != DEFAULT_OWNER &&
            !preferences.getBoolean(IMPORTED_DEFAULT_PREFIX + newOwner, false)
        ) {
            dao.all(DEFAULT_OWNER).forEach { local ->
                dao.upsert(local.copy(ownerId = newOwner, dirty = true))
            }
            preferences.edit().putBoolean(IMPORTED_DEFAULT_PREFIX + newOwner, true).apply()
        }
        preferences.edit().putString(ACTIVE_OWNER, newOwner).apply()
        dao.deleteOld4PartKeys(newOwner)
        rebuildResumeCache(newOwner)
    }

    private suspend fun rebuildResumeCache(ownerId: String) {
        DataStoreHelper.deleteAllResumeStateIds(deleteCloud = false)
        dao.allAsc(ownerId)
            .asSequence()
            .filter { !it.isCompleted && it.positionMs > 0L && it.durationMs >= 30_000L }
            .forEach { restoreResumeItem(it, it.legacyEpisodeId ?: it.episodeId.toIntOrNull(), it.durationMs) }
        MainActivity.bookmarksUpdatedEvent(true)
    }

    private fun restoreResumeItem(item: HsWatchHistory, episodeId: Int?, durationMs: Long) {
        val resolvedEpisodeId = episodeId ?: item.episodeId.toIntOrNull() ?: return
        val safeDuration = durationMs.takeIf { it >= 30_000L } ?: return
        DataStoreHelper.setViewPos(
            resolvedEpisodeId,
            item.positionMs.coerceIn(0L, safeDuration),
            safeDuration,
        )
        item.parentId?.let { parentId ->
            DataStoreHelper.setLastWatched(
                parentId,
                resolvedEpisodeId,
                item.episode,
                item.season,
                updateTime = item.watchedAt,
            )
            item.mediaUrl?.takeIf(String::isNotBlank)?.let { mediaUrl ->
                val type = runCatching { TvType.valueOf(item.tvType) }.getOrDefault(TvType.TvSeries)
                setKey(
                    DOWNLOAD_HEADER_CACHE,
                    parentId.toString(),
                    DownloadObjects.DownloadHeaderCached(
                        apiName = item.providerId,
                        url = mediaUrl,
                        type = type,
                        name = item.title,
                        poster = item.poster,
                        cacheTime = item.watchedAt,
                        id = parentId,
                    ),
                )
            }
        }
    }

    private fun uploadToFirestore(ownerId: String, item: HsWatchHistory, markSynced: Boolean) {
        val document = firestore.collection("users").document(ownerId)
            .collection("watch_history").document(documentId(item.stableKey))
        document.set(item.toFirestore(), SetOptions.merge())
            .addOnSuccessListener {
                if (markSynced) scope.launch {
                    dao.markSynced(ownerId, item.stableKey, item.watchedAt)
                }
            }
    }

    private fun mergeFromFirestore(ownerId: String, promoteToSupabase: Boolean = false) {
        firestore.collection("users").document(ownerId).collection("watch_history").get()
            .addOnSuccessListener { snapshot ->
                scope.launch {
                    snapshot.documents.forEach { doc ->
                        val provider = doc.getString("providerId") ?: "legacy"
                        val media = doc.getString("mediaId") ?: doc.get("channelId")?.toString() ?: doc.id
                        val episode = doc.getString("episodeId") ?: doc.get("channelId")?.toString() ?: doc.id
                        val legacyChannelId = doc.getString("legacyChannelId") ?: doc.get("channelId")?.toString()
                        val dub = doc.getString("dubStatus") ?: "none"
                        val stableKey = if (provider == "legacy") "legacy|${doc.id}" else
                            listOf(provider, media, dub).joinToString("|")
                        val watchedAt = (doc.get("watchedAt") as? Number)?.toLong() ?: 0L
                        val positionMs = ((doc.get("positionMs") ?: doc.get("positionSeconds")) as? Number)
                            ?.toLong()?.let { if (doc.contains("positionMs")) it else it * 1000L } ?: 0L
                        val durationMs = ((doc.get("durationMs") ?: doc.get("durationSeconds")) as? Number)
                            ?.toLong()?.let { if (doc.contains("durationMs")) it else it * 1000L } ?: 0L
                        mergeHistory(
                            ownerId,
                            HsWatchHistory(
                                ownerId = ownerId,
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
                                mediaUrl = doc.getString("mediaUrl"),
                                tvType = doc.getString("tvType") ?: TvType.TvSeries.name,
                                streamUrl = doc.getString("streamUrl"),
                                positionMs = positionMs,
                                durationMs = durationMs,
                                watchedAt = watchedAt,
                                isCompleted = doc.getBoolean("isCompleted") ?: false,
                                dirty = promoteToSupabase,
                            ),
                            markDirty = promoteToSupabase,
                        )
                    }
                    rebuildResumeCache(ownerId)
                    if (promoteToSupabase) flushToCloud()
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
        "mediaUrl" to mediaUrl,
        "tvType" to tvType,
        "positionMs" to positionMs,
        "durationMs" to durationMs,
        "watchedAt" to watchedAt,
        "isCompleted" to isCompleted,
        "channelId" to (legacyChannelId ?: episodeId),
        "channelName" to title,
        "groupTitle" to title,
        "logo" to poster,
        "positionSeconds" to positionMs / 1000L,
        "durationSeconds" to durationMs / 1000L,
        "streamUrl" to streamUrl,
    )

    private fun HsWatchHistory.toSupabase(ownerId: String): Map<String, Any?> = mapOf(
        "owner_id" to ownerId,
        "stable_key" to stableKey,
        "schema_version" to schemaVersion,
        "provider_id" to providerId,
        "media_id" to mediaId,
        "episode_id" to episodeId,
        "legacy_channel_id" to legacyChannelId,
        "dub_status" to dubStatus,
        "season" to season,
        "episode" to episode,
        "parent_id" to parentId,
        "legacy_episode_id" to legacyEpisodeId,
        "title" to title,
        "poster" to poster,
        "media_url" to mediaUrl,
        "tv_type" to tvType,
        "stream_url" to streamUrl,
        "position_ms" to positionMs,
        "duration_ms" to durationMs,
        "watched_at" to watchedAt,
        "is_completed" to isCompleted,
    )

    private fun JSONObject.toHistory(ownerId: String): HsWatchHistory? {
        val rawKey = optString("stable_key").takeIf(String::isNotBlank) ?: return null
        val providerId = optString("provider_id")
        val mediaId = optString("media_id")
        val dubStatus = optString("dub_status", "none")
        val stableKey = if (providerId.isNotBlank() && mediaId.isNotBlank() && !rawKey.startsWith("legacy|")) {
            listOf(providerId, mediaId, dubStatus).joinToString("|")
        } else {
            rawKey
        }
        return HsWatchHistory(
            ownerId = ownerId,
            stableKey = stableKey,
            schemaVersion = optInt("schema_version", 2),
            providerId = providerId,
            mediaId = mediaId,
            episodeId = optString("episode_id"),
            legacyChannelId = optNullableString("legacy_channel_id"),
            dubStatus = optString("dub_status", "none"),
            season = optNullableInt("season"),
            episode = optNullableInt("episode"),
            parentId = optNullableInt("parent_id"),
            legacyEpisodeId = optNullableInt("legacy_episode_id"),
            title = optString("title"),
            poster = optNullableString("poster"),
            mediaUrl = optNullableString("media_url"),
            tvType = optString("tv_type", TvType.TvSeries.name),
            streamUrl = optNullableString("stream_url"),
            positionMs = optLong("position_ms"),
            durationMs = optLong("duration_ms"),
            watchedAt = optLong("watched_at"),
            isCompleted = optBoolean("is_completed"),
            dirty = false,
        )
    }

    private suspend fun mergeHistory(
        ownerId: String,
        merged: HsWatchHistory,
        markDirty: Boolean = false,
    ) {
        val local = dao.find(ownerId, merged.stableKey)
        if (local != null && local.watchedAt >= merged.watchedAt) {
            if (markDirty && !local.dirty) {
                dao.upsert(local.copy(dirty = true))
            }
            return
        }
        dao.upsert(merged.copy(ownerId = ownerId, dirty = merged.dirty || markDirty))
    }

    private fun currentOwnerId(): String =
        HsAuthManager.currentHistoryOwnerUid()?.takeIf(String::isNotBlank) ?: DEFAULT_OWNER

    private fun JSONObject.optNullableString(name: String): String? =
        if (has(name) && !isNull(name)) optString(name).takeIf(String::isNotBlank) else null

    private fun JSONObject.optNullableInt(name: String): Int? =
        if (has(name) && !isNull(name)) optInt(name) else null

    private fun documentId(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private data class EpisodeIdentity(
        val stableKey: String,
        val providerId: String,
        val mediaId: String,
        val episodeId: String,
        val legacyChannelId: String?,
        val dubStatus: String,
    )

    private fun identity(meta: ResultEpisode): EpisodeIdentity {
        val payload = runCatching { JSONObject(meta.data) }.getOrNull()
        val providerId = payload?.optString("providerId")?.takeIf(String::isNotBlank) ?: meta.apiName
        val mediaId = payload?.optString("mediaId")?.takeIf(String::isNotBlank) ?: meta.parentId.toString()
        val episodeId = payload?.optString("episodeId")?.takeIf(String::isNotBlank) ?: meta.id.toString()
        val dubStatus = payload?.optString("dubStatus")?.takeIf(String::isNotBlank) ?: "none"
        return EpisodeIdentity(
            stableKey = listOf(providerId, mediaId, dubStatus).joinToString("|"),
            providerId = providerId,
            mediaId = mediaId,
            episodeId = episodeId,
            legacyChannelId = payload?.optString("legacyChannelId")?.takeIf(String::isNotBlank),
            dubStatus = dubStatus,
        )
    }
}
