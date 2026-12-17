package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.hs.providers.HsBuiltInProviderIdentity
import com.lagradost.cloudstream3.hs.skip.HsSkipSettingsRepository
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class HsAiNarrationController(
    context: Context,
    private val overlayView: HsAiOverlayView?,
    private val host: HostBridge,
) {
    interface HostBridge {
        fun currentPositionMs(): Long?
        fun currentWebViewMappedPositionMs(): Long? = null
        fun syncExistingExoHlsState() = Unit
        fun durationMs(): Long?
        fun isPlaying(): Boolean
        fun playbackSpeed(): Float
        fun setPausedForBuffering(paused: Boolean)
        fun setOriginalVideoVolume(duckActive: Boolean, originalVolumeFraction: Float)
        fun currentStreamUrl(): String
        fun currentStreamHeaders(): Map<String, String>
        fun currentReferer(): String
        fun currentEpisode(): ResultEpisode?
        fun currentLoadResponse(): LoadResponse?
        fun availableSubtitles(): List<SubtitleData>
        fun isWebViewMode(): Boolean
        fun isSettingsDialogOpen(): Boolean = false
        suspend fun webViewFetchText(url: String): String?
        suspend fun webViewFetchBytes(url: String): ByteArray?
        fun onActiveStateChanged(isActive: Boolean)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val dubAudioPlayer = HsDubAudioPlayer(appContext) { speaking ->
        // Uniform volume is applied immediately while dubbing is active rather than pumping per cue.
        applyConfiguredOriginalVolume()
        if (!speaking && movieSettings.dubEnabled && host.isPlaying()) {
            mainHandler.post { onPlaybackTick() }
        }
    }
    private val hlsTimeMapper = HsAiHlsTimeMapper()

    val exoHlsSyncObserver: CS3IPlayer.HsHlsSyncObserver = object : CS3IPlayer.HsHlsSyncObserver {
        override fun onHlsMediaChunkLoaded(url: String, mediaStartTimeMs: Long) {
            hlsTimeMapper.onExoMediaChunkLoaded(url, mediaStartTimeMs)
        }

        override fun onHlsSegmentPts(url: String, pts0: Double, actualDur: Double?) {
            val idx = hlsTimeMapper.resolveSegmentIndex(url)
            if (idx != null) {
                hlsTimeMapper.recordSegmentPts(idx, pts0, actualDur)
            } else {
                val durs = if (actualDur != null && actualDur.isFinite() && actualDur > 0.05) {
                    mapOf(url to actualDur)
                } else {
                    emptyMap()
                }
                hlsTimeMapper.importInitialExoState(emptyList(), mapOf(url to pts0), durs)
            }
        }

        override fun onHlsSeek(targetPosMs: Long) {
            hlsTimeMapper.onExoSeek(targetPosMs)
        }
    }

    fun importInitialExoHlsState(
        chunks: List<Pair<String, Long>>,
        ptsSamples: Map<String, Double>,
        ptsDurs: Map<String, Double> = emptyMap(),
    ) {
        hlsTimeMapper.importInitialExoState(chunks, ptsSamples, ptsDurs)
    }

    private fun currentCuePositionSec(): Double {
        val rawSec = maxOf(0.0, (host.currentPositionMs() ?: 0L) / 1000.0)
        if (!hlsTimeMapper.hasPlaylist()) {
            return rawSec
        }
        if (host.isWebViewMode()) {
            val mappedMs = host.currentWebViewMappedPositionMs()
            if (mappedMs != null && mappedMs >= 0L) {
                return mappedMs / 1000.0
            }
        }
        return hlsTimeMapper.mapPlayerTimeToCueTime(rawSec)
    }

    private var currentMediaId: String = ""
    private var currentEpisodeToken: String = ""
    var movieSettings: HsAiMovieSettings = HsAiMovieSettings()
        private set

    private var hubConfig: HsAiHubConfig? = null
    private var session: HsAiSessionCreated? = null
    private var generation = 0
    private var voiceEpoch = 0
    private var seekEpoch = 0
    private var sessionStartedStreamUrl: String = ""
    private var sessionAttemptedStreamUrl: String = ""
    private var sessionResolvedStreamUrl: String = ""
    private var waitingForWebViewStream = false
    private var sessionJob: Job? = null
    private var pollJob: Job? = null
    private var debouncePollJob: Job? = null
    private var heartbeatJob: Job? = null
    private val prefetchJobs = Collections.synchronizedSet(HashSet<Job>())
    private val activeHlsRelayJobs = Collections.synchronizedSet(HashSet<Job>())

    private val cues = ArrayList<HsAiSubtitleCue>()
    private val audioFilesByKey = ConcurrentHashMap<String, File>()
    private val downloadingAudioKeys = Collections.synchronizedSet(HashSet<String>())
    private val uploadedBatchKeys = Collections.synchronizedSet(HashSet<String>())
    private var audioRelayStage1Uploaded = false
    private val uploadedAudioRelayWindows = Collections.synchronizedSet(HashSet<String>())
    private var submittedClientPlaylist = false
    private val playedCueKeys = HashSet<String>()

    private var readyUntilSec = 0.0
    private val coveredRanges = ArrayList<DoubleArray>()
    private var isServerPreparing = false
    private var isComplete = false
    private var isConnectingSession = false
    private var isAwaitingSeekTranslation = false
    private var isPausedByBuffer = false
    private var wantsAutoResumeWhenReady = false
    private var wasPauseDispatchedForHold = false
    private var autoRecoveredPoisonedCache = false
    private var forceBottomOcrRecovery = false
    private var lastCueSpokenKey: String? = null
    private var lastSpokenAudioUrl: String? = null
    private var lastSpokenNormText: String = ""
    private var lastSpokenEndSec: Double = -1.0
    private var lastPositionSec = 0.0
    private var lastMappedPositionSec = 0.0
    private var lastRenderedSubtitle = ""
    private var pollFailureCount = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            onPlaybackTick()
            if (movieSettings.isActive) {
                mainHandler.postDelayed(this, TICK_INTERVAL_MS)
            }
        }
    }

    fun getVoiceChoices(): List<HsAiVoiceOption> =
        hubConfig?.voices?.takeIf { it.isNotEmpty() } ?: HsAiDefaultVoices.builtinList

    fun effectiveVoiceId(): String = HsAiDubPreferences.effectiveVoiceId(appContext, movieSettings)

    fun currentMediaId(): String = currentMediaId

    fun prefetchConfigAsync() {
        scope.launch {
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            hubConfig = HsAiDubApiClient.getConfig(serverUrl) ?: hubConfig
        }
    }

    fun onMediaLoaded(episode: ResultEpisode?, fallbackUrl: String) {
        val mediaId = resolveMediaId(episode, fallbackUrl)
        val epToken = "${mediaId}|${episode?.id ?: 0}|$fallbackUrl"
        if (epToken == currentEpisodeToken && movieSettings.isActive) {
            overlayView?.applyStyle(movieSettings.neonText, movieSettings.maskHardsubBox)
            applyConfiguredOriginalVolume()
            return
        }
        stopSession(clearStatus = true)
        currentMediaId = mediaId
        currentEpisodeToken = epToken
        autoRecoveredPoisonedCache = false
        forceBottomOcrRecovery = false
        movieSettings = HsAiDubPreferences.loadForMovie(appContext, mediaId)
        overlayView?.applyStyle(movieSettings.neonText, movieSettings.maskHardsubBox)
        host.onActiveStateChanged(movieSettings.isActive)
        applyConfiguredOriginalVolume()

        if (movieSettings.isActive) {
            startOrRestartSession(forceRefresh = false)
        }
    }

    fun onStreamUrlDiscoveredInWebView() {
        if (!movieSettings.isActive) return
        val discoveredUrl = host.currentStreamUrl().trim()
        if (discoveredUrl.isBlank()) return
        val alreadyTargetingUrl = discoveredUrl == sessionStartedStreamUrl ||
            discoveredUrl == sessionAttemptedStreamUrl ||
            discoveredUrl == sessionResolvedStreamUrl
        val isConnecting = sessionJob?.isActive == true
        val shouldStartRealSession = when {
            waitingForWebViewStream -> true
            session == null && !isConnecting -> true
            isConnecting -> !alreadyTargetingUrl && sessionAttemptedStreamUrl.isNotBlank()
            sessionStartedStreamUrl.isBlank() && session?.hlsRelay == null -> true
            else -> !alreadyTargetingUrl
        }
        if (shouldStartRealSession) {
            startOrRestartSession(forceRefresh = false)
        }
    }

    fun previewOriginalVolume(duckingEnabled: Boolean, volumePercent: Int) {
        val clamped = (volumePercent.coerceIn(0, 100)) / 100f
        if (movieSettings.dubEnabled && duckingEnabled && !isPausedByBuffer) {
            host.setOriginalVideoVolume(true, clamped)
        } else {
            host.setOriginalVideoVolume(false, 1.0f)
        }
    }

    private fun applyConfiguredOriginalVolume() {
        val s = movieSettings
        val shouldApply = s.dubEnabled && s.duckingEnabled && !isPausedByBuffer
        mainHandler.post {
            host.setOriginalVideoVolume(
                duckActive = shouldApply,
                originalVolumeFraction = if (shouldApply) s.originalVolumeFraction else 1.0f,
            )
        }
    }

    fun updateSettings(newSettings: HsAiMovieSettings, restartSession: Boolean = false, forceRefresh: Boolean = false) {
        val prev = movieSettings
        movieSettings = newSettings
        if (currentMediaId.isNotBlank()) {
            HsAiDubPreferences.saveForMovie(appContext, currentMediaId, newSettings)
        }
        overlayView?.applyStyle(newSettings.neonText, newSettings.maskHardsubBox)
        host.onActiveStateChanged(newSettings.isActive)

        if (!newSettings.isActive) {
            stopSession(clearStatus = true)
            return
        }

        if (!newSettings.dubEnabled) {
            dubAudioPlayer.stop(clearActiveCue = true)
            resumeHostIfPausedByBuffer()
        }
        applyConfiguredOriginalVolume()

        if (!newSettings.subVisible) {
            overlayView?.setSubtitleText("")
        }

        val voiceOrEmotionChanged = prev.voiceId != newSettings.voiceId ||
            prev.emotionMode != newSettings.emotionMode
        val sourceChanged = prev.sourceMode != newSettings.sourceMode ||
            prev.selectedTrackUrl != newSettings.selectedTrackUrl ||
            prev.customFileUri != newSettings.customFileUri
        val becameActive = !prev.isActive && newSettings.isActive

        if (becameActive || restartSession || forceRefresh || sourceChanged) {
            startOrRestartSession(forceRefresh = forceRefresh)
        } else if (voiceOrEmotionChanged) {
            voiceEpoch += 1
            wantsAutoResumeWhenReady = true
            isPausedByBuffer = true
            if (!host.isSettingsDialogOpen()) {
                host.setPausedForBuffering(true)
            }
            cancelPrefetchJobs()
            lastCueSpokenKey = null
            resetSpokenHistory()
            playedCueKeys.clear()
            dubAudioPlayer.stop(clearActiveCue = true)
            audioFilesByKey.clear()
            downloadingAudioKeys.clear()
            readyUntilSec = 0.0
            coveredRanges.clear()
            isAwaitingSeekTranslation = false
            isComplete = false
            isServerPreparing = true
            val nextVoiceId = effectiveVoiceId()
            for (i in cues.indices) {
                val c = cues[i]
                cues[i] = c.copy(
                    voiceId = nextVoiceId,
                    audioReady = c.silentCue,
                    audioUrl = null,
                )
            }
            scheduleDebouncedPoll(VOICE_SWITCH_DEBOUNCE_MS, priority = 1)
        }
    }

    fun startOrRestartSession(forceRefresh: Boolean = false) {
        if (!movieSettings.isActive) return
        val myGen = ++generation
        voiceEpoch += 1
        seekEpoch += 1
        waitingForWebViewStream = false
        isConnectingSession = false
        isAwaitingSeekTranslation = false
        wantsAutoResumeWhenReady = false
        wasPauseDispatchedForHold = false
        coveredRanges.clear()
        sessionStartedStreamUrl = ""
        sessionAttemptedStreamUrl = ""
        sessionResolvedStreamUrl = ""
        val previousSession = session
        session = null
        sessionJob?.cancel()
        pollJob?.cancel()
        debouncePollJob?.cancel()
        heartbeatJob?.cancel()
        cancelPrefetchJobs()
        cancelHlsRelayJobs()
        dubAudioPlayer.stop(clearActiveCue = true)
        cues.clear()
        playedCueKeys.clear()
        audioFilesByKey.clear()
        downloadingAudioKeys.clear()
        uploadedBatchKeys.clear()
        uploadedAudioRelayWindows.clear()
        audioRelayStage1Uploaded = false
        submittedClientPlaylist = false
        readyUntilSec = 0.0
        coveredRanges.clear()
        isServerPreparing = true
        isComplete = false
        isConnectingSession = true
        isAwaitingSeekTranslation = false
        wantsAutoResumeWhenReady = true
        isPausedByBuffer = true
        if (!host.isSettingsDialogOpen()) {
            wasPauseDispatchedForHold = true
            host.setPausedForBuffering(true)
        }
        lastCueSpokenKey = null
        resetSpokenHistory()
        lastRenderedSubtitle = ""
        lastPositionSec = 0.0
        lastMappedPositionSec = 0.0
        pollFailureCount = 0
        // Keep recorded ExoPlayer chunk/PTS state across session restarts for the same media, only clear old playlist if stream changed.

        applyConfiguredOriginalVolume()

        if (previousSession != null) {
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            scope.launch(Dispatchers.IO) {
                HsAiDubApiClient.cancelSession(serverUrl, previousSession.sessionId, previousSession.token)
            }
        }

        startTickLoop()
        overlayView?.showStatus("Đang kết nối Suri AI (${HsAiDubPreferences.DEFAULT_SERVER_URL.substringAfter("://").substringBefore('.')})...")

        sessionJob = scope.launch {
            try {
                val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
                if (hubConfig == null) {
                    hubConfig = HsAiDubApiClient.getConfig(serverUrl)
                }
                if (!isActive || myGen != generation || !movieSettings.isActive) return@launch

                val identity = buildIdentityPayload()
                val rawStreamUrl = host.currentStreamUrl().trim()
                sessionAttemptedStreamUrl = rawStreamUrl
                val referer = host.currentReferer()
                val streamHeaders = host.currentStreamHeaders()
                val subs = host.availableSubtitles()

                var chosenMode = movieSettings.sourceMode
                var inlineCuesJson: JSONArray? = null
                var subtitleUrl: String? = null
                var enableAsr = false
                var hlsPlaylistUrl: String? = null
                var hlsPlaylistText: String? = null
                var forceClientHlsRelay = false
                var resolvedVideoUrl = rawStreamUrl.takeIf { it.isNotBlank() }

                when (chosenMode) {
                    HsAiSourceMode.FILE -> {
                        val fileUri = movieSettings.customFileUri
                        if (fileUri.isBlank()) {
                            overlayView?.showStatus("Hãy chọn file phụ đề (.srt / .vtt / .ass) trong bảng Suri AI", 4000L)
                            return@launch
                        }
                        overlayView?.showStatus("Đang đọc file phụ đề...")
                        val parsed = HsAiSubtitleParser.loadFromUri(appContext, fileUri)
                        if (parsed.isEmpty()) {
                            overlayView?.showStatus("Không đọc được câu thoại từ file đã chọn", 4000L)
                            return@launch
                        }
                        inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                    }

                    HsAiSourceMode.SUB -> {
                        val target = pickTargetSubtitle(subs, movieSettings.selectedTrackUrl)
                        if (target == null) {
                            overlayView?.showStatus("Nguồn phim này chưa có phụ đề rời", 3500L)
                            return@launch
                        }
                        val parsed = resolveSubtitleCues(target)
                        if (parsed.isNotEmpty()) {
                            inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                        } else {
                            subtitleUrl = target.url
                        }
                    }

                    HsAiSourceMode.OCR -> {
                        enableAsr = true
                        if (rawStreamUrl.isM3u8Url()) {
                            overlayView?.showStatus("Đang nạp danh sách phân đoạn HLS để quét Vietsub...")
                            val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                                m3u8Url = rawStreamUrl,
                                referer = referer,
                                headers = streamHeaders,
                                webViewTextFetcher = if (host.isWebViewMode()) host::webViewFetchText else null,
                            )
                            if (resolved != null) {
                                hlsPlaylistUrl = resolved.playlistUrl
                                hlsPlaylistText = resolved.playlistText
                                hlsTimeMapper.setPlaylist(resolved.playlistText)
                                host.syncExistingExoHlsState()
                                resolvedVideoUrl = resolved.playlistUrl
                                forceClientHlsRelay = host.isWebViewMode()
                            }
                        }
                    }

                    HsAiSourceMode.AUDIO -> {
                        enableAsr = true
                        if (rawStreamUrl.isM3u8Url()) {
                            val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                                m3u8Url = rawStreamUrl,
                                referer = referer,
                                headers = streamHeaders,
                                webViewTextFetcher = if (host.isWebViewMode()) host::webViewFetchText else null,
                            )
                            if (resolved != null) {
                                hlsPlaylistUrl = resolved.playlistUrl
                                hlsPlaylistText = resolved.playlistText
                                hlsTimeMapper.setPlaylist(resolved.playlistText)
                                host.syncExistingExoHlsState()
                                resolvedVideoUrl = resolved.playlistUrl
                                forceClientHlsRelay = host.isWebViewMode()
                            }
                        }
                    }

                    HsAiSourceMode.AUTO -> {
                        val autoSub = pickTargetSubtitle(subs, movieSettings.selectedTrackUrl)
                        if (autoSub != null) {
                            overlayView?.showStatus("Đang nạp phụ đề gốc để dịch...")
                            val parsed = resolveSubtitleCues(autoSub)
                            if (parsed.isNotEmpty()) {
                                inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                            } else {
                                subtitleUrl = autoSub.url
                            }
                        } else if (rawStreamUrl.isM3u8Url()) {
                            enableAsr = true
                            overlayView?.showStatus("Đang quét luồng phim & tách Vietsub AI...")
                            val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                                m3u8Url = rawStreamUrl,
                                referer = referer,
                                headers = streamHeaders,
                                webViewTextFetcher = if (host.isWebViewMode()) host::webViewFetchText else null,
                            )
                            if (resolved != null) {
                                hlsPlaylistUrl = resolved.playlistUrl
                                hlsPlaylistText = resolved.playlistText
                                hlsTimeMapper.setPlaylist(resolved.playlistText)
                                host.syncExistingExoHlsState()
                                resolvedVideoUrl = resolved.playlistUrl
                                forceClientHlsRelay = host.isWebViewMode()
                            }
                        } else if (host.isWebViewMode() && rawStreamUrl.isBlank()) {
                            waitingForWebViewStream = true
                            isConnectingSession = false
                            resumeHostIfPausedByBuffer()
                            overlayView?.showStatus("Đang đợi luồng phát từ trình phát WebView...")
                            return@launch
                        } else {
                            enableAsr = true
                            chosenMode = HsAiSourceMode.AUDIO
                            overlayView?.showStatus("Đang chuẩn bị AI nghe lời thoại...")
                        }
                    }
                }

                if ((chosenMode == HsAiSourceMode.OCR || chosenMode == HsAiSourceMode.AUDIO) &&
                    host.isWebViewMode() &&
                    rawStreamUrl.isBlank()
                ) {
                    waitingForWebViewStream = true
                    isConnectingSession = false
                    resumeHostIfPausedByBuffer()
                    overlayView?.showStatus("Đang đợi luồng phát từ trình phát WebView...")
                    return@launch
                }

                if (!isActive || myGen != generation || !movieSettings.isActive) return@launch

                val initPosSec = currentCuePositionSec()
                val durSec = ((host.durationMs() ?: 0L) / 1000.0).takeIf { it > 0.0 } ?: 0.0
                val payload = JSONObject()
                    .put("bvid", identity.bvid)
                    .put("cid", identity.cid)
                    .put("page", identity.page)
                    .put("platform", identity.platform)
                    .put("title", identity.title)
                    .put("url", referer.ifBlank { rawStreamUrl })
                    .put("streamReferer", referer)
                    .put("sourceMode", chosenMode.wireValue)
                    .put("voice", effectiveVoiceId())
                    .put("emotionMode", movieSettings.emotionMode.wireValue)
                    .put("enableAsr", enableAsr)
                    .put("duration", durSec)
                    .put("initialFrom", initPosSec)
                if (forceRefresh) payload.put("forceRefresh", true)
                if (forceBottomOcrRecovery) {
                    payload.put(
                        "ocrRegion",
                        JSONObject()
                            .put("x", 0.05)
                            .put("y", 0.76)
                            .put("w", 0.90)
                            .put("h", 0.22),
                    )
                }
                if (!resolvedVideoUrl.isNullOrBlank()) payload.put("videoUrl", resolvedVideoUrl)
                if (!subtitleUrl.isNullOrBlank()) payload.put("subtitleUrl", subtitleUrl)
                if (inlineCuesJson != null) payload.put("inlineCues", inlineCuesJson)
                if (!hlsPlaylistText.isNullOrBlank()) {
                    payload.put("hlsPlaylistUrl", hlsPlaylistUrl ?: resolvedVideoUrl)
                    payload.put("hlsPlaylistText", hlsPlaylistText)
                }
                if (forceClientHlsRelay) payload.put("forceClientHlsRelay", true)

                val created = HsAiDubApiClient.createSession(serverUrl, payload)
                if (!isActive || myGen != generation || !movieSettings.isActive) return@launch
                if (created == null) {
                    isConnectingSession = false
                    overlayView?.showStatus("Không kết nối được Server Hugging Face. Kiểm tra mạng hoặc URL server!", 5000L)
                    resumeHostIfPausedByBuffer()
                    return@launch
                }

                isConnectingSession = false
                session = created
                waitingForWebViewStream = false
                sessionResolvedStreamUrl = resolvedVideoUrl.orEmpty()
                sessionStartedStreamUrl = rawStreamUrl.ifBlank { resolvedVideoUrl.orEmpty() }
                val currentSeekEpoch = seekEpoch
                created.hlsRelay?.let { pumpHlsRelayAsync(created, it, myGen, currentSeekEpoch) }
                created.audioRelay?.let { pumpAudioRelayAsync(created, it, myGen) }

                startPollingLoop(myGen)
                startHeartbeatLoop(myGen)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "startOrRestartSession error", t)
                if (myGen == generation) {
                    isConnectingSession = false
                    val cleanMsg = HsAiTextSanitizer.stripEmojis(t.message).ifBlank { "Không xác định" }
                    overlayView?.showStatus("Lỗi AI: $cleanMsg", 4500L)
                    resumeHostIfPausedByBuffer()
                }
            }
        }
    }

    private fun scheduleDebouncedPoll(delayMs: Long, priority: Int = 1) {
        val targetGen = generation
        debouncePollJob?.cancel()
        pollJob?.cancel()
        debouncePollJob = scope.launch {
            delay(delayMs)
            if (isActive && targetGen == generation && movieSettings.isActive && session != null) {
                startPollingLoop(targetGen, initialPriority = priority)
            }
        }
    }

    private fun startPollingLoop(targetGen: Int, initialPriority: Int = 1) {
        pollJob = scope.launch {
            var nextPriority = initialPriority
            while (isActive && targetGen == generation && movieSettings.isActive) {
                val activeSession = session ?: break
                val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
                val posSec = currentCuePositionSec()
                val fromSec = maxOf(0.0, posSec - 0.5)
                val requestedVoice = effectiveVoiceId()
                val requestedEmotion = movieSettings.emotionMode.wireValue
                val pollVoiceEpoch = voiceEpoch
                val pollSeekEpoch = seekEpoch
                val targetWindow = hubConfig?.bufferTargetSeconds ?: 120.0

                val resp = HsAiDubApiClient.getSegments(
                    serverUrl = serverUrl,
                    sessionId = activeSession.sessionId,
                    token = activeSession.token,
                    fromSec = fromSec,
                    voiceId = requestedVoice,
                    emotionMode = requestedEmotion,
                    targetSeconds = targetWindow,
                    includeAudio = movieSettings.dubEnabled,
                    priority = nextPriority,
                )
                if (!isActive || targetGen != generation || !movieSettings.isActive) break

                val midFlightChanged = pollVoiceEpoch != voiceEpoch ||
                    requestedVoice != effectiveVoiceId() ||
                    requestedEmotion != movieSettings.emotionMode.wireValue
                if (midFlightChanged) {
                    nextPriority = 1
                    continue
                }
                if (pollSeekEpoch != seekEpoch) {
                    nextPriority = 1
                    continue
                }

                if (resp == null) {
                    pollFailureCount += 1
                    if (pollFailureCount >= 3) {
                        overlayView?.showStatus("Mất kết nối tạm thời tới HF Space, đang thử lại...", 3000L)
                        resumeHostIfPausedByBuffer()
                    }
                    delay(1500L)
                    continue
                }
                pollFailureCount = 0

                if (resp.preparationError.isNotBlank() && cues.isEmpty()) {
                    overlayView?.showStatus(resp.preparationError, 5000L)
                    resumeHostIfPausedByBuffer()
                    delay(3000L)
                    continue
                }

                val badHardsubCount = resp.subtitles.count { it.hardsubOcr && isHallucinatedOcrText(it.textVi) }
                if (!autoRecoveredPoisonedCache && badHardsubCount >= 2) {
                    autoRecoveredPoisonedCache = true
                    forceBottomOcrRecovery = true
                    mainHandler.post {
                        if (isActive && targetGen == generation && movieSettings.isActive) {
                            startOrRestartSession(forceRefresh = true)
                        }
                    }
                    break
                }
                val cleanSubtitles = resp.subtitles.filterNot { it.hardsubOcr && isHallucinatedOcrText(it.textVi) }
                mergeIncomingCues(cleanSubtitles)
                if (resp.hlsSyncAnchors.isNotEmpty()) {
                    hlsTimeMapper.ingestServerSyncAnchors(resp.hlsSyncAnchors)
                }
                if (resp.readyUntil > fromSec) {
                    addCoveredRange(fromSec, resp.readyUntil)
                }
                val covAtPos = getCoveredUntil(posSec)
                readyUntilSec = if (covAtPos.isFinite()) maxOf(resp.readyUntil, covAtPos) else resp.readyUntil
                isServerPreparing = resp.preparing
                isComplete = resp.complete
                if (!resp.preparing || cleanSubtitles.isNotEmpty() || resp.readyUntil >= posSec + 4.5) {
                    isAwaitingSeekTranslation = false
                }

                val curSeekEpoch = seekEpoch
                resp.hlsRelay?.let { pumpHlsRelayAsync(activeSession, it, targetGen, curSeekEpoch) }
                resp.audioRelay?.let { pumpAudioRelayAsync(activeSession, it, targetGen) }

                if (movieSettings.dubEnabled) {
                    prefetchUpcomingAudio(cleanSubtitles, posSec, targetGen)
                }
                mainHandler.post {
                    if (isActive && targetGen == generation) {
                        onPlaybackTick()
                    }
                }

                val bufferedAheadSec = resp.readyUntil - posSec
                val hasHealthyBufferAhead = bufferedAheadSec >= HEALTHY_BUFFER_AHEAD_SEC &&
                    resp.hlsRelay == null &&
                    resp.audioRelay == null

                if ((resp.complete && cues.all { !movieSettings.dubEnabled || it.silentCue || audioFilesByKey.containsKey(audioCacheKey(it)) }) ||
                    hasHealthyBufferAhead
                ) {
                    nextPriority = 2
                } else if (bufferedAheadSec < 12.0 || resp.preparing) {
                    nextPriority = 1
                }

                val delayMs = if (hasHealthyBufferAhead) {
                    resp.retryAfterMs.coerceIn(1500L, 3500L)
                } else if (resp.preparing || resp.hlsRelay != null || resp.audioRelay != null) {
                    resp.retryAfterMs.coerceIn(450L, 1200L)
                } else {
                    resp.retryAfterMs.coerceIn(1500L, 3500L)
                }
                delay(delayMs)
            }
        }
    }

    private fun startHeartbeatLoop(targetGen: Int) {
        heartbeatJob = scope.launch {
            while (isActive && targetGen == generation && movieSettings.isActive) {
                delay(25_000L)
                val s = session ?: continue
                HsAiDubApiClient.sendHeartbeat(HsAiDubPreferences.getServerUrl(appContext), s.sessionId, s.token)
            }
        }
    }

    private fun pumpHlsRelayAsync(
        activeSession: HsAiSessionCreated,
        instruction: HsAiHlsRelayInstruction,
        targetGen: Int,
        targetSeekEpoch: Int = seekEpoch,
    ) {
        lateinit var relayJob: Job
        relayJob = scope.launch {
            if (targetGen != generation || targetSeekEpoch != seekEpoch || !movieSettings.isActive) return@launch
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            if (instruction.mode == "playlist" && !submittedClientPlaylist && instruction.m3u8Url.isNotBlank()) {
                submittedClientPlaylist = true
                val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                    m3u8Url = instruction.m3u8Url,
                    referer = instruction.referer.ifBlank { host.currentReferer() },
                    headers = host.currentStreamHeaders(),
                    webViewTextFetcher = if (host.isWebViewMode()) host::webViewFetchText else null,
                )
                if (resolved != null && isActive && targetGen == generation && targetSeekEpoch == seekEpoch) {
                    hlsTimeMapper.setPlaylist(resolved.playlistText)
                    host.syncExistingExoHlsState()
                    val followUp = HsAiDubApiClient.submitHlsPlaylist(
                        serverUrl = serverUrl,
                        sessionId = activeSession.sessionId,
                        token = activeSession.token,
                        playlistUrl = resolved.playlistUrl,
                        playlistText = resolved.playlistText,
                    )
                    if (followUp != null && isActive && targetGen == generation && targetSeekEpoch == seekEpoch) {
                        pumpHlsRelayAsync(activeSession, followUp, targetGen, targetSeekEpoch)
                    }
                }
                return@launch
            }

            if (instruction.mode == "segments" && instruction.batches.isNotEmpty()) {
                for (batch in instruction.batches) {
                    if (!isActive || targetGen != generation || targetSeekEpoch != seekEpoch || !movieSettings.isActive) break
                    if (!uploadedBatchKeys.add(batch.batchKey)) continue
                    try {
                        val normalized = HsAiHlsRelayHelper.fetchAndNormalizeRelayBatchWithPts(
                            batch = batch,
                            defaultHeaders = host.currentStreamHeaders(),
                            webViewBytesFetcher = if (host.isWebViewMode()) host::webViewFetchBytes else null,
                            onSegmentPts = { segIdx, pts0, dur ->
                                hlsTimeMapper.recordSegmentPts(segIdx, pts0, dur)
                            },
                        )
                        if (normalized == null || normalized.bytes.isEmpty()) {
                            uploadedBatchKeys.remove(batch.batchKey)
                            continue
                        }
                        if (!isActive || targetGen != generation || targetSeekEpoch != seekEpoch || !movieSettings.isActive) {
                            uploadedBatchKeys.remove(batch.batchKey)
                            break
                        }
                        val nextRelay = HsAiDubApiClient.uploadHlsBatch(
                            serverUrl = serverUrl,
                            sessionId = activeSession.sessionId,
                            token = activeSession.token,
                            batchKey = batch.batchKey,
                            buffer = normalized.bytes,
                            segPtsHeader = normalized.segPtsHeader,
                        )
                        if (nextRelay != null && isActive && targetGen == generation && targetSeekEpoch == seekEpoch) {
                            pumpHlsRelayAsync(activeSession, nextRelay, targetGen, targetSeekEpoch)
                        } else if (nextRelay == null) {
                            uploadedBatchKeys.remove(batch.batchKey)
                        }
                    } catch (ce: CancellationException) {
                        uploadedBatchKeys.remove(batch.batchKey)
                        throw ce
                    }
                }
            }
        }
        activeHlsRelayJobs.add(relayJob)
        relayJob.invokeOnCompletion { activeHlsRelayJobs.remove(relayJob) }
    }

    private fun pumpAudioRelayAsync(
        activeSession: HsAiSessionCreated,
        instruction: HsAiAudioRelayInstruction,
        targetGen: Int,
    ) {
        scope.launch {
            if (targetGen != generation || !movieSettings.isActive) return@launch
            val mediaUrl = instruction.mediaUrl.ifBlank { host.currentStreamUrl() }
            if (mediaUrl.isBlank()) return@launch
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            val referer = instruction.referer.ifBlank { host.currentReferer() }

            if (instruction.seekSec != null && instruction.seekSec >= 0.0) {
                val winKey = "win:${instruction.seekSec.toInt()}"
                if (!uploadedAudioRelayWindows.add(winKey)) return@launch
                val slice = HsAiHlsRelayHelper.fetchMediaSlice(mediaUrl, referer, 0L, 1_400_000L)
                    ?: return@launch
                HsAiDubApiClient.uploadAudioRelay(
                    serverUrl = serverUrl,
                    sessionId = activeSession.sessionId,
                    token = activeSession.token,
                    stage = "window",
                    mimeType = "audio/mp4",
                    totalBytes = 0L,
                    offsetSec = 0.0,
                    buffer = slice,
                )
                return@launch
            }

            if (!audioRelayStage1Uploaded) {
                audioRelayStage1Uploaded = true
                val slice = HsAiHlsRelayHelper.fetchMediaSlice(
                    mediaUrl = mediaUrl,
                    referer = referer,
                    startByte = 0L,
                    endByte = instruction.stage1Bytes.coerceAtLeast(380_000L),
                ) ?: return@launch
                HsAiDubApiClient.uploadAudioRelay(
                    serverUrl = serverUrl,
                    sessionId = activeSession.sessionId,
                    token = activeSession.token,
                    stage = "1",
                    mimeType = "audio/mp4",
                    totalBytes = 0L,
                    offsetSec = 0.0,
                    buffer = slice,
                )
            }
        }
    }

    private fun prefetchUpcomingAudio(incoming: List<HsAiSubtitleCue>, currentSec: Double, targetGen: Int) {
        val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
        val maxPrefetch = if (BuildConfig.Q10_LITE) 8 else 20
        val expectedVoice = effectiveVoiceId()
        val expectedEmotion = movieSettings.emotionMode.wireValue
        val targetVoiceEpoch = voiceEpoch
        val upcoming = incoming.filter {
            it.endSec > currentSec - 0.5 &&
                it.audioReady &&
                !it.silentCue &&
                !it.audioUrl.isNullOrBlank() &&
                (it.voiceId.isBlank() || it.voiceId == expectedVoice)
        }.take(maxPrefetch)

        for (cue in upcoming) {
            val key = audioCacheKey(cue)
            if (audioFilesByKey.containsKey(key) || !downloadingAudioKeys.add(key)) continue
            val url = cue.audioUrl ?: continue
            lateinit var job: Job
            job = scope.launch {
                try {
                    val file = HsAiDubApiClient.fetchCachedAudioFile(appContext, serverUrl, url)
                    if (file != null &&
                        isActive &&
                        targetGen == generation &&
                        targetVoiceEpoch == voiceEpoch &&
                        expectedVoice == effectiveVoiceId() &&
                        expectedEmotion == movieSettings.emotionMode.wireValue
                    ) {
                        if (cue.audioDurationSec <= 0.0) {
                            withContext(Dispatchers.IO) {
                                dubAudioPlayer.probeAudioDurationSec(file)
                            }
                        }
                        audioFilesByKey[key] = file
                        mainHandler.post {
                            if (isActive && targetGen == generation && (isPausedByBuffer || wantsAutoResumeWhenReady)) {
                                onPlaybackTick()
                            }
                        }
                    }
                } finally {
                    downloadingAudioKeys.remove(key)
                }
            }
            prefetchJobs.add(job)
            job.invokeOnCompletion { prefetchJobs.remove(job) }
        }
    }

    private fun mergeIncomingCues(incoming: List<HsAiSubtitleCue>) {
        mergeIncomingCuesInto(cues, incoming, playedCueKeys)
    }

    private fun computeCueTriggerStart(cue: HsAiSubtitleCue, cueIdx: Int, audioFile: File?): Double {
        val probed = if (cue.audioDurationSec <= 0.05 && audioFile != null) {
            dubAudioPlayer.probeAudioDurationSec(audioFile)
        } else {
            0.0
        }
        return computeCueTriggerStart(cues, cueIdx, cue, probed)
    }

    fun onHostSeeked() {
        mainHandler.post {
            if (movieSettings.isActive) {
                onPlaybackTick()
            }
        }
    }

    private fun addCoveredRange(startSec: Double, endSec: Double) {
        val s = maxOf(0.0, startSec)
        val e = maxOf(s, endSec)
        if (!s.isFinite() || !e.isFinite() || e <= s + 0.05) return
        coveredRanges += doubleArrayOf(s, e)
        coveredRanges.sortBy { it[0] }
        val merged = ArrayList<DoubleArray>(coveredRanges.size)
        for (r in coveredRanges) {
            if (merged.isEmpty() || r[0] > merged.last()[1] + 0.6) {
                merged += doubleArrayOf(r[0], r[1])
            } else {
                merged.last()[1] = maxOf(merged.last()[1], r[1])
            }
        }
        coveredRanges.clear()
        coveredRanges.addAll(merged)
    }

    private fun getCoveredUntil(sec: Double): Double {
        if (isComplete) return Double.POSITIVE_INFINITY
        val t = maxOf(0.0, sec)
        var maxCov = 0.0
        for (r in coveredRanges) {
            if (r[0] <= t + 0.8 && r[1] >= t - 0.5) {
                maxCov = maxOf(maxCov, r[1])
            }
        }
        return maxCov
    }

    private fun onPlaybackTick() {
        val settings = movieSettings
        if (!settings.isActive) return

        val posMs = host.currentPositionMs() ?: return
        val hostPlaying = host.isPlaying()
        val rawSec = posMs / 1000.0
        val mappedSec = currentCuePositionSec()
        val effectiveSec = mappedSec - (settings.syncDelayMs / 1000.0)

        // Detect seek jump and debounce polling so server queues do not pile up.
        // Guard against internal #EXT-X-DISCONTINUITY PTS dips where raw player time jumps
        // across discontinuity boundaries while mapped manifest cue time remains continuous.
        if (shouldTreatAsSeekJump(rawSec, lastPositionSec, mappedSec, lastMappedPositionSec, hlsTimeMapper.hasPlaylist())) {
            seekEpoch += 1
            cancelHlsRelayJobs()
            dubAudioPlayer.stop(clearActiveCue = true)
            lastCueSpokenKey = null
            resetSpokenHistory()
            playedCueKeys.clear()
            cues.forEach { c ->
                if (c.endSec <= effectiveSec - 0.5) playedCueKeys.add(cueIdentityKey(c))
            }
            val covUntil = getCoveredUntil(effectiveSec)
            readyUntilSec = if (covUntil.isFinite()) covUntil else readyUntilSec
            val bufferRemaining = readyUntilSec - effectiveSec
            wasPauseDispatchedForHold = false
            val hasUpcomingCached = isComplete || !shouldHoldPlaybackForBuffer(
                dubEnabled = settings.dubEnabled,
                hasSession = session != null,
                isComplete = isComplete,
                isServerPreparing = false,
                readyUntilSec = readyUntilSec,
                effectiveSec = effectiveSec,
                cues = cues,
                hasCachedAudio = { audioFilesByKey.containsKey(audioCacheKey(it)) },
                subVisible = settings.subVisible,
                isConnecting = isConnectingSession,
                isAwaitingSeek = false,
            )
            if (!isComplete && !hasUpcomingCached && readyUntilSec < effectiveSec + 4.5) {
                isAwaitingSeekTranslation = true
                isServerPreparing = true
            }
            if (lastRenderedSubtitle.isNotEmpty()) {
                lastRenderedSubtitle = ""
                overlayView?.setSubtitleText("")
            }
            wantsAutoResumeWhenReady = true
            if (session != null && (!hasUpcomingCached || bufferRemaining < SEEK_LOW_BUFFER_SEC || mappedSec < lastMappedPositionSec - 2.5)) {
                scheduleDebouncedPoll(SEEK_DEBOUNCE_MS, priority = 1)
            }
        }
        lastPositionSec = rawSec
        lastMappedPositionSec = mappedSec

        // 1. Smart Startup / Seek Buffer Management (suppress stale subtitles while waiting for seek translation)
        val effCoveredUntil = getCoveredUntil(effectiveSec)
        val needsBufferHold = shouldHoldPlaybackForBuffer(
            dubEnabled = settings.dubEnabled,
            hasSession = session != null,
            isComplete = isComplete,
            isServerPreparing = isServerPreparing,
            readyUntilSec = effCoveredUntil,
            effectiveSec = effectiveSec,
            cues = cues,
            hasCachedAudio = { audioFilesByKey.containsKey(audioCacheKey(it)) },
            subVisible = settings.subVisible,
            isConnecting = isConnectingSession,
            isAwaitingSeek = isAwaitingSeekTranslation,
        )

        if (host.isSettingsDialogOpen()) {
            if (lastRenderedSubtitle.isNotEmpty()) {
                lastRenderedSubtitle = ""
                overlayView?.setSubtitleText("")
            }
            if (needsBufferHold) {
                isPausedByBuffer = true
                wantsAutoResumeWhenReady = true
                dubAudioPlayer.pause()
            }
            return
        }

        if (needsBufferHold) {
            if (lastRenderedSubtitle.isNotEmpty()) {
                lastRenderedSubtitle = ""
                overlayView?.setSubtitleText("")
            }
            isPausedByBuffer = true
            wantsAutoResumeWhenReady = true
            if (hostPlaying || !wasPauseDispatchedForHold) {
                wasPauseDispatchedForHold = true
                host.setPausedForBuffering(true)
                dubAudioPlayer.pause()
                applyConfiguredOriginalVolume()
            }
            overlayView?.showStatus(
                if (isAwaitingSeekTranslation) "Đang dịch Vietsub & Thuyết minh tại vị trí mới..."
                else "Đang chuẩn bị Vietsub & Thuyết minh AI..."
            )
            return
        } else {
            if (isPausedByBuffer || wantsAutoResumeWhenReady) {
                resumeHostIfPausedByBuffer()
                applyConfiguredOriginalVolume()
                overlayView?.showStatus("Đã sẵn sàng thuyết minh AI", autoHideMs = 2000L)
            } else if (!isServerPreparing && session != null && cues.isNotEmpty()) {
                overlayView?.showStatus("", autoHideMs = 0L)
            }
        }

        // 2. Update Subtitle Overlay once ready
        val activeDisplayCue = cues.firstOrNull { effectiveSec >= it.startSec - 0.04 && effectiveSec <= it.endSec + 0.08 }
        if (settings.subVisible) {
            val nextText = activeDisplayCue?.textVi.orEmpty()
            if (nextText != lastRenderedSubtitle) {
                lastRenderedSubtitle = nextText
                overlayView?.setSubtitleText(nextText)
            }
        } else if (lastRenderedSubtitle.isNotEmpty()) {
            lastRenderedSubtitle = ""
            overlayView?.setSubtitleText("")
        }

        // 3. Synchronized Dub Voice Playback with pre-shift and skip tolerance
        if (!settings.dubEnabled) return

        if (!hostPlaying) {
            if (dubAudioPlayer.isSpeaking()) {
                dubAudioPlayer.pause()
            }
            host.setOriginalVideoVolume(false, 1.0f)
            return
        }

        applyConfiguredOriginalVolume()

        if (dubAudioPlayer.isSpeaking()) return

        if (session != null && cues.any {
                it.endSec > effectiveSec - 0.5 &&
                    it.startSec <= effectiveSec + 18.0 &&
                    it.audioReady &&
                    !it.silentCue &&
                    !it.audioUrl.isNullOrBlank() &&
                    (it.voiceId.isBlank() || it.voiceId == effectiveVoiceId()) &&
                    !audioFilesByKey.containsKey(audioCacheKey(it)) &&
                    !downloadingAudioKeys.contains(audioCacheKey(it))
            }) {
            prefetchUpcomingAudio(cues, effectiveSec, generation)
        }

        val canPreShift = MAX_PRE_SHIFT_SEC > 0.0
        val dueCues = ArrayList<Pair<Int, HsAiSubtitleCue>>()
        for (idx in cues.indices) {
            val c = cues[idx]
            val idKey = cueIdentityKey(c)
            if (playedCueKeys.contains(idKey)) continue
            if (c.startSec <= effectiveSec) {
                dueCues += idx to c
            } else if (canPreShift && (c.startSec - effectiveSec) <= (MAX_PRE_SHIFT_SEC + 0.05)) {
                val cached = audioFilesByKey[audioCacheKey(c)]
                if (computeCueTriggerStart(c, idx, cached) <= effectiveSec) {
                    dueCues += idx to c
                }
            }
        }

        for ((idx, cue) in dueCues) {
            val idKey = cueIdentityKey(cue)
            if (playedCueKeys.contains(idKey)) continue

            if (effectiveSec - cue.startSec > MAX_DRIFT_SEC) {
                playedCueKeys.add(idKey)
                continue
            }

            val hasNewerReadyDue = dueCues.any { (_, other) ->
                other.startSec > cue.startSec &&
                    !other.silentCue &&
                    audioFilesByKey.containsKey(audioCacheKey(other))
            }
            if (hasNewerReadyDue && effectiveSec > cue.endSec + CUE_OVERFLOW_TOLERANCE_SEC) {
                playedCueKeys.add(idKey)
                continue
            }

            if (cue.silentCue) {
                playedCueKeys.add(idKey)
                continue
            }

            if (isDuplicateBackToBackCue(cue, lastSpokenAudioUrl, lastSpokenNormText, lastSpokenEndSec)) {
                playedCueKeys.add(idKey)
                continue
            }

            val cueKey = audioCacheKey(cue)
            val cachedFile = audioFilesByKey[cueKey] ?: continue
            val backlogQueueSize = dueCues.count { (_, dc) ->
                dc !== cue &&
                    !dc.silentCue &&
                    !playedCueKeys.contains(cueIdentityKey(dc)) &&
                    audioFilesByKey.containsKey(audioCacheKey(dc))
            }
            val clipDur = if (cue.audioDurationSec > 0.05) {
                cue.audioDurationSec
            } else {
                dubAudioPlayer.probeAudioDurationSec(cachedFile)
            }
            val targetSpeed = computeAdaptiveDubSpeed(
                cues = cues,
                cueIdx = idx,
                cue = cue,
                clipDurSec = clipDur,
                currentVideoSec = effectiveSec,
                backlogQueueSize = backlogQueueSize,
                baseVideoSpeed = host.playbackSpeed(),
            )
            playedCueKeys.add(idKey)
            lastCueSpokenKey = cueKey
            lastSpokenAudioUrl = cue.audioUrl
            lastSpokenNormText = normalizeSubtitleForDedup(cue.textVi)
            lastSpokenEndSec = cue.endSec
            dubAudioPlayer.playCue(
                file = cachedFile,
                cue = cue,
                targetSpeed = targetSpeed,
                knownClipDurSec = clipDur,
            )
            val nextCue = cues.getOrNull(idx + 1)
            val nextFile = nextCue?.let { audioFilesByKey[audioCacheKey(it)] }
            dubAudioPlayer.preloadNextCue(nextFile)
            break
        }
    }

    fun isHoldingPlaybackForBuffer(): Boolean {
        val settings = movieSettings
        if (!settings.isActive) return false
        val effSec = currentCuePositionSec() - (settings.syncDelayMs / 1000.0)
        return shouldHoldPlaybackForBuffer(
            dubEnabled = settings.dubEnabled,
            hasSession = session != null,
            isComplete = isComplete,
            isServerPreparing = isServerPreparing,
            readyUntilSec = getCoveredUntil(effSec),
            effectiveSec = effSec,
            cues = cues,
            hasCachedAudio = { audioFilesByKey.containsKey(audioCacheKey(it)) },
            subVisible = settings.subVisible,
            isConnecting = isConnectingSession,
            isAwaitingSeek = isAwaitingSeekTranslation,
        )
    }

    fun notifyDialogClosed(wasPlayingBeforeDialog: Boolean) {
        if (!movieSettings.isActive) {
            if (wasPlayingBeforeDialog) {
                host.setPausedForBuffering(false)
            }
            return
        }
        if (isHoldingPlaybackForBuffer()) {
            isPausedByBuffer = true
            wantsAutoResumeWhenReady = true
            wasPauseDispatchedForHold = true
            host.setPausedForBuffering(true)
            overlayView?.showStatus("Đang chuẩn bị Vietsub & Thuyết minh AI...")
        } else if (isPausedByBuffer || wantsAutoResumeWhenReady || wasPlayingBeforeDialog) {
            resumeHostIfPausedByBuffer(forcePlay = true)
            applyConfiguredOriginalVolume()
        }
    }

    private fun resumeHostIfPausedByBuffer(forcePlay: Boolean = false) {
        if (!isPausedByBuffer && !wantsAutoResumeWhenReady && !forcePlay) return
        if (host.isSettingsDialogOpen()) return
        isPausedByBuffer = false
        wantsAutoResumeWhenReady = false
        wasPauseDispatchedForHold = false
        host.setPausedForBuffering(false)
    }

    private fun startTickLoop() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.post(tickRunnable)
    }

    fun onHostPaused() {
        dubAudioPlayer.pause()
        host.setOriginalVideoVolume(false, 1.0f)
    }

    fun stopSession(clearStatus: Boolean = true) {
        generation += 1
        voiceEpoch += 1
        seekEpoch += 1
        waitingForWebViewStream = false
        isConnectingSession = false
        isAwaitingSeekTranslation = false
        wantsAutoResumeWhenReady = false
        wasPauseDispatchedForHold = false
        coveredRanges.clear()
        sessionStartedStreamUrl = ""
        sessionAttemptedStreamUrl = ""
        sessionResolvedStreamUrl = ""
        mainHandler.removeCallbacks(tickRunnable)
        sessionJob?.cancel()
        pollJob?.cancel()
        debouncePollJob?.cancel()
        heartbeatJob?.cancel()
        cancelPrefetchJobs()
        cancelHlsRelayJobs()
        dubAudioPlayer.stop(clearActiveCue = true)
        host.setOriginalVideoVolume(false, 1.0f)
        resumeHostIfPausedByBuffer()

        val active = session
        session = null
        if (active != null) {
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            CoroutineScope(Dispatchers.IO).launch {
                HsAiDubApiClient.cancelSession(serverUrl, active.sessionId, active.token)
            }
        }
        cues.clear()
        playedCueKeys.clear()
        audioFilesByKey.clear()
        downloadingAudioKeys.clear()
        lastCueSpokenKey = null
        resetSpokenHistory()
        lastPositionSec = 0.0
        lastMappedPositionSec = 0.0
        lastRenderedSubtitle = ""
        if (clearStatus) {
            hlsTimeMapper.resetAll()
            overlayView?.clearAll()
        } else {
            overlayView?.setSubtitleText("")
        }
    }

    private fun cancelPrefetchJobs() {
        val jobs = synchronized(prefetchJobs) { prefetchJobs.toList().also { prefetchJobs.clear() } }
        jobs.forEach { it.cancel() }
    }

    private fun cancelHlsRelayJobs() {
        val jobs = synchronized(activeHlsRelayJobs) { activeHlsRelayJobs.toList().also { activeHlsRelayJobs.clear() } }
        jobs.forEach { it.cancel() }
    }

    private fun resetSpokenHistory() {
        lastSpokenAudioUrl = null
        lastSpokenNormText = ""
        lastSpokenEndSec = -1.0
    }

    fun destroy() {
        stopSession(clearStatus = true)
        dubAudioPlayer.release()
        scope.cancel()
    }

    private data class SessionIdentity(
        val platform: String,
        val bvid: String,
        val cid: String,
        val page: Int,
        val title: String,
    )

    private fun buildIdentityPayload(): SessionIdentity {
        val ep = host.currentEpisode()
        val loadResp = host.currentLoadResponse()
        val title = listOfNotNull(
            ep?.headerName?.takeIf { it.isNotBlank() },
            ep?.name?.takeIf { it.isNotBlank() && it != ep.headerName },
        ).joinToString(" - ").ifBlank { loadResp?.name ?: "HS Stream" }

        val dataJson = runCatching { JSONObject(ep?.data.orEmpty()) }.getOrNull()
        val providerId = dataJson?.optString("providerId").orEmpty()
        val slug = dataJson?.optString("settingsId").orEmpty().ifBlank { dataJson?.optString("mediaId").orEmpty() }
        val epId = dataJson?.optString("episodeId").orEmpty()
        val epNum = (ep?.episode ?: 1).coerceAtLeast(1)

        return when (providerId) {
            HsBuiltInProviderIdentity.KKPHIM -> {
                val safeSlug = slug.ifBlank { shortHash(currentMediaId) }
                SessionIdentity(
                    platform = "kkphim",
                    bvid = "kk_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.YANHH3D -> {
                val safeSlug = slug.ifBlank { shortHash(currentMediaId) }
                SessionIdentity(
                    platform = "yanhh3d",
                    bvid = "yan_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.NGUONC -> {
                val safeSlug = slug.ifBlank { shortHash(currentMediaId) }
                SessionIdentity(
                    platform = "nguonc",
                    bvid = "ngc_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.VSMOV -> {
                val safeSlug = slug.ifBlank { shortHash(currentMediaId) }
                SessionIdentity(
                    platform = "vsmov",
                    bvid = "vsm_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.PHIMHDC -> {
                val safeSlug = slug.ifBlank { shortHash(currentMediaId) }
                SessionIdentity(
                    platform = "phimhdc",
                    bvid = "hdc_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.HHTQ -> {
                val safeSlug = slug.ifBlank { shortHash(currentMediaId) }
                SessionIdentity(
                    platform = "hhtq",
                    bvid = "hhtq_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.PHIMLONGTIENG -> {
                val safeSlug = slug.ifBlank { shortHash(currentMediaId) }
                SessionIdentity(
                    platform = "phimlongtieng",
                    bvid = "plt_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            else -> {
                val baseHash = shortHash(currentMediaId.ifBlank { host.currentStreamUrl() })
                SessionIdentity(
                    platform = "web",
                    bvid = "hs_$baseHash",
                    cid = epId.ifBlank { "ep_${epNum}_${ep?.id ?: 0}" },
                    page = epNum,
                    title = title,
                )
            }
        }
    }

    private fun pickTargetSubtitle(subs: List<SubtitleData>, preferredUrl: String): SubtitleData? {
        if (subs.isEmpty()) return null
        if (preferredUrl.isNotBlank()) {
            subs.firstOrNull { it.url == preferredUrl }?.let { return it }
        }
        val viSub = subs.firstOrNull {
            val lang = (it.languageCode ?: it.name).lowercase()
            lang.startsWith("vi") || lang.contains("viet")
        }
        if (viSub != null) return viSub
        return subs.firstOrNull { !it.url.isBlank() }
    }

    private suspend fun resolveSubtitleCues(sub: SubtitleData): List<ParsedSubtitleCue> {
        return if (sub.origin == SubtitleOrigin.DOWNLOADED_FILE) {
            HsAiSubtitleParser.loadFromUri(appContext, sub.url)
        } else if (sub.url.startsWith("http://", true) || sub.url.startsWith("https://", true)) {
            HsAiSubtitleParser.loadFromUrl(sub.url, sub.headers)
        } else {
            emptyList()
        }
    }

    private fun resolveMediaId(episode: ResultEpisode?, fallbackUrl: String): String {
        if (episode != null) {
            return HsSkipSettingsRepository.mediaId(episode)
        }
        return "url|${shortHash(fallbackUrl)}"
    }

    private fun cueIdentityKey(cue: HsAiSubtitleCue): String =
        companionCueIdentityKey(cue)

    private fun audioCacheKey(cue: HsAiSubtitleCue): String =
        "${cue.voiceId}:${movieSettings.emotionMode.wireValue}:${cue.audioUrl.orEmpty()}"

    private fun String.isM3u8Url(): Boolean {
        val clean = substringBefore('?').substringBefore('#').lowercase()
        return clean.endsWith(".m3u8") || contains(".m3u8") || contains("play.php")
    }

    private fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "HsAiNarration"
        private const val TICK_INTERVAL_MS = 80L
        private const val VOICE_SWITCH_DEBOUNCE_MS = 180L
        private const val SEEK_DEBOUNCE_MS = 220L
        private const val SEEK_LOW_BUFFER_SEC = 15.0
        private const val HEALTHY_BUFFER_AHEAD_SEC = 25.0
        internal const val MAX_PRE_SHIFT_SEC = 0.20
        private const val MIN_TURN_GAP_SEC = 0.04
        private const val MAX_DRIFT_SEC = 6.0
        private const val CUE_OVERFLOW_TOLERANCE_SEC = 2.4

        internal fun companionCueIdentityKey(cue: HsAiSubtitleCue): String =
            cue.cueId.takeIf { it.isNotBlank() } ?: "${cue.startSec}:${cue.endSec}"

        internal fun computeCueTriggerStart(
            cues: List<HsAiSubtitleCue>,
            cueIdx: Int,
            cue: HsAiSubtitleCue,
            probedAudioDurSec: Double = 0.0,
        ): Double {
            val start = cue.startSec
            if (cue.silentCue) return start
            val audioDur = when {
                cue.audioDurationSec > 0.05 -> cue.audioDurationSec
                probedAudioDurSec > 0.05 -> probedAudioDurSec
                else -> 0.0
            }
            if (audioDur <= 0.1) return start

            val prev = if (cueIdx > 0) cues[cueIdx - 1] else null
            val prevEnd = prev?.let { maxOf(it.endSec, it.startSec) } ?: 0.0
            val availBefore = maxOf(0.0, start - (prevEnd + MIN_TURN_GAP_SEC))
            if (availBefore < 0.05) return start

            val nextCue = if (cueIdx + 1 < cues.size) cues[cueIdx + 1] else null
            val cueEnd = maxOf(start + 0.2, cue.endSec)
            val ownTargetSlot = if (nextCue != null) {
                maxOf(0.5, minOf(cueEnd - start + 0.35, nextCue.startSec - start - MIN_TURN_GAP_SEC))
            } else {
                maxOf(0.5, cueEnd - start + 0.35)
            }
            val singleOverflow = audioDur - ownTargetSlot

            var chainAudioDur = audioDur
            var lastCue = cue
            if (cueIdx >= 0) {
                var k = cueIdx + 1
                var chainCount = 1
                while (k < cues.size && chainCount < 3) {
                    val nextC = cues[k]
                    if (nextC.startSec - lastCue.endSec > 0.40) break
                    val nextDur = if (nextC.audioDurationSec > 0.05) {
                        nextC.audioDurationSec
                    } else {
                        maxOf(0.5, nextC.endSec - nextC.startSec)
                    }
                    chainAudioDur += MIN_TURN_GAP_SEC + nextDur
                    lastCue = nextC
                    chainCount++
                    k++
                }
            }
            val lastEnd = maxOf(start + 0.2, lastCue.endSec)
            val chainOverflow = chainAudioDur - (lastEnd - start)
            val overflow = maxOf(singleOverflow, chainOverflow)
            if (overflow <= 0.05) return start

            val preShift = minOf(MAX_PRE_SHIFT_SEC, availBefore, overflow)
            return maxOf(0.0, start - preShift)
        }

        internal fun computeAdaptiveDubSpeed(
            cues: List<HsAiSubtitleCue>,
            cueIdx: Int,
            cue: HsAiSubtitleCue,
            clipDurSec: Double,
            currentVideoSec: Double,
            backlogQueueSize: Int = 0,
            baseVideoSpeed: Float = 1.0f,
        ): Float {
            val nextCue = if (cueIdx + 1 < cues.size) cues[cueIdx + 1] else null
            val slotEnd = nextCue?.let { maxOf(cue.endSec, it.startSec - MIN_TURN_GAP_SEC) }
                ?: maxOf(cue.endSec + 0.65, cue.startSec + 1.0)
            val availSlot = maxOf(0.32, slotEnd - currentVideoSec)
            val slotDuration = maxOf(0.45, slotEnd - minOf(cue.startSec, currentVideoSec))
            val effectiveSlot = if (currentVideoSec > cue.startSec + 0.05) {
                availSlot
            } else {
                maxOf(0.32, minOf(slotDuration, availSlot))
            }
            val fallbackWords = cue.textVi.trim().split(Regex("""\s+""")).count { it.isNotEmpty() }
            val audioDuration = when {
                clipDurSec > 0.05 -> clipDurSec
                cue.audioDurationSec > 0.05 -> cue.audioDurationSec
                else -> maxOf(1.0, fallbackWords * 0.35)
            }

            var chainRate = 1.0
            if (cueIdx >= 0 && cueIdx < cues.size) {
                var chainAudio = audioDuration
                var lastC = cue
                var chainCount = 1
                var k = cueIdx + 1
                while (k < cues.size && chainCount < 3) {
                    val nc = cues[k]
                    val gap = nc.startSec - lastC.endSec
                    if (gap > 0.40) break
                    val estDur = if (nc.audioDurationSec > 0.05) {
                        nc.audioDurationSec
                    } else {
                        maxOf(0.45, nc.endSec - nc.startSec)
                    }
                    chainAudio += MIN_TURN_GAP_SEC + estDur
                    lastC = nc
                    chainCount++
                    k++
                }
                if (chainCount >= 2) {
                    val chainStart = maxOf(minOf(cue.startSec, currentVideoSec), currentVideoSec)
                    val nextAfterChain = if (cueIdx + chainCount < cues.size) cues[cueIdx + chainCount] else null
                    val chainEnd = nextAfterChain?.let { maxOf(lastC.endSec, it.startSec - MIN_TURN_GAP_SEC) }
                        ?: maxOf(lastC.endSec + 0.45, chainStart + 0.8)
                    val chainSpan = maxOf(0.45, chainEnd - chainStart)
                    if (chainAudio > chainSpan) {
                        chainRate = chainAudio / chainSpan
                    }
                }
            }

            val backlogDelay = maxOf(0.0, currentVideoSec - cue.startSec)
            val hasTightNext = nextCue != null && (nextCue.startSec - cue.endSec) <= 0.85
            val recRate = cue.recommendedRate.takeIf { it.isFinite() && it > 1.0f } ?: 1.0f
            val hasRecFloor = recRate > 1.0f && backlogDelay < 1.2

            val relRate: Double = if (
                audioDuration <= effectiveSlot + 0.12 &&
                chainRate <= 1.04 &&
                backlogDelay < 0.8 &&
                backlogQueueSize < 2 &&
                !hasRecFloor
            ) {
                1.0
            } else {
                var cap: Double
                var desired: Double
                if (backlogDelay < 0.8 && backlogQueueSize < 2) {
                    if (hasTightNext && (audioDuration > effectiveSlot + 0.05 || chainRate > 1.04)) {
                        cap = 1.42
                        desired = maxOf(audioDuration / effectiveSlot, chainRate)
                    } else {
                        cap = 1.16
                        desired = maxOf(audioDuration / (effectiveSlot + if (hasTightNext) 0.0 else 0.25), chainRate)
                    }
                } else if (backlogDelay < 2.2 && backlogQueueSize < 4) {
                    cap = 1.48
                    desired = maxOf(audioDuration / effectiveSlot, chainRate, 1.15)
                } else if (backlogDelay < 4.5 && backlogQueueSize < 6) {
                    cap = 1.53
                    desired = maxOf(audioDuration / effectiveSlot, chainRate, 1.24)
                } else {
                    cap = 1.58
                    desired = maxOf(audioDuration / effectiveSlot, chainRate, 1.32)
                }
                if (hasRecFloor) {
                    cap = maxOf(cap, minOf(1.58, recRate.toDouble()))
                    desired = maxOf(desired, recRate.toDouble())
                }
                minOf(cap, maxOf(1.0, desired))
            }
            return (relRate.toFloat() * baseVideoSpeed.coerceIn(0.75f, 1.6f)).coerceIn(0.8f, 1.75f)
        }

        internal fun shouldTreatAsSeekJump(
            rawSec: Double,
            lastRawSec: Double,
            mappedSec: Double,
            lastMappedSec: Double,
            hasHlsMap: Boolean,
        ): Boolean {
            if (kotlin.math.abs(rawSec - lastRawSec) <= 3.0) return false
            return !hasHlsMap || kotlin.math.abs(mappedSec - lastMappedSec) > 2.5
        }

        internal fun normalizeSubtitleForDedup(raw: String): String =
            raw.lowercase()
                .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()

        private val OCR_AD_BANNER_REGEX = Regex(
            """(?:cho\s+lần\s+nạp\s+đầu|lần\s+nạp\s+đầu\s+tiên|tích\s+lũy\s+h[ũủữ]|nổ\s+h[ũủ]|nhận\s+thưởng\s+tháng|thưởng\s+tháng\s+trọn\s+đời|hoàn\s+trả\s+\d+|nhà\s+cái|cược\s+ngay|tải\s+app\s+nhận|đăng\s+ký\s+tặng|\b999\s*tỷ\b|bộ\s+phim\s+này\s+do|tài\s+trợ\s+và\s+công\s+bố|sản\s+phẩm\s*:\s*nổ\s+hũ|game\s+bài.*bắn\s+cá|sòng\s+bài.*thể\s+thao|rút\s+tiền\s+24\s*[/!]\s*7|i999\.ai)""",
            RegexOption.IGNORE_CASE,
        )
        private val OCR_GARBLED_SYM_REGEX = Regex("""-[A-Za-z]{2,}\?!-|(?:--|\?!-)""")
        private val OCR_WORD_REGEX = Regex("""[\p{L}\p{N}]+""")
        private val OCR_COLLAPSE_WORDS = setOf(
            "thi", "the", "that", "chu", "chi", "hai", "hay", "ma", "la",
            "a", "o", "ha", "u", "oi", "nay", "vay", "toi", "minh", "co", "da", "do",
        )
        private val OCR_LEGIT_TRIPLE_WORDS = setOf("khong", "doi", "cho", "khoan", "dung", "thoi", "nao", "chay")

        private fun foldOcrAscii(raw: String): String {
            val nfd = Normalizer.normalize(raw.lowercase().replace('đ', 'd'), Normalizer.Form.NFD)
            return nfd.replace(Regex("""\p{Mn}"""), "").replace(Regex("""[^a-z0-9]"""), "")
        }

        internal fun isHallucinatedOcrText(raw: String): Boolean {
            val s = raw.replace(Regex("""\s+"""), " ").trim()
            if (s.isEmpty()) return false
            if (OCR_AD_BANNER_REGEX.containsMatchIn(s) || OCR_GARBLED_SYM_REGEX.containsMatchIn(s)) return true
            val words = OCR_WORD_REGEX.findAll(s.lowercase()).map { it.value }.toList()
            if (words.isEmpty()) return true
            val nonWordChars = s.count { !it.isLetterOrDigit() && !it.isWhitespace() }
            if (s.length >= 5 && (nonWordChars.toDouble() / s.length) > 0.35 && words.size <= 3) return true

            val wFold = words.map(::foldOcrAscii).filter { it.isNotEmpty() }
            if (wFold.isEmpty()) return true
            var adjDups = 0
            var consec = 1
            for (i in 1 until wFold.size) {
                if (wFold[i] == wFold[i - 1]) {
                    consec += 1
                    if (consec >= 3 && (wFold[i] !in OCR_LEGIT_TRIPLE_WORDS || consec >= 4)) return true
                    if (!(consec == 3 && wFold[i] in OCR_LEGIT_TRIPLE_WORDS)) {
                        adjDups += 1
                    }
                } else {
                    consec = 1
                }
            }
            if (adjDups >= 2) return true
            if (wFold.size >= 5 && (wFold.toSet().size.toDouble() / wFold.size) <= 0.45) return true
            if (wFold.size >= 3) {
                val collapseCnt = wFold.count { it in OCR_COLLAPSE_WORDS }
                if ((collapseCnt.toDouble() / wFold.size) >= 0.75 &&
                    (adjDups >= 1 || wFold.toSet().size <= maxOf(2, wFold.size / 2))
                ) {
                    return true
                }
            }
            return false
        }

        internal fun shouldHoldPlaybackForBuffer(
            dubEnabled: Boolean,
            hasSession: Boolean,
            isComplete: Boolean,
            isServerPreparing: Boolean,
            readyUntilSec: Double,
            effectiveSec: Double,
            cues: List<HsAiSubtitleCue>,
            hasCachedAudio: (HsAiSubtitleCue) -> Boolean,
            subVisible: Boolean = false,
            isConnecting: Boolean = false,
            isAwaitingSeek: Boolean = false,
        ): Boolean {
            if ((!dubEnabled && !subVisible) || (!hasSession && !isConnecting) || isComplete) return false
            if (isConnecting || !hasSession || isAwaitingSeek) return true
            if (!dubEnabled) {
                val hasUpcomingSub = cues.any { it.endSec > effectiveSec + 0.05 && it.startSec <= effectiveSec + 8.0 }
                return !hasUpcomingSub &&
                    (isServerPreparing || readyUntilSec < effectiveSec + 1.0) &&
                    readyUntilSec < effectiveSec + 4.5
            }

            val nextCue = cues.firstOrNull {
                it.endSec > effectiveSec + 0.05 &&
                    it.startSec <= effectiveSec + 8.0 &&
                    !it.silentCue
            }
            if (nextCue != null) {
                return !hasCachedAudio(nextCue)
            }

            return (isServerPreparing || readyUntilSec < effectiveSec + 1.0) &&
                readyUntilSec < effectiveSec + 4.5
        }

        internal fun mergeIncomingCuesInto(
            target: MutableList<HsAiSubtitleCue>,
            incoming: List<HsAiSubtitleCue>,
            playedCueKeys: MutableSet<String> = HashSet(),
        ) {
            if (incoming.isEmpty()) return
            for (nc in incoming) {
                val ncNorm = normalizeSubtitleForDedup(nc.textVi)
                val existingIdx = if (nc.cueId.isNotBlank()) {
                    val byId = target.indexOfFirst { it.cueId == nc.cueId }
                    if (byId >= 0) byId else target.indexOfFirst { old ->
                        val sameTiming = kotlin.math.abs(old.startSec - nc.startSec) < 0.25 &&
                            kotlin.math.abs(old.endSec - nc.endSec) < 0.45
                        val extendedBoundarySameText = ncNorm.isNotEmpty() &&
                            normalizeSubtitleForDedup(old.textVi) == ncNorm &&
                            (kotlin.math.abs(old.startSec - nc.startSec) < 0.35 ||
                                (minOf(old.endSec, nc.endSec) - maxOf(old.startSec, nc.startSec) > 0.25))
                        sameTiming || extendedBoundarySameText
                    }
                } else {
                    target.indexOfFirst { old ->
                        val sameTiming = kotlin.math.abs(old.startSec - nc.startSec) < 0.25 &&
                            kotlin.math.abs(old.endSec - nc.endSec) < 0.45
                        val extendedBoundarySameText = ncNorm.isNotEmpty() &&
                            normalizeSubtitleForDedup(old.textVi) == ncNorm &&
                            (kotlin.math.abs(old.startSec - nc.startSec) < 0.35 ||
                                (minOf(old.endSec, nc.endSec) - maxOf(old.startSec, nc.startSec) > 0.25))
                        sameTiming || extendedBoundarySameText
                    }
                }
                if (existingIdx >= 0) {
                    val old = target[existingIdx]
                    val wasPlayed = playedCueKeys.contains(companionCueIdentityKey(old))
                    val mergedCue = nc.copy(
                        startSec = minOf(old.startSec, nc.startSec),
                        endSec = maxOf(old.endSec, nc.endSec),
                        cueId = nc.cueId.ifBlank { old.cueId },
                        audioDurationSec = if (nc.audioDurationSec > 0.05) nc.audioDurationSec else old.audioDurationSec,
                        recommendedRate = if (nc.recommendedRate > 1.0f) nc.recommendedRate else old.recommendedRate,
                    )
                    target[existingIdx] = mergedCue
                    if (wasPlayed) {
                        playedCueKeys.add(companionCueIdentityKey(mergedCue))
                    }
                } else {
                    target += nc
                }
            }
            target.sortWith(compareBy<HsAiSubtitleCue> { it.startSec }.thenBy { it.endSec })
        }

        internal fun isDuplicateBackToBackCue(
            cue: HsAiSubtitleCue,
            lastSpokenAudioUrl: String?,
            lastSpokenNormText: String,
            lastSpokenEndSec: Double,
        ): Boolean {
            if (!cue.audioUrl.isNullOrBlank() && cue.audioUrl == lastSpokenAudioUrl) {
                return true
            }
            val norm = normalizeSubtitleForDedup(cue.textVi)
            return norm.isNotEmpty() &&
                norm == lastSpokenNormText &&
                cue.startSec <= lastSpokenEndSec + 1.5
        }
    }
}
