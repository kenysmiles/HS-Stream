package com.lagradost.cloudstream3.hs.providers

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class YanHH3DAndroidPlaybackTest {
    @Test
    fun discoversAndLoadsLiveCatalogOnAndroid() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("yanhh3dLive") == "true")
        YanHH3DDomainResolver.invalidate()

        val origin = checkNotNull(YanHH3DDomainResolver.resolve(emptySet())) {
            "Android did not find a working YANHH3D domain"
        }
        val catalog = checkNotNull(YanHH3DDomainResolver.consumeProbedCatalog("$origin/moi-cap-nhat?page=1"))
        assertEquals(origin, YanHH3DDomainResolver.originOf(catalog.finalUrl))
        assertTrue(catalog.catalog.items.isNotEmpty())
    }

    @Test
    fun parsesOrdinaryWrapperWithoutFailingOnAndroidRegex() {
        val html = """
            <script>var cccc = "https://video.example/episode.mp4";</script>
        """.trimIndent()

        assertEquals(
            listOf("https://video.example/episode.mp4"),
            YanHH3DHtmlParser.parsePlayerSources(html),
        )
    }

    @Test
    fun parsesHlsStorageTemplateOnAndroid() {
        val html = """
            <script>const m3u8Url = `https://video.example/master.m3u8?storage=${'$'}{storage}`;</script>
        """.trimIndent()

        assertEquals(
            listOf("https://video.example/master.m3u8?storage=drive"),
            YanHH3DHtmlParser.parsePlayerSources(html),
        )
        assertEquals(
            listOf("https://video.example/master.m3u8?storage=mirror2"),
            YanHH3DHtmlParser.parsePlayerSources(html, "https://video.example/embed?storage=mirror2"),
        )
    }
}
