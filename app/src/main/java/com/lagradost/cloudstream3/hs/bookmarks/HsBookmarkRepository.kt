package com.lagradost.cloudstream3.hs.bookmarks

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import com.lagradost.cloudstream3.hs.providers.HsBuiltInProviderIdentity
import com.lagradost.cloudstream3.hs.providers.YanHH3DDomainResolver
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

object HsBookmarkRepository {
    private const val DEFAULT_OWNER = "app-default"
    private const val PREFS = "hs_bookmark_repository"
    private const val RECORDS_PREFIX = "records_"
    private const val DELETIONS_PREFIX = "deletions_"
    private const val IMPORTED_LOCAL_PREFIX = "imported_local_"

    internal data class SyncedBookmarkRecord(
        val bookmarkKey: String,
        val localId: Int,
        val providerId: String,
        val apiName: String,
        val mediaUrl: String,
        val title: String,
        val poster: String?,
        val tvType: String,
        val year: Int?,
        val plot: String?,
        val tags: List<String>?,
        val watchStatus: Int,
        val isFavorite: Boolean,
        val bookmarkedAt: Long,
        val favoritesAt: Long,
        val updatedAtMs: Long,
        val dirty: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localMutex = Mutex()
    private val syncMutex = Mutex()
    private val flushRequests = Channel<String>(Channel.CONFLATED)

    private lateinit var appContext: Context

    @Volatile
    private var applyingCloudSync = false

    fun init(context: Context) {
        appContext = context.applicationContext
        scope.launch {
            for (ownerId in flushRequests) {
                syncMutex.withLock {
                    if (currentOwnerId() != ownerId) return@withLock
                    flushPendingDeletionsLocked(ownerId)
                    flushDirtyLocked(ownerId)
                }
            }
        }
        FirebaseAuth.getInstance().addAuthStateListener { onAccountChanged() }
        onAccountChanged()
    }

    fun onAccountChanged() {
        if (!::appContext.isInitialized) return
        scope.launch {
            val ownerId = currentOwnerId().takeUnless { it == DEFAULT_OWNER } ?: return@launch
            localMutex.withLock { seedLocalBookmarksIfNeeded(ownerId) }
            syncMutex.withLock {
                if (currentOwnerId() != ownerId) return@withLock
                flushPendingDeletionsLocked(ownerId)
                flushDirtyLocked(ownerId)
                mergeFromCloudLocked(ownerId)
            }
        }
    }

    fun mergeFromCloud() {
        if (!::appContext.isInitialized) return
        scope.launch {
            val ownerId = currentOwnerId().takeUnless { it == DEFAULT_OWNER } ?: return@launch
            syncMutex.withLock {
                if (currentOwnerId() != ownerId) return@withLock
                flushPendingDeletionsLocked(ownerId)
                flushDirtyLocked(ownerId)
                mergeFromCloudLocked(ownerId)
            }
        }
    }

    fun flushToCloud() {
        if (!::appContext.isInitialized) return
        val ownerId = currentOwnerId().takeUnless { it == DEFAULT_OWNER } ?: return
        flushRequests.trySend(ownerId)
    }

    fun onLocalStateMutated(
        id: Int?,
        previousBookmark: DataStoreHelper.BookmarkedData? = null,
        previousFavorite: DataStoreHelper.FavoritesData? = null,
    ) {
        if (!::appContext.isInitialized || id == null || applyingCloudSync) return
        val ownerId = currentOwnerId()
        if (ownerId == DEFAULT_OWNER) return

        val watchState = DataStoreHelper.getResultWatchState(id)
        val bookmark = DataStoreHelper.getBookmarkedData(id)
        val favorite = DataStoreHelper.getFavoritesData(id)
        val sourceBookmark = bookmark ?: previousBookmark
        val sourceFavorite = favorite ?: previousFavorite
        val metaName = sourceBookmark?.name ?: sourceFavorite?.name ?: return
        val metaUrl = sourceBookmark?.url ?: sourceFavorite?.url ?: return
        val metaApiName = sourceBookmark?.apiName ?: sourceFavorite?.apiName ?: return
        val metaPoster = sourceBookmark?.posterUrl ?: sourceFavorite?.posterUrl
        val metaType = (sourceBookmark?.type ?: sourceFavorite?.type ?: TvType.TvSeries).name
        val metaYear = sourceBookmark?.year ?: sourceFavorite?.year
        val metaPlot = sourceBookmark?.plot ?: sourceFavorite?.plot
        val metaTags = sourceBookmark?.tags ?: sourceFavorite?.tags
        val resolvedProviderId = HsBuiltInProviderIdentity.providerId(metaApiName) ?: metaApiName
        val bookmarkKey = canonicalBookmarkKey(metaApiName, metaUrl)
        val now = System.currentTimeMillis()
        val isDeleted = watchState == WatchType.NONE && favorite == null

        val record = if (isDeleted) {
            null
        } else {
            SyncedBookmarkRecord(
                bookmarkKey = bookmarkKey,
                localId = id,
                providerId = resolvedProviderId,
                apiName = HsBuiltInProviderIdentity.providerName(resolvedProviderId, metaUrl) ?: metaApiName,
                mediaUrl = metaUrl,
                title = metaName,
                poster = metaPoster,
                tvType = metaType,
                year = metaYear,
                plot = metaPlot,
                tags = metaTags,
                watchStatus = watchState.internalId,
                isFavorite = favorite != null,
                bookmarkedAt = bookmark?.bookmarkedTime ?: sourceBookmark?.bookmarkedTime ?: now,
                favoritesAt = favorite?.favoritesTime ?: sourceFavorite?.favoritesTime ?: 0L,
                updatedAtMs = now,
                dirty = true,
            )
        }

        scope.launch {
            localMutex.withLock {
                val records = readRecordsMap(ownerId)
                val deletions = readDeletionsMap(ownerId)
                if (record == null) {
                    records.remove(bookmarkKey)
                    deletions[bookmarkKey] = maxOf(deletions[bookmarkKey] ?: 0L, now)
                } else {
                    deletions.remove(bookmarkKey)
                    records[bookmarkKey] = record
                }
                writeRecordsMap(ownerId, records)
                writeDeletionsMap(ownerId, deletions)
            }
            flushRequests.trySend(ownerId)
        }
    }

    internal fun canonicalBookmarkKey(apiName: String, url: String): String {
        val cleanUrl = url.trim()
        val builtInId = HsBuiltInProviderIdentity.providerId(apiName)
            ?: HsBuiltInProviderIdentity.providerName(apiName, cleanUrl)
                ?.let(HsBuiltInProviderIdentity::providerId)
        if (builtInId != null) {
            val slug = cleanUrl
                .substringBefore('?')
                .substringBefore('#')
                .trimEnd('/')
                .substringAfterLast('/')
            return if (slug.isNotBlank()) "$builtInId|$slug" else "$builtInId|$cleanUrl"
        }
        return "${apiName.trim().lowercase()}|$cleanUrl"
    }

    internal fun mergeBookmarkRecords(
        local: SyncedBookmarkRecord?,
        remote: SyncedBookmarkRecord,
    ): SyncedBookmarkRecord =
        if (local != null && local.updatedAtMs > remote.updatedAtMs) {
            local
        } else {
            remote.copy(dirty = false)
        }

    private suspend fun seedLocalBookmarksIfNeeded(ownerId: String) {
        val prefs = preferences()
        val importedKey = IMPORTED_LOCAL_PREFIX + ownerId
        if (prefs.getBoolean(importedKey, false)) return

        val records = readRecordsMap(ownerId)
        val now = System.currentTimeMillis()
        val favoritesById = DataStoreHelper.getAllFavorites()
            .mapNotNull { fav -> fav.id?.let { it to fav } }
            .toMap()
        val bookmarksById = DataStoreHelper.getAllBookmarkedData()
            .mapNotNull { bm -> bm.id?.let { it to bm } }
            .toMap()

        val allIds = (favoritesById.keys + bookmarksById.keys).distinct()
        allIds.forEach { id ->
            val bookmark = bookmarksById[id]
            val favorite = favoritesById[id]
            val watchType = DataStoreHelper.getResultWatchState(id)
            if (watchType == WatchType.NONE && favorite == null) return@forEach
            val apiName = bookmark?.apiName ?: favorite?.apiName ?: return@forEach
            val mediaUrl = bookmark?.url ?: favorite?.url ?: return@forEach
            val title = bookmark?.name ?: favorite?.name ?: return@forEach
            val providerId = HsBuiltInProviderIdentity.providerId(apiName) ?: apiName
            val key = canonicalBookmarkKey(apiName, mediaUrl)
            if (records.containsKey(key)) return@forEach
            records[key] = SyncedBookmarkRecord(
                bookmarkKey = key,
                localId = id,
                providerId = providerId,
                apiName = HsBuiltInProviderIdentity.providerName(providerId, mediaUrl) ?: apiName,
                mediaUrl = mediaUrl,
                title = title,
                poster = bookmark?.posterUrl ?: favorite?.posterUrl,
                tvType = (bookmark?.type ?: favorite?.type ?: TvType.TvSeries).name,
                year = bookmark?.year ?: favorite?.year,
                plot = bookmark?.plot ?: favorite?.plot,
                tags = bookmark?.tags ?: favorite?.tags,
                watchStatus = watchType.internalId,
                isFavorite = favorite != null,
                bookmarkedAt = bookmark?.bookmarkedTime ?: now,
                favoritesAt = favorite?.favoritesTime ?: 0L,
                updatedAtMs = maxOf(
                    bookmark?.latestUpdatedTime ?: 0L,
                    favorite?.latestUpdatedTime ?: 0L,
                    now,
                ),
                dirty = true,
            )
        }
        writeRecordsMap(ownerId, records)
        prefs.edit().putBoolean(importedKey, true).apply()
    }

    private suspend fun flushPendingDeletionsLocked(ownerId: String) {
        if (currentOwnerId() != ownerId) return
        val deletionsSnapshot = localMutex.withLock { readDeletionsMap(ownerId).toMap() }
        if (deletionsSnapshot.isEmpty()) return

        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials(ownerId)
        val acknowledged = mutableListOf<String>()

        deletionsSnapshot.forEach { (key, deletedAt) ->
            if (currentOwnerId() != ownerId) return
            val ok = when {
                supabaseOwner == ownerId -> HsSupabaseClient.deleteBookmark(ownerId, key, deletedAt)
                device != null -> HsSupabaseClient.deleteBookmarkForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    key,
                    deletedAt,
                )
                else -> false
            }
            if (ok) acknowledged += key
        }
        if (acknowledged.isNotEmpty()) {
            localMutex.withLock {
                val liveDeletions = readDeletionsMap(ownerId)
                acknowledged.forEach { key ->
                    if (liveDeletions[key] == deletionsSnapshot[key]) {
                        liveDeletions.remove(key)
                    }
                }
                writeDeletionsMap(ownerId, liveDeletions)
            }
        }
    }

