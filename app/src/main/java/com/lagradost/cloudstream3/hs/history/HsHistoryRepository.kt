package com.lagradost.cloudstream3.hs.history

import android.content.Context
import android.os.SystemClock
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import com.lagradost.cloudstream3.hs.providers.HsBuiltInProviderIdentity
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object HsHistoryRepository {
    private const val DEFAULT_OWNER = "app-default"
    private const val PREFS = "hs_history_repository"
    private const val ACTIVE_OWNER = "active_owner"
    private const val IMPORTED_DEFAULT_PREFIX = "imported_default_"
    private const val FIRESTORE_MIGRATED_PREFIX = "firestore_migrated_"
    private const val CLEAR_ALL_OPERATION = "all"
    private const val STABLE_KEY_OPERATION_PREFIX = "key:"
    private const val PARENT_OPERATION_PREFIX = "parent:"
    private const val LOCAL_WRITE_INTERVAL_MS = 5_000L
    private const val AUTO_FLUSH_INTERVAL_MS = 20_000L
    private const val CONTINUE_WATCHING_REMOTE_TIMEOUT_MS = 8_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localMutex = Mutex()
    private val syncMutex = Mutex()
    private val flushRequests = Channel<String>(Channel.CONFLATED)
    private val lastLocalWrite = ConcurrentHashMap<String, Long>()
    private var lastCloudFlush = 0L
    private lateinit var appContext: Context
    private lateinit var dao: HsWatchHistoryDao
    private val firestore by lazy { FirebaseFirestore.getInstance() }

    fun init(context: Context) {
        appContext = context.applicationContext
        dao = HsHistoryDatabase.get(appContext).history()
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

    /** Called after sign-in, sign-out, or a TV pairing changes the effective history owner. */
    fun onAccountChanged() {
        if (!::dao.isInitialized) return
        scope.launch {
            localMutex.withLock { synchronizeOwner() }
            syncMutex.withLock {
                val ownerId = currentOwnerId().takeUnless { it == DEFAULT_OWNER }
                    ?: return@withLock
                flushPendingDeletionsLocked(ownerId)
                flushDirtyLocked(ownerId)
                mergeFromCloudLocked(ownerId)
            }
        }
    }

    /** Every regular provider and installed plugin participates in account history. */
    fun handles(meta: ResultEpisode): Boolean = meta.apiName.isNotBlank()

    fun recordImmediate(meta: ResultEpisode, positionMs: Long, durationMs: Long) {
        record(meta, positionMs, durationMs, forceLocalWrite = true, flushNow = true)
    }

    /** Seek/pause should bypass the local throttle, not send a network request on every press. */
    fun recordCheckpoint(meta: ResultEpisode, positionMs: Long, durationMs: Long) {
        record(meta, positionMs, durationMs, forceLocalWrite = true)
    }

    fun record(meta: ResultEpisode, positionMs: Long, durationMs: Long) {
        record(meta, positionMs, durationMs, forceLocalWrite = false)
    }

    private fun record(
        meta: ResultEpisode,
        positionMs: Long,
        durationMs: Long,
        forceLocalWrite: Boolean,
        flushNow: Boolean = false,
    ) {
        if (!handles(meta) || !::dao.isInitialized || durationMs < 30_000L || positionMs !in 0..durationMs) return
        val ownerId = currentOwnerId()
        val identity = identity(meta)
        val writeKey = "$ownerId|${identity.stableKey}"
        val elapsed = SystemClock.elapsedRealtime()
        val now = System.currentTimeMillis()
        val last = lastLocalWrite[writeKey]
        if (!forceLocalWrite && last != null && elapsed - last < LOCAL_WRITE_INTERVAL_MS) return
        lastLocalWrite[writeKey] = elapsed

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
            val shouldFlush = localMutex.withLock {
                val existing = dao.find(ownerId, item.stableKey)
                if (existing != null && existing.watchedAt > now) return@withLock false
                val deletedAt = dao.pendingDeletions(ownerId).filter {
                    it.clearAll || it.stableKey == item.stableKey ||
                        (it.parentId != null && it.parentId == item.parentId)
                }.maxOfOrNull(HsHistoryDeletion::deletedAt)
                if (deletedAt != null && deletedAt >= now) return@withLock false
                dao.upsert(item)
                if (ownerId != DEFAULT_OWNER && (flushNow ||
                        now - lastCloudFlush >= AUTO_FLUSH_INTERVAL_MS)) {
                    lastCloudFlush = now
                    true
                } else false
            }
            if (shouldFlush) flushRequests.trySend(ownerId)
        }
    }

    fun deleteHistoryByParentId(parentId: Int?) {
        if (parentId == null || !::dao.isInitialized) return
        val ownerId = currentOwnerId()
        scope.launch {
            localMutex.withLock {
                val rows = dao.byParentId(ownerId, parentId)
                val unmatchedNullParentRows = (dao.all(ownerId) + dao.all(DEFAULT_OWNER))
                    .distinctBy(HsWatchHistory::stableKey)
                    .filter { row ->
                        row.parentId == null &&
                            (resolveParentId(row) == parentId || stableSyntheticId(row.stableKey) == parentId)
                    }
                val combinedRows = (rows + unmatchedNullParentRows).distinctBy(HsWatchHistory::stableKey)
                if (ownerId != DEFAULT_OWNER) {
                    val deletedAt = System.currentTimeMillis()
                    if (combinedRows.isEmpty()) {
                        queueDeletion(ownerId, parentId = parentId, deletedAt = deletedAt)
                    } else {
                        combinedRows.forEach { row ->
                            queueDeletion(ownerId, stableKey = row.stableKey, deletedAt = deletedAt)
                        }
                    }
                }
                dao.deleteByParentId(ownerId, parentId)
                dao.deleteByParentId(DEFAULT_OWNER, parentId)
                unmatchedNullParentRows.forEach { row ->
                    dao.deleteByStableKey(ownerId, row.stableKey)
                    dao.deleteByStableKey(DEFAULT_OWNER, row.stableKey)
                }
                deleteLegacyFirestore(ownerId, combinedRows.map(HsWatchHistory::stableKey), parentId)
                rebuildResumeCache(ownerId, clearLocalWhenEmpty = true)
            }
            if (ownerId != DEFAULT_OWNER) flushRequests.trySend(ownerId)
        }
    }

    fun deleteHistoryByStableKey(stableKey: String?) {
        if (stableKey.isNullOrEmpty() || !::dao.isInitialized) return
        val ownerId = currentOwnerId()
        scope.launch {
            localMutex.withLock {
                if (ownerId != DEFAULT_OWNER) {
                    queueDeletion(
                        ownerId,
                        stableKey = stableKey,
                        deletedAt = System.currentTimeMillis(),
                    )
                }
                dao.deleteByStableKey(ownerId, stableKey)
                dao.deleteByStableKey(DEFAULT_OWNER, stableKey)
                deleteLegacyFirestore(ownerId, listOf(stableKey), null)
                rebuildResumeCache(ownerId, clearLocalWhenEmpty = true)
            }
            if (ownerId != DEFAULT_OWNER) flushRequests.trySend(ownerId)
        }
    }

    fun deleteAllHistory() {
        if (!::dao.isInitialized) return
        val ownerId = currentOwnerId()
        scope.launch {
            localMutex.withLock {
                if (ownerId != DEFAULT_OWNER) {
                    queueDeletion(
                        ownerId,
                        clearAll = true,
                        deletedAt = System.currentTimeMillis(),
                    )
                }
                dao.deleteAll(ownerId)
                dao.deleteAll(DEFAULT_OWNER)
                deleteLegacyFirestore(ownerId, emptyList(), null, clearAll = true)
                rebuildResumeCache(ownerId, clearLocalWhenEmpty = true)
            }
            if (ownerId != DEFAULT_OWNER) flushRequests.trySend(ownerId)
        }
    }

    suspend fun loadContinueWatching(
        readLocalDataStore: suspend () -> List<DataStoreHelper.ResumeWatchingResult>,
    ): List<DataStoreHelper.ResumeWatchingResult> {
        val signedInOwner = HsAuthManager.currentHistoryOwnerUid()?.takeIf(String::isNotBlank)

        val readLocalFallback: suspend () -> List<DataStoreHelper.ResumeWatchingResult> = {
            val fromDataStore = readLocalDataStore()
            if (fromDataStore.isNotEmpty() || !::dao.isInitialized) {
                fromDataStore
            } else {
                withContext(Dispatchers.IO) {
                    localMutex.withLock {
                        val ownerForPending = signedInOwner ?: DEFAULT_OWNER
                        val pending = dao.pendingDeletions(ownerForPending)
                        val clearAllPending = pending.any(HsHistoryDeletion::clearAll)
                        if (clearAllPending) return@withLock emptyList()
                        val pendingKeys = pending.mapNotNull(HsHistoryDeletion::stableKey).toHashSet()
                        val pendingParents = pending.mapNotNull(HsHistoryDeletion::parentId).toHashSet()

                        val combined = buildList {
                            if (signedInOwner != null) addAll(dao.all(signedInOwner))
                            addAll(dao.all(DEFAULT_OWNER))
                        }
                            .asSequence()
                            .filter { row ->
                                row.stableKey !in pendingKeys &&
                                    row.parentId?.let(pendingParents::contains) != true &&
                                    isResumablePosition(row.positionMs, row.durationMs, row.isCompleted)
                            }
                            .sortedByDescending(HsWatchHistory::watchedAt)
                            .mapNotNull { row -> row.toResumeWatchingResult()?.let { row to it } }
                            .distinctBy { (_, card) -> card.parentId ?: card.id }
                            .toList()

                        combined.asReversed().forEach { (row, _) ->
                            restoreResumeItem(row, row.legacyEpisodeId ?: row.episodeId.toIntOrNull(), row.durationMs)
                        }
                        combined.map { (_, card) -> card }
                    }
                }
            }
        }

        val fetchRemoteFirst: suspend () -> List<DataStoreHelper.ResumeWatchingResult>? = remote@{
            val ownerId = signedInOwner ?: return@remote null
            if (!::dao.isInitialized) return@remote null
            withTimeoutOrNull(CONTINUE_WATCHING_REMOTE_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    localMutex.withLock { synchronizeOwner(notifyUi = false) }
                    syncMutex.withLock {
                        if (currentOwnerId() != ownerId) return@withLock null
                        flushPendingDeletionsLocked(ownerId)
                        flushDirtyLocked(ownerId)
                        val snapshot = fetchCloudSnapshot(ownerId) ?: return@withLock null
                        localMutex.withLock {
                            if (currentOwnerId() != ownerId) return@withLock null
                            mergeCloudRows(ownerId, snapshot, notifyUi = false)
                            val pending = dao.pendingDeletions(ownerId)
                            val clearAllPending = pending.any(HsHistoryDeletion::clearAll)
                            if (clearAllPending) return@withLock emptyList()
                            val pendingKeys = pending.mapNotNull(HsHistoryDeletion::stableKey).toHashSet()
                            val pendingParents = pending.mapNotNull(HsHistoryDeletion::parentId).toHashSet()

                            buildList {
                                for (index in 0 until snapshot.rows.length()) {
                                    val row = snapshot.rows.optJSONObject(index)?.toHistory(ownerId) ?: continue
                                    if (row.stableKey in pendingKeys ||
                                        row.parentId?.let(pendingParents::contains) == true
                                    ) continue
                                    add(row)
                                }
                            }
                                .asSequence()
                                .filter { isResumablePosition(it.positionMs, it.durationMs, it.isCompleted) }
                                .sortedByDescending(HsWatchHistory::watchedAt)
                                .mapNotNull { it.toResumeWatchingResult() }
                                .distinctBy { it.parentId ?: it.id }
                                .toList()
                        }
                    }
                }
            }
        }

        return resolveContinueWatching(
            isSignedIn = signedInOwner != null,
            fetchRemote = fetchRemoteFirst,
            readLocal = readLocalFallback,
        )
    }

    internal suspend fun <T> resolveContinueWatching(
        isSignedIn: Boolean,
        fetchRemote: suspend () -> List<T>?,
        readLocal: suspend () -> List<T>,
    ): List<T> {
        if (!isSignedIn) return readLocal()
        val remote = fetchRemote()
        return if (!remote.isNullOrEmpty()) remote else readLocal()
    }

    internal fun isResumablePosition(
        positionMs: Long,
        durationMs: Long,
        isCompleted: Boolean,
    ): Boolean = !isCompleted &&
        durationMs >= 30_000L &&
        positionMs > 0L &&
        positionMs < durationMs &&
        positionMs * 100L / durationMs < 95L

    internal fun stableSyntheticId(value: String): Int =
        (value.hashCode() and 0x7fffffff).let { if (it == 0) 1 else it }

    fun resolveResume(meta: ResultEpisode, durationMs: Long, callback: (Long?) -> Unit) {
        if (!::dao.isInitialized || durationMs < 30_000L) {
            callback(null)
            return
        }
        val ownerId = currentOwnerId()
        val identity = identity(meta)
        scope.launch {
            val exact = dao.find(ownerId, identity.stableKey)
            val item = (exact ?: identity.legacyChannelId?.let {
                dao.findByLegacyChannelId(ownerId, it)
            })?.takeIf { stored -> matchesEpisode(stored, meta, identity) }
            val position = item?.positionMs?.takeIf {
                !item.isCompleted && it > 0L && it < durationMs && it * 100L / durationMs < 95L
            }
            if (currentOwnerId() != ownerId) {
                callback(null)
                return@launch
            }
            if (position != null) restoreResumeItem(item, meta.id, durationMs)
            callback(position)
        }
    }

    /** Episode-scoped key used to reject stale asynchronous resume callbacks after switching. */
    fun identityKey(meta: ResultEpisode): String = identity(meta).let {
        "${it.stableKey}|${it.episodeId}"
    }

    internal fun matchesEpisode(
        storedEpisodeId: String,
        storedLegacyEpisodeId: Int?,
        storedLegacyChannelId: String?,
        meta: ResultEpisode,
    ): Boolean = matchesEpisode(
        storedEpisodeId,
        storedLegacyEpisodeId,
        storedLegacyChannelId,
        meta,
        identity(meta),
    )

    private fun matchesEpisode(
        stored: HsWatchHistory,
        meta: ResultEpisode,
        identity: EpisodeIdentity,
    ): Boolean = matchesEpisode(
        stored.episodeId,
        stored.legacyEpisodeId,
        stored.legacyChannelId,
        meta,
        identity,
    )

    private fun matchesEpisode(
        storedEpisodeId: String,
        storedLegacyEpisodeId: Int?,
        storedLegacyChannelId: String?,
        meta: ResultEpisode,
        identity: EpisodeIdentity,
    ): Boolean = storedEpisodeId == identity.episodeId ||
        storedLegacyEpisodeId == meta.id ||
        (identity.legacyChannelId != null && storedLegacyChannelId == identity.legacyChannelId)

    fun flushToCloud() {
        if (!::dao.isInitialized) return
        val ownerId = currentOwnerId().takeUnless { it == DEFAULT_OWNER } ?: return
        flushRequests.trySend(ownerId)
    }

    fun mergeFromCloud() {
        if (!::dao.isInitialized) return
        scope.launch {
            syncMutex.withLock {
                val ownerId = currentOwnerId().takeUnless { it == DEFAULT_OWNER }
                    ?: return@withLock
                // Flush first. If another device deleted a dirty local row, the server-side
                // tombstone suppresses that stale upload and the following merge removes it.
                flushPendingDeletionsLocked(ownerId)
                flushDirtyLocked(ownerId)
                mergeFromCloudLocked(ownerId)
            }
        }
    }

    private suspend fun flushDirtyLocked(ownerId: String) {
        if (currentOwnerId() != ownerId) return
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials(ownerId)
        dao.dirty(ownerId).forEach { item ->
            if (currentOwnerId() != ownerId) return
            val uploaded = when {
                supabaseOwner == ownerId -> HsSupabaseClient.upsertHistory(ownerId, item.toSupabase(ownerId))
                device != null -> HsSupabaseClient.upsertHistoryForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    item.toSupabase(ownerId),
                )
                else -> false
            }
            if (uploaded) {
                dao.markSynced(ownerId, item.stableKey, item.watchedAt)
            } else if (device == null && currentOwnerId() == ownerId) {
                uploadToFirestore(ownerId, item, markSynced = supabaseOwner == null)
            }
        }
    }

    private suspend fun flushPendingDeletionsLocked(ownerId: String) {
        if (currentOwnerId() != ownerId) return
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials(ownerId)
        dao.pendingDeletions(ownerId).forEach { deletion ->
            if (currentOwnerId() != ownerId) return
            val deleted = when {
                supabaseOwner == ownerId -> HsSupabaseClient.deleteHistory(
                    ownerId = ownerId,
                    stableKey = deletion.stableKey,
                    parentId = deletion.parentId,
                    clearAll = deletion.clearAll,
                    deletedAt = deletion.deletedAt,
                )
                device != null -> HsSupabaseClient.deleteHistoryForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    stableKey = deletion.stableKey,
                    parentId = deletion.parentId,
                    clearAll = deletion.clearAll,
                    deletedAt = deletion.deletedAt,
                )
                else -> false
            }
            if (deleted) {
                dao.acknowledgeDeletion(ownerId, deletion.operationKey, deletion.deletedAt)
            }
        }
    }

    private suspend fun fetchCloudSnapshot(ownerId: String): HsSupabaseClient.HistorySnapshot? {
        if (currentOwnerId() != ownerId) return null
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        val device = HsAuthManager.currentPairingDeviceCredentials(ownerId)
        return when {
            supabaseOwner == ownerId -> HsSupabaseClient.fetchHistory(ownerId)
            device != null -> HsSupabaseClient.fetchHistoryForDevice(
                device.deviceId,
                device.deviceSecret,
            )?.let { HsSupabaseClient.HistorySnapshot(it, complete = true) }
            else -> null
        }
    }

    private suspend fun mergeFromCloudLocked(ownerId: String) {
        val snapshot = fetchCloudSnapshot(ownerId)
        if (currentOwnerId() != ownerId) return
        if (snapshot == null) {
            val preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!preferences.getBoolean(FIRESTORE_MIGRATED_PREFIX + ownerId, false)) {
                mergeFromFirestore(ownerId)
            }
            return
        }
        localMutex.withLock {
            if (currentOwnerId() != ownerId) return@withLock
            mergeCloudRows(ownerId, snapshot)
        }
    }

    private suspend fun mergeCloudRows(
        ownerId: String,
        snapshot: HsSupabaseClient.HistorySnapshot,
        notifyUi: Boolean = true,
    ) {
        val rows = snapshot.rows
        val pending = dao.pendingDeletions(ownerId)
        val clearAllPending = pending.any(HsHistoryDeletion::clearAll)
        val pendingKeys = pending.mapNotNull(HsHistoryDeletion::stableKey).toHashSet()
        val pendingParents = pending.mapNotNull(HsHistoryDeletion::parentId).toHashSet()
        val cloudKeys = HashSet<String>()
        for (index in 0 until rows.length()) {
            rows.optJSONObject(index)?.toHistory(ownerId)?.let { history ->
                if (clearAllPending || history.stableKey in pendingKeys ||
                    history.parentId?.let(pendingParents::contains) == true
                ) return@let
                cloudKeys.add(history.stableKey)
                mergeHistory(ownerId, history)
            }
        }
        if (snapshot.complete) {
            dao.all(ownerId).forEach { local ->
                if (!local.dirty && local.stableKey !in cloudKeys) {
                    dao.deleteByStableKey(ownerId, local.stableKey)
                }
            }
        }
        rebuildResumeCache(ownerId, notifyUi = notifyUi)
        maybePromoteLegacyFirestore(ownerId)
    }

    private suspend fun queueDeletion(
        ownerId: String,
        stableKey: String? = null,
        parentId: Int? = null,
        clearAll: Boolean = false,
        deletedAt: Long,
    ) {
        val operationKey = when {
            clearAll -> CLEAR_ALL_OPERATION
            stableKey != null -> STABLE_KEY_OPERATION_PREFIX + stableKey
            parentId != null -> PARENT_OPERATION_PREFIX + parentId
            else -> return
        }
        dao.upsertDeletion(
            HsHistoryDeletion(
                ownerId = ownerId,
                operationKey = operationKey,
                stableKey = stableKey,
                parentId = parentId,
                clearAll = clearAll,
                deletedAt = deletedAt,
            ),
        )
    }

    private suspend fun synchronizeOwner(notifyUi: Boolean = true) {
        val preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previousOwner = preferences.getString(ACTIVE_OWNER, DEFAULT_OWNER) ?: DEFAULT_OWNER
        val newOwner = currentOwnerId()
        val signedOut = previousOwner != DEFAULT_OWNER && newOwner == DEFAULT_OWNER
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
        rebuildResumeCache(newOwner, clearLocalWhenEmpty = signedOut, notifyUi = notifyUi)
    }

    private suspend fun rebuildResumeCache(
        ownerId: String,
        clearLocalWhenEmpty: Boolean = false,
        notifyUi: Boolean = true,
    ) {
        if (currentOwnerId() != ownerId) return
        val resumable = dao.allAsc(ownerId)
            .filter { isResumablePosition(it.positionMs, it.durationMs, it.isCompleted) }
        if (resumable.isEmpty() && !clearLocalWhenEmpty && ownerId != DEFAULT_OWNER) {
            // Preserve local on-device history when an authenticated account has no remote items.
            if (notifyUi) MainActivity.bookmarksUpdatedEvent(true)
            return
        }
        DataStoreHelper.deleteAllResumeStateIds(deleteCloud = false)
        resumable.forEach {
            restoreResumeItem(it, it.legacyEpisodeId ?: it.episodeId.toIntOrNull(), it.durationMs)
        }
        if (notifyUi) MainActivity.bookmarksUpdatedEvent(true)
    }

    internal fun resolveParentId(item: HsWatchHistory): Int {
        item.parentId?.let { return it }
        val slug = HsBuiltInProviderIdentity.extractSettingsSlug(item.providerId, item.mediaUrl.orEmpty())
            ?.takeIf(String::isNotBlank)
            ?: item.mediaId.trim()
        if (slug.isNotEmpty()) {
            return when (item.providerId) {
                HsBuiltInProviderIdentity.YANHH3D,
                HsBuiltInProviderIdentity.PHIMAI,
                HsBuiltInProviderIdentity.PHIMHDC, -> slug.hashCode()
                HsBuiltInProviderIdentity.PHIMLONGTIENG -> slug.replace("--", "").hashCode()
                HsBuiltInProviderIdentity.KKPHIM,
                HsBuiltInProviderIdentity.NGUONC,
                HsBuiltInProviderIdentity.VSMOV,
                HsBuiltInProviderIdentity.HHTQ, -> "phim$slug".hashCode()
                else -> stableSyntheticId(item.stableKey)
            }
        }
        return stableSyntheticId(item.stableKey)
    }

    internal fun findResumeEpisode(
        stored: HsWatchHistory,
        episodes: List<ResultEpisode>,
    ): ResultEpisode? {
        if (episodes.isEmpty()) return null
        val sameMovie = episodes.mapNotNull { ep ->
            val id = identity(ep)
            val epSlug = HsBuiltInProviderIdentity.extractSettingsSlug(id.providerId, "").orEmpty()
            val mediaMatches = id.providerId == stored.providerId && (
                id.mediaId == stored.mediaId ||
                    (epSlug.isNotBlank() && epSlug == stored.mediaId) ||
                    run {
                        val settingsId = runCatching { JSONObject(ep.data).optString("settingsId") }
                            .getOrNull().orEmpty()
                        settingsId.isNotBlank() && settingsId == stored.mediaId
                    }
                )
            if (mediaMatches) ep to id else null
        }
        if (sameMovie.isEmpty()) return null

        sameMovie.firstOrNull { (ep, id) ->
            id.dubStatus == stored.dubStatus && matchesEpisode(stored, ep, id)
        }?.let { return it.first }

        sameMovie.firstOrNull { (ep, id) ->
            matchesEpisode(stored, ep, id)
        }?.let { return it.first }

        val targetEpNum = stored.episode ?: return null
        sameMovie.firstOrNull { (ep, id) ->
            ep.episode == targetEpNum && id.dubStatus == stored.dubStatus
        }?.let { return it.first }

        sameMovie.firstOrNull { (ep, _) ->
            ep.episode == targetEpNum &&
                (stored.season == null || ep.season == stored.season || ep.seasonIndex == stored.season)
        }?.let { return it.first }

        return sameMovie.firstOrNull { (ep, _) -> ep.episode == targetEpNum }?.first
    }

    suspend fun reconcileLoadedEpisodes(
        mainId: Int,
        episodes: List<ResultEpisode>,
    ): ResultEpisode? {
        if (!::dao.isInitialized || episodes.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            localMutex.withLock {
                val ownerId = currentOwnerId()
                val pending = dao.pendingDeletions(ownerId)
                if (pending.any(HsHistoryDeletion::clearAll)) return@withLock null
                val pendingKeys = pending.mapNotNull(HsHistoryDeletion::stableKey).toHashSet()
                val pendingParents = pending.mapNotNull(HsHistoryDeletion::parentId).toHashSet()

                val candidates = buildList {
                    addAll(dao.all(ownerId))
                    if (ownerId != DEFAULT_OWNER) addAll(dao.all(DEFAULT_OWNER))
                }
                    .asSequence()
                    .filter { row ->
                        row.stableKey !in pendingKeys &&
                            row.parentId?.let(pendingParents::contains) != true &&
                            isResumablePosition(row.positionMs, row.durationMs, row.isCompleted)
                    }
                    .sortedByDescending(HsWatchHistory::watchedAt)

                for (row in candidates) {
                    val matched = findResumeEpisode(row, episodes) ?: continue
                    val normalizedRow = row.copy(
                        parentId = mainId,
                        legacyEpisodeId = matched.id,
                        season = matched.seasonIndex ?: matched.season,
                        episode = matched.episode,
                    )
                    restoreResumeItem(normalizedRow, matched.id, row.durationMs)
                    return@withLock matched
                }
                null
            }
        }
    }

    private fun restoreResumeItem(item: HsWatchHistory, episodeId: Int?, durationMs: Long) {
        val resolvedEpisodeId = episodeId
            ?: item.legacyEpisodeId
            ?: item.episodeId.toIntOrNull()
            ?: stableSyntheticId("${item.stableKey}|${item.episodeId}")
        val resolvedParentId = resolveParentId(item)
        val safeDuration = durationMs.takeIf { it >= 30_000L } ?: return
        DataStoreHelper.setViewPos(
            resolvedEpisodeId,
            item.positionMs.coerceIn(0L, safeDuration),
            safeDuration,
        )
        DataStoreHelper.setLastWatched(
            resolvedParentId,
            resolvedEpisodeId,
            item.episode,
            item.season,
            updateTime = item.watchedAt,
        )
        item.mediaUrl?.takeIf(String::isNotBlank)?.let { rawMediaUrl ->
            val mediaUrl = HsBuiltInProviderIdentity.rewriteToActiveDomain(item.providerId, rawMediaUrl)
            val type = runCatching { TvType.valueOf(item.tvType) }.getOrDefault(TvType.TvSeries)
            setKey(
                DOWNLOAD_HEADER_CACHE,
                resolvedParentId.toString(),
                DownloadObjects.DownloadHeaderCached(
                    apiName = HsBuiltInProviderIdentity.providerName(
                        item.providerId,
                        mediaUrl,
                    ) ?: item.providerId,
                    url = mediaUrl,
                    type = type,
                    name = item.title,
                    poster = item.poster,
                    cacheTime = item.watchedAt,
                    id = resolvedParentId,
                ),
            )
        }
    }

    private fun HsWatchHistory.toResumeWatchingResult(): DataStoreHelper.ResumeWatchingResult? {
        if (!isResumablePosition(positionMs, durationMs, isCompleted)) return null
        val resolvedParentId = resolveParentId(this)
        val resolvedEpisodeId = legacyEpisodeId
            ?: episodeId.toIntOrNull()
            ?: stableSyntheticId("$stableKey|$episodeId")
        val headerCache = getKey<DownloadObjects.DownloadHeaderCached>(
            DOWNLOAD_HEADER_CACHE,
            resolvedParentId.toString(),
        ) ?: getKey(
            DOWNLOAD_HEADER_CACHE_BACKUP,
            resolvedParentId.toString(),
        )
        val rawUrl = mediaUrl?.takeIf(String::isNotBlank)
            ?: headerCache?.url?.takeIf(String::isNotBlank)
            ?: return null
        val resolvedUrl = HsBuiltInProviderIdentity.rewriteToActiveDomain(providerId, rawUrl)
        val resolvedName = title.ifBlank { headerCache?.name.orEmpty() }
            .takeIf(String::isNotBlank)
            ?: return null
        val resolvedApiName = HsBuiltInProviderIdentity.providerName(providerId, resolvedUrl)
            ?: headerCache?.apiName?.takeIf(String::isNotBlank)
            ?: providerId.takeIf(String::isNotBlank)
            ?: return null
        val resolvedType = runCatching { TvType.valueOf(tvType) }.getOrNull()
            ?: headerCache?.type
            ?: TvType.TvSeries
        val resolvedPoster = poster ?: headerCache?.poster
        return DataStoreHelper.ResumeWatchingResult(
            name = resolvedName,
            url = resolvedUrl,
            apiName = resolvedApiName,
            type = resolvedType,
            posterUrl = resolvedPoster,
            watchPos = DataStoreHelper.PosDur(positionMs.coerceIn(0L, durationMs), durationMs),
            id = resolvedEpisodeId,
            parentId = resolvedParentId,
            episode = episode,
            season = season,
            isFromDownload = false,
        )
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

    private fun maybePromoteLegacyFirestore(ownerId: String) {
        val preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val migrationKey = FIRESTORE_MIGRATED_PREFIX + ownerId
        if (preferences.getBoolean(migrationKey, false)) return
        mergeFromFirestore(ownerId, promoteToSupabase = true) {
            preferences.edit().putBoolean(migrationKey, true).apply()
        }
    }

    private fun mergeFromFirestore(
        ownerId: String,
        promoteToSupabase: Boolean = false,
        onSuccess: (() -> Unit)? = null,
    ) {
        firestore.collection("users").document(ownerId).collection("watch_history").get()
            .addOnSuccessListener { snapshot ->
                scope.launch {
                    localMutex.withLock {
                        if (currentOwnerId() != ownerId) return@withLock
                        val pending = dao.pendingDeletions(ownerId)
                        val clearAllPending = pending.any(HsHistoryDeletion::clearAll)
                        val pendingKeys = pending.mapNotNull(HsHistoryDeletion::stableKey).toHashSet()
                        val pendingParents = pending.mapNotNull(HsHistoryDeletion::parentId).toHashSet()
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
                            val stableKey = if (provider == "legacy") {
                                "legacy|${doc.id}"
                            } else {
                                listOf(provider, media, dub).joinToString("|")
                            }
                            val parentId = (doc.get("parentId") as? Number)?.toInt()
                            if (clearAllPending || stableKey in pendingKeys ||
                                parentId?.let(pendingParents::contains) == true
                            ) return@forEach
                            val watchedAt = (doc.get("watchedAt") as? Number)?.toLong() ?: 0L
                            val positionMs = ((doc.get("positionMs")
                                ?: doc.get("positionSeconds")) as? Number)
                                ?.toLong()?.let { if (doc.contains("positionMs")) it else it * 1000L }
                                ?: 0L
                            val durationMs = ((doc.get("durationMs")
                                ?: doc.get("durationSeconds")) as? Number)
                                ?.toLong()?.let { if (doc.contains("durationMs")) it else it * 1000L }
                                ?: 0L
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
                                    parentId = parentId,
                                    legacyEpisodeId = (doc.get("legacyEpisodeId") as? Number)?.toInt(),
                                    title = doc.getString("channelName")
                                        ?: doc.getString("title")
                                        ?: "",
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
                        onSuccess?.invoke()
                        if (promoteToSupabase) flushToCloud()
                    }
                }
            }
    }

    /** Remove legacy Firestore copies so the one-time migration cannot resurrect a deletion. */
    private fun deleteLegacyFirestore(
        ownerId: String,
        stableKeys: List<String>,
        parentId: Int?,
        clearAll: Boolean = false,
    ) {
        if (ownerId == DEFAULT_OWNER) return
        val collection = firestore.collection("users").document(ownerId)
            .collection("watch_history")
        stableKeys.distinct().forEach { stableKey ->
            collection.document(documentId(stableKey)).delete()
        }
        when {
            clearAll -> collection.get().addOnSuccessListener { snapshot ->
                snapshot.documents.forEach { it.reference.delete() }
            }
            parentId != null -> collection.whereEqualTo("parentId", parentId).get()
                .addOnSuccessListener { snapshot ->
                    snapshot.documents.forEach { it.reference.delete() }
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
