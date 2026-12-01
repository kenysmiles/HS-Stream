package com.lagradost.cloudstream3.ui.home

import android.view.ContextThemeWrapper
import android.view.View.MeasureSpec
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.DataStoreHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ResumeRowLayoutTest {
    @Test
    fun syncKeepsLeadingCardVisibleAndRespectsManualScroll() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val cached = (1..20).map(::movie)
        val synced = (21..24).map(::movie) + cached
        lateinit var row: RecyclerView
        lateinit var layout: LinearLayoutManager
        lateinit var adapter: ResumeItemAdapter
        var startLeft = 0

        fun layoutRow() {
            row.measure(
                MeasureSpec.makeMeasureSpec(540, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
            )
            row.layout(0, 0, 540, 400)
        }

        fun submit(movies: List<SearchResponse>) {
            val committed = CountDownLatch(1)
            instrumentation.runOnMainSync {
                adapter.submitResumeList(row, movies, committed::countDown)
            }
            assertTrue("History list diff was not applied", committed.await(5, TimeUnit.SECONDS))
        }

        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.AppTheme)
            HomeChildItemAdapter.updatePosterSize(context, 0)
            adapter = ResumeItemAdapter(clickCallback = {}, removeCallback = {})
            layout = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            row = RecyclerView(context).apply {
                layoutManager = layout
                this.adapter = adapter
                itemAnimator = null
                setPadding(8, 0, 8, 0)
            }
        }

        submit(cached)
        instrumentation.runOnMainSync {
            layoutRow()
            assertEquals(0, layout.findFirstVisibleItemPosition())
            startLeft = layout.getDecoratedLeft(requireNotNull(layout.findViewByPosition(0)))
        }

        submit(synced)
        instrumentation.runOnMainSync {
            layoutRow()
            assertEquals(0, layout.findFirstVisibleItemPosition())
            assertEquals(startLeft, layout.getDecoratedLeft(requireNotNull(layout.findViewByPosition(0))))
            assertEquals(synced.first(), adapter.getItem(0))

            layout.scrollToPositionWithOffset(7, 0)
            layoutRow()
            assertEquals(7, layout.findFirstVisibleItemPosition())
        }

        submit(listOf(movie(25)) + synced)
        instrumentation.runOnMainSync {
            layoutRow()
            assertTrue("A history update should not reset a manually scrolled row", row.canScrollHorizontally(-1))
        }
    }

    private fun movie(id: Int): SearchResponse = DataStoreHelper.ResumeWatchingResult(
        name = "Movie $id",
        url = "https://example.test/movie/$id",
        apiName = "Test",
        type = TvType.Movie,
        posterUrl = null,
        watchPos = null,
        id = id,
        parentId = id,
        episode = null,
        season = null,
        isFromDownload = false,
    )
}
