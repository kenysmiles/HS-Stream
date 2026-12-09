package com.lagradost.cloudstream3.ui.player

import android.annotation.SuppressLint
import android.content.Context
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
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.lagradost.cloudstream3.hs.providers.HsEmbedPlayback
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.ExtractorLink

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
    var detectedM3u8Headers: Map<String, String> = emptyMap()
        private set

    private val pendingWebFetches = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()

    private inner class HsAiWebBridge {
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
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var customViewHolder: FrameLayout? = null
    private var activeCustomView: View? = null
    private var activeCustomViewCallback: WebChromeClient.CustomViewCallback? = null

    private var topBar: LinearLayout? = null
    private var cornerMenuButton: TextView? = null
    private var floatingSkipButton: TextView? = null
    private var titleView: TextView? = null
    private var backButton: TextView? = null
    private var skipActionButton: TextView? = null
    private var skipSettingsButton: TextView? = null
    private var serverButton: TextView? = null
    private var episodesButton: TextView? = null
    private var aiDubButton: TextView? = null
    private var prevButton: TextView? = null
    private var nextButton: TextView? = null
    private var reloadButton: TextView? = null
    private var hideBarButton: TextView? = null

    private var currentEmbedUrl: String = ""
    private var currentReferer: String = ""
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
    private var lastDurationMs: Long? = null
    private var lastIsPaused: Boolean = true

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
        detectedM3u8Headers = emptyMap()
        skipActionVisible = false
        floatingIntroSkipVisible = false
        lastPositionMs = null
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
            if (headers.isEmpty()) {
                wv.loadUrl(currentEmbedUrl)
            } else {
                wv.loadUrl(currentEmbedUrl, headers)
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
            text = "$label ⏭"
            isVisible = isActive && floatingIntroVisible && topBar?.isVisible != true
        }
    }

    fun getPosition(): Long? = lastPositionMs?.takeIf { isActive }

    fun getDuration(): Long? = lastDurationMs?.takeIf { isActive && it > 0L }

    fun isVideoPlaying(): Boolean = isActive && hasDetectedVideo && !lastIsPaused

    fun setPausedForAiBuffering(paused: Boolean) {
        if (!isActive) return
        evaluateOnVideo(
            """
            (function(){
                var jw = document.querySelector('.jwplayer');
                if (jw && jw.classList.contains('jw-flag-ads')) return;
                if (typeof window.jwplayer === 'function') {
                    try {
                        var p = window.jwplayer();
                        if (p && typeof p.getState === 'function') {
                            if (${if (paused) "true" else "false"}) p.pause(true); else p.play(true);
                            return;
                        }
                    } catch (_) {}
                }
                var v = (jw && jw.querySelector('.jw-media video')) || document.querySelector('video');
                if (v) {
                    if (${if (paused) "true" else "false"}) { v.pause(); } else { try { v.play(); } catch (_) {} }
                }
            })();
            """.trimIndent(),
        )
    }

    fun setAiVocalDucking(speechActive: Boolean, keepBgmSfx: Boolean, originalVolFraction: Float) {
        if (!isActive) return
        val vol = if (speechActive) originalVolFraction.coerceIn(0f, 1f) else 1.0f
        evaluateOnVideo(
            """
            (function(){
                var jw = document.querySelector('.jwplayer');
                if (jw && jw.classList.contains('jw-flag-ads')) return;
                var v = (jw && jw.querySelector('.jw-media video')) || document.querySelector('video');
                if (!v) return;
                try {
                    if (${if (keepBgmSfx && speechActive) "true" else "false"} && window.AudioContext && !v.__hsDuckInit) {
                        v.__hsDuckInit = true;
                        var AC = window.AudioContext || window.webkitAudioContext;
                        var ctx = new AC();
                        var src = ctx.createMediaElementSource(v);
                        var notch = ctx.createBiquadFilter();
                        notch.type = 'peaking';
                        notch.frequency.value = 1100;
                        notch.Q.value = 0.7;
                        notch.gain.value = 0;
                        src.connect(notch);
                        notch.connect(ctx.destination);
                        v.__hsDuckCtx = ctx;
                        v.__hsDuckNotch = notch;
                    }
                    if (v.__hsDuckNotch && v.__hsDuckCtx) {
                        if (v.__hsDuckCtx.state === 'suspended') v.__hsDuckCtx.resume().catch(function(){});
                        v.__hsDuckNotch.gain.value = ${if (speechActive && keepBgmSfx) "-16.0" else "0.0"};
                    }
                } catch (_) {}
                try {
                    v.volume = ${if (keepBgmSfx) maxOf(vol, 0.45f) else vol};
                } catch (_) {}
            })();
            """.trimIndent(),
        )
    }

    fun updateAiDubActiveState(dubActive: Boolean) {
        aiDubButton?.text = if (dubActive) "🎙️ AI: BẬT" else "🎙️ AI Lồng tiếng"
    }

    suspend fun fetchTextInWebView(url: String): String? =
        fetchBytesInWebView(url)?.toString(Charsets.UTF_8)

    suspend fun fetchBytesInWebView(url: String): ByteArray? {
        if (!isActive || webView == null) return null
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<ByteArray?>()
        pendingWebFetches[reqId] = deferred
        val escapedUrl = JSONObject.quote(url)
        val escapedId = JSONObject.quote(reqId)
        val js = """
            (function(){
                if (!window.HsAiBridge || typeof window.HsAiBridge.onFetchResult !== 'function') return;
                fetch($escapedUrl, { credentials: 'include' }).then(function(r){
                    if (!r.ok) { window.HsAiBridge.onFetchResult($escapedId, false, ''); return null; }
                    return r.arrayBuffer();
                }).then(function(buf){
                    if (!buf) return;
                    var bytes = new Uint8Array(buf);
                    var bin = '';
                    for (var i = 0; i < bytes.length; i += 0x8000) {
                        bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
                    }
                    window.HsAiBridge.onFetchResult($escapedId, true, btoa(bin));
                }).catch(function(){
                    try { window.HsAiBridge.onFetchResult($escapedId, false, ''); } catch (_) {}
                });
            })();
        """.trimIndent()
        mainHandler.post {
            val wv = webView
            if (wv == null || !isActive) {
                pendingWebFetches.remove(reqId)?.complete(null)
            } else {
                runCatching { wv.evaluateJavascript(js, null) }.onFailure {
                    pendingWebFetches.remove(reqId)?.complete(null)
                }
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
        evaluateOnVideo(
            """
            (function(){
                var jw = document.querySelector('.jwplayer');
                if (jw && jw.classList.contains('jw-flag-ads')) return;
                if (typeof window.jwplayer === 'function') {
                    try {
                        var p = window.jwplayer();
                        if (p && typeof p.seek === 'function' && typeof p.getDuration === 'function' && p.getDuration() > 0) {
                            p.seek(Math.min(Math.max(0, $targetSeconds), Math.max(0, p.getDuration() - 0.5)));
                            return;
                        }
                    } catch (_) {}
                }
                var v = (jw && jw.querySelector('.jw-media video')) || document.querySelector('video');
                if (v && v.duration > 0) {
                    v.currentTime = Math.min(Math.max(0, $targetSeconds), Math.max(0, v.duration - 0.5));
                }
            })();
            """.trimIndent(),
        )
    }

    fun seekBy(deltaMs: Long) {
        if (!isActive) return
        val deltaSeconds = deltaMs / 1000.0
        evaluateOnVideo(
            """
            (function(){
                var jw = document.querySelector('.jwplayer');
                if (jw && jw.classList.contains('jw-flag-ads')) return;
                if (typeof window.jwplayer === 'function') {
                    try {
                        var p = window.jwplayer();
                        if (p && typeof p.seek === 'function' && typeof p.getPosition === 'function' && typeof p.getDuration === 'function' && p.getDuration() > 0) {
                            var target = Math.min(Math.max(0, p.getPosition() + ($deltaSeconds)), Math.max(0, p.getDuration() - 0.25));
                            p.seek(target);
                            return;
                        }
                    } catch (_) {}
                }
                var v = (jw && jw.querySelector('.jw-media video')) || document.querySelector('video');
                if (v && v.duration > 0) {
                    v.currentTime = Math.min(Math.max(0, v.currentTime + ($deltaSeconds)), Math.max(0, v.duration - 0.25));
                }
            })();
            """.trimIndent(),
        )
    }

    fun togglePlayPause() {
        if (!isActive) return
        evaluateOnVideo(
            """
            (function(){
                var jw = document.querySelector('.jwplayer');
                if (jw && jw.classList.contains('jw-flag-ads')) return;
                if (typeof window.jwplayer === 'function') {
                    try {
                        var p = window.jwplayer();
                        if (p && typeof p.getState === 'function') {
                            if (p.getState() === 'playing') p.pause(true); else p.play(true);
                            return;
                        }
                    } catch (_) {}
                }
                var v = (jw && jw.querySelector('.jw-media video')) || document.querySelector('video');
                if (v) {
                    if (v.paused) { v.play(); } else { v.pause(); }
                }
            })();
            """.trimIndent(),
        )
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
        lastDurationMs = null
        hasDetectedVideo = false
        detectedM3u8Url = ""
        detectedM3u8Headers = emptyMap()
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
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false
            }
            addJavascriptInterface(HsAiWebBridge(), "HsAiBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val req = request ?: return false
                    if (!req.isForMainFrame) return false
                    val targetUrl = req.url?.toString().orEmpty()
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

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!isActive || url.isNullOrBlank() || url == "about:blank") return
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

        val createdCornerButton = createPillButton(ctx, "☰", focusable = false).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply {
                marginStart = dp(ctx, 12)
                topMargin = dp(ctx, 12)
            }
            alpha = 0.55f
            isVisible = false
            setOnClickListener {
                setTopBarVisible(true, focusFirstButton = false)
            }
        }

        val createdFloatingSkipButton = createPillButton(ctx, "Bỏ qua mở đầu ⏭", focusable = true).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                marginEnd = dp(ctx, 18)
                bottomMargin = dp(ctx, 68)
            }
            alpha = 0.9f
            isVisible = false
            setOnClickListener {
                callbacks.onSkipOp()
            }
            setOnLongClickListener {
                callbacks.onConfigureSkipSettings()
            }
        }

        val createdTopBar = buildTopBar(ctx)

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
            intArrayOf(0xD8000000.toInt(), 0x88000000.toInt(), Color.TRANSPARENT),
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
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 18))

            val backBtn = createPillButton(ctx, "← Quay lại").apply {
                setOnClickListener { callbacks.onExit() }
            }
            val titleTxt = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(ctx, 10)
                    marginEnd = dp(ctx, 10)
                }
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            val actionsRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val skipBtn = createPillButton(ctx, skipActionLabel).apply {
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
            val skipCfgBtn = createPillButton(ctx, "Cài đặt bỏ qua").apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onConfigureSkipSettings()
                }
            }
            val srvBtn = createPillButton(ctx, "Máy chủ").apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onSelectMirror()
                }
                setOnLongClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onConfigureSkipSettings()
                }
            }
            val epsBtn = createPillButton(ctx, "Danh sách tập").apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onSelectEpisode()
                }
            }
            val aiBtn = createPillButton(ctx, "🎙️ AI Lồng tiếng").apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    callbacks.onOpenAiDubSettings()
                }
            }
            val prvBtn = createPillButton(ctx, "◀ Tập trước").apply {
                setOnClickListener { callbacks.onPrevEpisode() }
            }
            val nxtBtn = createPillButton(ctx, "Tập tiếp ▶").apply {
                setOnClickListener { callbacks.onNextEpisode() }
            }
            val rldBtn = createPillButton(ctx, "Tải lại").apply {
                setOnClickListener {
                    scheduleTopBarAutoHide()
                    reloadCurrentEmbed()
                }
            }
            val clsBtn = createPillButton(ctx, "✕").apply {
                setOnClickListener {
                    setTopBarVisible(false)
                }
            }

            listOf(skipBtn, skipCfgBtn, srvBtn, aiBtn, epsBtn, prvBtn, nxtBtn, rldBtn, clsBtn).forEach { btn ->
                actionsRow.addView(
                    btn,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginStart = dp(ctx, 6)
                    },
                )
            }

            val actionsScroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                addView(actionsRow)
            }

            addView(backBtn)
            addView(titleTxt)
            addView(actionsScroll)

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
            if (headers.isEmpty()) wv.loadUrl(currentEmbedUrl) else wv.loadUrl(currentEmbedUrl, headers)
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
        runCatching {
            wv.evaluateJavascript(POLL_AND_SKIP_ADS_JS) { rawResult ->
                if (!isActive || !isResumed || generation != loadGeneration) return@evaluateJavascript
                when (val result = HsEmbedPlayback.parsePollResult(rawResult)) {
                    HsEmbedPlayback.PollResult.Verifying -> {
                        scheduleNextPoll(VERIFYING_POLL_INTERVAL_MS)
                    }
                    HsEmbedPlayback.PollResult.SkippingAd -> {
                        scheduleNextPoll(AD_SKIP_POLL_INTERVAL_MS)
                    }
                    HsEmbedPlayback.PollResult.Idle -> {
                        scheduleNextPoll(FAST_POLL_INTERVAL_MS)
                    }
                    is HsEmbedPlayback.PollResult.Ready -> {
                        val state = result.state
                        val firstDetection = !hasDetectedVideo
                        hasDetectedVideo = true
                        lastPositionMs = state.positionMs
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

                        scheduleNextPoll(STEADY_POLL_INTERVAL_MS)
                    }
                }
            }
        }.onFailure { err ->
            logError(err)
            scheduleNextPoll(STEADY_POLL_INTERVAL_MS)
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

    private fun createPillButton(
        ctx: Context,
        label: String,
        focusable: Boolean = true,
    ): TextView {
        val focusedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 18).toFloat()
            setColor(0xEEFFFFFF.toInt())
            setStroke(dp(ctx, 2), 0xFFFBBF24.toInt())
        }
        val normalBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 18).toFloat()
            setColor(0x991F2937.toInt())
            setStroke(dp(ctx, 1), 0x55FFFFFF)
        }
        val bg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedBg)
            addState(intArrayOf(android.R.attr.state_pressed), focusedBg)
            addState(intArrayOf(), normalBg)
        }

        return TextView(ctx).apply {
            text = label
            background = bg
            isClickable = true
            isFocusable = focusable
            isFocusableInTouchMode = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(ctx, 12), dp(ctx, 7), dp(ctx, 12), dp(ctx, 7))
            setOnFocusChangeListener { _, hasFocus ->
                setTextColor(if (hasFocus) Color.BLACK else Color.WHITE)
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
                        if (label !== 'đóng thông báo' && label.indexOf('đóng thông báo') === -1) continue;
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
                return [Math.floor(v.currentTime * 1000), Math.floor(v.duration * 1000), v.paused ? 1 : 0, v.ended ? 1 : 0, seekCompleted].join(',');
            })();
            """.trimIndent()
    }
}
