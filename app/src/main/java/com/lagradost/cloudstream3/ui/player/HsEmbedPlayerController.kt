package com.lagradost.cloudstream3.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.Keep
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.hs.providers.HsEmbedPlayback
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.ExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class HsEmbedPlayerController(
    private val container: FrameLayout,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onExit()
        fun hasMultipleMirrors(): Boolean
        fun onSelectMirror()
        fun hasEpisodeList(): Boolean
        fun onSelectEpisode()
        fun hasPrevEpisode(): Boolean
        fun onPrevEpisode()
        fun hasNextEpisode(): Boolean
        fun onNextEpisode()
        fun onPositionChanged(positionMs: Long, durationMs: Long)
        fun onHistoryPosition(
            positionMs: Long,
            durationMs: Long,
            isPlaying: Boolean,
            seekCompleted: Boolean,
            justPausedOrEnded: Boolean,
        )
        fun onVideoEnded()
        fun onSkipOp()
        fun onConfigureSkipSettings(): Boolean
        fun onCustomAdSkip(): Boolean
        fun onOpenAiDubSettings()
        fun onEmbedHlsDetected(m3u8Url: String, headers: Map<String, String>)
    }

    var isActive: Boolean = false
        private set

    @Volatile
    var detectedM3u8Url: String = ""
        private set

    @Volatile
    var detectedM3u8PlaylistText: String = ""
        private set

    @Volatile
    var detectedM3u8Headers: Map<String, String> = emptyMap()
        private set

    @Volatile
    private var lastCapturedPlaylistSignature: String = ""

    @Volatile
    private var lastBridgeStateAtMs: Long = 0L

    private val pendingWebFetches = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()

    @Keep
    private inner class HsAiWebBridge {
        @Keep
        @JavascriptInterface
        fun onFetchResult(requestId: String, ok: Boolean, base64Data: String) {
            val deferred = pendingWebFetches.remove(requestId) ?: return
            if (!ok || base64Data.isBlank()) {
                deferred.complete(null)
                return
            }
            val bytes = runCatching {
                android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
            }.getOrNull()
            deferred.complete(bytes)
        }

        @Keep
        @JavascriptInterface
        fun onHlsPlaylistCaptured(
            playlistUrl: String,
            playlistText: String,
            frameOrigin: String,
            frameHref: String,
        ) {
            if (!isActive) return
            val cleanText = playlistText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (!cleanText.startsWith("#EXTM3U") || cleanText.length > 3_500_000) return

            val cleanUrl = playlistUrl.trim()
                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: frameHref.trim()
                    .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: currentEmbedUrl
            val isMedia = cleanText.contains("#EXTINF:")
            val existingIsMedia = detectedM3u8PlaylistText.contains("#EXTINF:")
            val sig = "$cleanUrl|${cleanText.length}|${cleanText.take(96)}|${cleanText.takeLast(64)}"
            if (existingIsMedia && !isMedia) return
            if (sig == lastCapturedPlaylistSignature && detectedM3u8PlaylistText.isNotBlank()) return

            val originHeader = frameOrigin.trim()
                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: frameHref.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
                ?: currentEmbedUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
                .orEmpty()
            val refererHeader = frameHref.trim()
                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: currentEmbedUrl.ifBlank { currentReferer }

            val capturedHeaders = buildMap {
                if (refererHeader.isNotBlank()) put("Referer", refererHeader)
                if (originHeader.isNotBlank()) put("Origin", originHeader)
            }

            lastCapturedPlaylistSignature = sig
            detectedM3u8PlaylistText = cleanText
            detectedM3u8Url = cleanUrl
            detectedM3u8Headers = capturedHeaders

            val gen = loadGeneration
            mainHandler.post {
                if (!isActive || gen != loadGeneration) return@post
                if (currentWrapperBaseOrigin.isNotEmpty() && !hasDetectedVideo) {
                    hasDetectedVideo = true
                    lastIsPaused = false
                    if (topBar?.isVisible == true) scheduleTopBarAutoHide()
                }
                callbacks.onEmbedHlsDetected(cleanUrl, capturedHeaders)
            }
        }

        @Keep
        @JavascriptInterface
        fun onDirectMediaDetected(
            mediaUrl: String,
            frameOrigin: String,
            frameHref: String,
        ) {
            if (!isActive || detectedM3u8PlaylistText.isNotBlank()) return
            val cleanUrl = mediaUrl.trim()
            if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) return
            if (cleanUrl.contains("doubleclick.net", true) ||
                cleanUrl.contains("googlesyndication.com", true) ||
                cleanUrl.contains("imasdk.googleapis.com", true) ||
                cleanUrl.contains("adnxs.com", true)
            ) return
            if (detectedM3u8Url == cleanUrl) return

            val originHeader = frameOrigin.trim()
                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: frameHref.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
                ?: currentEmbedUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
                .orEmpty()
            val refererHeader = frameHref.trim()
                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: currentEmbedUrl.ifBlank { currentReferer }

            val capturedHeaders = buildMap {
                if (refererHeader.isNotBlank()) put("Referer", refererHeader)
                if (originHeader.isNotBlank()) put("Origin", originHeader)
            }
            detectedM3u8Url = cleanUrl
            detectedM3u8Headers = capturedHeaders

            val gen = loadGeneration
            mainHandler.post {
                if (!isActive || gen != loadGeneration) return@post
                if (currentWrapperBaseOrigin.isNotEmpty() && !hasDetectedVideo) {
                    hasDetectedVideo = true
                    lastIsPaused = false
                    if (topBar?.isVisible == true) scheduleTopBarAutoHide()
                }
                callbacks.onEmbedHlsDetected(cleanUrl, capturedHeaders)
            }
        }

        @Keep
        @JavascriptInterface
        fun onVideoStateReport(rawState: String) {
            val gen = loadGeneration
            mainHandler.post {
                if (!isActive || !isResumed || gen != loadGeneration) return@post
                lastBridgeStateAtMs = System.currentTimeMillis()
                handleParsedPollResult(
                    HsEmbedPlayback.parsePollResult(rawState),
                    gen,
                    scheduleNext = false,
                )
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var customViewHolder: FrameLayout? = null
    private var activeCustomView: View? = null
    private var activeCustomViewCallback: WebChromeClient.CustomViewCallback? = null

    private var topBar: LinearLayout? = null
    private var cornerMenuButton: ImageButton? = null
    private var floatingSkipButton: TextView? = null
    private var titleView: TextView? = null
    private var backButton: ImageButton? = null
    private var skipActionButton: TextView? = null
    private var skipSettingsButton: ImageButton? = null
    private var serverButton: TextView? = null
    private var episodesButton: ImageButton? = null
    private var aiDubButton: TextView? = null
    private var prevButton: ImageButton? = null
    private var nextButton: ImageButton? = null
    private var reloadButton: ImageButton? = null
    private var hideBarButton: ImageButton? = null

    private var currentEmbedUrl: String = ""
    private var currentReferer: String = ""
    private var currentWrapperBaseOrigin: String = ""
    private var pendingStartPositionMs: Long = 0L
    private var appliedInitialSeek: Boolean = false
    private var endedDispatched: Boolean = false
    private var hasDetectedVideo: Boolean = false
    private var isResumed: Boolean = true
    private var loadGeneration: Int = 0

    private var skipActionVisible: Boolean = false
    private var floatingIntroSkipVisible: Boolean = false
    private var skipActionLabel: String = "Bỏ qua mở đầu"

    private var lastPositionMs: Long? = null
    private var lastMappedPositionMs: Long? = null
    private var lastDurationMs: Long? = null
    private var lastIsPaused: Boolean = true
    private var aiDubActive: Boolean = false

    private val autoHideRunnable = Runnable {
        if (isActive && hasDetectedVideo && !lastIsPaused) {
            setTopBarVisible(false)
        }
    }

    private val videoPollRunnable = Runnable {
        if (!isActive || !isResumed) return@Runnable
        pollVideoElementState()
    }

    fun load(
        link: ExtractorLink,
        title: String,
        startPositionMs: Long?,
    ) {
        ensureViewsCreated()
        loadGeneration += 1
        val generation = loadGeneration

        isActive = true
        currentEmbedUrl = link.url
        currentReferer = link.referer.ifBlank {
            link.headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
        }
        pendingStartPositionMs = (startPositionMs ?: 0L).coerceAtLeast(0L)
        appliedInitialSeek = false
        endedDispatched = false
        hasDetectedVideo = false
        detectedM3u8Url = ""
        detectedM3u8PlaylistText = ""
        detectedM3u8Headers = emptyMap()
        lastCapturedPlaylistSignature = ""
        lastBridgeStateAtMs = 0L
        skipActionVisible = false
        floatingIntroSkipVisible = false
        lastPositionMs = null
        lastMappedPositionMs = null
        lastDurationMs = null
        lastIsPaused = true

        container.isVisible = true
        container.keepScreenOn = true

        titleView?.text = title
        floatingSkipButton?.isVisible = false
        refreshActionButtons()
        setTopBarVisible(true, scheduleHide = false)

        mainHandler.removeCallbacks(videoPollRunnable)
        mainHandler.removeCallbacks(autoHideRunnable)

        val headers = buildMap {
            if (currentReferer.isNotBlank()) {
                put("Referer", currentReferer)
            }
        }
        webView?.let { wv ->
            wv.onResume()
            wv.stopLoading()
            if (HsEmbedPlayback.requiresIframeWrapper(currentEmbedUrl)) {
                val baseOrigin = currentReferer.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}/" }
                    ?: "https://phim.nguonc.com/"
                currentWrapperBaseOrigin = baseOrigin
                wv.loadDataWithBaseURL(
                    baseOrigin,
                    HsEmbedPlayback.buildIframeWrapperHtml(currentEmbedUrl),
                    "text/html",
                    "UTF-8",
                    null,
                )
            } else {
                currentWrapperBaseOrigin = ""
                if (headers.isEmpty()) {
                    wv.loadUrl(currentEmbedUrl)
                } else {
                    wv.loadUrl(currentEmbedUrl, headers)
                }
            }
            wv.requestFocus()
        }

        mainHandler.postDelayed({
            if (isActive && generation == loadGeneration && isResumed) {
                scheduleNextPoll(FAST_POLL_INTERVAL_MS)
            }
        }, INITIAL_POLL_DELAY_MS)
    }

    fun updateNavigationState(title: String? = null) {
        if (!isActive) return
        if (title != null) {
            titleView?.text = title
        }
        refreshActionButtons()
    }

    fun updateSkipActionState(
        visible: Boolean,
        floatingIntroVisible: Boolean,
        label: String,
    ) {
        skipActionVisible = visible
        floatingIntroSkipVisible = floatingIntroVisible
        skipActionLabel = label

        skipActionButton?.apply {
            text = label
            isVisible = visible
        }
        floatingSkipButton?.apply {
            text = label
            isVisible = isActive && floatingIntroVisible && topBar?.isVisible != true
        }
    }

    fun getPosition(): Long? = lastPositionMs?.takeIf { isActive }

    fun getAiCuePositionMs(): Long? = lastMappedPositionMs?.takeIf { isActive }

    fun getDuration(): Long? = lastDurationMs?.takeIf { isActive && it > 0L }

    fun isVideoPlaying(): Boolean = isActive && hasDetectedVideo && !lastIsPaused

    private fun dispatchFrameCommand(type: String, payloadJson: String = "{}") {
        if (!isActive) return
        val escapedType = JSONObject.quote(type)
        val script = """
            (function(){
                var cmd = { __hsEmbedCmd: true, type: $escapedType, payload: $payloadJson };
                if (typeof window.__hsDispatchCmd === 'function') {
                    window.__hsDispatchCmd(cmd);
                } else {
                    try { window.postMessage(cmd, '*'); } catch (_) {}
                    var iframes = document.querySelectorAll('iframe');
                    for (var i = 0; i < iframes.length; i++) {
                        try { iframes[i].contentWindow.postMessage(cmd, '*'); } catch (_) {}
                    }
                }
            })();
        """.trimIndent()
        evaluateOnVideo(script)
    }

    fun setPausedForAiBuffering(paused: Boolean) {
        if (!isActive) return
        dispatchFrameCommand("setPaused", JSONObject().put("paused", paused).toString())
    }

    fun setAiOriginalVolume(duckActive: Boolean, originalVolFraction: Float) {
        if (!isActive) return
        val vol = if (duckActive) originalVolFraction.coerceIn(0f, 1f) else 1.0f
        dispatchFrameCommand(
            "setVolume",
            JSONObject()
                .put("duckActive", duckActive)
                .put("volume", vol.toDouble())
                .toString(),
        )
    }

    fun updateAiDubActiveState(dubActive: Boolean) {
        aiDubActive = dubActive
        aiDubButton?.let { btn ->
            btn.text = if (dubActive) "AI • BẬT" else "AI"
            styleAiDubButton(btn, dubActive)
        }
        if (dubActive && isActive && isResumed) {
            scheduleNextPoll(AI_ACTIVE_POLL_INTERVAL_MS)
        }
    }

    suspend fun fetchTextInWebView(url: String): String? =
        fetchBytesInWebView(url)?.toString(Charsets.UTF_8)

    suspend fun fetchBytesInWebView(url: String): ByteArray? {
        if (!isActive || webView == null) return null
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<ByteArray?>()
        pendingWebFetches[reqId] = deferred
        val payload = JSONObject()
            .put("requestId", reqId)
            .put("url", url)
            .toString()
        mainHandler.post {
            val wv = webView
            if (wv == null || !isActive) {
                pendingWebFetches.remove(reqId)?.complete(null)
            } else {
                dispatchFrameCommand("fetchBytes", payload)
            }
        }
        return try {
            withTimeoutOrNull(18_000L) { deferred.await() }
        } finally {
            pendingWebFetches.remove(reqId)
        }
    }

    fun seekTo(positionMs: Long) {
        if (!isActive) return
        val targetSeconds = (positionMs.coerceAtLeast(0L)) / 1000.0
        dispatchFrameCommand("seekTo", JSONObject().put("seconds", targetSeconds).toString())
    }

    fun seekBy(deltaMs: Long) {
        if (!isActive) return
        val deltaSeconds = deltaMs / 1000.0
        dispatchFrameCommand("seekBy", JSONObject().put("delta", deltaSeconds).toString())
    }

    fun togglePlayPause() {
        if (!isActive) return
        dispatchFrameCommand("togglePlayPause", "{}")
    }

    fun handleKeyEvent(event: KeyEvent, hasNavigated: Boolean): Boolean {
        if (!isActive || event.action != KeyEvent.ACTION_DOWN) return false
        val isBarShowing = topBar?.isVisible == true

        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            setTopBarVisible(!isBarShowing, focusFirstButton = !isBarShowing)
            return true
        }

        if (isBarShowing) {
            scheduleTopBarAutoHide()
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !hasNavigated) {
                if (hasDetectedVideo && !lastIsPaused) {
                    setTopBarVisible(false)
                } else if (floatingSkipButton?.isVisible == true) {
                    floatingSkipButton?.requestFocus()
                } else {
                    webView?.requestFocus()
                }
                return true
            }
            return false
        }

        // If floating intro-skip button is visible on TV, allow OK/Enter when focused on it.
        if (floatingSkipButton?.isVisible == true && floatingSkipButton?.hasFocus() == true) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                callbacks.onSkipOp()
                return true
            }
        }

        // While Stream Guard / Cloudflare Turnstile is still on screen (before <video> starts),
        // pass D-pad events directly to the WebView so the user can interact with any prompt.
        if (!hasDetectedVideo) {
            return false
        }

        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                setTopBarVisible(true, focusFirstButton = true)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> callbacks.onCustomAdSkip()
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekBy(-SEEK_STEP_MS)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekBy(SEEK_STEP_MS)
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                togglePlayPause()
                true
            }
            else -> false
        }
    }

    /** Returns true if consumed internally (e.g. closing fullscreen view or hiding TV top bar). */
    fun handleBackPressed(): Boolean {
        if (!isActive) return false
        if (activeCustomView != null) {
            hideCustomView()
            return true
        }
        if (isLayout(TV or EMULATOR) && hasDetectedVideo && topBar?.isVisible == true) {
            setTopBarVisible(false)
            return true
        }
        return false
    }

    fun onPause() {
        isResumed = false
        mainHandler.removeCallbacks(videoPollRunnable)
        mainHandler.removeCallbacks(autoHideRunnable)
        if (isActive) {
            runCatching { webView?.onPause() }
        }
    }

    fun onResume() {
        isResumed = true
        if (isActive) {
            runCatching { webView?.onResume() }
            scheduleNextPoll(FAST_POLL_INTERVAL_MS)
        }
    }

    fun stop() {
        loadGeneration += 1
        isActive = false
        mainHandler.removeCallbacks(videoPollRunnable)
        mainHandler.removeCallbacks(autoHideRunnable)
        hideCustomView()
        lastPositionMs = null
        lastMappedPositionMs = null
        lastDurationMs = null
        hasDetectedVideo = false
        detectedM3u8Url = ""
        detectedM3u8PlaylistText = ""
        detectedM3u8Headers = emptyMap()
        lastCapturedPlaylistSignature = ""
        lastBridgeStateAtMs = 0L
        pendingWebFetches.values.forEach { it.complete(null) }
        pendingWebFetches.clear()
        skipActionVisible = false
        floatingIntroSkipVisible = false
        floatingSkipButton?.isVisible = false
        container.keepScreenOn = false
        container.isVisible = false
        runCatching {
            webView?.stopLoading()
            webView?.loadUrl("about:blank")
            webView?.onPause()
        }
    }

    fun destroy() {
        stop()
        runCatching {
            container.removeAllViews()
            webView?.apply {
                webChromeClient = null
                stopLoading()
                removeAllViews()
                destroy()
            }
        }
        webView = null
        customViewHolder = null
        topBar = null
        cornerMenuButton = null
        floatingSkipButton = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureViewsCreated() {
        if (webView != null) return
        val ctx = container.context

        val createdWebView = WebView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
            keepScreenOn = true

            val targetWebView = this
            runCatching {
                CookieManager.getInstance()?.let { cookieManager ->
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(targetWebView, true)
                }
            }

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false
                userAgentString = userAgentString
                    .replace("; wv)", ")")
                    .replace(Regex("""Version/\d+\.\d+\s+"""), "")
            }
            addJavascriptInterface(HsAiWebBridge(), "HsAiBridge")
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        targetWebView,
                        ALL_FRAMES_EMBED_SCRIPT_JS,
                        setOf("*"),
                    )
                }.onFailure(::logError)
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val req = request ?: return false
                    if (!req.isForMainFrame) return false
                    val targetUrl = req.url?.toString().orEmpty()
                    if (currentWrapperBaseOrigin.isNotEmpty() &&
                        targetUrl.startsWith(currentWrapperBaseOrigin, ignoreCase = true)
                    ) {
                        return false
                    }
                    return !HsEmbedPlayback.shouldAllowMainFrameNavigation(currentEmbedUrl, targetUrl)
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val req = request ?: return null
                    if (req.isForMainFrame) return null
                    val targetUrl = req.url?.toString().orEmpty()
                    val cleanLower = targetUrl.substringBefore('?').lowercase()
                    if ((cleanLower.endsWith(".m3u8") || targetUrl.contains(".m3u8")) &&
                        !targetUrl.contains("doubleclick.net", true) &&
                        !targetUrl.contains("googlesyndication.com", true) &&
                        !targetUrl.contains("imasdk.googleapis.com", true)
                    ) {
                        val capturedHeaders = HashMap(req.requestHeaders ?: emptyMap())
                        if (detectedM3u8Url != targetUrl) {
                            detectedM3u8Url = targetUrl
                            detectedM3u8Headers = capturedHeaders
                            mainHandler.post {
                                if (isActive) {
                                    if (currentWrapperBaseOrigin.isNotEmpty() && !hasDetectedVideo) {
                                        hasDetectedVideo = true
                                        lastIsPaused = false
                                        if (topBar?.isVisible == true) scheduleTopBarAutoHide()
                                    }
                                    callbacks.onEmbedHlsDetected(targetUrl, capturedHeaders)
                                }
                            }
                        }
                    }
                    return if (HsEmbedPlayback.shouldBlockSubresourceRequest(currentEmbedUrl, targetUrl)) {
                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    } else {
                        null
                    }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (!isActive || url.isNullOrBlank() || url == "about:blank") return
                    evaluateOnVideo(ALL_FRAMES_EMBED_SCRIPT_JS)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!isActive || url.isNullOrBlank() || url == "about:blank") return
                    evaluateOnVideo(ALL_FRAMES_EMBED_SCRIPT_JS)
                    if (currentWrapperBaseOrigin.isNotEmpty()) {
                        val gen = loadGeneration
                        mainHandler.postDelayed({
                            if (isActive && gen == loadGeneration && currentWrapperBaseOrigin.isNotEmpty() && !hasDetectedVideo) {
                                hasDetectedVideo = true
                                lastIsPaused = false
                                if (topBar?.isVisible == true) scheduleTopBarAutoHide()
                            }
                        }, 2500L)
                    }
                    scheduleNextPoll(FAST_POLL_INTERVAL_MS)
                }

                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?,
                ) {
                    handler?.cancel()
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    // Drop ad popups/popunders without navigating the active player page.
                    return false
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    val protectedMedia = request?.resources?.filter {
                        it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                    }?.toTypedArray()
                    if (!protectedMedia.isNullOrEmpty()) {
                        request.grant(protectedMedia)
                    } else {
                        request?.deny()
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    hideCustomView()
                    activeCustomView = view
                    activeCustomViewCallback = callback
                    customViewHolder?.apply {
                        removeAllViews()
                        addView(
                            view,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                        isVisible = true
                    }
                }

                override fun onHideCustomView() {
                    hideCustomView()
                }
            }
        }

        val createdCustomHolder = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.BLACK)
            isVisible = false
        }

        val createdCornerButton = createIconButton(
            ctx = ctx,
            iconRes = R.drawable.ic_baseline_sort_24,
            desc = "Hiện thanh điều khiển",
            focusable = false,
            sizeDp = 38,
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(ctx, 38),
                dp(ctx, 38),
                Gravity.TOP or Gravity.START,
            ).apply {
                marginStart = dp(ctx, 12)
                topMargin = dp(ctx, 12)
            }
            alpha = 0.72f
            isVisible = false
            setOnClickListener {
                setTopBarVisible(true, focusFirstButton = false)
            }
        }

        val createdFloatingSkipButton = createPillButton(
            ctx = ctx,
            label = "Bỏ qua mở đầu",
            focusable = true,
            iconRes = R.drawable.ic_baseline_fast_forward_24,
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                marginEnd = dp(ctx, 18)
                bottomMargin = dp(ctx, 68)
            }
            alpha = 0.92f
            isVisible = false
            setOnClickListener {
                callbacks.onSkipOp()
            }
            setOnLongClickListener {
                callbacks.onConfigureSkipSettings()
            }
        }

        val createdTopBar = buildTopBar(ctx)

        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            createdTopBar.setPadding(
                dp(ctx, 12) + bars.left,
                dp(ctx, 10) + bars.top,
                dp(ctx, 12) + bars.right,
                dp(ctx, 20),
            )
            (createdCornerButton.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.marginStart = dp(ctx, 12) + bars.left
                lp.topMargin = dp(ctx, 12) + bars.top
                createdCornerButton.layoutParams = lp
            }
            (createdFloatingSkipButton.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.marginEnd = dp(ctx, 18) + bars.right
                lp.bottomMargin = dp(ctx, 68) + bars.bottom
                createdFloatingSkipButton.layoutParams = lp
            }
            insets
        }

        container.removeAllViews()
        container.addView(createdWebView)
        container.addView(createdCustomHolder)
        container.addView(createdCornerButton)
        container.addView(createdFloatingSkipButton)
        container.addView(createdTopBar)

        webView = createdWebView
        customViewHolder = createdCustomHolder
        cornerMenuButton = createdCornerButton
        floatingSkipButton = createdFloatingSkipButton
        topBar = createdTopBar
    }

    private fun buildTopBar(ctx: Context): LinearLayout {
        val barBackground = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xE6050811.toInt(), 0xA8050811.toInt(), Color.TRANSPARENT),
        )

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = barBackground
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 20))

            val backBtn = createIconButton(
                ctx = ctx,
                iconRes = R.drawable.ic_baseline_arrow_back_24,
                desc = "Quay lại",
            ).apply {
                setOnClickListener { callbacks.onExit() }
            }
            val titleTxt = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(ctx, 10)
                    marginEnd = dp(ctx, 10)
                }
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTypeface(typeface, Typeface.BOLD)
                setShadowLayer(4f, 0f, 1.5f, 0xCC000000.toInt())
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            val actionsRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val skipBtn = createPillButton(
                ctx = ctx,
                label = skipActionLabel,
                iconRes = R.drawable.ic_baseline_fast_forward_24,
            ).apply {
                isVisible = false
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onSkipOp()
                }
                setOnLongClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onConfigureSkipSettings()
                }
            }
            val srvBtn = createPillButton(
                ctx = ctx,
                label = "Nguồn",
                iconRes = R.drawable.ic_baseline_sort_24,
            ).apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onSelectMirror()
                }
                setOnLongClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onConfigureSkipSettings()
                }
            }
            val aiBtn = createPillButton(
                ctx = ctx,
                label = if (aiDubActive) "AI • BẬT" else "AI",
                iconRes = R.drawable.ic_hs_ai_dub_24,
            ).apply {
                styleAiDubButton(this, aiDubActive)
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onOpenAiDubSettings()
                }
            }
            val prvBtn = createIconButton(ctx, R.drawable.baseline_skip_previous_24, "Tập trước").apply {
                setOnClickListener { callbacks.onPrevEpisode() }
            }
            val nxtBtn = createIconButton(ctx, R.drawable.ic_baseline_skip_next_24, "Tập tiếp").apply {
                setOnClickListener { callbacks.onNextEpisode() }
            }
            val epsBtn = createIconButton(ctx, R.drawable.ic_baseline_playlist_play_24, "Danh sách tập").apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onSelectEpisode()
                }
            }
            val rldBtn = createIconButton(ctx, R.drawable.ic_refresh, "Tải lại").apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    reloadCurrentEmbed()
                }
            }
            val skipCfgBtn = createIconButton(ctx, R.drawable.ic_outline_settings_24, "Cài đặt bỏ qua").apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onConfigureSkipSettings()
                }
            }
            val clsBtn = createIconButton(ctx, R.drawable.ic_baseline_close_24, "Ẩn thanh điều khiển").apply {
                setOnClickListener {
                    setTopBarVisible(false)
                }
            }

            listOf<View>(skipBtn, aiBtn, srvBtn, prvBtn, nxtBtn, epsBtn, rldBtn, skipCfgBtn, clsBtn).forEach { btn ->
                val isIcon = btn is ImageButton
                actionsRow.addView(
                    btn,
                    LinearLayout.LayoutParams(
                        if (isIcon) dp(ctx, 36) else ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(ctx, 36),
                    ).apply {
                        marginStart = dp(ctx, 6)
                    },
                )
            }

            // Cap actionsScroll width to 66% of parent so titleView ALWAYS retains readable width!
            val actionsScroll = object : HorizontalScrollView(ctx) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val parentW = (parent as? View)?.measuredWidth ?: 0
                    val mode = MeasureSpec.getMode(widthMeasureSpec)
                    val specW = if (parentW > 0 && mode != MeasureSpec.UNSPECIFIED) {
                        val capW = (parentW * 0.66f).toInt().coerceAtLeast(dp(ctx, 180))
                        MeasureSpec.makeMeasureSpec(minOf(MeasureSpec.getSize(widthMeasureSpec), capW), MeasureSpec.AT_MOST)
                    } else {
                        widthMeasureSpec
                    }
                    super.onMeasure(specW, heightMeasureSpec)
                }
            }.apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                addView(actionsRow)
            }

            addView(backBtn, LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36)))
            addView(titleTxt)
            addView(actionsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            backButton = backBtn
            titleView = titleTxt
            skipActionButton = skipBtn
            skipSettingsButton = skipCfgBtn
            serverButton = srvBtn
            aiDubButton = aiBtn
            episodesButton = epsBtn
            prevButton = prvBtn
            nextButton = nxtBtn
            reloadButton = rldBtn
            hideBarButton = clsBtn
        }
    }

    private fun refreshActionButtons() {
        skipActionButton?.apply {
            text = skipActionLabel
            isVisible = skipActionVisible
        }
        serverButton?.isVisible = callbacks.hasMultipleMirrors()
        episodesButton?.isVisible = callbacks.hasEpisodeList()
        prevButton?.isVisible = callbacks.hasPrevEpisode()
        nextButton?.isVisible = callbacks.hasNextEpisode()
    }

    private fun reloadCurrentEmbed() {
        if (currentEmbedUrl.isBlank()) return
        val headers = buildMap {
            if (currentReferer.isNotBlank()) put("Referer", currentReferer)
        }
        webView?.let { wv ->
            wv.stopLoading()
            if (HsEmbedPlayback.requiresIframeWrapper(currentEmbedUrl)) {
                val baseOrigin = currentWrapperBaseOrigin.ifBlank {
                    currentReferer.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}/" }
                        ?: "https://phim.nguonc.com/"
                }
                currentWrapperBaseOrigin = baseOrigin
                wv.loadDataWithBaseURL(
                    baseOrigin,
                    HsEmbedPlayback.buildIframeWrapperHtml(currentEmbedUrl),
                    "text/html",
                    "UTF-8",
                    null,
                )
            } else {
                if (headers.isEmpty()) wv.loadUrl(currentEmbedUrl) else wv.loadUrl(currentEmbedUrl, headers)
            }
            wv.requestFocus()
        }
    }

    private fun setTopBarVisible(
        visible: Boolean,
        scheduleHide: Boolean = true,
        focusFirstButton: Boolean = false,
    ) {
        if (visible) refreshActionButtons()
        topBar?.isVisible = visible
        cornerMenuButton?.isVisible = !visible && !isLayout(TV or EMULATOR)
        floatingSkipButton?.isVisible = !visible && floatingIntroSkipVisible

        if (visible) {
            if (focusFirstButton) {
                backButton?.requestFocus()
            }
            if (scheduleHide) {
                scheduleTopBarAutoHide()
            }
        } else {
            mainHandler.removeCallbacks(autoHideRunnable)
            webView?.requestFocus()
        }
    }

    private fun scheduleTopBarAutoHide() {
        mainHandler.removeCallbacks(autoHideRunnable)
        if (hasDetectedVideo && !lastIsPaused) {
            mainHandler.postDelayed(autoHideRunnable, TOP_BAR_AUTO_HIDE_MS)
        }
    }

    private fun scheduleNextPoll(delayMs: Long) {
        mainHandler.removeCallbacks(videoPollRunnable)
        if (isActive && isResumed) {
            mainHandler.postDelayed(videoPollRunnable, delayMs)
        }
    }

    private fun pollVideoElementState() {
        val wv = webView ?: return
        val generation = loadGeneration
        if (System.currentTimeMillis() - lastBridgeStateAtMs < 1_200L) {
            scheduleNextPoll(if (aiDubActive) AI_ACTIVE_POLL_INTERVAL_MS else STEADY_POLL_INTERVAL_MS)
            return
        }
        runCatching {
            wv.evaluateJavascript(POLL_AND_SKIP_ADS_JS) { rawResult ->
                if (!isActive || !isResumed || generation != loadGeneration) return@evaluateJavascript
                handleParsedPollResult(HsEmbedPlayback.parsePollResult(rawResult), generation, scheduleNext = true)
            }
        }.onFailure { err ->
            logError(err)
            scheduleNextPoll(STEADY_POLL_INTERVAL_MS)
        }
    }

    private fun handleParsedPollResult(
        result: HsEmbedPlayback.PollResult,
        generation: Int,
        scheduleNext: Boolean,
    ) {
        if (!isActive || !isResumed || generation != loadGeneration) return
        when (result) {
            HsEmbedPlayback.PollResult.Verifying -> {
                if (scheduleNext) scheduleNextPoll(VERIFYING_POLL_INTERVAL_MS)
            }
            HsEmbedPlayback.PollResult.SkippingAd -> {
                if (scheduleNext) scheduleNextPoll(AD_SKIP_POLL_INTERVAL_MS)
            }
            HsEmbedPlayback.PollResult.Idle -> {
                if (scheduleNext) scheduleNextPoll(FAST_POLL_INTERVAL_MS)
            }
            is HsEmbedPlayback.PollResult.Ready -> {
                val state = result.state
                val firstDetection = !hasDetectedVideo
                hasDetectedVideo = true
                lastPositionMs = state.positionMs
                lastMappedPositionMs = state.mappedPositionMs
                lastDurationMs = state.durationMs
                val wasPaused = lastIsPaused
                lastIsPaused = state.isPaused

                if (!appliedInitialSeek) {
                    appliedInitialSeek = true
                    if (pendingStartPositionMs > 5_000L && pendingStartPositionMs < state.durationMs - 5_000L) {
                        seekTo(pendingStartPositionMs)
                    }
                }

                if ((firstDetection || wasPaused) && !state.isPaused && topBar?.isVisible == true) {
                    scheduleTopBarAutoHide()
                }

                callbacks.onPositionChanged(state.positionMs, state.durationMs)
                callbacks.onHistoryPosition(
                    positionMs = state.positionMs,
                    durationMs = state.durationMs,
                    isPlaying = !state.isPaused && !state.isEnded,
                    seekCompleted = state.seekCompleted,
                    justPausedOrEnded = (!wasPaused && state.isPaused) ||
                        (state.isEnded && !endedDispatched),
                )

                if (state.isEnded && !endedDispatched) {
                    endedDispatched = true
                    callbacks.onVideoEnded()
                } else if (!state.isEnded && state.positionMs < state.durationMs - 3_000L) {
                    endedDispatched = false
                }

                if (scheduleNext) {
                    scheduleNextPoll(if (aiDubActive) AI_ACTIVE_POLL_INTERVAL_MS else STEADY_POLL_INTERVAL_MS)
                }
            }
        }
    }

    private fun evaluateOnVideo(script: String) {
        runCatching {
            webView?.evaluateJavascript(script, null)
        }.onFailure(::logError)
    }

    private fun hideCustomView() {
        runCatching {
            customViewHolder?.apply {
                removeAllViews()
                isVisible = false
            }
            activeCustomViewCallback?.onCustomViewHidden()
        }
        activeCustomView = null
        activeCustomViewCallback = null
    }

    private fun createButtonBg(
        ctx: Context,
        cornerDp: Int,
        normalColor: Int = 0xB8111827.toInt(),
        pressedColor: Int = 0xE61E293B.toInt(),
        focusedColor: Int = 0xFFFBBF24.toInt(),
        normalStroke: Int = 0x30FFFFFF,
    ): StateListDrawable {
        val focusedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, cornerDp).toFloat()
            setColor(focusedColor)
            setStroke(dp(ctx, 2), Color.WHITE)
        }
        val pressedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, cornerDp).toFloat()
            setColor(pressedColor)
            setStroke(dp(ctx, 1), 0x88FBBF24.toInt())
        }
        val normalBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, cornerDp).toFloat()
            setColor(normalColor)
            setStroke(dp(ctx, 1), normalStroke)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedBg)
            addState(intArrayOf(android.R.attr.state_pressed), pressedBg)
            addState(intArrayOf(), normalBg)
        }
    }

    private fun styleAiDubButton(btn: TextView, active: Boolean) {
        val ctx = btn.context
        if (active) {
            btn.background = createButtonBg(
                ctx = ctx,
                cornerDp = 18,
                normalColor = 0xD9FBBF24.toInt(),
                pressedColor = 0xFFE5A910.toInt(),
                focusedColor = Color.WHITE,
                normalStroke = 0xFFFDE68A.toInt(),
            )
            val tint = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                intArrayOf(0xFF0B0F19.toInt(), 0xFF0B0F19.toInt()),
            )
            btn.setTextColor(tint)
            btn.compoundDrawableTintList = tint
        } else {
            btn.background = createButtonBg(ctx, cornerDp = 18)
            val tint = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                intArrayOf(0xFF0B0F19.toInt(), Color.WHITE),
            )
            btn.setTextColor(tint)
            btn.compoundDrawableTintList = tint
        }
    }

    private fun createIconButton(
        ctx: Context,
        iconRes: Int,
        desc: String,
        focusable: Boolean = true,
        sizeDp: Int = 36,
    ): ImageButton {
        val tintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(0xFF0B0F19.toInt(), Color.WHITE),
        )
        return ImageButton(ctx).apply {
            setImageResource(iconRes)
            imageTintList = tintList
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(ctx, if (sizeDp >= 38) 9 else 8)
            setPadding(pad, pad, pad, pad)
            background = createButtonBg(ctx, cornerDp = sizeDp / 2)
            contentDescription = desc
            isClickable = true
            isFocusable = focusable
            isFocusableInTouchMode = false
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) scheduleTopBarAutoHide()
            }
        }
    }

    private fun createPillButton(
        ctx: Context,
        label: String,
        focusable: Boolean = true,
        iconRes: Int = 0,
    ): TextView {
        val tintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(0xFF0B0F19.toInt(), Color.WHITE),
        )
        return TextView(ctx).apply {
            text = label
            background = createButtonBg(ctx, cornerDp = 18)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = focusable
            isFocusableInTouchMode = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(tintList)
            if (iconRes != 0) {
                val icon = ContextCompat.getDrawable(ctx, iconRes)?.mutate()
                if (icon != null) {
                    val iconPx = dp(ctx, 16)
                    icon.setBounds(0, 0, iconPx, iconPx)
                    setCompoundDrawablesRelative(icon, null, null, null)
                    compoundDrawablePadding = dp(ctx, 5)
                    compoundDrawableTintList = tintList
                }
            }
            setPadding(dp(ctx, 11), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) scheduleTopBarAutoHide()
            }
        }
    }

    private fun dp(ctx: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            ctx.resources.displayMetrics,
        ).toInt()

    internal companion object {
        private const val INITIAL_POLL_DELAY_MS = 400L
        private const val VERIFYING_POLL_INTERVAL_MS = 300L
        private const val AD_SKIP_POLL_INTERVAL_MS = 200L
        private const val FAST_POLL_INTERVAL_MS = 350L
        private const val AI_ACTIVE_POLL_INTERVAL_MS = 250L
        private const val STEADY_POLL_INTERVAL_MS = 1_000L
        private const val TOP_BAR_AUTO_HIDE_MS = 4_000L
        private const val SEEK_STEP_MS = 10_000L

        /**
         * Stays completely passive while `#verification` (Stream Guard / Cloudflare Turnstile)
         * is still visible. Once verification is done:
         * 1. Installs a MutationObserver that immediately hides and clicks "Đóng thông báo" on
         *    StreamC's "Thông báo phát video" ad-check modal before it can interrupt viewing,
         *    then resumes playback if paused.
         * 2. Fast-forwards JWPlayer VAST/IMA pre-roll and mid-roll ads muted at 16x so they
         *    finish naturally (`adComplete`) without triggering ad-abort warnings.
         * 3. Hides external ad banners/overlays outside `#player` and `#verification`.
         * 4. Reads playback state strictly from the main content `<video>`, never from an ad clip.
         */
        internal val POLL_AND_SKIP_ADS_JS =
            """
            (function(){
                var ver = document.getElementById('verification');
                if (ver && !ver.hidden && window.getComputedStyle(ver).display !== 'none') {
                    return 'VERIFYING';
                }
                function resumeMainPlayback() {
                    var jwEl = document.querySelector('.jwplayer');
                    if (jwEl && jwEl.classList.contains('jw-flag-ads')) return;
                    if (typeof window.jwplayer === 'function') {
                        try {
                            var p = window.jwplayer();
                            if (p && typeof p.getState === 'function') {
                                var st = p.getState();
                                if (st === 'idle' || st === 'paused') p.play(true);
                                return;
                            }
                        } catch (_) {}
                    }
                    var v = (jwEl && jwEl.querySelector('.jw-media video')) || document.querySelector('video');
                    if (v && v.paused && !v.ended) {
                        try { v.play(); } catch (_) {}
                    }
                }
                function dismissAdNotice() {
                    var buttons = document.querySelectorAll('button, [role="button"]');
                    var dismissed = false;
                    for (var i = 0; i < buttons.length; i++) {
                        var btn = buttons[i];
                        if (!btn || btn.disabled || btn.hidden) continue;
                        if (btn.closest('#verification')) continue;
                        var label = (btn.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                        if (label !== 'đóng thông báo' && label.indexOf('đóng thông báo') === -1 && label !== 'kiểm tra lại' && label.indexOf('kiểm tra lại') === -1) continue;
                        var clicks = parseInt(btn.getAttribute('data-hs-dismiss-clicks') || '0', 10);
                        if (clicks >= 4) continue;
                        var modal = btn.closest('[role="dialog"], [role="alertdialog"], .stream-playback-recovery');
                        if (!modal) {
                            var cur = btn.parentElement;
                            while (cur && cur !== document.body && cur.id !== 'player' && !cur.classList.contains('jwplayer')) {
                                var txt = (cur.textContent || '').toLowerCase();
                                if (txt.indexOf('thông báo phát video') !== -1 || txt.indexOf('tải lại trang') !== -1) {
                                    modal = cur;
                                }
                                var pos = window.getComputedStyle(cur).position;
                                if (modal && (pos === 'fixed' || pos === 'absolute')) break;
                                cur = cur.parentElement;
                            }
                        }
                        if (modal && modal !== document.body && modal.id !== 'player') {
                            modal.style.opacity = '0';
                            modal.style.pointerEvents = 'none';
                        }
                        btn.setAttribute('data-hs-dismiss-clicks', String(clicks + 1));
                        try { btn.click(); } catch (_) {}
                        setTimeout(function() {
                            if (document.body.contains(btn) && !btn.hidden) {
                                try { btn.click(); } catch (_) {}
                            }
                            resumeMainPlayback();
                        }, 60);
                        dismissed = true;
                    }
                    return dismissed;
                }
                if (!window.__hsNoticeObserverInstalled && window.MutationObserver && document.body) {
                    window.__hsNoticeObserverInstalled = true;
                    var obs = new MutationObserver(function() {
                        dismissAdNotice();
                    });
                    obs.observe(document.body, {
                        childList: true,
                        subtree: true,
                        attributes: true,
                        attributeFilter: ['hidden', 'class', 'style']
                    });
                }
                dismissAdNotice();
                var banners = document.querySelectorAll('.ads-banner, .banner-ads, .catfish-ads, [id^="ads-"], [class*="-ads-overlay"]');
                for (var b = 0; b < banners.length; b++) {
                    if (!banners[b].closest('#player') && !banners[b].closest('#verification')) {
                        banners[b].style.setProperty('display', 'none', 'important');
                    }
                }
                function purgeJwAd() {
                    var jwEl = document.querySelector('.jwplayer');
                    var skipEl = jwEl ? jwEl.querySelector('.jw-skip') : null;
                    var skipShown = !!(skipEl && skipEl.offsetWidth > 0 && skipEl.offsetHeight > 0);
                    var activeAd = !!(jwEl && (jwEl.classList.contains('jw-flag-ads') || skipShown));
                    if (!activeAd) return false;
                    window.__hsWasInAd = true;
                    var adContainer = jwEl.querySelector('.jw-ad-media-container');
                    if (adContainer) adContainer.style.opacity = '0';
                    var vids = document.querySelectorAll('video');
                    for (var i = 0; i < vids.length; i++) {
                        var av = vids[i];
                        av.muted = true;
                        try { av.playbackRate = 16; } catch (_) {}
                        if (av.duration > 0 && isFinite(av.duration) && av.currentTime < av.duration - 0.08) {
                            try { av.currentTime = Math.max(0, av.duration - 0.04); } catch (_) {}
                        }
                    }
                    if (skipEl && skipEl.classList.contains('jw-skippable')) {
                        try { skipEl.click(); } catch (_) {}
                    }
                    return true;
                }
                function restoreAfterAd() {
                    if (!window.__hsWasInAd) return;
                    var jwEl = document.querySelector('.jwplayer');
                    if (jwEl && jwEl.classList.contains('jw-flag-ads')) return;
                    window.__hsWasInAd = false;
                    var mediaEl = jwEl ? jwEl.querySelector('.jw-media') : null;
                    if (mediaEl) mediaEl.style.opacity = '1';
                    var vids = document.querySelectorAll('video');
                    for (var r = 0; r < vids.length; r++) {
                        vids[r].muted = false;
                        try { vids[r].playbackRate = 1; } catch (_) {}
                    }
                }
                if (typeof window.jwplayer === 'function' && !window.__hsAdHookInstalled) {
                    try {
                        var playerInst = window.jwplayer();
                        if (playerInst && typeof playerInst.on === 'function') {
                            window.__hsAdHookInstalled = true;
                            playerInst.on('adImpression', purgeJwAd);
                            playerInst.on('adStarted', purgeJwAd);
                            playerInst.on('adPlay', purgeJwAd);
                            playerInst.on('adTime', purgeJwAd);
                            playerInst.on('adComplete', restoreAfterAd);
                            playerInst.on('adSkipped', restoreAfterAd);
                            playerInst.on('adError', function() { restoreAfterAd(); setTimeout(dismissAdNotice, 20); });
                            playerInst.on('play', restoreAfterAd);
                        }
                    } catch (_) {}
                }
                if (purgeJwAd()) {
                    return 'AD';
                }
                restoreAfterAd();
                var jwRoot = document.querySelector('.jwplayer');
                var v = (jwRoot && jwRoot.querySelector('.jw-media video')) || document.querySelector('video');
                if (!v || !(v.duration > 0) || !isFinite(v.duration)) return '';
                if (!v.__hsHistorySeekListener) {
                    v.__hsHistorySeekListener = true;
                    v.addEventListener('seeked', function() { v.__hsHistorySeekCompleted = true; });
                }
                if (v.seeking) return '';
                var seekCompleted = v.__hsHistorySeekCompleted ? 1 : 0;
                v.__hsHistorySeekCompleted = false;
                var mappedMs = (typeof window.__hsMapVideoTime === 'function')
                    ? Math.floor(window.__hsMapVideoTime(v.currentTime) * 1000)
                    : -1;
                return [Math.floor(v.currentTime * 1000), Math.floor(v.duration * 1000), v.paused ? 1 : 0, v.ended ? 1 : 0, seekCompleted, mappedMs].join(',');
            })();
            """.trimIndent()

        internal val INSTALL_HLS_TIME_MAP_JS =
            """
            (function(){
                if (window.__hsTimeMapInstalled) return;
                window.__hsTimeMapInstalled = true;
                var m3u8SegList = [];
                var m3u8SegMap = new Map();
                var recentAppends = [];
                var ccOffsetMap = new Map();
                var anchorBySegIdx = new Map();
                var sbMetaMap = typeof WeakMap === 'function' ? new WeakMap() : null;
                var activeSig = '';
                var lastRawSec = NaN;
                var lastMappedSec = NaN;

                function segTailKey(rawUrl) {
                    try {
                        var u = new URL(String(rawUrl || ''), window.location.href);
                        var parts = u.pathname.split('/').filter(Boolean);
                        if (parts.length >= 2 && !/^(?:hls|\d+kb)$/i.test(parts[parts.length - 2])) {
                            return (parts[parts.length - 2] + '/' + parts[parts.length - 1]).toLowerCase();
                        }
                        return (parts[parts.length - 1] || u.pathname).toLowerCase();
                    } catch (_e) {
                        return String(rawUrl || '').split('/').slice(-1)[0].split('?')[0].toLowerCase();
                    }
                }
                function isAdSegUrl(abs) {
                    return /\/v\d+\/[a-f0-9]{16,}\/segment_\d+\.ts(?:\?|$)/i.test(abs) || /(?:^|\/)(?:adjump|ads?)\//i.test(abs);
                }
                function parsePlaylist(text, baseUrl) {
                    if (!text || text.indexOf('#EXTINF:') === -1) return;
                    var lines = String(text).split(/\r?\n/);
                    var dur = 4.0, elapsed = 0, cc = 0, list = [];
                    for (var i = 0; i < lines.length; i++) {
                        var line = lines[i].trim();
                        if (!line) continue;
                        if (line === '#EXT-X-DISCONTINUITY') { cc += 1; continue; }
                        if (line.indexOf('#EXTINF:') === 0) {
                            var v = parseFloat(line.slice(8).split(',')[0]);
                            if (isFinite(v) && v > 0) dur = v;
                            continue;
                        }
                        if (line.charAt(0) === '#') continue;
                        var abs = line;
                        try { abs = new URL(line, baseUrl || window.location.href).href; } catch (_e) {}
                        if (isAdSegUrl(abs)) continue;
                        list.push({ index: list.length, key: segTailKey(abs), start: elapsed, end: elapsed + dur, duration: dur, cc: cc, pts0: NaN });
                        elapsed += dur;
                    }
                    if (!list.length) return;
                    var sig = list.length + '|' + list[0].key + '|' + list[list.length - 1].key;
                    if (sig === activeSig) return;
                    activeSig = sig;
                    m3u8SegList = list;
                    m3u8SegMap.clear();
                    recentAppends = [];
                    ccOffsetMap.clear();
                    anchorBySegIdx.clear();
                    lastRawSec = NaN;
                    lastMappedSec = NaN;
                    for (var k = 0; k < list.length; k++) m3u8SegMap.set(list[k].key, list[k]);
                }
                function parseTsPts(ab) {
                    var b = ab instanceof Uint8Array ? ab : new Uint8Array(ab || 0);
                    if (b.length < 188) return NaN;
                    var startOff = -1;
                    var scanMax = Math.min(4096, b.length - 188);
                    for (var s = 0; s <= scanMax; s++) {
                        if (b[s] === 0x47 && (s + 188 >= b.length || b[s + 188] === 0x47)) {
                            startOff = s;
                            break;
                        }
                    }
                    if (startOff < 0) return NaN;
                    var lim = Math.min(b.length - 188, startOff + 188 * 180);
                    var audioPts = NaN;
                    for (var off = startOff; off <= lim; off += 188) {
                        if (b[off] !== 0x47 || (b[off + 1] & 0x40) === 0) continue;
                        var afc = (b[off + 3] >>> 4) & 0x03;
                        var p = off + 4;
                        if (afc === 2 || afc === 0) continue;
                        if (afc === 3) { if (p >= off + 188) continue; p += 1 + b[p]; }
                        if (p + 14 > off + 188) continue;
                        if (b[p] === 0 && b[p + 1] === 0 && b[p + 2] === 1 && (b[p + 7] & 0x80) !== 0) {
                            var sid = b[p + 3];
                            var pts = (((b[p + 9] & 0x0e) * 536870912) + (b[p + 10] * 4194304) + ((b[p + 11] & 0xfe) * 16384) + (b[p + 12] * 128) + ((b[p + 13] & 0xfe) >>> 1)) / 90000;
                            if (sid >= 0xe0 && sid <= 0xef) return pts;
                            if (sid >= 0xc0 && sid <= 0xdf && !isFinite(audioPts)) audioPts = pts;
                        }
                    }
                    return audioPts;
                }
                function parseMp4Boxes(u8) {
                    var out = {};
                    function walk(s, e) {
                        var off = s;
                        while (off + 8 <= e) {
                            var dv = new DataView(u8.buffer, u8.byteOffset + off, e - off);
                            var sz = dv.getUint32(0);
                            var tp = String.fromCharCode(u8[off + 4], u8[off + 5], u8[off + 6], u8[off + 7]);
                            var hdr = 8;
                            if (sz === 1) { if (off + 16 > e) break; sz = dv.getUint32(8) * 4294967296 + dv.getUint32(12); hdr = 16; }
                            else if (sz === 0) sz = e - off;
                            if (!isFinite(sz) || sz < hdr || off + sz > e) break;
                            if (tp === 'moov' || tp === 'trak' || tp === 'mdia' || tp === 'moof' || tp === 'traf') walk(off + hdr, off + sz);
                            else if (tp === 'hdlr' && sz >= hdr + 12) out.handler = String.fromCharCode(u8[off + hdr + 8], u8[off + hdr + 9], u8[off + hdr + 10], u8[off + hdr + 11]);
                            else if (tp === 'mdhd') {
                                var ver = u8[off + hdr];
                                if (ver === 1 && sz >= hdr + 24) out.timescale = dv.getUint32(hdr + 20);
                                else if (ver === 0 && sz >= hdr + 16) out.timescale = dv.getUint32(hdr + 12);
                            } else if (tp === 'tfdt') {
                                var v2 = u8[off + hdr];
                                if (v2 === 1 && sz >= hdr + 12) out.tfdt = dv.getUint32(hdr + 4) * 4294967296 + dv.getUint32(hdr + 8);
                                else if (v2 === 0 && sz >= hdr + 8) out.tfdt = dv.getUint32(hdr + 4);
                            }
                            off += sz;
                        }
                    }
                    try { walk(0, u8.byteLength); } catch (_e) {}
                    return out;
                }
                function reconcile() {
                    for (var i = 0; i < m3u8SegList.length; i++) {
                        var seg = m3u8SegList[i];
                        if (!isFinite(seg.pts0)) continue;
                        for (var j = recentAppends.length - 1; j >= 0; j--) {
                            var ap = recentAppends[j];
                            var diff = seg.pts0 - ap.tfdtSec;
                            if (diff >= -0.08 && diff <= 0.45) { ccOffsetMap.set(seg.cc, ap.tsOff); break; }
                        }
                    }
                    for (var k = 0; k < m3u8SegList.length; k++) {
                        var s = m3u8SegList[k];
                        if (!isFinite(s.pts0) || !ccOffsetMap.has(s.cc)) continue;
                        var off = ccOffsetMap.get(s.cc);
                        var p0 = s.pts0 + off;
                        var nxt = m3u8SegList[k + 1];
                        var p1 = (nxt && nxt.cc === s.cc && isFinite(nxt.pts0) && nxt.pts0 > s.pts0) ? (nxt.pts0 + off) : (p0 + s.duration);
                        if (p1 > p0) anchorBySegIdx.set(s.index, { idx: s.index, cc: s.cc, p0: p0, p1: p1, m0: s.start, m1: s.end });
                    }
                }
                if (typeof window.MediaSource === 'function' && window.MediaSource.prototype && window.MediaSource.prototype.addSourceBuffer) {
                    var origAdd = window.MediaSource.prototype.addSourceBuffer;
                    window.MediaSource.prototype.addSourceBuffer = function (mime) {
                        var sb = origAdd.apply(this, arguments);
                        try { if (sb && !/^audio\//i.test(String(mime || '')) && sbMetaMap) sbMetaMap.set(sb, { timescale: 90000, handler: '' }); } catch (_e) {}
                        return sb;
                    };
                }
                if (typeof window.SourceBuffer === 'function' && window.SourceBuffer.prototype && window.SourceBuffer.prototype.appendBuffer) {
                    var origApp = window.SourceBuffer.prototype.appendBuffer;
                    window.SourceBuffer.prototype.appendBuffer = function (data) {
                        try {
                            var st = sbMetaMap && sbMetaMap.get(this);
                            if (st && data) {
                                var u8 = data instanceof Uint8Array ? data : (ArrayBuffer.isView(data) ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength) : new Uint8Array(data));
                                var info = parseMp4Boxes(u8);
                                if (info.timescale > 0) st.timescale = info.timescale;
                                if (info.handler) st.handler = info.handler;
                                if (st.handler !== 'soun' && info.tfdt !== undefined) {
                                    var tfdtSec = info.tfdt / (st.timescale || 90000);
                                    var tsOff = Number(this.timestampOffset);
                                    if (isFinite(tfdtSec) && isFinite(tsOff)) {
                                        recentAppends.push({ tfdtSec: tfdtSec, tsOff: tsOff });
                                        if (recentAppends.length > 64) recentAppends.shift();
                                        reconcile();
                                    }
                                }
                            }
                        } catch (_e) {}
                        return origApp.apply(this, arguments);
                    };
                }
                if (typeof window.fetch === 'function') {
                    var origF = window.fetch;
                    window.fetch = function () {
                        var reqUrl = (typeof arguments[0] === 'string' || arguments[0] instanceof URL) ? String(arguments[0]) : (arguments[0] && arguments[0].url || '');
                        var p = origF.apply(this, arguments);
                        if (reqUrl) p.then(function (r) {
                            if (!r || !r.ok) return;
                            var eu = r.url || reqUrl;
                            if (/\.m3u8(?:\?|$)/i.test(eu) || /\.m3u8(?:\?|$)/i.test(reqUrl)) {
                                r.clone().text().then(function (t) { parsePlaylist(t, eu); }).catch(function () {});
                            } else if (m3u8SegMap.has(segTailKey(eu))) {
                                r.clone().arrayBuffer().then(function (ab) {
                                    var s = m3u8SegMap.get(segTailKey(eu));
                                    var pts0 = parseTsPts(ab);
                                    if (s && isFinite(pts0)) { s.pts0 = pts0; reconcile(); }
                                }).catch(function () {});
                            }
                        }).catch(function () {});
                        return p;
                    };
                }
                if (window.XMLHttpRequest && window.XMLHttpRequest.prototype) {
                    var origOpen = window.XMLHttpRequest.prototype.open;
                    var origSend = window.XMLHttpRequest.prototype.send;
                    window.XMLHttpRequest.prototype.open = function () {
                        try { this.__hsUrl = String(arguments[1] || ''); } catch (_e) {}
                        return origOpen.apply(this, arguments);
                    };
                    window.XMLHttpRequest.prototype.send = function () {
                        var reqUrl = String(this.__hsUrl || '');
                        if (reqUrl) {
                            this.addEventListener('load', function () {
                                try {
                                    if (this.status < 200 || this.status >= 300) return;
                                    var eu = this.responseURL || reqUrl;
                                    if ((!this.responseType || this.responseType === 'text') && typeof this.responseText === 'string' && this.responseText.indexOf('#EXTINF:') !== -1) {
                                        parsePlaylist(this.responseText, eu);
                                    } else if (this.responseType === 'arraybuffer' && this.response instanceof ArrayBuffer) {
                                        if (this.response.byteLength >= 7 && this.response.byteLength < 2 * 1024 * 1024 && typeof TextDecoder === 'function') {
                                            var headTxt = new TextDecoder('utf-8', { fatal: false }).decode(new Uint8Array(this.response, 0, Math.min(16, this.response.byteLength)));
                                            if (headTxt.replace(/^\uFEFF/, '').trimStart().indexOf('#EXTM3U') === 0) {
                                                var plTxt = new TextDecoder('utf-8', { fatal: false }).decode(new Uint8Array(this.response));
                                                if (plTxt.indexOf('#EXTINF:') !== -1) {
                                                    parsePlaylist(plTxt, eu);
                                                    return;
                                                }
                                            }
                                        }
                                        var s = m3u8SegMap.get(segTailKey(eu));
                                        if (s) {
                                            var pts0 = parseTsPts(this.response);
                                            if (isFinite(pts0)) { s.pts0 = pts0; reconcile(); }
                                        }
                                    }
                                } catch (_e) {}
                            });
                        }
                        return origSend.apply(this, arguments);
                    };
                }
                function collectAnchors() {
                    var cands = [window.hls, window.hlsPlayer, window.player && window.player.hls, window.art && window.art.hls, window.dp && window.dp.plugins && window.dp.plugins.hls];
                    try { var pv = window.jwplayer && window.jwplayer().getProvider && window.jwplayer().getProvider(); if (pv && (pv.hlsjs || pv.hls)) cands.unshift(pv.hlsjs || pv.hls); } catch (_e) {}
                    try { var v = document.querySelector('video'); if (v && (v.hls || v._hls || v.hlsjs)) cands.push(v.hls || v._hls || v.hlsjs); } catch (_e) {}
                    for (var i = 0; i < cands.length; i++) {
                        var h = cands[i];
                        var lvls = h && h.levels;
                        if (!Array.isArray(lvls) || !lvls.length) continue;
                        var lvlIdx = (typeof h.currentLevel === 'number' && h.currentLevel >= 0) ? h.currentLevel : ((typeof h.loadLevel === 'number' && h.loadLevel >= 0) ? h.loadLevel : 0);
                        var frags = (lvls[lvlIdx] && lvls[lvlIdx].details && lvls[lvlIdx].details.fragments) || null;
                        if (!frags || !frags.length) {
                            for (var li = 0; li < lvls.length; li++) {
                                if (lvls[li] && lvls[li].details && Array.isArray(lvls[li].details.fragments) && lvls[li].details.fragments.length) {
                                    frags = lvls[li].details.fragments;
                                    break;
                                }
                            }
                        }
                        if (!Array.isArray(frags) || !frags.length) continue;
                        if (!m3u8SegMap.size) {
                            var el = 0, cc0 = 0;
                            for (var f0 = 0; f0 < frags.length; f0++) {
                                var fr0 = frags[f0];
                                if (!fr0 || !(fr0.duration > 0)) continue;
                                var u0 = fr0.url || fr0.relurl || '';
                                if (isAdSegUrl(u0)) continue;
                                var k0 = segTailKey(u0);
                                m3u8SegMap.set(k0, { index: f0, key: k0, start: el, end: el + fr0.duration, duration: fr0.duration, cc: fr0.cc || cc0 });
                                el += fr0.duration;
                            }
                        }
                        var out = [];
                        for (var f = 0; f < frags.length; f++) {
                            var fr = frags[f];
                            if (!fr || !isFinite(fr.start) || !(fr.duration > 0)) continue;
                            var ms = m3u8SegMap.get(segTailKey(fr.url || fr.relurl || ''));
                            if (!ms) continue;
                            out.push({ idx: ms.index, cc: ms.cc, p0: fr.start, p1: fr.start + fr.duration, m0: ms.start, m1: ms.end });
                        }
                        if (out.length) return out;
                    }
                    return Array.from(anchorBySegIdx.values()).sort(function (a, b) { return a.p0 - b.p0; });
                }
                window.__hsMapVideoTime = function (rawT) {
                    var t = Math.max(0, Number(rawT) || 0);
                    var anchors = collectAnchors();
                    if (!anchors.length) {
                        lastRawSec = t;
                        return -1;
                    }
                    var hits = [];
                    for (var i = 0; i < anchors.length; i++) {
                        var a = anchors[i];
                        if (t >= a.p0 - 0.08 && t <= a.p1 + 0.08) hits.push(a);
                    }
                    var smoothStep = isFinite(lastRawSec) && Math.abs(t - lastRawSec) <= 4.0;
                    var hint = (smoothStep && isFinite(lastMappedSec)) ? lastMappedSec : NaN;
                    lastRawSec = t;
                    if (hits.length) {
                        var bestMapped = hits[0].m0;
                        if (hits.length === 1 || !isFinite(hint)) {
                            var h0 = hits[0];
                            var pSpan0 = Math.max(0.1, h0.p1 - h0.p0);
                            var ratio0 = Math.max(0, Math.min(1, (t - h0.p0) / pSpan0));
                            bestMapped = Math.max(0, h0.m0 + ratio0 * (h0.m1 - h0.m0));
                        } else {
                            var bestScore = Infinity;
                            for (var hi = 0; hi < hits.length; hi++) {
                                var hh = hits[hi];
                                var pSpan = Math.max(0.1, hh.p1 - hh.p0);
                                var ratio = Math.max(0, Math.min(1, (t - hh.p0) / pSpan));
                                var mp = Math.max(0, hh.m0 + ratio * (hh.m1 - hh.m0));
                                var sc = Math.abs(mp - hint) + (mp < hint - 0.5 ? 2.0 : 0);
                                if (sc < bestScore) { bestScore = sc; bestMapped = mp; }
                            }
                        }
                        lastMappedSec = bestMapped;
                        return bestMapped;
                    }
                    var aPrev = null, aNext = null, best = null, bestDist = Infinity;
                    for (var j = 0; j < anchors.length; j++) {
                        var c = anchors[j];
                        if (c.p1 < t && (!aPrev || c.p1 > aPrev.p1)) aPrev = c;
                        if (c.p0 > t && (!aNext || c.p0 < aNext.p0)) aNext = c;
                        var d = t < c.p0 ? (c.p0 - t) : (t > c.p1 ? (t - c.p1) : 0);
                        if (d < bestDist) { bestDist = d; best = c; }
                    }
                    if (aPrev && aNext && (aNext.p0 - aPrev.p1) <= 25.0 && aPrev.cc === aNext.cc) {
                        var span = Math.max(0.05, aNext.p0 - aPrev.p1);
                        var r = Math.max(0, Math.min(1, (t - aPrev.p1) / span));
                        var gapMapped = Math.max(0, aPrev.m1 + r * (aNext.m0 - aPrev.m1));
                        lastMappedSec = gapMapped;
                        return gapMapped;
                    }
                    if (!best || bestDist > 90.0) return t;
                    var drift = t < best.p0 ? (best.p0 - best.m0) : (best.p1 - best.m1);
                    var extMapped = Math.max(0, t - drift);
                    lastMappedSec = extMapped;
                    return extMapped;
                };
            })();
            """.trimIndent()

        /**
         * Injected into EVERY frame (top wrapper, cross-origin `embed*.streamc.xyz`, and child
         * `imasdk.googleapis.com` / ad iframes) via `WebViewCompat.addDocumentStartJavaScript`.
         *
         * Responsibilities:
         * 1. Cross-frame `postMessage` command bus (`__hsEmbedCmd`) so play/pause, AI buffer hold,
         *    AI duck volume, seek, and WebView segment fetches reach cross-origin player frames.
         * 2. StreamC AES-GCM (`#ENC-AESGCM`) + universal `#EXTM3U` capture across `SubtleCrypto`,
         *    `Blob`, `URL.createObjectURL`, `Response.prototype.text`, `fetch`, and `XHR`.
         * 3. In-place spliced HLS ad pod sanitizer inside `new Blob(...)` and before reporting.
         * 4. Passive-until-verified multi-layer ad eliminator (ad iframes, JWPlayer/IMA pre/mid-rolls,
         *    skip buttons, `"Đóng thông báo"` modals, banners, click-hijack overlays) with zero
         *    ad-probe blocking so StreamC's anti-adblock lock never fires.
         * 5. `220ms` playback state reporter + `MediaSource`/`SourceBuffer` HLS PTS time mapper.
         */
        internal val ALL_FRAMES_EMBED_SCRIPT_JS =
            """
            (function(){
                if (window.__hsAllFramesInstalled) return;
                window.__hsAllFramesInstalled = true;

                var host = String(location.hostname || '').toLowerCase();
                var href = String(location.href || '');
                var isAdFrame = /(?:^|\.)(?:imasdk\.googleapis\.com|googlesyndication\.com|doubleclick\.net|adnxs\.com|popads\.net|popcash\.net)$/i.test(host)
                    || href.indexOf('imasdk.googleapis.com') !== -1;
                var isStreamcHost = /(?:^|\.)streamc\.xyz$/i.test(host);

                function isWrapperFrame() {
                    return !!document.getElementById('hs-embed-frame');
                }
                function isVerifying() {
                    var ver = document.getElementById('verification');
                    if (!ver || ver.hidden) return false;
                    try { return window.getComputedStyle(ver).display !== 'none'; } catch (_e) { return true; }
                }

                try { window.open = function() { return null; }; } catch (_e) {}

                var origFetch = typeof window.fetch === 'function' ? window.fetch.bind(window) : null;
                var origSubtleDecrypt = (window.SubtleCrypto && window.SubtleCrypto.prototype && window.SubtleCrypto.prototype.decrypt) || null;
                var OrigBlob = window.Blob;
                var origCreateObjectURL = (window.URL && window.URL.createObjectURL) || null;
                var origResponseText = (window.Response && window.Response.prototype && window.Response.prototype.text) || null;

                window.__hsAiDuckActive = false;
                window.__hsAiOrigVol = 1.0;
                window.__hsUserPausedForAi = false;
                window.__hsWasInAd = false;

                var capturedMovieDurSec = 0;
                var lastHlsAesGcmKey = null;
                var recentEncryptedUrls = [];
                var blobM3u8Map = typeof WeakMap === 'function' ? new WeakMap() : null;
                var blobUrlToM3u8Map = new Map();
                var originHints = new Map();
                var segCache = new Map();
                var segCacheBytes = 0;
                var MAX_SEG_CACHE_ITEMS = 36;
                var MAX_SEG_CACHE_BYTES = 40 * 1024 * 1024;
                var hasCapturedHls = false;
                var capturedMasterUrl = '';
                var capturedMasterText = '';
                var capturedMediaUrl = '';
                var capturedMediaText = '';
                var lastSentMediaSig = '';
                var lastSentDirectUrl = '';
                var isResolvingMaster = false;
                var lastJwProbeAt = 0;

                var m3u8SegList = [];
                var m3u8SegMap = new Map();
                var recentAppends = [];
                var ccOffsetMap = new Map();
                var anchorBySegIdx = new Map();
                var sbMetaMap = typeof WeakMap === 'function' ? new WeakMap() : null;
                var activeSig = '';
                var lastRawSec = NaN;
                var lastMappedSec = NaN;

                function normHttpUrl(raw) {
                    try {
                        var u = new URL(String(raw || ''), href);
                        if (u.protocol === 'http:' || u.protocol === 'https:') return u.href;
                    } catch (_e) {}
                    return '';
                }
                function resolveAbs(raw, base) {
                    try { return new URL(String(raw || '').trim(), base || href).href; } catch (_e) { return String(raw || '').trim(); }
                }
                function getDirKey(absUrl) {
                    try {
                        var u = new URL(absUrl);
                        var p = u.pathname;
                        var slash = p.lastIndexOf('/');
                        return u.origin + (slash >= 0 ? p.slice(0, slash + 1) : '/');
                    } catch (_e) { return ''; }
                }
                function isExplicitAdSeg(abs) {
                    return /(?:^|\/)(?:adjump|ads?)\//i.test(abs) || /\/v\d+\/[0-9a-f]{16,}\/segment_\d+\.ts(?:\?|$)/i.test(abs);
                }
                function segTailKey(rawUrl) {
                    try {
                        var u = new URL(String(rawUrl || ''), href);
                        var parts = u.pathname.split('/').filter(Boolean);
                        if (parts.length >= 2 && !/^(?:hls|\d+kb)$/i.test(parts[parts.length - 2])) {
                            return (parts[parts.length - 2] + '/' + parts[parts.length - 1]).toLowerCase();
                        }
                        return (parts[parts.length - 1] || u.pathname).toLowerCase();
                    } catch (_e) {
                        return String(rawUrl || '').split('/').slice(-1)[0].split('?')[0].toLowerCase();
                    }
                }
                function segAltKey(urlStr) {
                    try {
                        var u = new URL(String(urlStr || ''), href);
                        var si = u.searchParams.get('si') || u.searchParams.get('seq') || u.searchParams.get('id') || '';
                        return u.origin + u.pathname + (si ? ('?si=' + si) : '');
                    } catch (_e) { return ''; }
                }
                function cacheSegBytes(urlStr, buf) {
                    if (!urlStr || !(buf instanceof ArrayBuffer) || buf.byteLength < 1024 || buf.byteLength > 12 * 1024 * 1024) return;
                    var copy = new Uint8Array(buf.slice(0));
                    var keys = [urlStr];
                    var alt = segAltKey(urlStr);
                    if (alt && alt !== urlStr) keys.push(alt);
                    for (var i = 0; i < keys.length; i++) {
                        var k = keys[i];
                        if (segCache.has(k)) {
                            var prev = segCache.get(k);
                            segCache.delete(k);
                            if (k === urlStr) segCacheBytes = Math.max(0, segCacheBytes - (prev ? prev.byteLength : 0));
                        }
                        while (segCache.size >= MAX_SEG_CACHE_ITEMS || (segCacheBytes + copy.byteLength) > MAX_SEG_CACHE_BYTES) {
                            var oldestKey = segCache.keys().next().value;
                            if (!oldestKey) break;
                            var oldestVal = segCache.get(oldestKey);
                            segCache.delete(oldestKey);
                            segCacheBytes = Math.max(0, segCacheBytes - (oldestVal ? oldestVal.byteLength : 0));
                        }
                        segCache.set(k, copy);
                    }
                    segCacheBytes += copy.byteLength;
                }
                function getCachedSeg(urlStr) {
                    if (!urlStr) return null;
                    if (segCache.has(urlStr)) return segCache.get(urlStr);
                    var alt = segAltKey(urlStr);
                    return (alt && segCache.has(alt)) ? segCache.get(alt) : null;
                }
                function looksLikeSegBytes(ab) {
                    var b = ab instanceof Uint8Array ? ab : new Uint8Array(ab || 0);
                    if (b.length < 1024) return false;
                    var isGif = b[0] === 0x47 && b[1] === 0x49 && b[2] === 0x46 && b[3] === 0x38;
                    if (!isGif && b[0] === 0x47 && b[188] === 0x47 && (b.length <= 376 || b[376] === 0x47)) return true;
                    if (b.length >= 8) {
                        var tag = String.fromCharCode(b[4], b[5], b[6], b[7]);
                        if (tag === 'ftyp' || tag === 'styp' || tag === 'moof' || tag === 'mdat' || tag === 'sidx') return true;
                    }
                    var max = Math.min(2048, b.length - 189);
                    for (var off = 1; off <= max; off++) {
                        if (b[off] === 0x47 && b[off + 188] === 0x47 && (off + 376 >= b.length || b[off + 376] === 0x47)) return true;
                        if (off + 8 <= b.length) {
                            var tg = String.fromCharCode(b[off + 4], b[off + 5], b[off + 6], b[off + 7]);
                            if (tg === 'ftyp' || tg === 'styp' || tg === 'moof') return true;
                        }
                    }
                    return false;
                }
                function decodeExtM3uBuf(ab) {
                    if (!(ab instanceof ArrayBuffer) || ab.byteLength < 7 || ab.byteLength > 3 * 1024 * 1024) return '';
                    if (typeof TextDecoder !== 'function') return '';
                    try {
                        var head = new TextDecoder('utf-8', { fatal: false }).decode(new Uint8Array(ab, 0, Math.min(64, ab.byteLength)));
                        if (head.replace(/^\uFEFF/, '').trimStart().indexOf('#EXTM3U') !== 0) return '';
                        return new TextDecoder('utf-8', { fatal: false }).decode(new Uint8Array(ab)).replace(/^\uFEFF/, '').trimStart();
                    } catch (_e) { return ''; }
                }
                function recordOriginHint(urlStr, hint) {
                    try {
                        var origin = new URL(String(urlStr || ''), href).origin;
                        if (!origin) return;
                        var prev = originHints.get(origin) || {};
                        var hdrs = Object.assign({}, prev.headers || {}, (hint && hint.headers) || {});
                        if (originHints.size > 40) originHints.delete(originHints.keys().next().value);
                        originHints.set(origin, {
                            credentials: (hint && hint.credentials) || prev.credentials || '',
                            referrerPolicy: (hint && hint.referrerPolicy) || prev.referrerPolicy || '',
                            headers: hdrs
                        });
                    } catch (_e) {}
                }
                function fetchSmart(urlStr, init) {
                    if (!origFetch) return Promise.reject(new Error('No fetch'));
                    var targetOrigin = '';
                    var sameOrigin = false;
                    try {
                        targetOrigin = new URL(String(urlStr || ''), href).origin;
                        sameOrigin = targetOrigin === location.origin;
                    } catch (_e) {}
                    var hint = targetOrigin ? originHints.get(targetOrigin) : null;
                    var baseHeaders = (init && init.headers) || {};
                    var profiles = [];
                    if (hint) {
                        var hp = { credentials: hint.credentials || (sameOrigin ? 'same-origin' : 'omit'), headers: Object.assign({}, hint.headers || {}, baseHeaders) };
                        if (hint.referrerPolicy) hp.referrerPolicy = hint.referrerPolicy;
                        profiles.push(hp);
                    }
                    profiles.push({ credentials: sameOrigin ? 'same-origin' : 'omit', headers: baseHeaders });
                    profiles.push({ credentials: 'omit', referrerPolicy: 'no-referrer', headers: baseHeaders });
                    profiles.push({ credentials: 'include', headers: baseHeaders });
                    var seen = {};
                    var idx = 0;
                    var lastRes = null;
                    var lastErr = null;
                    function tryNext() {
                        if (idx >= profiles.length) {
                            if (lastRes) return Promise.resolve(lastRes);
                            return Promise.reject(lastErr || new Error('Fetch failed'));
                        }
                        var p = profiles[idx++];
                        var pKey = (p.credentials || '') + '|' + (p.referrerPolicy || '');
                        if (seen[pKey]) return tryNext();
                        seen[pKey] = true;
                        var opts = { method: 'GET', credentials: p.credentials, headers: p.headers };
                        if (p.referrerPolicy) opts.referrerPolicy = p.referrerPolicy;
                        return origFetch(urlStr, opts).then(function(r) {
                            lastRes = r;
                            if (r && r.ok) return r;
                            if (r && r.status >= 400 && idx < profiles.length) return tryNext();
                            return r;
                        }, function(err) {
                            lastErr = err;
                            return tryNext();
                        });
                    }
                    return tryNext();
                }

                function sanitizeM3u8AdPods(rawText, baseUrl) {
                    var clean = String(rawText || '').replace(/^\uFEFF/, '').trimStart();
                    if (clean.indexOf('#EXTINF:') === -1) return { text: clean, strippedCount: 0, totalDurSec: 0 };
                    var lines = clean.split(/\r?\n/);
                    var headerLines = [];
                    var hasEndList = false;
                    var blocks = [];
                    var curBlock = { segs: [], dur: 0, dirDurs: {}, keyLine: '', mapLine: '' };
                    var activeKey = '';
                    var activeMap = '';
                    var pendingInf = '';
                    var pendingDur = 0;
                    var pendingExtras = [];
                    var inHeader = true;
                    var strippedCount = 0;

                    for (var i = 0; i < lines.length; i++) {
                        var line = lines[i].trim();
                        if (!line) continue;
                        if (line === '#EXT-X-ENDLIST') { hasEndList = true; continue; }
                        if (line === '#EXT-X-DISCONTINUITY') {
                            inHeader = false;
                            if (curBlock.segs.length > 0) {
                                blocks.push(curBlock);
                                curBlock = { segs: [], dur: 0, dirDurs: {}, keyLine: activeKey, mapLine: activeMap };
                            }
                            continue;
                        }
                        if (line.indexOf('#EXT-X-KEY:') === 0) {
                            activeKey = line;
                            if (inHeader) headerLines.push(line);
                            else pendingExtras.push(line);
                            continue;
                        }
                        if (line.indexOf('#EXT-X-MAP:') === 0) {
                            activeMap = line;
                            if (inHeader) headerLines.push(line);
                            else pendingExtras.push(line);
                            continue;
                        }
                        if (line.indexOf('#EXTINF:') === 0) {
                            inHeader = false;
                            pendingInf = line;
                            var dv = parseFloat(line.slice(8).split(',')[0]);
                            pendingDur = (isFinite(dv) && dv > 0) ? dv : 0;
                            continue;
                        }
                        if (line.charAt(0) === '#') {
                            if (inHeader) headerLines.push(line);
                            else pendingExtras.push(line);
                            continue;
                        }
                        inHeader = false;
                        var abs = resolveAbs(line, baseUrl);
                        if (isExplicitAdSeg(abs)) {
                            strippedCount += 1;
                            pendingInf = '';
                            pendingDur = 0;
                            pendingExtras = [];
                            continue;
                        }
                        var dir = getDirKey(abs);
                        curBlock.segs.push({ inf: pendingInf, extras: pendingExtras, uri: line, abs: abs, dir: dir, dur: pendingDur });
                        curBlock.dur += pendingDur;
                        if (dir) curBlock.dirDurs[dir] = (curBlock.dirDurs[dir] || 0) + pendingDur;
                        pendingInf = '';
                        pendingDur = 0;
                        pendingExtras = [];
                    }
                    if (curBlock.segs.length > 0) blocks.push(curBlock);

                    var totalDur = 0;
                    var globalDirs = {};
                    for (var bi = 0; bi < blocks.length; bi++) {
                        totalDur += blocks[bi].dur;
                        for (var dk in blocks[bi].dirDurs) {
                            globalDirs[dk] = (globalDirs[dk] || 0) + blocks[bi].dirDurs[dk];
                        }
                    }
                    var dominantDir = '';
                    var dominantDur = 0;
                    for (var gdk in globalDirs) {
                        if (globalDirs[gdk] > dominantDur) {
                            dominantDur = globalDirs[gdk];
                            dominantDir = gdk;
                        }
                    }
                    var keptBlocks = [];
                    var useDomFilter = totalDur > 240 && dominantDir && (dominantDur >= totalDur * 0.75);
                    for (var ki = 0; ki < blocks.length; ki++) {
                        var blk = blocks[ki];
                        var blkDom = '';
                        var blkDomDur = 0;
                        for (var bdk in blk.dirDurs) {
                            if (blk.dirDurs[bdk] > blkDomDur) { blkDomDur = blk.dirDurs[bdk]; blkDom = bdk; }
                        }
                        var isConvert = /\/convertv\d+\//i.test(blkDom);
                        if (useDomFilter && blk.dur <= 95 && blkDom && blkDom !== dominantDir && !isConvert) {
                            strippedCount += blk.segs.length;
                            continue;
                        }
                        keptBlocks.push(blk);
                    }
                    var keptDur = 0;
                    var out = headerLines.slice();
                    if (out.length === 0 || out[0].indexOf('#EXTM3U') !== 0) out.unshift('#EXTM3U');
                    for (var oi = 0; oi < keptBlocks.length; oi++) {
                        if (oi > 0) out.push('#EXT-X-DISCONTINUITY');
                        var kb = keptBlocks[oi];
                        keptDur += kb.dur;
                        for (var si = 0; si < kb.segs.length; si++) {
                            var sg = kb.segs[si];
                            for (var ei = 0; ei < sg.extras.length; ei++) out.push(sg.extras[ei]);
                            if (sg.inf) out.push(sg.inf);
                            out.push(sg.uri);
                        }
                    }
                    if (hasEndList) out.push('#EXT-X-ENDLIST');
                    return { text: out.join('\n'), strippedCount: strippedCount, totalDurSec: keptDur };
                }

                function rewriteM3u8Abs(text, baseUrl) {
                    var lines = String(text || '').split(/\r?\n/);
                    var out = [];
                    var isMaster = false;
                    var isMedia = false;
                    var variants = [];
                    var pendingBw = -1;
                    var pendingH = 0;
                    for (var i = 0; i < lines.length; i++) {
                        var t = lines[i].trim();
                        if (!t) continue;
                        if (t.charAt(0) === '#') {
                            if (t.indexOf('#EXTINF:') === 0) isMedia = true;
                            if (t.indexOf('#EXT-X-STREAM-INF') === 0) {
                                isMaster = true;
                                var bm = t.match(/BANDWIDTH=(\d+)/i);
                                var rm = t.match(/RESOLUTION=\d+x(\d+)/i);
                                pendingBw = bm ? Number(bm[1]) : 0;
                                pendingH = rm ? Number(rm[1]) : 0;
                            }
                            if (/URI="([^"]+)"/i.test(t)) {
                                t = t.replace(/URI="([^"]+)"/gi, function(_m, uri) {
                                    return 'URI="' + resolveAbs(uri, baseUrl) + '"';
                                });
                            }
                            out.push(t);
                        } else {
                            var abs = resolveAbs(t, baseUrl);
                            out.push(abs);
                            if (pendingBw >= 0) {
                                variants.push({ url: abs, h: pendingH, bw: pendingBw });
                                pendingBw = -1;
                                pendingH = 0;
                            }
                        }
                    }
                    var bestVariant = '';
                    if (variants.length > 0) {
                        var capped = variants.filter(function(v) { return v.h <= 0 || v.h <= 720; });
                        var pool = capped.length > 0 ? capped : variants;
                        pool.sort(function(a, b) {
                            if (capped.length > 0) return (b.h - a.h) || (b.bw - a.bw);
                            return (a.h - b.h) || (b.bw - a.bw);
                        });
                        bestVariant = pool[0].url;
                    }
                    return { text: out.join('\n'), isMaster: isMaster, isMedia: isMedia, bestVariant: bestVariant };
                }

                function pushEncUrl(u) {
                    var abs = normHttpUrl(u);
                    if (!abs) return;
                    recentEncryptedUrls.push(abs);
                    if (recentEncryptedUrls.length > 16) recentEncryptedUrls.shift();
                }
                function decodeAesGcmEnv(txt) {
                    var lines = String(txt || '').trim().split(/\r?\n/);
                    var m = /^#ENC-AESGCM;iv=([a-fA-F0-9]{24})$/.exec(lines[1] || '');
                    if (lines.length !== 4 || lines[0] !== '#EXTM3U' || !m || !lines[3]) return null;
                    try {
                        var hexPairs = m[1].match(/../g);
                        var iv = new Uint8Array(hexPairs.length);
                        for (var hi = 0; hi < hexPairs.length; hi++) iv[hi] = parseInt(hexPairs[hi], 16);
                        var bin = atob(lines[3]);
                        var combined = new Uint8Array(bin.length);
                        for (var bi = 0; bi < bin.length; bi++) combined[bi] = bin.charCodeAt(bi);
                        return { iv: iv, combined: combined };
                    } catch (_e) { return null; }
                }
                function deriveStreamcKey() {
                    if (lastHlsAesGcmKey) return Promise.resolve(lastHlsAesGcmKey);
                    if (!window.crypto || !window.crypto.subtle) return Promise.resolve(null);
                    try {
                        var vHash = typeof window.videoHash === 'string' ? window.videoHash.trim() : '';
                        if (!vHash) {
                            var bs = document.getElementById('stream-bootstrap');
                            if (bs && bs.textContent) {
                                var parsed = JSON.parse(bs.textContent);
                                if (parsed && typeof parsed.video === 'string' && parsed.video.trim()) vHash = parsed.video.trim();
                            }
                        }
                        if (!vHash) return Promise.resolve(null);
                        var enc = new TextEncoder();
                        return window.crypto.subtle.importKey('raw', enc.encode('stream-derive-v1'), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign'])
                            .then(function(hmacKey) { return window.crypto.subtle.sign('HMAC', hmacKey, enc.encode(vHash)); })
                            .then(function(rawKey) { return window.crypto.subtle.importKey('raw', rawKey, { name: 'AES-GCM' }, false, ['decrypt']); })
                            .then(function(aesKey) { lastHlsAesGcmKey = aesKey; return aesKey; })
                            .catch(function() { return null; });
                    } catch (_e) { return Promise.resolve(null); }
                }
                function unwrapIfEncrypted(rawText) {
                    var clean = String(rawText || '').replace(/^\uFEFF/, '').trimStart();
                    if (!clean) return Promise.resolve('');
                    var env = decodeAesGcmEnv(clean);
                    if (env && origSubtleDecrypt) {
                        return deriveStreamcKey().then(function(key) {
                            if (!key) return '';
                            return origSubtleDecrypt.call(window.crypto.subtle, { name: 'AES-GCM', iv: env.iv, tagLength: 128 }, key, env.combined)
                                .then(function(buf) { return new TextDecoder('utf-8', { fatal: true }).decode(buf); })
                                .catch(function() { return ''; });
                        });
                    }
                    return Promise.resolve(clean.indexOf('#EXTM3U') === 0 ? clean : '');
                }

                function parsePlaylistForTimeMap(text, baseUrl) {
                    if (!text || text.indexOf('#EXTINF:') === -1) return;
                    var lines = String(text).split(/\r?\n/);
                    var dur = 4.0, elapsed = 0, cc = 0, list = [];
                    for (var i = 0; i < lines.length; i++) {
                        var line = lines[i].trim();
                        if (!line) continue;
                        if (line === '#EXT-X-DISCONTINUITY') { cc += 1; continue; }
                        if (line.indexOf('#EXTINF:') === 0) {
                            var v = parseFloat(line.slice(8).split(',')[0]);
                            if (isFinite(v) && v > 0) dur = v;
                            continue;
                        }
                        if (line.charAt(0) === '#') continue;
                        var abs = resolveAbs(line, baseUrl);
                        if (isExplicitAdSeg(abs)) continue;
                        list.push({ index: list.length, key: segTailKey(abs), start: elapsed, end: elapsed + dur, duration: dur, cc: cc, pts0: NaN });
                        elapsed += dur;
                    }
                    if (!list.length) return;
                    var sig = list.length + '|' + list[0].key + '|' + list[list.length - 1].key;
                    if (sig === activeSig) return;
                    activeSig = sig;
                    m3u8SegList = list;
                    m3u8SegMap.clear();
                    recentAppends = [];
                    ccOffsetMap.clear();
                    anchorBySegIdx.clear();
                    lastRawSec = NaN;
                    lastMappedSec = NaN;
                    for (var k = 0; k < list.length; k++) m3u8SegMap.set(list[k].key, list[k]);
                }
                function parseTsPts(ab) {
                    var b = ab instanceof Uint8Array ? ab : new Uint8Array(ab || 0);
                    if (b.length < 188) return NaN;
                    var startOff = -1;
                    var scanMax = Math.min(4096, b.length - 188);
                    for (var s = 0; s <= scanMax; s++) {
                        if (b[s] === 0x47 && (s + 188 >= b.length || b[s + 188] === 0x47)) { startOff = s; break; }
                    }
                    if (startOff < 0) return NaN;
                    var lim = Math.min(b.length - 188, startOff + 188 * 180);
                    var audioPts = NaN;
                    for (var off = startOff; off <= lim; off += 188) {
                        if (b[off] !== 0x47 || (b[off + 1] & 0x40) === 0) continue;
                        var afc = (b[off + 3] >>> 4) & 0x03;
                        var p = off + 4;
                        if (afc === 2 || afc === 0) continue;
                        if (afc === 3) { if (p >= off + 188) continue; p += 1 + b[p]; }
                        if (p + 14 > off + 188) continue;
                        if (b[p] === 0 && b[p + 1] === 0 && b[p + 2] === 1 && (b[p + 7] & 0x80) !== 0) {
                            var sid = b[p + 3];
                            var pts = (((b[p + 9] & 0x0e) * 536870912) + (b[p + 10] * 4194304) + ((b[p + 11] & 0xfe) * 16384) + (b[p + 12] * 128) + ((b[p + 13] & 0xfe) >>> 1)) / 90000;
                            if (sid >= 0xe0 && sid <= 0xef) return pts;
                            if (sid >= 0xc0 && sid <= 0xdf && !isFinite(audioPts)) audioPts = pts;
                        }
                    }
                    return audioPts;
                }
                function parseMp4Boxes(u8) {
                    var out = {};
                    function walk(s, e) {
                        var off = s;
                        while (off + 8 <= e) {
                            var dv = new DataView(u8.buffer, u8.byteOffset + off, e - off);
                            var sz = dv.getUint32(0);
                            var tp = String.fromCharCode(u8[off + 4], u8[off + 5], u8[off + 6], u8[off + 7]);
                            var hdr = 8;
                            if (sz === 1) { if (off + 16 > e) break; sz = dv.getUint32(8) * 4294967296 + dv.getUint32(12); hdr = 16; }
                            else if (sz === 0) sz = e - off;
                            if (!isFinite(sz) || sz < hdr || off + sz > e) break;
                            if (tp === 'moov' || tp === 'trak' || tp === 'mdia' || tp === 'moof' || tp === 'traf') walk(off + hdr, off + sz);
                            else if (tp === 'hdlr' && sz >= hdr + 12) out.handler = String.fromCharCode(u8[off + hdr + 8], u8[off + hdr + 9], u8[off + hdr + 10], u8[off + hdr + 11]);
                            else if (tp === 'mdhd') {
                                var ver = u8[off + hdr];
                                if (ver === 1 && sz >= hdr + 24) out.timescale = dv.getUint32(hdr + 20);
                                else if (ver === 0 && sz >= hdr + 16) out.timescale = dv.getUint32(hdr + 12);
                            } else if (tp === 'tfdt') {
                                var v2 = u8[off + hdr];
                                if (v2 === 1 && sz >= hdr + 12) out.tfdt = dv.getUint32(hdr + 4) * 4294967296 + dv.getUint32(hdr + 8);
                                else if (v2 === 0 && sz >= hdr + 8) out.tfdt = dv.getUint32(hdr + 4);
                            }
                            off += sz;
                        }
                    }
                    try { walk(0, u8.byteLength); } catch (_e) {}
                    return out;
                }
                function reconcilePts() {
                    for (var i = 0; i < m3u8SegList.length; i++) {
                        var seg = m3u8SegList[i];
                        if (!isFinite(seg.pts0)) continue;
                        for (var j = recentAppends.length - 1; j >= 0; j--) {
                            var ap = recentAppends[j];
                            var diff = seg.pts0 - ap.tfdtSec;
                            if (diff >= -0.08 && diff <= 0.45) { ccOffsetMap.set(seg.cc, ap.tsOff); break; }
                        }
                    }
                    for (var k = 0; k < m3u8SegList.length; k++) {
                        var s = m3u8SegList[k];
                        if (!isFinite(s.pts0) || !ccOffsetMap.has(s.cc)) continue;
                        var off = ccOffsetMap.get(s.cc);
                        var p0 = s.pts0 + off;
                        var nxt = m3u8SegList[k + 1];
                        var p1 = (nxt && nxt.cc === s.cc && isFinite(nxt.pts0) && nxt.pts0 > s.pts0) ? (nxt.pts0 + off) : (p0 + s.duration);
                        if (p1 > p0) anchorBySegIdx.set(s.index, { idx: s.index, cc: s.cc, p0: p0, p1: p1, m0: s.start, m1: s.end });
                    }
                }
                function collectAnchors() {
                    var cands = [window.hls, window.hlsPlayer, window.player && window.player.hls, window.art && window.art.hls, window.dp && window.dp.plugins && window.dp.plugins.hls];
                    try { var pv = window.jwplayer && window.jwplayer().getProvider && window.jwplayer().getProvider(); if (pv && (pv.hlsjs || pv.hls)) cands.unshift(pv.hlsjs || pv.hls); } catch (_e) {}
                    try { var v = document.querySelector('video'); if (v && (v.hls || v._hls || v.hlsjs)) cands.push(v.hls || v._hls || v.hlsjs); } catch (_e) {}
                    for (var i = 0; i < cands.length; i++) {
                        var h = cands[i];
                        var lvls = h && h.levels;
                        if (!Array.isArray(lvls) || !lvls.length) continue;
                        var lvlIdx = (typeof h.currentLevel === 'number' && h.currentLevel >= 0) ? h.currentLevel : ((typeof h.loadLevel === 'number' && h.loadLevel >= 0) ? h.loadLevel : 0);
                        var frags = (lvls[lvlIdx] && lvls[lvlIdx].details && lvls[lvlIdx].details.fragments) || null;
                        if (!frags || !frags.length) {
                            for (var li = 0; li < lvls.length; li++) {
                                if (lvls[li] && lvls[li].details && Array.isArray(lvls[li].details.fragments) && lvls[li].details.fragments.length) { frags = lvls[li].details.fragments; break; }
                            }
                        }
                        if (!Array.isArray(frags) || !frags.length) continue;
                        if (!m3u8SegMap.size) {
                            var el = 0;
                            for (var f0 = 0; f0 < frags.length; f0++) {
                                var fr0 = frags[f0];
                                if (!fr0 || !(fr0.duration > 0)) continue;
                                var u0 = fr0.url || fr0.relurl || '';
                                if (isExplicitAdSeg(u0)) continue;
                                var k0 = segTailKey(u0);
                                m3u8SegMap.set(k0, { index: f0, key: k0, start: el, end: el + fr0.duration, duration: fr0.duration, cc: fr0.cc || 0 });
                                el += fr0.duration;
                            }
                        }
                        var out = [];
                        for (var f = 0; f < frags.length; f++) {
                            var fr = frags[f];
                            if (!fr || !isFinite(fr.start) || !(fr.duration > 0)) continue;
                            var ms = m3u8SegMap.get(segTailKey(fr.url || fr.relurl || ''));
                            if (!ms) continue;
                            out.push({ idx: ms.index, cc: ms.cc, p0: fr.start, p1: fr.start + fr.duration, m0: ms.start, m1: ms.end });
                        }
                        if (out.length) return out;
                    }
                    return Array.from(anchorBySegIdx.values()).sort(function(a, b) { return a.p0 - b.p0; });
                }
                window.__hsMapVideoTime = function(rawT) {
                    var t = Math.max(0, Number(rawT) || 0);
                    var anchors = collectAnchors();
                    if (!anchors.length) { lastRawSec = t; return -1; }
                    var hits = [];
                    for (var i = 0; i < anchors.length; i++) {
                        if (t >= anchors[i].p0 - 0.08 && t <= anchors[i].p1 + 0.08) hits.push(anchors[i]);
                    }
                    var smooth = isFinite(lastRawSec) && Math.abs(t - lastRawSec) <= 4.0;
                    var hint = (smooth && isFinite(lastMappedSec)) ? lastMappedSec : NaN;
                    lastRawSec = t;
                    if (hits.length) {
                        var bestMapped = hits[0].m0;
                        if (hits.length === 1 || !isFinite(hint)) {
                            var h0 = hits[0];
                            bestMapped = Math.max(0, h0.m0 + Math.max(0, Math.min(1, (t - h0.p0) / Math.max(0.1, h0.p1 - h0.p0))) * (h0.m1 - h0.m0));
                        } else {
                            var bestSc = Infinity;
                            for (var hi = 0; hi < hits.length; hi++) {
                                var hh = hits[hi];
                                var mp = Math.max(0, hh.m0 + Math.max(0, Math.min(1, (t - hh.p0) / Math.max(0.1, hh.p1 - hh.p0))) * (hh.m1 - hh.m0));
                                var sc = Math.abs(mp - hint) + (mp < hint - 0.5 ? 2.0 : 0);
                                if (sc < bestSc) { bestSc = sc; bestMapped = mp; }
                            }
                        }
                        lastMappedSec = bestMapped;
                        return bestMapped;
                    }
                    var aPrev = null, aNext = null, best = null, bestDist = Infinity;
                    for (var j = 0; j < anchors.length; j++) {
                        var c = anchors[j];
                        if (c.p1 < t && (!aPrev || c.p1 > aPrev.p1)) aPrev = c;
                        if (c.p0 > t && (!aNext || c.p0 < aNext.p0)) aNext = c;
                        var d = t < c.p0 ? (c.p0 - t) : (t > c.p1 ? (t - c.p1) : 0);
                        if (d < bestDist) { bestDist = d; best = c; }
                    }
                    if (aPrev && aNext && (aNext.p0 - aPrev.p1) <= 25.0 && aPrev.cc === aNext.cc) {
                        var gm = Math.max(0, aPrev.m1 + Math.max(0, Math.min(1, (t - aPrev.p1) / Math.max(0.05, aNext.p0 - aPrev.p1))) * (aNext.m0 - aPrev.m1));
                        lastMappedSec = gm;
                        return gm;
                    }
                    if (!best || bestDist > 90.0) return t;
                    var em = Math.max(0, t - (t < best.p0 ? (best.p0 - best.m0) : (best.p1 - best.m1)));
                    lastMappedSec = em;
                    return em;
                };

                function reportPlaylistToNative(url, text) {
                    if (!window.HsAiBridge || typeof window.HsAiBridge.onHlsPlaylistCaptured !== 'function') return;
                    var sig = url + '|' + text.length + '|' + text.slice(0, 64) + '|' + text.slice(-48);
                    if (sig === lastSentMediaSig) return;
                    lastSentMediaSig = sig;
                    try {
                        window.HsAiBridge.onHlsPlaylistCaptured(url, text, String(location.origin || ''), href);
                    } catch (_e) {}
                }
                function reportDirectMediaUrl(url) {
                    var abs = normHttpUrl(url);
                    if (!abs || hasCapturedHls || abs === lastSentDirectUrl) return;
                    if (!/\.m3u8(?:\?|$)/i.test(abs)) return;
                    if (/doubleclick\.net|googlesyndication\.com|imasdk\.googleapis\.com|adnxs\.com/i.test(abs)) return;
                    lastSentDirectUrl = abs;
                    try {
                        if (window.HsAiBridge && typeof window.HsAiBridge.onDirectMediaDetected === 'function') {
                            window.HsAiBridge.onDirectMediaDetected(abs, String(location.origin || ''), href);
                        }
                    } catch (_e) {}
                }
                function ingestPlainM3u8(sourceUrl, rawText) {
                    var clean = String(rawText || '').replace(/^\uFEFF/, '').trimStart();
                    if (clean.indexOf('#EXTM3U') !== 0) return;
                    if (clean.indexOf('#ENC-AESGCM') !== -1 || clean.indexOf('#EXT-X-B65') !== -1) {
                        pushEncUrl(sourceUrl);
                        return;
                    }
                    var baseUrl = normHttpUrl(sourceUrl) || capturedMasterUrl || recentEncryptedUrls[recentEncryptedUrls.length - 1] || href;
                    var san = sanitizeM3u8AdPods(clean, baseUrl);
                    var rw = rewriteM3u8Abs(san.text, baseUrl);
                    if (rw.isMedia) {
                        hasCapturedHls = true;
                        capturedMediaUrl = baseUrl;
                        capturedMediaText = rw.text;
                        if (san.totalDurSec > 60) capturedMovieDurSec = Math.max(capturedMovieDurSec, san.totalDurSec);
                        parsePlaylistForTimeMap(rw.text, baseUrl);
                        reportPlaylistToNative(baseUrl, rw.text);
                    } else if (rw.isMaster) {
                        capturedMasterUrl = baseUrl;
                        capturedMasterText = rw.text;
                        if (!hasCapturedHls && !capturedMediaText) {
                            reportPlaylistToNative(baseUrl, rw.text);
                        }
                        if (rw.bestVariant && !capturedMediaText && !isResolvingMaster) {
                            if (rw.bestVariant.indexOf('blob:') === 0 && blobUrlToM3u8Map.has(rw.bestVariant)) {
                                ingestPlainM3u8(baseUrl, blobUrlToM3u8Map.get(rw.bestVariant));
                            } else if (/^https?:\/\//i.test(rw.bestVariant)) {
                                isResolvingMaster = true;
                                fetchSmart(rw.bestVariant, {})
                                    .then(function(r) {
                                        if (!r || !r.ok) return null;
                                        var vu = r.url || rw.bestVariant;
                                        return r.text().then(function(vt) { return { vu: vu, vt: vt }; });
                                    })
                                    .then(function(res) {
                                        if (!res || !res.vt) return;
                                        return unwrapIfEncrypted(res.vt).then(function(plain) {
                                            if (plain) ingestPlainM3u8(res.vu, plain);
                                        });
                                    })
                                    .catch(function() {})
                                    .then(function() { isResolvingMaster = false; });
                            }
                        }
                    }
                }

                if (origSubtleDecrypt) {
                    window.SubtleCrypto.prototype.decrypt = function(_alg, key, _data) {
                        var p = origSubtleDecrypt.apply(this, arguments);
                        Promise.resolve(p).then(function(plainBuf) {
                            try {
                                if (!(plainBuf instanceof ArrayBuffer) || plainBuf.byteLength < 7 || plainBuf.byteLength > 2 * 1024 * 1024) return;
                                var prefix = new TextDecoder('utf-8', { fatal: false }).decode(new Uint8Array(plainBuf, 0, Math.min(64, plainBuf.byteLength)));
                                if (prefix.replace(/^\uFEFF/, '').trimStart().indexOf('#EXTM3U') !== 0) return;
                                if (key) lastHlsAesGcmKey = key;
                                var decoded = new TextDecoder('utf-8', { fatal: false }).decode(plainBuf).replace(/^\uFEFF/, '');
                                var srcUrl = recentEncryptedUrls.pop() || capturedMasterUrl || href;
                                ingestPlainM3u8(srcUrl, decoded);
                            } catch (_e) {}
                        }).catch(function() {});
                        return p;
                    };
                }

                if (typeof OrigBlob === 'function') {
                    window.Blob = function HsSanitizingBlob(parts, options) {
                        var finalParts = parts;
                        var capturedText = '';
                        try {
                            if (Array.isArray(parts) && parts.length > 0 && parts.length <= 24) {
                                var totalBytes = 0;
                                for (var i = 0; i < parts.length; i++) {
                                    var pt = parts[i];
                                    if (typeof pt === 'string') totalBytes += pt.length * 2;
                                    else if (pt instanceof ArrayBuffer || ArrayBuffer.isView(pt)) totalBytes += pt.byteLength;
                                    else if (pt && typeof pt.size === 'number') totalBytes += pt.size;
                                    if (totalBytes > 4 * 1024 * 1024) break;
                                }
                                if (totalBytes > 12 && totalBytes <= 4 * 1024 * 1024) {
                                    var dec = typeof TextDecoder === 'function' ? new TextDecoder('utf-8', { fatal: false }) : null;
                                    var joined = '';
                                    for (var j = 0; j < parts.length; j++) {
                                        var el = parts[j];
                                        if (typeof el === 'string') joined += el;
                                        else if (el instanceof ArrayBuffer && dec) joined += dec.decode(new Uint8Array(el));
                                        else if (ArrayBuffer.isView(el) && dec) joined += dec.decode(new Uint8Array(el.buffer, el.byteOffset, el.byteLength));
                                        else if (el && blobM3u8Map && blobM3u8Map.has(el)) joined += blobM3u8Map.get(el);
                                    }
                                    var clean = joined.replace(/^\uFEFF/, '').trimStart();
                                    if (clean.indexOf('#EXTM3U') === 0) {
                                        if (clean.indexOf('#ENC-AESGCM') === -1 && clean.indexOf('#EXT-X-B65') === -1) {
                                            var baseForSan = capturedMasterUrl || recentEncryptedUrls[recentEncryptedUrls.length - 1] || href;
                                            if (clean.indexOf('#EXTINF:') !== -1) {
                                                var san = sanitizeM3u8AdPods(clean, baseForSan);
                                                if (san.strippedCount > 0) {
                                                    finalParts = [san.text];
                                                    capturedText = san.text;
                                                } else {
                                                    capturedText = clean;
                                                }
                                            } else {
                                                capturedText = clean;
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (_e) {}
                        var inst = options !== undefined ? new OrigBlob(finalParts, options) : new OrigBlob(finalParts);
                        if (capturedText) {
                            try { if (blobM3u8Map) blobM3u8Map.set(inst, capturedText); } catch (_e) {}
                            setTimeout(function() {
                                if (!capturedMediaText || capturedText.indexOf('#EXTINF:') !== -1) {
                                    ingestPlainM3u8(capturedMasterUrl || recentEncryptedUrls[recentEncryptedUrls.length - 1] || href, capturedText);
                                }
                            }, 0);
                        }
                        return inst;
                    };
                    window.Blob.prototype = OrigBlob.prototype;
                }
                if (typeof origCreateObjectURL === 'function') {
                    window.URL.createObjectURL = function(obj) {
                        var blobUrl = origCreateObjectURL.apply(this, arguments);
                        try {
                            if (blobUrl && blobM3u8Map && obj && blobM3u8Map.has(obj)) {
                                var txt = blobM3u8Map.get(obj);
                                if (blobUrlToM3u8Map.size > 32) blobUrlToM3u8Map.delete(blobUrlToM3u8Map.keys().next().value);
                                blobUrlToM3u8Map.set(blobUrl, txt);
                                ingestPlainM3u8(capturedMasterUrl || recentEncryptedUrls[recentEncryptedUrls.length - 1] || href, txt);
                            }
                        } catch (_e) {}
                        return blobUrl;
                    };
                }
                if (origResponseText) {
                    window.Response.prototype.text = function() {
                        var selfRes = this;
                        var p = origResponseText.apply(this, arguments);
                        Promise.resolve(p).then(function(txt) {
                            try {
                                var clean = String(txt || '').replace(/^\uFEFF/, '').trimStart();
                                if (clean.indexOf('#EXTM3U') === 0) {
                                    if (clean.indexOf('#ENC-AESGCM') !== -1 || clean.indexOf('#EXT-X-B65') !== -1) {
                                        pushEncUrl(selfRes.url || '');
                                    } else {
                                        ingestPlainM3u8(normHttpUrl(selfRes.url || '') || capturedMasterUrl || href, clean);
                                    }
                                }
                            } catch (_e) {}
                        }).catch(function() {});
                        return p;
                    };
                }
                if (origFetch) {
                    window.fetch = function() {
                        var args = arguments;
                        var reqUrl = '';
                        var reqInit = null;
                        try {
                            reqUrl = (typeof args[0] === 'string' || args[0] instanceof URL) ? String(args[0]) : (args[0] && args[0].url || '');
                            reqInit = (args[1] && typeof args[1] === 'object') ? args[1] : null;
                            if (/\.m3u8(?:\?|$)/i.test(reqUrl)) reportDirectMediaUrl(reqUrl);
                            if (reqUrl.indexOf('blob:') === 0 && blobUrlToM3u8Map.has(reqUrl)) {
                                ingestPlainM3u8(capturedMasterUrl || href, blobUrlToM3u8Map.get(reqUrl));
                            }
                        } catch (_e) {}
                        var p = origFetch.apply(window, args);
                        p.then(function(res) {
                            if (!res || !res.ok) return;
                            var eff = normHttpUrl(res.url || reqUrl);
                            if (eff) recordOriginHint(eff, reqInit || {});
                            var ct = String((res.headers && res.headers.get && res.headers.get('content-type')) || '').toLowerCase();
                            var len = Number((res.headers && res.headers.get && res.headers.get('content-length')) || 0);
                            if (/javascript|css|text\/html|font\//i.test(ct) || /\.(?:woff2?|css|js|svg|html?)(?:$|\?)/i.test(reqUrl)) return;
                            if (len > 12 * 1024 * 1024) return;
                            res.clone().arrayBuffer().then(function(ab) {
                                var m3u8 = decodeExtM3uBuf(ab);
                                if (m3u8) {
                                    if (m3u8.indexOf('#ENC-AESGCM') !== -1 || m3u8.indexOf('#EXT-X-B65') !== -1) {
                                        pushEncUrl(eff || reqUrl);
                                    } else {
                                        ingestPlainM3u8(eff || capturedMasterUrl || href, m3u8);
                                    }
                                    return;
                                }
                                if (eff && ab instanceof ArrayBuffer && ab.byteLength >= 1024 && ab.byteLength <= 12 * 1024 * 1024 && looksLikeSegBytes(ab)) {
                                    cacheSegBytes(eff, ab);
                                    var s = m3u8SegMap.get(segTailKey(eff));
                                    if (s) {
                                        var pts0 = parseTsPts(ab);
                                        if (isFinite(pts0)) { s.pts0 = pts0; reconcilePts(); }
                                    }
                                }
                            }).catch(function() {});
                        }).catch(function() {});
                        return p;
                    };
                }
                if (window.XMLHttpRequest && window.XMLHttpRequest.prototype) {
                    var origOpen = window.XMLHttpRequest.prototype.open;
                    var origSetHdr = window.XMLHttpRequest.prototype.setRequestHeader;
                    var origSend = window.XMLHttpRequest.prototype.send;
                    window.XMLHttpRequest.prototype.open = function() {
                        try {
                            this.__hsUrl = String(arguments[1] || '');
                            this.__hsHdrs = {};
                            if (/\.m3u8(?:\?|$)/i.test(this.__hsUrl)) reportDirectMediaUrl(this.__hsUrl);
                            if (this.__hsUrl.indexOf('blob:') === 0 && blobUrlToM3u8Map.has(this.__hsUrl)) {
                                ingestPlainM3u8(capturedMasterUrl || href, blobUrlToM3u8Map.get(this.__hsUrl));
                            }
                        } catch (_e) {}
                        return origOpen.apply(this, arguments);
                    };
                    window.XMLHttpRequest.prototype.setRequestHeader = function(k, v) {
                        try {
                            var lk = String(k || '').toLowerCase();
                            if (lk && lk !== 'range' && this.__hsHdrs && typeof v === 'string' && v.length < 512) this.__hsHdrs[k] = v;
                        } catch (_e) {}
                        return origSetHdr.apply(this, arguments);
                    };
                    window.XMLHttpRequest.prototype.send = function() {
                        var reqUrl = String(this.__hsUrl || '');
                        this.addEventListener('load', function() {
                            try {
                                if (this.status < 200 || this.status >= 300) return;
                                var eff = normHttpUrl(this.responseURL || reqUrl);
                                if (eff) recordOriginHint(eff, { credentials: this.withCredentials ? 'include' : '', headers: this.__hsHdrs || {} });
                                if ((!this.responseType || this.responseType === 'text') && typeof this.responseText === 'string') {
                                    var tr = this.responseText.replace(/^\uFEFF/, '').trimStart();
                                    if (tr.indexOf('#EXTM3U') === 0) {
                                        if (tr.indexOf('#ENC-AESGCM') !== -1 || tr.indexOf('#EXT-X-B65') !== -1) pushEncUrl(eff || reqUrl);
                                        else ingestPlainM3u8(eff || capturedMasterUrl || href, tr);
                                    }
                                } else if (this.responseType === 'arraybuffer' && this.response instanceof ArrayBuffer) {
                                    var m3u8 = decodeExtM3uBuf(this.response);
                                    if (m3u8) {
                                        if (m3u8.indexOf('#ENC-AESGCM') !== -1 || m3u8.indexOf('#EXT-X-B65') !== -1) pushEncUrl(eff || reqUrl);
                                        else ingestPlainM3u8(eff || capturedMasterUrl || href, m3u8);
                                    } else if (eff && looksLikeSegBytes(this.response)) {
                                        cacheSegBytes(eff, this.response);
                                        var s = m3u8SegMap.get(segTailKey(eff));
                                        if (s) {
                                            var pts0 = parseTsPts(this.response);
                                            if (isFinite(pts0)) { s.pts0 = pts0; reconcilePts(); }
                                        }
                                    }
                                }
                            } catch (_e) {}
                        });
                        return origSend.apply(this, arguments);
                    };
                }
                if (typeof window.MediaSource === 'function' && window.MediaSource.prototype && window.MediaSource.prototype.addSourceBuffer) {
                    var origAdd = window.MediaSource.prototype.addSourceBuffer;
                    window.MediaSource.prototype.addSourceBuffer = function(mime) {
                        var sb = origAdd.apply(this, arguments);
                        try { if (sb && !/^audio\//i.test(String(mime || '')) && sbMetaMap) sbMetaMap.set(sb, { timescale: 90000, handler: '' }); } catch (_e) {}
                        return sb;
                    };
                }
                if (typeof window.SourceBuffer === 'function' && window.SourceBuffer.prototype && window.SourceBuffer.prototype.appendBuffer) {
                    var origApp = window.SourceBuffer.prototype.appendBuffer;
                    window.SourceBuffer.prototype.appendBuffer = function(data) {
                        try {
                            var st = sbMetaMap && sbMetaMap.get(this);
                            if (st && data) {
                                var u8 = data instanceof Uint8Array ? data : (ArrayBuffer.isView(data) ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength) : new Uint8Array(data));
                                var info = parseMp4Boxes(u8);
                                if (info.timescale > 0) st.timescale = info.timescale;
                                if (info.handler) st.handler = info.handler;
                                if (st.handler !== 'soun' && info.tfdt !== undefined) {
                                    var tfdtSec = info.tfdt / (st.timescale || 90000);
                                    var tsOff = Number(this.timestampOffset);
                                    if (isFinite(tfdtSec) && isFinite(tsOff)) {
                                        recentAppends.push({ tfdtSec: tfdtSec, tsOff: tsOff });
                                        if (recentAppends.length > 64) recentAppends.shift();
                                        reconcilePts();
                                    }
                                }
                            }
                        } catch (_e) {}
                        return origApp.apply(this, arguments);
                    };
                }

                function getMainVideo() {
                    var jwRoot = document.querySelector('.jwplayer');
                    var jwVid = jwRoot ? jwRoot.querySelector('.jw-media video') : null;
                    if (jwVid) return jwVid;
                    var vids = document.querySelectorAll('video');
                    for (var i = 0; i < vids.length; i++) {
                        if (vids[i].closest('.jw-ad-media-container, .ima-ad-container')) continue;
                        if ((vids[i].currentSrc || vids[i].src || '').indexOf('blob:') === 0) return vids[i];
                    }
                    for (var j = 0; j < vids.length; j++) {
                        if (!vids[j].closest('.jw-ad-media-container, .ima-ad-container')) return vids[j];
                    }
                    return null;
                }
                function applyAiVolumeToVideo(v) {
                    if (!v || window.__hsWasInAd) return;
                    try {
                        if (v.muted !== true) v.volume = window.__hsAiDuckActive ? window.__hsAiOrigVol : 1.0;
                    } catch (_e) {}
                }
                function clickVisibleSkipButtons() {
                    var skipSelectors = '.jw-skip.jw-skippable, .videoAdUiSkipButton, [class*="skip-ad"], [class*="skipAd"]';
                    var els = document.querySelectorAll(skipSelectors);
                    for (var i = 0; i < els.length; i++) {
                        var el = els[i];
                        if (el.offsetWidth > 0 && el.offsetHeight > 0 && !el.closest('#verification')) {
                            try { el.click(); } catch (_e) {}
                        }
                    }
                    var btns = document.querySelectorAll('button, [role="button"], a');
                    for (var j = 0; j < btns.length; j++) {
                        var b = btns[j];
                        if (!b || b.disabled || b.hidden || b.closest('#verification')) continue;
                        if (b.offsetWidth <= 0 || b.offsetHeight <= 0) continue;
                        var lbl = (b.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                        if (lbl === 'bỏ qua' || lbl === 'bỏ qua quảng cáo' || lbl === 'skip' || lbl === 'skip ad' || lbl === 'skip ads') {
                            try { b.click(); } catch (_e) {}
                        }
                    }
                }
                function hasVisibleAdBadge() {
                    var els = document.querySelectorAll('.jw-flag-ads .jw-text, .videoAdUiAttribution, .ima-ad-container, [class*="ad-badge"], [class*="adBadge"], [class*="skip-ad"]');
                    for (var i = 0; i < els.length; i++) {
                        var el = els[i];
                        if (el.offsetWidth > 0 && el.offsetHeight > 0 && !el.closest('#verification')) {
                            var txt = (el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                            if (/bỏ qua quảng cáo|skip ad|quảng cáo/.test(txt) || el.classList.contains('videoAdUiAttribution')) return true;
                        }
                    }
                    return false;
                }
                function isAdVideoElement(av, allVids) {
                    if (!av) return false;
                    if (isAdFrame) return true;
                    if (av.closest('.jw-ad-media-container, .ima-ad-container')) return true;
                    var src = String(av.currentSrc || av.src || '');
                    if (isStreamcHost && src && src.indexOf('blob:') !== 0 && !/^data:/i.test(src)) {
                        var hasBlobSibling = false;
                        for (var si = 0; si < allVids.length; si++) {
                            if (allVids[si] !== av && String(allVids[si].currentSrc || allVids[si].src || '').indexOf('blob:') === 0) {
                                hasBlobSibling = true;
                                break;
                            }
                        }
                        if (hasBlobSibling || lastHlsAesGcmKey !== null) return true;
                    }
                    if (capturedMovieDurSec > 240 && av.duration > 0 && isFinite(av.duration) && av.duration <= 115) {
                        return true;
                    }
                    return false;
                }
                function fastForwardAdVideo(av) {
                    av.muted = true;
                    try { av.style.opacity = '0'; } catch (_e) {}
                    try { av.playbackRate = 16; } catch (_e) {}
                    if (av.duration > 0 && isFinite(av.duration) && av.currentTime < av.duration - 0.08) {
                        try { av.currentTime = Math.max(0, av.duration - 0.03); } catch (_e) {}
                    }
                    if (av.paused && !av.ended) {
                        try { av.play(); } catch (_e) {}
                    }
                }
                function purgeActiveAds() {
                    var jwEl = document.querySelector('.jwplayer');
                    var skipEl = jwEl ? jwEl.querySelector('.jw-skip') : null;
                    var skipShown = !!(skipEl && skipEl.offsetWidth > 0 && skipEl.offsetHeight > 0);
                    var jwFlagAd = !!(jwEl && (jwEl.classList.contains('jw-flag-ads') || skipShown));
                    var vids = document.querySelectorAll('video');
                    var adBadge = hasVisibleAdBadge();
                    var foundAd = jwFlagAd || adBadge;

                    if (foundAd) {
                        window.__hsWasInAd = true;
                        var adC = jwEl ? jwEl.querySelector('.jw-ad-media-container') : null;
                        if (adC) adC.style.opacity = '0';
                        var imaC = document.querySelector('.ima-ad-container');
                        if (imaC) imaC.style.opacity = '0';
                        for (var i = 0; i < vids.length; i++) fastForwardAdVideo(vids[i]);
                        clickVisibleSkipButtons();
                        return true;
                    }
                    for (var j = 0; j < vids.length; j++) {
                        if (isAdVideoElement(vids[j], vids) && !vids[j].ended && (vids[j].duration > 0 || vids[j].currentSrc)) {
                            window.__hsWasInAd = true;
                            fastForwardAdVideo(vids[j]);
                            clickVisibleSkipButtons();
                            foundAd = true;
                        }
                    }
                    return foundAd;
                }
                function restoreAfterAd() {
                    if (!window.__hsWasInAd) return;
                    var jwEl = document.querySelector('.jwplayer');
                    if (jwEl && jwEl.classList.contains('jw-flag-ads')) return;
                    window.__hsWasInAd = false;
                    var mediaEl = jwEl ? jwEl.querySelector('.jw-media') : null;
                    if (mediaEl) mediaEl.style.opacity = '1';
                    var vids = document.querySelectorAll('video');
                    for (var r = 0; r < vids.length; r++) {
                        if (vids[r].closest('.jw-ad-media-container, .ima-ad-container')) continue;
                        vids[r].muted = false;
                        try { vids[r].style.opacity = '1'; } catch (_e) {}
                        try { vids[r].playbackRate = 1; } catch (_e) {}
                        applyAiVolumeToVideo(vids[r]);
                    }
                }
                function resumeMainPlayback() {
                    if (window.__hsUserPausedForAi) return;
                    var jwEl = document.querySelector('.jwplayer');
                    if (jwEl && jwEl.classList.contains('jw-flag-ads')) return;
                    if (typeof window.jwplayer === 'function') {
                        try {
                            var p = window.jwplayer();
                            if (p && typeof p.getState === 'function') {
                                var st = p.getState();
                                if (st === 'idle' || st === 'paused') p.play(true);
                                return;
                            }
                        } catch (_e) {}
                    }
                    var v = getMainVideo();
                    if (v && v.paused && !v.ended) {
                        try { v.play(); } catch (_e) {}
                    }
                }
                function dismissAdNotice() {
                    var buttons = document.querySelectorAll('button, [role="button"]');
                    for (var i = 0; i < buttons.length; i++) {
                        var btn = buttons[i];
                        if (!btn || btn.disabled || btn.hidden || btn.closest('#verification')) continue;
                        var label = (btn.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                        if (label.indexOf('đóng thông báo') === -1 && label.indexOf('kiểm tra lại') === -1) continue;
                        var clicks = parseInt(btn.getAttribute('data-hs-dismiss-clicks') || '0', 10);
                        if (clicks >= 4) continue;
                        var modal = btn.closest('[role="dialog"], [role="alertdialog"], .stream-playback-recovery');
                        if (!modal) {
                            var cur = btn.parentElement;
                            while (cur && cur !== document.body && cur.id !== 'player' && !cur.classList.contains('jwplayer')) {
                                var txt = (cur.textContent || '').toLowerCase();
                                if (txt.indexOf('thông báo phát video') !== -1 || txt.indexOf('tải lại trang') !== -1) modal = cur;
                                var pos = '';
                                try { pos = window.getComputedStyle(cur).position; } catch (_e) {}
                                if (modal && (pos === 'fixed' || pos === 'absolute')) break;
                                cur = cur.parentElement;
                            }
                        }
                        if (modal && modal !== document.body && modal.id !== 'player') {
                            modal.style.opacity = '0';
                            modal.style.pointerEvents = 'none';
                        }
                        btn.setAttribute('data-hs-dismiss-clicks', String(clicks + 1));
                        try { btn.click(); } catch (_e) {}
                        setTimeout(function() {
                            if (document.body && document.body.contains(btn) && !btn.hidden) {
                                try { btn.click(); } catch (_e) {}
                            }
                            resumeMainPlayback();
                        }, 60);
                    }
                }
                function hideOverlayAds() {
                    var banners = document.querySelectorAll('.ads-banner, .banner-ads, .catfish-ads, [id^="ads-"], [class*="-ads-overlay"]');
                    for (var b = 0; b < banners.length; b++) {
                        if (!banners[b].closest('#player') && !banners[b].closest('#verification')) {
                            banners[b].style.setProperty('display', 'none', 'important');
                        }
                    }
                    var links = document.querySelectorAll('a[target="_blank"]');
                    var vw = window.innerWidth || 0;
                    var vh = window.innerHeight || 0;
                    if (vw > 0 && vh > 0) {
                        for (var li = 0; li < links.length; li++) {
                            var a = links[li];
                            if (a.closest('#verification, .jw-controlbar, .jw-controls')) continue;
                            if (a.querySelector('#player, .jwplayer, video, #verification')) continue;
                            var st;
                            try { st = window.getComputedStyle(a); } catch (_e) { continue; }
                            if (st.position !== 'fixed' && st.position !== 'absolute') continue;
                            var r = a.getBoundingClientRect();
                            if (r.width >= vw * 0.4 && r.height >= vh * 0.4) {
                                a.style.setProperty('display', 'none', 'important');
                                a.style.setProperty('pointer-events', 'none', 'important');
                            }
                        }
                    }
                }
                function installNoticeObserver() {
                    if (window.__hsNoticeObserverInstalled || !window.MutationObserver || !document.body) return;
                    window.__hsNoticeObserverInstalled = true;
                    var obs = new MutationObserver(function() {
                        if (isVerifying()) return;
                        dismissAdNotice();
                        hideOverlayAds();
                    });
                    obs.observe(document.body, {
                        childList: true,
                        subtree: true,
                        attributes: true,
                        attributeFilter: ['hidden', 'class', 'style']
                    });
                }
                function probeJwPlayerUrlIfNeeded() {
                    if (hasCapturedHls || typeof window.jwplayer !== 'function') return;
                    var now = Date.now();
                    if (now - lastJwProbeAt < 1500) return;
                    lastJwProbeAt = now;
                    try {
                        var p = window.jwplayer();
                        var f = (p && p.getPlaylistItem && p.getPlaylistItem() && p.getPlaylistItem().file)
                            || (p && p.getPlaylist && p.getPlaylist()[0] && p.getPlaylist()[0].file)
                            || '';
                        var url = normHttpUrl(f);
                        if (url && /\.m3u8(?:\?|$)/i.test(url)) {
                            reportDirectMediaUrl(url);
                            fetchSmart(url, {}).then(function(r) {
                                if (!r || !r.ok) return null;
                                var ru = r.url || url;
                                return r.text().then(function(rt) { return { ru: ru, rt: rt }; });
                            }).then(function(res) {
                                if (!res || !res.rt) return;
                                return unwrapIfEncrypted(res.rt).then(function(plain) {
                                    if (plain) ingestPlainM3u8(res.ru, plain);
                                });
                            }).catch(function() {});
                        }
                    } catch (_e) {}
                }
                function sendState(raw) {
                    try {
                        if (window.HsAiBridge && typeof window.HsAiBridge.onVideoStateReport === 'function') {
                            window.HsAiBridge.onVideoStateReport(raw);
                        }
                    } catch (_e) {}
                }
                function tickAdAndReport() {
                    if (isWrapperFrame()) return;
                    if (isAdFrame) {
                        var adVids = document.querySelectorAll('video');
                        var adPlaying = false;
                        for (var ai = 0; ai < adVids.length; ai++) {
                            if (adVids[ai].duration > 0 && !adVids[ai].ended) {
                                fastForwardAdVideo(adVids[ai]);
                                adPlaying = true;
                            }
                        }
                        clickVisibleSkipButtons();
                        if (adPlaying) sendState('AD');
                        return;
                    }
                    if (isVerifying()) {
                        sendState('VERIFYING');
                        return;
                    }
                    installNoticeObserver();
                    dismissAdNotice();
                    hideOverlayAds();
                    probeJwPlayerUrlIfNeeded();

                    if (typeof window.jwplayer === 'function' && !window.__hsAdHookInstalled) {
                        try {
                            var pi = window.jwplayer();
                            if (pi && typeof pi.on === 'function') {
                                window.__hsAdHookInstalled = true;
                                pi.on('adImpression', purgeActiveAds);
                                pi.on('adStarted', purgeActiveAds);
                                pi.on('adPlay', purgeActiveAds);
                                pi.on('adTime', purgeActiveAds);
                                pi.on('adComplete', restoreAfterAd);
                                pi.on('adSkipped', restoreAfterAd);
                                pi.on('adError', function() { restoreAfterAd(); setTimeout(dismissAdNotice, 20); });
                                pi.on('play', restoreAfterAd);
                            }
                        } catch (_e) {}
                    }

                    if (purgeActiveAds()) {
                        sendState('AD');
                        return;
                    }
                    restoreAfterAd();

                    var v = getMainVideo();
                    if (!v || !(v.duration > 0) || !isFinite(v.duration)) return;
                    if (!v.__hsHistorySeekListener) {
                        v.__hsHistorySeekListener = true;
                        v.addEventListener('seeked', function() { v.__hsHistorySeekCompleted = true; });
                    }
                    if (v.seeking) return;
                    var seekCompleted = v.__hsHistorySeekCompleted ? 1 : 0;
                    v.__hsHistorySeekCompleted = false;
                    var mappedMs = (typeof window.__hsMapVideoTime === 'function')
                        ? Math.floor(window.__hsMapVideoTime(v.currentTime) * 1000)
                        : -1;
                    sendState([Math.floor(v.currentTime * 1000), Math.floor(v.duration * 1000), v.paused ? 1 : 0, v.ended ? 1 : 0, seekCompleted, mappedMs].join(','));
                }

                function replyFetchResult(reqId, ok, bytes) {
                    if (!window.HsAiBridge || typeof window.HsAiBridge.onFetchResult !== 'function') return;
                    if (!ok || !bytes) {
                        try { window.HsAiBridge.onFetchResult(reqId, false, ''); } catch (_e) {}
                        return;
                    }
                    var u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
                    var bin = '';
                    for (var i = 0; i < u8.length; i += 0x8000) {
                        bin += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000));
                    }
                    try { window.HsAiBridge.onFetchResult(reqId, true, btoa(bin)); } catch (_e) {}
                }
                function handleCmdLocal(cmd) {
                    if (!cmd || !cmd.__hsEmbedCmd) return;
                    var type = cmd.type;
                    var p = cmd.payload || {};
                    if (type === 'fetchBytes') {
                        if (isWrapperFrame() || isAdFrame) return;
                        var reqId = String(p.requestId || '');
                        var targetUrl = String(p.url || '');
                        if (!reqId || !targetUrl) return;
                        var cached = getCachedSeg(targetUrl);
                        if (cached) {
                            replyFetchResult(reqId, true, cached);
                            return;
                        }
                        var sameOrig = false;
                        try { sameOrig = new URL(targetUrl, href).origin === location.origin; } catch (_e) {}
                        var ownsStream = hasCapturedHls || sameOrig || !!getMainVideo();
                        if (!ownsStream) return;
                        fetchSmart(targetUrl, {}).then(function(r) {
                            if (!r || !r.ok) {
                                if (hasCapturedHls || sameOrig) replyFetchResult(reqId, false, null);
                                return null;
                            }
                            return r.arrayBuffer();
                        }).then(function(buf) {
                            if (!buf) return;
                            cacheSegBytes(targetUrl, buf);
                            replyFetchResult(reqId, true, new Uint8Array(buf));
                        }).catch(function() {
                            if (hasCapturedHls || sameOrig) replyFetchResult(reqId, false, null);
                        });
                        return;
                    }
                    if (isWrapperFrame() || isAdFrame || isVerifying()) return;
                    if (type === 'setPaused') {
                        var wantPause = !!p.paused;
                        window.__hsUserPausedForAi = wantPause;
                        if (document.querySelector('.jwplayer.jw-flag-ads')) return;
                        if (typeof window.jwplayer === 'function') {
                            try {
                                var jp = window.jwplayer();
                                if (jp && typeof jp.getState === 'function') {
                                    if (wantPause) jp.pause(true); else jp.play(true);
                                    return;
                                }
                            } catch (_e) {}
                        }
                        var pv = getMainVideo();
                        if (pv) {
                            if (wantPause) pv.pause(); else { try { pv.play(); } catch (_e) {} }
                        }
                    } else if (type === 'setVolume') {
                        window.__hsAiDuckActive = !!p.duckActive;
                        var vol = Number(p.volume);
                        window.__hsAiOrigVol = isFinite(vol) ? Math.max(0, Math.min(1, vol)) : 1.0;
                        applyAiVolumeToVideo(getMainVideo());
                    } else if (type === 'seekTo') {
                        if (document.querySelector('.jwplayer.jw-flag-ads')) return;
                        var ts = Math.max(0, Number(p.seconds) || 0);
                        if (typeof window.jwplayer === 'function') {
                            try {
                                var jp2 = window.jwplayer();
                                if (jp2 && typeof jp2.seek === 'function' && typeof jp2.getDuration === 'function' && jp2.getDuration() > 0) {
                                    jp2.seek(Math.min(ts, Math.max(0, jp2.getDuration() - 0.5)));
                                    return;
                                }
                            } catch (_e) {}
                        }
                        var sv = getMainVideo();
                        if (sv && sv.duration > 0) sv.currentTime = Math.min(ts, Math.max(0, sv.duration - 0.5));
                    } else if (type === 'seekBy') {
                        if (document.querySelector('.jwplayer.jw-flag-ads')) return;
                        var d = Number(p.delta) || 0;
                        if (typeof window.jwplayer === 'function') {
                            try {
                                var jp3 = window.jwplayer();
                                if (jp3 && typeof jp3.seek === 'function' && typeof jp3.getPosition === 'function' && typeof jp3.getDuration === 'function' && jp3.getDuration() > 0) {
                                    jp3.seek(Math.min(Math.max(0, jp3.getPosition() + d), Math.max(0, jp3.getDuration() - 0.25)));
                                    return;
                                }
                            } catch (_e) {}
                        }
                        var dv = getMainVideo();
                        if (dv && dv.duration > 0) dv.currentTime = Math.min(Math.max(0, dv.currentTime + d), Math.max(0, dv.duration - 0.25));
                    } else if (type === 'togglePlayPause') {
                        if (document.querySelector('.jwplayer.jw-flag-ads')) return;
                        if (typeof window.jwplayer === 'function') {
                            try {
                                var jp4 = window.jwplayer();
                                if (jp4 && typeof jp4.getState === 'function') {
                                    if (jp4.getState() === 'playing') { window.__hsUserPausedForAi = true; jp4.pause(true); }
                                    else { window.__hsUserPausedForAi = false; jp4.play(true); }
                                    return;
                                }
                            } catch (_e) {}
                        }
                        var tv = getMainVideo();
                        if (tv) {
                            if (tv.paused) { window.__hsUserPausedForAi = false; try { tv.play(); } catch (_e) {} }
                            else { window.__hsUserPausedForAi = true; tv.pause(); }
                        }
                    }
                }
                function forwardToChildren(cmd) {
                    var iframes = document.querySelectorAll('iframe');
                    for (var i = 0; i < iframes.length; i++) {
                        try { iframes[i].contentWindow.postMessage(cmd, '*'); } catch (_e) {}
                    }
                }
                window.__hsDispatchCmd = function(cmd) {
                    if (!cmd || !cmd.__hsEmbedCmd) return;
                    handleCmdLocal(cmd);
                    forwardToChildren(cmd);
                };
                window.addEventListener('message', function(ev) {
                    var data = ev && ev.data;
                    if (data && typeof data === 'object' && data.__hsEmbedCmd) {
                        handleCmdLocal(data);
                        forwardToChildren(data);
                    }
                });

                setInterval(tickAdAndReport, 220);
            })();
            """.trimIndent()
    }
}