    private suspend fun flushDirtyLocked(ownerId: String) {
        if (currentOwnerId() != ownerId) return
        val dirtySnapshot = localMutex.withLock {
            readRecordsMap(ownerId).values.filter(SyncedBookmarkRecord::dirty)
        }
        if (dirtySnapshot.isEmpty()) return

        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials(ownerId)
        val synced = mutableMapOf<String, Long>()

        dirtySnapshot.forEach { item ->
            if (currentOwnerId() != ownerId) return
            val payload = item.toSupabase()
            val ok = when {
                supabaseOwner == ownerId -> HsSupabaseClient.upsertBookmark(ownerId, payload)
                device != null -> HsSupabaseClient.upsertBookmarkForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    payload,
                )
                else -> false
            }
            if (ok) synced[item.bookmarkKey] = item.updatedAtMs
        }
        if (synced.isNotEmpty()) {
            localMutex.withLock {
                val records = readRecordsMap(ownerId)
                synced.forEach { (key, updatedAtMs) ->
                    val current = records[key]
                    if (current != null && current.updatedAtMs <= updatedAtMs) {
                        records[key] = current.copy(dirty = false)
                    }
                }
                writeRecordsMap(ownerId, records)
            }
        }
    }

    private suspend fun mergeFromCloudLocked(ownerId: String) {
        if (currentOwnerId() != ownerId) return
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials(ownerId)
        val rows = when {
            supabaseOwner == ownerId -> HsSupabaseClient.fetchBookmarks(ownerId)
            device != null -> HsSupabaseClient.fetchBookmarksForDevice(
                device.deviceId,
                device.deviceSecret,
            )
            else -> null
        } ?: return
        if (currentOwnerId() != ownerId) return

        localMutex.withLock {
            if (currentOwnerId() != ownerId) return@withLock
            applyCloudRowsLocked(ownerId, rows)
        }
    }

    private fun applyCloudRowsLocked(ownerId: String, rows: JSONArray) {
        val records = readRecordsMap(ownerId)
        val deletions = readDeletionsMap(ownerId)
        val remoteKeys = HashSet<String>()
        val existingIdByCanonicalKey = HashMap<String, Int>()
        DataStoreHelper.getAllBookmarkedData().forEach { bm ->
            bm.id?.let { existingIdByCanonicalKey[canonicalBookmarkKey(bm.apiName, bm.url)] = it }
        }
        DataStoreHelper.getAllFavorites().forEach { fav ->
            fav.id?.let { existingIdByCanonicalKey.putIfAbsent(canonicalBookmarkKey(fav.apiName, fav.url), it) }
        }

        val pendingRemoteApplies = mutableListOf<SyncedBookmarkRecord>()
        for (index in 0 until rows.length()) {
            val remote = rows.optJSONObject(index)?.toRecord() ?: continue
            val pendingDeletedAt = deletions[remote.bookmarkKey]
            if (pendingDeletedAt != null && pendingDeletedAt >= remote.updatedAtMs) continue

            remoteKeys.add(remote.bookmarkKey)
            val local = records[remote.bookmarkKey]
            val merged = mergeBookmarkRecords(local, remote)
            records[remote.bookmarkKey] = merged
            if (merged === remote || !merged.dirty) {
                pendingRemoteApplies += merged
            }
        }

        val removedLocalIds = mutableListOf<Int>()
        val toRemoveKeys = records.values
            .filter { !it.dirty && it.bookmarkKey !in remoteKeys }
            .map(SyncedBookmarkRecord::bookmarkKey)
        toRemoveKeys.forEach { key ->
            val removed = records.remove(key)
            val targetId = existingIdByCanonicalKey[key] ?: removed?.localId
            if (targetId != null && targetId != 0) {
                removedLocalIds += targetId
            }
        }

        writeRecordsMap(ownerId, records)

        applyingCloudSync = true
        try {
            removedLocalIds.forEach { localId ->
                DataStoreHelper.deleteBookmarkedData(localId)
                DataStoreHelper.removeFavoritesData(localId)
            }
            pendingRemoteApplies.forEach { rec ->
                val resolvedUrl = resolveActiveMediaUrl(rec.providerId, rec.mediaUrl)
                val targetId = existingIdByCanonicalKey[rec.bookmarkKey]
                    ?: rec.localId.takeIf { it != 0 && !isIdOccupiedByDifferentKey(it, rec.bookmarkKey) }
                    ?: stableSyntheticId(rec.bookmarkKey)
                val tvType = runCatching { TvType.valueOf(rec.tvType) }.getOrDefault(TvType.TvSeries)
                val apiName = HsBuiltInProviderIdentity.providerName(rec.providerId, resolvedUrl)
                    ?: rec.apiName
                val watchType = WatchType.fromInternalId(rec.watchStatus)
                DataStoreHelper.setResultWatchState(targetId, watchType.internalId)
                if (watchType != WatchType.NONE) {
                    DataStoreHelper.setBookmarkedData(
                        targetId,
                        DataStoreHelper.BookmarkedData(
                            bookmarkedTime = rec.bookmarkedAt.takeIf { it > 0L } ?: rec.updatedAtMs,
                            id = targetId,
                            latestUpdatedTime = rec.updatedAtMs,
                            name = rec.title,
                            url = resolvedUrl,
                            apiName = apiName,
                            type = tvType,
                            posterUrl = rec.poster,
                            year = rec.year,
                            plot = rec.plot,
                            tags = rec.tags,
                        ),
                    )
                }
                if (rec.isFavorite) {
                    DataStoreHelper.setFavoritesData(
                        targetId,
                        DataStoreHelper.FavoritesData(
                            favoritesTime = rec.favoritesAt.takeIf { it > 0L } ?: rec.updatedAtMs,
                            id = targetId,
                            latestUpdatedTime = rec.updatedAtMs,
                            name = rec.title,
                            url = resolvedUrl,
                            apiName = apiName,
                            type = tvType,
                            posterUrl = rec.poster,
                            year = rec.year,
                            plot = rec.plot,
                            tags = rec.tags,
                        ),
                    )
                } else {
                    DataStoreHelper.removeFavoritesData(targetId)
                }
            }
        } finally {
            applyingCloudSync = false
        }

        if (removedLocalIds.isNotEmpty() || pendingRemoteApplies.isNotEmpty()) {
            MainActivity.bookmarksUpdatedEvent(true)
            MainActivity.reloadLibraryEvent(true)
        }
    }

    private fun isIdOccupiedByDifferentKey(id: Int, expectedKey: String): Boolean {
        val existingBookmark = DataStoreHelper.getBookmarkedData(id)
        if (existingBookmark != null &&
            canonicalBookmarkKey(existingBookmark.apiName, existingBookmark.url) != expectedKey
        ) {
            return true
        }
        val existingFavorite = DataStoreHelper.getFavoritesData(id)
        if (existingFavorite != null &&
            canonicalBookmarkKey(existingFavorite.apiName, existingFavorite.url) != expectedKey
        ) {
            return true
        }
        return false
    }

    private fun resolveActiveMediaUrl(providerId: String, storedUrl: String): String {
        if (providerId == HsBuiltInProviderIdentity.YANHH3D || YanHH3DDomainResolver.matchesUrl(storedUrl)) {
            val active = YanHH3DDomainResolver.activeOrigin() ?: YanHH3DDomainResolver.DEFAULT_DOMAIN
            return YanHH3DDomainResolver.rewriteToActiveDomain(storedUrl, active)
        }
        return storedUrl
    }

    private fun stableSyntheticId(key: String): Int =
        (key.hashCode() and 0x7fffffff).let { if (it == 0) 1 else it }

    private fun currentOwnerId(): String =
        HsAuthManager.currentHistoryOwnerUid()?.takeIf(String::isNotBlank) ?: DEFAULT_OWNER

    private fun preferences() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun readRecordsMap(ownerId: String): MutableMap<String, SyncedBookmarkRecord> {
        val raw = preferences().getString(RECORDS_PREFIX + ownerId, null) ?: return mutableMapOf()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return mutableMapOf()
        val map = mutableMapOf<String, SyncedBookmarkRecord>()
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.toLocalJsonRecord()?.let { map[it.bookmarkKey] = it }
        }
        return map
    }

    private fun writeRecordsMap(ownerId: String, records: Map<String, SyncedBookmarkRecord>) {
        val array = JSONArray()
        records.values.forEach { array.put(it.toLocalJson()) }
        preferences().edit().putString(RECORDS_PREFIX + ownerId, array.toString()).apply()
    }

    private fun readDeletionsMap(ownerId: String): MutableMap<String, Long> {
        val raw = preferences().getString(DELETIONS_PREFIX + ownerId, null) ?: return mutableMapOf()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return mutableMapOf()
        val map = mutableMapOf<String, Long>()
        obj.keys().forEach { key -> map[key] = obj.optLong(key, 0L) }
        return map
    }

    private fun writeDeletionsMap(ownerId: String, deletions: Map<String, Long>) {
        val obj = JSONObject()
        deletions.forEach { (key, deletedAt) -> obj.put(key, deletedAt) }
        preferences().edit().putString(DELETIONS_PREFIX + ownerId, obj.toString()).apply()
    }

    private fun SyncedBookmarkRecord.toSupabase(): Map<String, Any?> = mapOf(
        "bookmark_key" to bookmarkKey,
        "local_id" to localId,
        "provider_id" to providerId,
        "api_name" to apiName,
        "media_url" to mediaUrl,
        "title" to title,
        "poster" to poster,
        "tv_type" to tvType,
        "year" to year,
        "plot" to plot,
        "tags" to tags,
        "watch_status" to watchStatus,
        "is_favorite" to isFavorite,
        "bookmarked_at" to bookmarkedAt,
        "favorites_at" to favoritesAt,
        "updated_at_ms" to updatedAtMs,
    )

    private fun JSONObject.toRecord(): SyncedBookmarkRecord? {
        val key = optString("bookmark_key").takeIf(String::isNotBlank) ?: return null
        val mediaUrl = optString("media_url").takeIf(String::isNotBlank) ?: return null
        val tagsArray = optJSONArray("tags")
        val tags = tagsArray?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }
        return SyncedBookmarkRecord(
            bookmarkKey = key,
            localId = optInt("local_id", 0),
            providerId = optString("provider_id"),
            apiName = optString("api_name"),
            mediaUrl = mediaUrl,
            title = optString("title"),
            poster = if (has("poster") && !isNull("poster")) optString("poster").takeIf(String::isNotBlank) else null,
            tvType = optString("tv_type", TvType.TvSeries.name),
            year = if (has("year") && !isNull("year")) optInt("year") else null,
            plot = if (has("plot") && !isNull("plot")) optString("plot").takeIf(String::isNotBlank) else null,
            tags = tags,
            watchStatus = optInt("watch_status", WatchType.NONE.internalId),
            isFavorite = optBoolean("is_favorite", false),
            bookmarkedAt = optLong("bookmarked_at", 0L),
            favoritesAt = optLong("favorites_at", 0L),
            updatedAtMs = optLong("updated_at_ms", 0L),
            dirty = false,
        )
    }

    private fun SyncedBookmarkRecord.toLocalJson(): JSONObject = JSONObject().apply {
        put("bookmark_key", bookmarkKey)
        put("local_id", localId)
        put("provider_id", providerId)
        put("api_name", apiName)
        put("media_url", mediaUrl)
        put("title", title)
        put("poster", poster)
        put("tv_type", tvType)
        put("year", year)
        put("plot", plot)
        tags?.let { put("tags", JSONArray(it)) }
        put("watch_status", watchStatus)
        put("is_favorite", isFavorite)
        put("bookmarked_at", bookmarkedAt)
        put("favorites_at", favoritesAt)
        put("updated_at_ms", updatedAtMs)
        put("dirty", dirty)
    }

    private fun JSONObject.toLocalJsonRecord(): SyncedBookmarkRecord? =
        toRecord()?.copy(dirty = optBoolean("dirty", false))
}
