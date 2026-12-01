package com.lagradost.cloudstream3.ui.player

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import androidx.core.view.isVisible
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.PlayerCustomLayoutBinding
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NextEpisodeControlsTest {
    @Test
    fun nextEpisodeIsVisibleOnBothLayoutsEvenWithSkipIntroVisible() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.AppTheme)
            val inflater = LayoutInflater.from(context)
            for (layout in listOf(R.layout.player_custom_layout, R.layout.player_custom_layout_tv)) {
                val controls = PlayerCustomLayoutBinding.bind(inflater.inflate(layout, null))
                if (layout == R.layout.player_custom_layout) {
                    assertSame(controls.playerSkipEpisode, controls.playerLockHolder.getChildAt(0))
                }
                controls.playerSkipOp.isVisible = true
                controls.setNextEpisodeControls(hasNext = true, showCenterShortcut = true)
                assertTrue(controls.playerSkipEpisode.isVisible)
                assertTrue(controls.playerGoForwardRoot.isVisible)
                assertTrue(controls.playerSkipOp.isVisible)

                controls.setNextEpisodeControls(hasNext = true, showCenterShortcut = false)
                assertTrue(controls.playerSkipEpisode.isVisible)
                assertFalse(controls.playerGoForwardRoot.isVisible)

                controls.setNextEpisodeControls(hasNext = false, showCenterShortcut = true)
                assertFalse(controls.playerSkipEpisode.isVisible)
                assertFalse(controls.playerGoForwardRoot.isVisible)
            }
        }
    }
}
