package com.lagradost.cloudstream3.plugins

import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryCompatibilityTest {
    @Test
    fun `normalizes legacy short url and removes canonical duplicate`() {
        val repositories = RepositoryCatalog.normalize(
            defaults = listOf(
                RepositoryData("Vietnamese Movie", RepositoryCatalog.VIETNAMESE_MOVIE_URL)
            ),
            stored = listOf(
                RepositoryData("Old Vietnamese Movie", "https://bom.so/adaden"),
                RepositoryData("Custom", "https://example.com/repo.json")
            )
        )

        assertEquals(2, repositories.size)
        assertEquals(1, repositories.count { it.url == RepositoryCatalog.VIETNAMESE_MOVIE_URL })
        assertTrue(repositories.any { it.url == "https://example.com/repo.json" })
    }

    @Test
    fun `normalizes insecure legacy short url used by old installs`() {
        val repositories = RepositoryCatalog.normalize(
            defaults = listOf(
                RepositoryData("Vietnamese Movie", RepositoryCatalog.VIETNAMESE_MOVIE_URL)
            ),
            stored = listOf(
                RepositoryData("Old Vietnamese Movie", " HTTP://bom.so/adaden/ ")
            )
        )

        assertEquals(1, repositories.size)
        assertEquals(RepositoryCatalog.VIETNAMESE_MOVIE_URL, repositories.single().url)
    }

    @Test
    fun `legacy identity applies only to exact tearrs movie artifact urls`() {
        assertTrue(
            PluginCompatibilityPolicy.useLegacyCloudStreamIdentity(
                "https://gitlab.com/tearrs/movie/-/raw/main/AnimeHayProvider.cs3"
            )
        )
        assertFalse(
            PluginCompatibilityPolicy.useLegacyCloudStreamIdentity(
                "https://gitlab.com/tearrs/movie-evil/-/raw/main/AnimeHayProvider.cs3"
            )
        )
        assertFalse(
            PluginCompatibilityPolicy.useLegacyCloudStreamIdentity(
                "http://gitlab.com/tearrs/movie/-/raw/main/AnimeHayProvider.cs3"
            )
        )
        assertFalse(
            PluginCompatibilityPolicy.useLegacyCloudStreamIdentity(
                "https://example.com/tearrs/movie/AnimeHayProvider.cs3"
            )
        )
        assertFalse(
            PluginCompatibilityPolicy.useLegacyCloudStreamIdentity(
                "https://gitlab.com/tearrs/movie/../movie-evil/AnimeHayProvider.cs3"
            )
        )
        assertFalse(
            PluginCompatibilityPolicy.useLegacyCloudStreamIdentity(
                "https://gitlab.com/tearrs/movie/-/raw/main/repo.json"
            )
        )
        assertFalse(
            PluginCompatibilityPolicy.useLegacyCloudStreamIdentity(
                "https://gitlab.com/tearrs/movie/-/raw/main/AnimeHayProvider.cs3?redirect=evil"
            )
        )
    }
}
