package com.lagradost.cloudstream3.hs

import com.lagradost.cloudstream3.hs.bookmarks.HsBookmarkRepository
import com.lagradost.cloudstream3.hs.providers.HsApiDomainResolver
import com.lagradost.cloudstream3.hs.providers.HsBuiltInProviderIdentity
import com.lagradost.cloudstream3.hs.providers.KKPhimProvider
import com.lagradost.cloudstream3.hs.skip.HsSkipSettings
import com.lagradost.cloudstream3.hs.skip.HsSkipSettingsRepository
import com.lagradost.cloudstream3.ui.search.resolveProviderIndexWithHeaders
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HsFullUpgradeTest {
    @Test
    fun `search provider list maps clicks past ListView header rows without out of bounds`() {
        assertNull(resolveProviderIndexWithHeaders(listPosition = 0, headerCount = 1, itemCount = 3))
        assertEquals(0, resolveProviderIndexWithHeaders(listPosition = 1, headerCount = 1, itemCount = 3))
        assertEquals(2, resolveProviderIndexWithHeaders(listPosition = 3, headerCount = 1, itemCount = 3))
        assertNull(resolveProviderIndexWithHeaders(listPosition = 4, headerCount = 1, itemCount = 3))
        assertEquals(1, resolveProviderIndexWithHeaders(listPosition = 1, headerCount = 0, itemCount = 3))
    }

    @Test
    fun `cross source title normalization matches Vietnamese movies across KKPHIM and NGUONC`() {
        assertEquals("dao hai tac", KKPhimProvider.normalizeTitleForMatch("Đảo Hải Tặc"))
        assertTrue(
            KKPhimProvider.titlesMatch(
                "Đấu Phá Thương Khung (Phần 5)",
                "dau pha thuong khung phan 5",
            )
        )

        val candidates = listOf(
            JSONObject().put("name", "Tiên Nghịch").put("year", 2022).put("slug", "tien-nghich-2022"),
            JSONObject().put("name", "Tiên Nghịch").put("year", 2023).put("slug", "tien-nghich"),
        )
        assertEquals("tien-nghich", KKPhimProvider.pickBestSlugMatch(candidates, "Tiên Nghịch", 2023))
    }

    @Test
    fun `bookmark canonical key ignores domain churn and merges newest timestamp`() {
        val keyOldDomain = HsBookmarkRepository.canonicalBookmarkKey("YANHH3D", "https://yanhh3d.de/gia-thien?ref=home")
        val keyNewDomain = HsBookmarkRepository.canonicalBookmarkKey("YANHH3D", "https://yanhh3d.you/gia-thien/")
        assertEquals(keyOldDomain, keyNewDomain)
        assertEquals("${HsBuiltInProviderIdentity.YANHH3D}|gia-thien", keyNewDomain)

        val olderLocal = HsBookmarkRepository.SyncedBookmarkRecord(
            bookmarkKey = keyNewDomain,
            localId = 10,
            providerId = HsBuiltInProviderIdentity.YANHH3D,
            apiName = "YANHH3D",
            mediaUrl = "https://yanhh3d.you/gia-thien",
            title = "Già Thiên",
            poster = null,
            tvType = "Anime",
            year = 2023,
            plot = null,
            tags = null,
            watchStatus = 0,
            isFavorite = false,
            bookmarkedAt = 1_000L,
            favoritesAt = 0L,
            updatedAtMs = 2_000L,
            dirty = true,
        )
        val newerRemote = olderLocal.copy(isFavorite = true, updatedAtMs = 5_000L, dirty = false)
        assertEquals(true, HsBookmarkRepository.mergeBookmarkRecords(olderLocal, newerRemote).isFavorite)
        assertEquals(false, HsBookmarkRepository.mergeBookmarkRecords(newerRemote.copy(updatedAtMs = 9_000L, dirty = true), olderLocal).dirty.not())
    }

    @Test
    fun `personal skip settings override community suggestions`() {
        val community = HsSkipSettings(
            movieId = "builtin://hs-stream/yanhh3d|gia-thien",
            movieName = "",
            skipIntroStartSeconds = 10,
            skipIntroDurationSeconds = 95,
            isCommunitySuggestion = true,
        )
        val personal = community.copy(skipIntroStartSeconds = 0, skipIntroDurationSeconds = 120, isCommunitySuggestion = false)

        assertEquals(community, HsSkipSettingsRepository.chooseEffectiveSkipSettings(null, community))
        assertEquals(personal, HsSkipSettingsRepository.chooseEffectiveSkipSettings(personal, community))
        assertNull(HsSkipSettingsRepository.chooseEffectiveSkipSettings(null, null))
    }

    @Test
    fun `api domain resolver rewrites origin and validates https urls`() {
        assertEquals(
            "https://backup.phimapi.com/v1/api/phim/dao-hai-tac",
            HsApiDomainResolver.rewriteOrigin("https://phimapi.com/v1/api/phim/dao-hai-tac", "https://backup.phimapi.com"),
        )
        assertNull(HsApiDomainResolver.normalizeOrigin("http://insecure.example.com"))
        assertEquals("https://phim.nguonc.com", HsApiDomainResolver.normalizeOrigin("https://phim.nguonc.com/films"))
    }
}
