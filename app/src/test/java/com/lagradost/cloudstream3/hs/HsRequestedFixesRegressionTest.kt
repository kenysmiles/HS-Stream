package com.lagradost.cloudstream3.hs

import com.lagradost.cloudstream3.hs.providers.KKPhimProvider
import com.lagradost.cloudstream3.ui.settings.extensions.PluginCatalogPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

class HsRequestedFixesRegressionTest {
    @Test
    fun `adaden providers are not hidden by internal name`() {
        assertTrue(PluginCatalogPolicy.shouldDisplay("YanHH3DProvider", emptyList(), false))
        assertTrue(PluginCatalogPolicy.shouldDisplay("KKPhimProvider", emptyList(), false))
    }

    @Test
    fun `modern Android does not replace transparent icon with adaptive black tile`() {
        val resourceRoot = resourceRoot()
        assertTrue(!File(resourceRoot, "mipmap-anydpi-v26/ic_launcher.xml").exists())
        assertTrue(!File(resourceRoot, "mipmap-anydpi-v26/ic_launcher_round.xml").exists())
        assertTransparentSafeZone(File(resourceRoot, "drawable-nodpi/hs_stream_launcher_padded.png"))
    }

    @Test
    fun `legacy launcher icon has its own safe zone instead of edge to edge png`() {
        val resourceRoot = resourceRoot()
        assertTrue("Legacy anydpi XML must not override density PNG safe zones",
            !File(resourceRoot, "mipmap-anydpi/ic_launcher.xml").exists())
        mapOf("mdpi" to 48, "hdpi" to 72, "xhdpi" to 96, "xxhdpi" to 144, "xxxhdpi" to 192)
            .forEach { (density, size) ->
                listOf("ic_launcher.png", "ic_launcher_round.png").forEach { name ->
                    val file = File(resourceRoot, "mipmap-$density/$name")
                    val image = ImageIO.read(file)
                    assertEquals(size, image.width)
                    assertEquals(size, image.height)
                    assertTransparentSafeZone(file)
                }
        }

        val background = File(resourceRoot, "values/ic_launcher_background.xml").readText()
        assertTrue(background.contains("#00000000"))
    }

    @Test
    fun `player clock is opt in and never captures playback controls`() {
        val resourceRoot = resourceRoot()
        val settings = File(resourceRoot, "xml/settings_player.xml").readText()
        assertTrue(settings.contains("@string/show_player_clock_key"))
        assertTrue(settings.contains("android:defaultValue=\"false\""))

        listOf("fragment_player.xml", "fragment_player_tv.xml").forEach { name ->
            val layout = File(resourceRoot, "layout/$name").readText()
            assertTrue("$name must contain the system TextClock", layout.contains("<TextClock"))
            assertTrue("$name clock must not take focus", layout.contains("android:focusable=\"false\""))
            assertTrue("$name clock must not intercept clicks", layout.contains("android:clickable=\"false\""))
            assertTrue("$name clock must be disabled by default", layout.contains("android:visibility=\"gone\""))
        }
    }

    private fun resourceRoot(): File = sequenceOf(
        File(System.getProperty("user.dir"), "app/src/main/res"),
        File(System.getProperty("user.dir"), "src/main/res"),
    ).first(File::isDirectory)

    private fun assertTransparentSafeZone(file: File) {
        val image = ImageIO.read(file)
        val visible = buildList {
            for (y in 0 until image.height) for (x in 0 until image.width) {
                if ((image.getRGB(x, y) ushr 24) != 0) add(x to y)
            }
        }
        val minimumMargin = (image.width * 0.12).toInt()
        assertTrue("Icon must contain visible pixels: $file", visible.isNotEmpty())
        assertTrue("Icon content must have a real transparent safe zone: $file",
            visible.minOf { it.first } >= minimumMargin &&
                image.width - 1 - visible.maxOf { it.first } >= minimumMargin &&
                visible.minOf { it.second } >= minimumMargin &&
                image.height - 1 - visible.maxOf { it.second } >= minimumMargin)
    }

    @Test
    fun `kkphim exposes voice over and dubbed catalogs`() {
        val catalogs = KKPhimProvider().mainPage.associate { it.name to it.data }

        assertEquals("lang:thuyet-minh", catalogs["Phim thuyết minh"])
        assertEquals("lang:long-tieng", catalogs["Phim lồng tiếng"])
    }
}
