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
    fun `cold start registers built in providers before history initialization`() {
        val application = File(sourceRoot(), "CloudStreamApp.kt").readText()
        val registration = application.indexOf("HsBuiltInProviders.register()")
        val historyInitialization = application.indexOf("HsHistoryRepository.init(this)")

        assertTrue("Built-in providers must be registered during Application startup", registration >= 0)
        assertTrue(
            "Provider registration must happen before history can open a result page",
            registration < historyInitialization,
        )
    }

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

    @Test
    fun `phone navigation exposes both built in movie sources`() {
        val layout = File(resourceRoot(), "layout/activity_main.xml").readText()

        assertTrue(layout.contains("@+id/hs_source_nav_container"))
        assertTrue(layout.contains("@+id/hs_source_yanhh3d"))
        assertTrue(layout.contains("@+id/hs_source_kkphim"))
        assertTrue(layout.contains("@string/source_yanhh3d"))
        assertTrue(layout.contains("@string/source_kkphim"))
    }

    @Test
    fun `TV root remains compatible with the shared main binding`() {
        val layout = File(resourceRoot(), "layout/activity_main_tv.xml").readText()

        assertTrue(layout.contains("@+id/hs_source_nav_container"))
        assertTrue(layout.contains("@+id/hs_source_yanhh3d"))
        assertTrue(layout.contains("@+id/hs_source_kkphim"))
        assertTrue(layout.contains("android:visibility=\"gone\""))
    }

    @Test
    fun `history deletion is durable locally and protected from stale devices remotely`() {
        val historyRoot = File(sourceRoot(), "hs/history")
        val database = File(historyRoot, "HsHistoryDatabase.kt").readText()
        val repository = File(historyRoot, "HsHistoryRepository.kt").readText()
        val migration = projectFile(
            "supabase/migrations/20260903000000_hs_history_reliable_sync.sql",
        ).readText()
        val edgeFunction = projectFile("supabase/functions/hs-account-sync/index.ts").readText()

        assertTrue(database.contains("hs_history_deletions"))
        assertTrue(database.contains("MIGRATION_2_3"))
        assertTrue(repository.contains("flushPendingDeletionsLocked"))
        assertTrue(repository.contains("private val syncMutex = Mutex()"))
        assertTrue(repository.contains("maybePromoteLegacyFirestore"))
        assertTrue(migration.contains("hs_history_tombstones"))
        assertTrue(migration.contains("hs_watch_history.watched_at <= excluded.watched_at"))
        assertTrue(migration.contains("hs_account_delete_history"))
        assertTrue(edgeFunction.contains("/rest/v1/rpc/hs_account_upsert_history"))
        assertTrue(edgeFunction.contains("/rest/v1/rpc/hs_account_delete_history"))
    }

    @Test
    fun `history long press exposes skip setup and TV buttons have dpad routes`() {
        val adapter = File(
            sourceRoot(),
            "ui/home/HomeParentItemAdapterPreview.kt",
        ).readText()
        val resultTv = File(sourceRoot(), "ui/result/ResultFragmentTv.kt").readText()
        val layout = File(resourceRoot(), "layout/fragment_result_tv.xml").readText()

        assertTrue(adapter.contains("R.string.hs_skip_intro"))
        assertTrue(adapter.contains("R.string.hs_skip_ad"))
        assertTrue(adapter.contains("HsSkipSettingsDialogs.showIntro"))
        assertTrue(adapter.contains("HsSkipSettingsDialogs.showAd"))
        assertTrue(resultTv.contains("resultSkipIntroButton.nextFocusDownId"))
        assertTrue(resultTv.contains("resultSkipAdButton.nextFocusDownId"))
        assertTrue(layout.contains("android:nextFocusRight=\"@id/result_skip_ad_button\""))
        assertTrue(layout.contains("android:nextFocusLeft=\"@id/result_skip_intro_button\""))
    }

    @Test
    fun `player captures final history position before releasing playback`() {
        val player = File(sourceRoot(), "ui/player/GeneratorPlayer.kt").readText()
        val release = player.substringAfter("fun releasePlayer()").substringBefore("fun exitPlayer()")
        val exit = player.substringAfter("fun exitPlayer()").substringBefore("override fun onSaveInstanceState")

        assertTrue(release.indexOf("persistHsHistoryNow()") < release.indexOf("player.release()"))
        assertTrue(exit.indexOf("persistHsHistoryNow()") < exit.indexOf("player.release()"))
        assertTrue(player.contains("HsHistoryRepository.recordImmediate(meta, position, duration)"))
    }

    private fun resourceRoot(): File = sequenceOf(
        File(System.getProperty("user.dir"), "app/src/main/res"),
        File(System.getProperty("user.dir"), "src/main/res"),
    ).first(File::isDirectory)

    private fun sourceRoot(): File = sequenceOf(
        File(System.getProperty("user.dir"), "app/src/main/java/com/lagradost/cloudstream3"),
        File(System.getProperty("user.dir"), "src/main/java/com/lagradost/cloudstream3"),
    ).first(File::isDirectory)

    private fun projectFile(relativePath: String): File = sequenceOf(
        File(System.getProperty("user.dir"), relativePath),
        File(System.getProperty("user.dir"), "../$relativePath"),
    ).first(File::isFile)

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
