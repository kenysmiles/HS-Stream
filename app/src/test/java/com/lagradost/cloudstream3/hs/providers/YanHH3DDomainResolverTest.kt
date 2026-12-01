package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.hs.providers.YanHH3DDomainResolver.DiscoveryPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class YanHH3DDomainResolverTest {
    @Test
    fun `reads short link Location and checks catalog without loading destination home page`() = runBlocking {
        val visited = mutableListOf<String>()
        val page = YanHH3DDomainResolver.findCatalog(
            localOrigins = listOf(OLD),
            excludedOrigins = emptySet(),
            fetch = { url ->
                visited += url
                when (url) {
                    SHORT_LINK -> DiscoveryPage(301, "$NEW/")
                    "$NEW$CATALOG" -> DiscoveryPage(200, html = validCatalog)
                    else -> null
                }
            },
            fallbackOrigins = { emptyList() },
        )

        assertEquals(NEW, page?.origin)
        assertEquals("$NEW/phim-mau", page?.catalog?.items?.single()?.url)
        assertFalse("$NEW/" in visited)
    }

    @Test
    fun `failed host is not retried for a film even if it still serves a catalog`() = runBlocking {
        val tried = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val visited = mutableListOf<String>()
        val result = YanHH3DDomainResolver.withFailover(
            resolve = { excluded ->
                if (excluded.isEmpty()) OLD else YanHH3DDomainResolver.findCatalog(
                    localOrigins = listOf(OLD, "https://yanhh3d.de"),
                    excludedOrigins = excluded,
                    fetch = { url ->
                        visited += url
                        when (url) {
                            "$OLD$CATALOG", "$NEW$CATALOG" -> DiscoveryPage(200, html = validCatalog)
                            "https://yanhh3d.de$CATALOG" -> DiscoveryPage(301, "$OLD$CATALOG")
                            SHORT_LINK -> DiscoveryPage(301, "https://yanhh3d.baby/")
                            "https://yanhh3d.baby$CATALOG" -> awaitCancellation()
                            else -> null
                        }
                    },
                    fallbackOrigins = { listOf(OLD, NEW) },
                )?.origin
            },
            onFailure = failures::add,
        ) { origin ->
            tried += origin
            check(origin != OLD) { "The episode has moved" }
            YanHH3DDomainResolver.rewriteToActiveDomain("$OLD/phim-mau/tap-2?sv=2", origin)
        }

        assertEquals(listOf(OLD, NEW), tried)
        assertEquals(listOf(OLD), failures)
        assertEquals("$NEW/phim-mau/tap-2?sv=2", result)
        assertEquals(1, visited.count { it == "$OLD$CATALOG" })
        assertTrue("https://yanhh3d.baby$CATALOG" in visited)
    }

    @Test
    fun `learns new origin from a redirect on the failed host even without remote signals`() = runBlocking {
        val page = YanHH3DDomainResolver.findCatalog(
            localOrigins = listOf(OLD),
            excludedOrigins = setOf(OLD),
            fetch = { url ->
                when (url) {
                    "$OLD$CATALOG" -> DiscoveryPage(308, "$NEW/")
                    "$NEW$CATALOG" -> DiscoveryPage(200, html = validCatalog)
                    else -> null
                }
            },
            fallbackOrigins = { emptyList() },
        )
        assertEquals(NEW, page?.origin)
    }

    @Test
    fun `learns another domain from an announcement page`() = runBlocking {
        val page = YanHH3DDomainResolver.findCatalog(
            localOrigins = listOf(OLD),
            excludedOrigins = emptySet(),
            fetch = { url ->
                when (url) {
                    "$OLD$CATALOG" -> DiscoveryPage(200, html = """<a href="$NEW">Moved</a>""")
                    "$NEW$CATALOG" -> DiscoveryPage(200, html = validCatalog)
                    else -> null
                }
            },
            fallbackOrigins = { emptyList() },
        )
        assertEquals(NEW, page?.origin)
    }

    @Test
    fun `rejects unrelated redirect targets and pages without a catalog`() = runBlocking {
        val visited = mutableListOf<String>()
        val page = YanHH3DDomainResolver.findCatalog(
            localOrigins = listOf(OLD),
            excludedOrigins = emptySet(),
            fetch = { url ->
                visited += url
                when (url) {
                    "$OLD$CATALOG" -> DiscoveryPage(200, html = "<title>Domain parked</title>")
                    SHORT_LINK -> DiscoveryPage(301, "https://yanhh3d.example.com/")
                    else -> error("Unexpected request: $url")
                }
            },
            fallbackOrigins = { emptyList() },
        )
        assertNull(page)
        assertEquals(setOf("$OLD$CATALOG", SHORT_LINK), visited.toSet())
        assertEquals("https://www.yanhh3d.now", YanHH3DDomainResolver.originOf("https://www.yanhh3d.now/"))
        assertEquals("https://yanhh3d.com.vn", YanHH3DDomainResolver.originOf("https://yanhh3d.com.vn/"))
    }

    @Test
    fun `cancelling a request does not invalidate a domain or retry`() = runBlocking {
        var resolves = 0
        try {
            YanHH3DDomainResolver.withFailover<Unit>(
                resolve = { ++resolves; OLD },
                onFailure = { fail("Cancelled domain must not be invalidated") },
            ) {
                throw CancellationException("Navigation closed")
            }
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertEquals(1, resolves)
        }
    }

    @Test
    fun `default domain points to yanhh3d you`() {
        assertEquals("https://yanhh3d.you", YanHH3DDomainResolver.DEFAULT_DOMAIN)
    }

    @Test
    fun `timed out catalog url can be retried by backup short link probe`() = runBlocking {
        var catalogAttempts = 0
        val page = YanHH3DDomainResolver.findCatalog(
            localOrigins = listOf(NEW),
            excludedOrigins = emptySet(),
            fetch = { url ->
                when (url) {
                    "$NEW$CATALOG" -> {
                        catalogAttempts += 1
                        if (catalogAttempts == 1) null else DiscoveryPage(200, html = validCatalog)
                    }
                    SHORT_LINK -> DiscoveryPage(301, "$NEW/")
                    else -> null
                }
            },
            fallbackOrigins = { emptyList() },
        )

        assertEquals(NEW, page?.origin)
        assertEquals(2, catalogAttempts)
    }

    private val validCatalog = """
        <div class="film_list-wrap">
            <div class="flw-item">
                <a class="film-poster-ahref" href="/phim-mau" title="Phim mẫu">Phim mẫu</a>
            </div>
        </div>
    """.trimIndent()

    private companion object {
        const val OLD = "https://yanhh3d.now"
        const val NEW = "https://yanhh3d.org"
        const val SHORT_LINK = "https://bit.ly/yanhh3d"
        const val CATALOG = "/moi-cap-nhat?page=1"
    }
}
