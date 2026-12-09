package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.providers.HsBuiltInProviderIdentity
import com.lagradost.cloudstream3.hs.skip.HsSkipSettingsRepository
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class HsAiNarrationController(
    context: Context,
    private val overlayView: HsAiOverlayView?,
    private val host: HostBridge,
) {
    interface HostBridge {
        fun currentPositionMs(): Long?
        fun durationMs(): Long?
        fun isPlaying(): Boolean
        fun playbackSpeed(): Float
        fun setPausedForBuffering(paused: Boolean)
        fun setVocalDucking(speechActive: Boolean, keepBgmSfx: Boolean, originalVolumeFraction: Float)
        fun currentStreamUrl(): String
        fun currentStreamHeaders(): Map<String, String>
        fun currentReferer(): String
        fun currentEpisode(): ResultEpisode?
        fun currentLoadResponse(): LoadResponse?
        fun availableSubtitles(): List<SubtitleData>
        fun isWebViewMode(): Boolean
        suspend fun webViewFetchText(url: String): String?
        suspend fun webViewFetchBytes(url: String): ByteArray?
        fun onActiveStateChanged(isActive: Boolean)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val dubAudioPlayer = HsDubAudioPlayer(appContext) { speaking ->
        mainHandler.post {
            val s = movieSettings
            host.setVocalDucking(
                speechActive = speaking && s.dubEnabled && !isPausedByBuffer,
                keepBgmSfx = s.keepBgmSfx,
                originalVolumeFraction = s.originalVolumeFraction,
            )
        }
    }

    private var currentMediaId: String = ""
    private var currentEpisodeToken: String = ""
    var movieSettings: HsAiMovieSettings = HsAiMovieSettings()
        private set

    private var hubConfig: HsAiHubConfig? = null
    private var session: HsAiSessionCreated? = null
    private var generation = 0
    private var sessionJob: Job? = null
    private var pollJob: Job? = null
    private var heartbeatJob: Job? = null

    private val cues = ArrayList<HsAiSubtitleCue>()
    private val audioFilesByKey = ConcurrentHashMap<String, File>()
    private val downloadingAudioKeys = Collections.synchronizedSet(HashSet<String>())
    private val uploadedBatchKeys = Collections.synchronizedSet(HashSet<String>())
    private var audioRelayStage1Uploaded = false
    private val uploadedAudioRelayWindows = Collections.synchronizedSet(HashSet<String>())
    private var submittedClientPlaylist = false

    private var readyUntilSec = 0.0
    private var isServerPreparing = false
    private var isComplete = false
    private var isPausedByBuffer = false
    private var lastCueSpokenKey: String? = null
    private var lastPositionSec = 0.0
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
            // Re-apply style and refresh source if stream URL changed after WebView intercept
            overlayView?.applyStyle(movieSettings.neonText, movieSettings.maskHardsubBox)
            return
        }
        stopSession(clearStatus = true)
        currentMediaId = mediaId
        currentEpisodeToken = epToken
        movieSettings = HsAiDubPreferences.loadForMovie(appContext, mediaId)
        overlayView?.applyStyle(movieSettings.neonText, movieSettings.maskHardsubBox)
        host.onActiveStateChanged(movieSettings.isActive)

        if (movieSettings.isActive) {
            startOrRestartSession(forceRefresh = false)
        }
    }

    fun onStreamUrlDiscoveredInWebView() {
        if (!movieSettings.isActive) return
        if (session == null && sessionJob?.isActive != true) {
            startOrRestartSession(forceRefresh = false)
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
            host.setVocalDucking(false, newSettings.keepBgmSfx, newSettings.originalVolumeFraction)
            resumeHostIfPausedByBuffer()
        } else {
            host.setVocalDucking(
                dubAudioPlayer.isSpeaking(),
                newSettings.keepBgmSfx,
                newSettings.originalVolumeFraction,
            )
        }

        if (!newSettings.subVisible) {
            overlayView?.setSubtitleText("")
        }

        val voiceChanged = prev.voiceId != newSettings.voiceId
        val sourceChanged = prev.sourceMode != newSettings.sourceMode ||
            prev.selectedTrackUrl != newSettings.selectedTrackUrl ||
            prev.customFileUri != newSettings.customFileUri
        val becameActive = !prev.isActive && newSettings.isActive

        if (becameActive || restartSession || forceRefresh || sourceChanged) {
            startOrRestartSession(forceRefresh = forceRefresh)
        } else if (voiceChanged) {
            lastCueSpokenKey = null
            dubAudioPlayer.stop(clearActiveCue = true)
            audioFilesByKey.clear()
            downloadingAudioKeys.clear()
            readyUntilSec = 0.0
            triggerPollNow(priority = 1)
        }
    }

    fun startOrRestartSession(forceRefresh: Boolean = false) {
        if (!movieSettings.isActive) return
        val myGen = ++generation
        val previousSession = session
        session = null
        sessionJob?.cancel()
        pollJob?.cancel()
        heartbeatJob?.cancel()
        dubAudioPlayer.stop(clearActiveCue = true)
        cues.clear()
        audioFilesByKey.clear()
        downloadingAudioKeys.clear()
        uploadedBatchKeys.clear()
        uploadedAudioRelayWindows.clear()
        audioRelayStage1Uploaded = false
        submittedClientPlaylist = false
        readyUntilSec = 0.0
        isServerPreparing = true
        isComplete = false
        lastCueSpokenKey = null
        lastRenderedSubtitle = ""
        pollFailureCount = 0

        if (previousSession != null) {
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            scope.launch(Dispatchers.IO) {
                HsAiDubApiClient.cancelSession(serverUrl, previousSession.sessionId, previousSession.token)
            }
        }

        startTickLoop()
        overlayView?.showStatus("⏳ Đang kết nối Suri AI (${HsAiDubPreferences.DEFAULT_SERVER_URL.substringAfter("://").substringBefore('.')})...")

        sessionJob = scope.launch {
            try {
                val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
                if (hubConfig == null) {
                    hubConfig = HsAiDubApiClient.getConfig(serverUrl)
                }
                if (!isActive || myGen != generation || !movieSettings.isActive) return@launch

                val identity = buildIdentityPayload()
                val rawStreamUrl = host.currentStreamUrl()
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
                            overlayView?.showStatus("⚠️ Hãy chọn file phụ đề (.srt / .vtt / .ass) trong bảng Suri AI", 4000L)
                            return@launch
                        }
                        overlayView?.showStatus("📂 Đang đọc file phụ đề...")
                        val parsed = HsAiSubtitleParser.loadFromUri(appContext, fileUri)
                        if (parsed.isEmpty()) {
                            overlayView?.showStatus("⚠️ Không đọc được câu thoại từ file đã chọn", 4000L)
                            return@launch
                        }
                        inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                    }

                    HsAiSourceMode.SUB -> {
                        val target = pickTargetSubtitle(subs, movieSettings.selectedTrackUrl)
                        if (target == null) {
                            overlayView?.showStatus("⚠️ Nguồn phim này chưa có phụ đề rời", 3500L)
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
                            overlayView?.showStatus("👁️ Đang nạp danh sách phân đoạn HLS để quét Vietsub...")
                            val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                                m3u8Url = rawStreamUrl,
                                referer = referer,
                                headers = streamHeaders,
                                webViewTextFetcher = if (host.isWebViewMode()) host::webViewFetchText else null,
                            )
                            if (resolved != null) {
                                hlsPlaylistUrl = resolved.playlistUrl
                                hlsPlaylistText = resolved.playlistText
                                resolvedVideoUrl = resolved.playlistUrl
                                forceClientHlsRelay = true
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
                                resolvedVideoUrl = resolved.playlistUrl
                                forceClientHlsRelay = true
                            }
                        }
                    }

                    HsAiSourceMode.AUTO -> {
                        val autoSub = pickTargetSubtitle(subs, movieSettings.selectedTrackUrl)
                        if (autoSub != null) {
                            overlayView?.showStatus("📝 Đang nạp phụ đề gốc để dịch...")
                            val parsed = resolveSubtitleCues(autoSub)
                            if (parsed.isNotEmpty()) {
                                inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                            } else {
                                subtitleUrl = autoSub.url
                            }
                        } else if (rawStreamUrl.isM3u8Url()) {
                            enableAsr = true
                            overlayView?.showStatus("👁️ Đang quét luồng phim & tách Vietsub AI...")
                            val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                                m3u8Url = rawStreamUrl,
                                referer = referer,
                                headers = streamHeaders,
                                webViewTextFetcher = if (host.isWebViewMode()) host::webViewFetchText else null,
                            )
                            if (resolved != null) {
                                hlsPlaylistUrl = resolved.playlistUrl
                                hlsPlaylistText = resolved.playlistText
                                resolvedVideoUrl = resolved.playlistUrl
                                forceClientHlsRelay = true
                            }
                        } else {
                            enableAsr = true
                            chosenMode = HsAiSourceMode.AUDIO
                            overlayView?.showStatus("🎙️ Đang chuẩn bị AI nghe lời thoại...")
                        }
                    }
                }

                if (!isActive || myGen != generation || !movieSettings.isActive) return@launch

                val initPosSec = maxOf(0.0, (host.currentPositionMs() ?: 0L) / 1000.0)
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
                    .put("maleVoice", hubConfig?.multiMaleVoice.orEmpty())
                    .put("femaleVoice", hubConfig?.multiFemaleVoice.orEmpty())
                    .put("enableAsr", enableAsr)
                    .put("duration", durSec)
                    .put("initialFrom", initPosSec)
                if (forceRefresh) payload.put("forceRefresh", true)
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
                    overlayView?.showStatus("⚠️ Không kết nối được Server Hugging Face. Kiểm tra mạng hoặc URL server!", 5000L)
                    resumeHostIfPausedByBuffer()
                    return@launch
                }

                session = created
                created.hlsRelay?.let { pumpHlsRelayAsync(created, it, myGen) }
                created.audioRelay?.let { pumpAudioRelayAsync(created, it, myGen) }

                startPollingLoop(myGen)
                startHeartbeatLoop(myGen)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "startOrRestartSession error", t)
                if (myGen == generation) {
                    overlayView?.showStatus("⚠️ Lỗi AI: ${t.message ?: "Không xác định"}", 4500L)
                    resumeHostIfPausedByBuffer()
                }
            }
        }
    }

    private fun triggerPollNow(priority: Int) {
        val currentGen = generation
        pollJob?.cancel()
        startPollingLoop(currentGen, initialPriority = priority)
    }

    private fun startPollingLoop(targetGen: Int, initialPriority: Int = 1) {
        pollJob = scope.launch {
            var nextPriority = initialPriority
            while (isActive && targetGen == generation && movieSettings.isActive) {
                val activeSession = session ?: break
                val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
                val posSec = maxOf(0.0, (host.currentPositionMs() ?: 0L) / 1000.0)
                val fromSec = maxOf(0.0, posSec - 0.5)
                val resp = HsAiDubApiClient.getSegments(
                    serverUrl = serverUrl,
                    sessionId = activeSession.sessionId,
                    token = activeSession.token,
                    fromSec = fromSec,
                    voiceId = effectiveVoiceId(),
                    maleVoice = hubConfig?.multiMaleVoice.orEmpty(),
                    femaleVoice = hubConfig?.multiFemaleVoice.orEmpty(),
                    targetSeconds = 120.0,
                    includeAudio = movieSettings.dubEnabled,
                    priority = nextPriority,
                )
                if (!isActive || targetGen != generation || !movieSettings.isActive) break

                if (resp == null) {
                    pollFailureCount += 1
                    if (pollFailureCount >= 3) {
                        overlayView?.showStatus("⏳ Mất kết nối tạm thời tới HF Space, đang thử lại...", 3000L)
                        resumeHostIfPausedByBuffer()
                    }
                    delay(1500L)
                    continue
                }
                pollFailureCount = 0

                if (resp.preparationError.isNotBlank() && cues.isEmpty()) {
                    overlayView?.showStatus("⚠️ ${resp.preparationError}", 5000L)
                    resumeHostIfPausedByBuffer()
                    delay(3000L)
                    continue
                }

                mergeIncomingCues(resp.subtitles)
                readyUntilSec = resp.readyUntil
                isServerPreparing = resp.preparing
                isComplete = resp.complete

                resp.hlsRelay?.let { pumpHlsRelayAsync(activeSession, it, targetGen) }
                resp.audioRelay?.let { pumpAudioRelayAsync(activeSession, it, targetGen) }

                if (movieSettings.dubEnabled) {
                    prefetchUpcomingAudio(resp.subtitles, posSec, targetGen)
                }

                if (resp.complete && cues.all { !movieSettings.dubEnabled || it.silentCue || audioFilesByKey.containsKey(audioCacheKey(it)) }) {
                    nextPriority = 2
                }

                val delayMs = if (resp.preparing || resp.hlsRelay != null || resp.audioRelay != null) {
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
    ) {
        scope.launch {
            if (targetGen != generation || !movieSettings.isActive) return@launch
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            if (instruction.mode == "playlist" && !submittedClientPlaylist && instruction.m3u8Url.isNotBlank()) {
                submittedClientPlaylist = true
                val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                    m3u8Url = instruction.m3u8Url,
                    referer = instruction.referer.ifBlank { host.currentReferer() },
                    headers = host.currentStreamHeaders(),
                    webViewTextFetcher = if (host.isWebViewMode()) host::webViewFetchText else null,
                )
                if (resolved != null && targetGen == generation) {
                    val followUp = HsAiDubApiClient.submitHlsPlaylist(
                        serverUrl = serverUrl,
                        sessionId = activeSession.sessionId,
                        token = activeSession.token,
                        playlistUrl = resolved.playlistUrl,
                        playlistText = resolved.playlistText,
                    )
                    if (followUp != null) {
                        pumpHlsRelayAsync(activeSession, followUp, targetGen)
                    }
                }
                return@launch
            }

            if (instruction.mode == "segments" && instruction.batches.isNotEmpty()) {
                for (batch in instruction.batches) {
                    if (targetGen != generation || !movieSettings.isActive) break
                    if (!uploadedBatchKeys.add(batch.batchKey)) continue
                    val bytes = HsAiHlsRelayHelper.fetchAndNormalizeRelayBatch(
                        batch = batch,
                        defaultHeaders = host.currentStreamHeaders(),
                        webViewBytesFetcher = if (host.isWebViewMode()) host::webViewFetchBytes else null,
                    )
                    if (bytes == null || bytes.isEmpty()) {
                        uploadedBatchKeys.remove(batch.batchKey)
                        continue
                    }
                    if (targetGen != generation || !movieSettings.isActive) break
                    val nextRelay = HsAiDubApiClient.uploadHlsBatch(
                        serverUrl = serverUrl,
                        sessionId = activeSession.sessionId,
                        token = activeSession.token,
                        batchKey = batch.batchKey,
                        buffer = bytes,
                    )
                    if (nextRelay != null) {
                        pumpHlsRelayAsync(activeSession, nextRelay, targetGen)
                    }
                }
            }
        }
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
        val upcoming = incoming.filter {
            it.endSec > currentSec - 0.5 &&
                it.audioReady &&
                !it.silentCue &&
                !it.audioUrl.isNullOrBlank()
        }.take(6)

        for (cue in upcoming) {
            val key = audioCacheKey(cue)
            if (audioFilesByKey.containsKey(key) || !downloadingAudioKeys.add(key)) continue
            val url = cue.audioUrl ?: continue
            scope.launch {
                try {
                    val file = HsAiDubApiClient.fetchCachedAudioFile(appContext, serverUrl, url)
                    if (file != null && targetGen == generation) {
                        audioFilesByKey[key] = file
                    }
                } finally {
                    downloadingAudioKeys.remove(key)
                }
            }
        }
    }

    private fun mergeIncomingCues(incoming: List<HsAiSubtitleCue>) {
        if (incoming.isEmpty()) return
        for (nc in incoming) {
            val existingIdx = cues.indexOfFirst {
                it.index == nc.index ||
                    (kotlin.math.abs(it.startSec - nc.startSec) < 0.15 && kotlin.math.abs(it.endSec - nc.endSec) < 0.35)
            }
            if (existingIdx >= 0) {
                cues[existingIdx] = nc
            } else {
                cues += nc
            }
        }
        cues.sortWith(compareBy<HsAiSubtitleCue> { it.startSec }.thenBy { it.endSec })
    }

    private fun onPlaybackTick() {
        val settings = movieSettings
        if (!settings.isActive) return

        val posMs = host.currentPositionMs() ?: return
        val hostPlaying = host.isPlaying()
        val rawSec = posMs / 1000.0
        val effectiveSec = rawSec - (settings.syncDelayMs / 1000.0)

        // Detect seek jump
        if (kotlin.math.abs(rawSec - lastPositionSec) > 3.0) {
            dubAudioPlayer.stop(clearActiveCue = true)
            lastCueSpokenKey = null
            if (session != null && (readyUntilSec < effectiveSec || rawSec < lastPositionSec - 3.0)) {
                triggerPollNow(priority = 1)
            }
        }
        lastPositionSec = rawSec

        // 1. Update Subtitle Overlay
        val activeCue = cues.firstOrNull { effectiveSec >= it.startSec - 0.04 && effectiveSec <= it.endSec + 0.08 }
        if (settings.subVisible) {
            val nextText = activeCue?.textVi.orEmpty()
            if (nextText != lastRenderedSubtitle) {
                lastRenderedSubtitle = nextText
                overlayView?.setSubtitleText(nextText)
            }
        } else if (lastRenderedSubtitle.isNotEmpty()) {
            lastRenderedSubtitle = ""
            overlayView?.setSubtitleText("")
        }

        // 2. Smart Startup / Seek Buffer Management
        val needsBufferHold = settings.dubEnabled &&
            session != null &&
            !isComplete &&
            (isServerPreparing || readyUntilSec < effectiveSec + 0.4) &&
            cues.none {
                it.endSec > effectiveSec + 0.1 &&
                    it.startSec <= effectiveSec + 8.0 &&
                    (it.silentCue || audioFilesByKey.containsKey(audioCacheKey(it)))
            } &&
            cues.none { it.startSec > effectiveSec + 5.0 && readyUntilSec >= effectiveSec + 2.0 }

        if (needsBufferHold) {
            if (hostPlaying && !isPausedByBuffer) {
                isPausedByBuffer = true
                host.setPausedForBuffering(true)
                dubAudioPlayer.pause()
                host.setVocalDucking(false, settings.keepBgmSfx, settings.originalVolumeFraction)
            }
            overlayView?.showStatus("⏳ Đang chuẩn bị Vietsub & Thuyết minh AI...")
            return
        } else {
            if (isPausedByBuffer) {
                resumeHostIfPausedByBuffer()
                overlayView?.showStatus("✅ Đã sẵn sàng thuyết minh AI!", autoHideMs = 2000L)
            } else if (!isServerPreparing && session != null && cues.isNotEmpty()) {
                // Hide startup status pill once cues are flowing
                overlayView?.showStatus("", autoHideMs = 0L)
            }
        }

        // 3. Synchronized Dub Voice Playback
        if (!settings.dubEnabled) return

        if (!hostPlaying) {
            if (dubAudioPlayer.isSpeaking()) {
                dubAudioPlayer.pause()
                host.setVocalDucking(false, settings.keepBgmSfx, settings.originalVolumeFraction)
            }
            return
        }

        if (activeCue != null && !activeCue.silentCue) {
            val cueKey = audioCacheKey(activeCue)
            if (cueKey != lastCueSpokenKey && effectiveSec <= activeCue.endSec - 0.12) {
                val cachedFile = audioFilesByKey[cueKey]
                if (cachedFile != null) {
                    val idx = cues.indexOf(activeCue)
                    val nextStart = if (idx >= 0 && idx + 1 < cues.size) cues[idx + 1].startSec else null
                    lastCueSpokenKey = cueKey
                    dubAudioPlayer.playCue(
                        file = cachedFile,
                        cue = activeCue,
                        currentVideoSec = effectiveSec,
                        nextCueStartSec = nextStart,
                        baseVideoSpeed = host.playbackSpeed(),
                    )
                }
            }
        }
    }

    private fun resumeHostIfPausedByBuffer() {
        if (!isPausedByBuffer) return
        isPausedByBuffer = false
        host.setPausedForBuffering(false)
    }

    private fun startTickLoop() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.post(tickRunnable)
    }

    fun onHostPaused() {
        dubAudioPlayer.pause()
        host.setVocalDucking(false, movieSettings.keepBgmSfx, movieSettings.originalVolumeFraction)
    }

    fun stopSession(clearStatus: Boolean = true) {
        generation += 1
        mainHandler.removeCallbacks(tickRunnable)
        sessionJob?.cancel()
        pollJob?.cancel()
        heartbeatJob?.cancel()
        dubAudioPlayer.stop(clearActiveCue = true)
        host.setVocalDucking(false, movieSettings.keepBgmSfx, movieSettings.originalVolumeFraction)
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
        audioFilesByKey.clear()
        downloadingAudioKeys.clear()
        lastRenderedSubtitle = ""
        if (clearStatus) overlayView?.clearAll() else overlayView?.setSubtitleText("")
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

    private fun audioCacheKey(cue: HsAiSubtitleCue): String =
        "${cue.index}:${cue.voiceId}:${cue.audioUrl.orEmpty()}"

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
    }
}

