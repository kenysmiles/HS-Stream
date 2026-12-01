package com.lagradost.cloudstream3.ui

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import com.google.android.material.navigationrail.NavigationRailView

class HsNavigationRailView(context: Context, attrs: AttributeSet?) : NavigationRailView(context, attrs) {
    @SuppressLint("RestrictedApi")
    override fun getCollapsedMaxItemCount(): Int = 8
}
