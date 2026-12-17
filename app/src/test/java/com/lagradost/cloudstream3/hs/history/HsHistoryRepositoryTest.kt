package com.lagradost.cloudstream3.hs.history

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.hs.providers.HsBuiltInProviderIdentity
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HsHistoryRepositoryTest {
    @Test
    fun `playback identity is different for every episode`() {
        assertNotEquals(
            HsHistoryRepository.identityKey(episode("tap-1", 101)),
            HsHistoryRepository.identityKey(episode("tap-2", 102)),
        )
    }

    @Test
    fun `resume item is accepted only for its own episode`() {
        val current = episode("tap-2", 102)

        assertFalse(
            HsHistoryRepository.matchesEpisode(
                storedEpisodeId = "tap-1",
                storedLegacyEpisodeId = 101,
                storedLegacyChannelId = null,
                meta = current,
            ),
        )
        assertTrue(
            HsHistoryRepository.matchesEpisode(
                storedEpisodeId = "tap-2",
                storedLegacyEpisodeId = 102,
                storedLegacyChannelId = null,
                meta = current,
            ),
        )
    }

    @Test
    fun `signed in user loads continue watching from database first without reading local storage`() = runBlocking {
        var readLocalCalled = false
        val result = HsHistoryRepository.resolveContinueWatching(
            isSignedIn = true,
            fetchRemote = { listOf("db-movie-1", "db-movie-2") },
            readLocal = {
                readLocalCalled = true
                listOf("local-movie-1")
            },
        )

        assertEquals(listOf("db-movie-1", "db-movie-2"), result)
        assertFalse(readLocalCalled)
    }

    @Test
    fun `signed in user falls back to local data when database list is empty`() = runBlocking {
        var fetchCalled = false
        val result = HsHistoryRepository.resolveContinueWatching(
            isSignedIn = true,
            fetchRemote = {
                fetchCalled = true
                emptyList()
            },
            readLocal = { listOf("local-movie-1") },
        )

        assertTrue(fetchCalled)
        assertEquals(listOf("local-movie-1"), result)
    }

    @Test
    fun `signed in user falls back to local data when database request fails`() = runBlocking {
        val result = HsHistoryRepository.resolveContinueWatching(
            isSignedIn = true,
            fetchRemote = { null },
            readLocal = { listOf("local-movie-1") },
        )

        assertEquals(listOf("local-movie-1"), result)
    }

    @Test
    fun `signed out user loads local data immediately without querying database`() = runBlocking {
        val result = HsHistoryRepository.resolveContinueWatching(
            isSignedIn = false,
            fetchRemote = { fail("fetchRemote must not be called when signed out"); null },
            readLocal = { listOf("local-movie-1", "local-movie-2") },
        )

        assertEquals(listOf("local-movie-1", "local-movie-2"), result)
    }

    @Test
    fun `resumable check and synthetic ids are deterministic`() {
        assertFalse(HsHistoryRepository.isResumablePosition(0L, 120_000L, isCompleted = false))
        assertFalse(HsHistoryRepository.isResumablePosition(60_000L, 120_000L, isCompleted = true))
        assertFalse(HsHistoryRepository.isResumablePosition(115_000L, 120_000L, isCompleted = false))
        assertFalse(HsHistoryRepository.isResumablePosition(10_000L, 20_000L, isCompleted = false))
        assertTrue(HsHistoryRepository.isResumablePosition(45_000L, 120_000L, isCompleted = false))

        val id = HsHistoryRepository.stableSyntheticId("builtin://hs-stream/yanhh3d|gia-thien|vietsub")
        assertTrue(id > 0)
        assertEquals(
            id,
            HsHistoryRepository.stableSyntheticId("builtin://hs-stream/yanhh3d|gia-thien|vietsub"),
        )
    }

    @Test
    fun `resolveParentId matches Android getLoadResponseIdFromUrl java hashCodes across providers`() {
        val yanRow = historyRow(
            providerId = HsBuiltInProviderIdentity.YANHH3D,
            mediaId = "gia-thien",
            mediaUrl = "https://yanhh3d.you/gia-thien",
            parentId = null,
        )
        assertEquals("gia-thien".hashCode(), HsHistoryRepository.resolveParentId(yanRow))

        val kkRow = historyRow(
            providerId = HsBuiltInProviderIdentity.KKPHIM,
            mediaId = "Tien-Nghich",
            mediaUrl = "https://phimapi.com/phim/tien-nghich",
            parentId = null,
        )
        assertEquals("phimtien-nghich".hashCode(), HsHistoryRepository.resolveParentId(kkRow))

        val pltRow = historyRow(
            providerId = HsBuiltInProviderIdentity.PHIMLONGTIENG,
            mediaId = "phim--phong-sinh-thuy-khoi-long-tieng",
            mediaUrl = "https://www.baprangtv.com/phim/phong-sinh-thuy-khoi-long-tieng/",
            parentId = null,
        )
        assertEquals(
            "phimphong-sinh-thuy-khoi-long-tieng".hashCode(),
            HsHistoryRepository.resolveParentId(pltRow),
        )
    }

    @Test
    fun `findResumeEpisode matches Web-saved YANHH3D history with null parentId and dub server`() {
        val webRow = historyRow(
            providerId = HsBuiltInProviderIdentity.YANHH3D,
            mediaId = "tien-nghich",
            mediaUrl = "https://yanhh3d.you/tien-nghich",
            episodeId = "tap-45",
            dubStatus = "thuyet-minh",
            season = 2,
            episode = 45,
            parentId = null,
            legacyEpisodeId = null,
        )

        val epVietsub = yanhh3dEpisode(localId = 1046, epNum = 45, epSlug = "tap-45", dubStatus = "vietsub", season = 1)
        val epThuyetMinh = yanhh3dEpisode(localId = 200_046, epNum = 45, epSlug = "tap-45", dubStatus = "thuyet-minh", season = 2)

        val matched = HsHistoryRepository.findResumeEpisode(webRow, listOf(epVietsub, epThuyetMinh))
        assertEquals(200_046, matched?.id)
        assertEquals(2, matched?.season)
    }

    private fun historyRow(
        providerId: String,
        mediaId: String,
        mediaUrl: String?,
        episodeId: String = "tap-1",
        dubStatus: String = "vietsub",
        season: Int? = 1,
        episode: Int? = 1,
        parentId: Int? = 123,
        legacyEpisodeId: Int? = null,
    ) = HsWatchHistory(
        ownerId = "user-1",
        stableKey = "$providerId|$mediaId|$dubStatus",
        schemaVersion = 3,
        providerId = providerId,
        mediaId = mediaId,
        episodeId = episodeId,
        legacyChannelId = null,
        dubStatus = dubStatus,
        season = season,
        episode = episode,
        parentId = parentId,
        legacyEpisodeId = legacyEpisodeId,
        title = "Phim Test",
        poster = null,
        mediaUrl = mediaUrl,
        tvType = TvType.Anime.name,
        streamUrl = null,
        positionMs = 120_000L,
        durationMs = 600_000L,
        watchedAt = 1_700_000_000_000L,
        isCompleted = false,
        dirty = false,
    )

    private fun yanhh3dEpisode(
        localId: Int,
        epNum: Int,
        epSlug: String,
        dubStatus: String,
        season: Int,
    ) = ResultEpisode(
        headerName = "Tiên Nghịch",
        name = "Tập $epNum",
        poster = null,
        episode = epNum,
        seasonIndex = season,
        season = season,
        data = JSONObject()
            .put("providerId", HsBuiltInProviderIdentity.YANHH3D)
            .put("mediaId", "tien-nghich")
            .put("settingsId", "tien-nghich")
            .put("episodeId", epSlug)
            .put("dubStatus", dubStatus)
            .toString(),
        apiName = "YANHH3D",
        id = localId,
        index = 0,
        position = 0L,
        duration = 0L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.Anime,
        parentId = "tien-nghich".hashCode(),
        videoWatchState = VideoWatchState.None,
    )

    private fun episode(episodeId: String, localId: Int) = ResultEpisode(
        headerName = "Phim thử nghiệm",
        name = "Tập $episodeId",
        poster = null,
        episode = localId,
        seasonIndex = null,
        season = null,
        data = JSONObject()
            .put("providerId", "builtin://hs-stream/test")
            .put("mediaId", "same-movie")
            .put("episodeId", episodeId)
            .put("dubStatus", "none")
            .toString(),
        apiName = "Test",
        id = localId,
        index = 0,
        position = 0L,
        duration = 0L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.TvSeries,
        parentId = 99,
        videoWatchState = VideoWatchState.None,
    )
}
