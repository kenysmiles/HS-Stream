package com.lagradost.cloudstream3.ui.player

import androidx.core.view.isVisible
import com.lagradost.cloudstream3.databinding.PlayerCustomLayoutBinding

internal fun PlayerCustomLayoutBinding.setNextEpisodeControls(hasNext: Boolean, showCenterShortcut: Boolean) {
    playerSkipEpisode.isVisible = hasNext
    playerGoForwardRoot.isVisible = hasNext && showCenterShortcut
}
