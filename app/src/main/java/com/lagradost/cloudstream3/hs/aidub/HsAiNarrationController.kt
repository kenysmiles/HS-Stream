package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.hs.HsDeviceProfile
import com.lagradost.cloudstream3.hs.providers.HsBuiltInProviderIdentity
import com.lagradost.cloudstream3.hs.providers.KKPhimHlsSanitizer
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    internal enum class PrewarmAllowance {
        NONE,
        STAGE1_HEAD,
        STAGE2_FULL,
    }

    data class NextEpisodeCandidate(
        val episode: ResultEpisode,
        val loadResponse: LoadResponse?,
        val streamUrl: String,
        val referer: String,
        val streamHeaders: Map<String, String> = emptyMap(),
        val subtitles: List<SubtitleData> = emptyList(),
    )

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
        fun currentPreloadedHlsPlaylistText(): String = ""
        fun currentStreamHeaders(): Map<String, String>
        fun currentReferer(): String
        fun currentEpisode(): ResultEpisode?
        fun currentLoadResponse(): LoadResponse?
        fun availableSubtitles(): List<SubtitleData>
        fun isWebViewMode(): Boolean
        fun isSettingsDialogOpen(): Boolean = false
        suspend fun webViewFetchText(url: String): String?
        suspend fun webViewFetchBytes(url: String): ByteArray?
        suspend fun resolveNextEpisodeCandidate(): NextEpisodeCandidate? = null
        fun onActiveStateChanged(isActive: Boolean)
    }

    private val appContext = context.applicationContext
    private val lowResourceDevice = HsDeviceProfile.isLowResourceDevice(appContext)
    private val tickIntervalMs = TICK_INTERVAL_MS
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
    @Volatile
    private var sessionSyncRev: Long = 0L
    @Volatile
    private var sessionSyncEpoch: String = ""
    @Volatile
    private var sessionKnownUntil: Double = 0.0
    @Volatile
    private var pendingOcrRescan: Boolean = false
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
    private val audioFetchFailCounts = ConcurrentHashMap<String, Int>()
    private val failedAudioKeys: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val downloadingAudioKeys = Collections.synchronizedSet(HashSet<String>())
    private val pendingAudioPrefetchCues = LinkedHashMap<String, HsAiSubtitleCue>()
    private val uploadedBatchKeys = Collections.synchronizedSet(HashSet<String>())
    private val pendingHlsRelayBatches = ArrayList<HsAiRelayBatch>()
    @Volatile
    private var inFlightHlsRelayKey: String? = null
    private var hlsRelayPumpJob: Job? = null
    private val pollWakeupSignal = Channel<Unit>(Channel.CONFLATED)
    private var audioRelayStage1Uploaded = false
    private val uploadedAudioRelayWindows = Collections.synchronizedSet(HashSet<String>())
    private var submittedClientPlaylist = false
    private val playedCueKeys = HashSet<String>()

    private var readyUntilSec = 0.0
    @Volatile
    private var sessionDurationSec = 0.0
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
    private var lastAppliedCueSpeed: Float = 0f
    private var lastSpokenAudioUrl: String? = null
    private var lastSpokenNormText: String = ""
    private var lastSpokenEndSec: Double = -1.0
    private var lastPositionSec = 0.0
    private var lastMappedPositionSec = 0.0
    private var lastRenderedSubtitle = ""
    private var pollFailureCount = 0
    private var lastSessionAutoRecoverMs: Long = 0L
    private var sessionAutoRecoverStreak: Int = 0

    private enum class PrewarmLifecycleState {
        IDLE,
        RESOLVING,
        STAGE1_ACTIVE,
        STAGE1_HOLDING,
        STAGE2_ACTIVE,
        COMPLETE,
        FAILED,
    }

    private var prewarmGeneration = 0
    private var prewarmState = PrewarmLifecycleState.IDLE
    private var prewarmCandidate: NextEpisodeCandidate? = null
    private var prewarmEpisodeToken: String = ""
    private var prewarmSession: HsAiSessionCreated? = null
    private var prewarmVoiceId: String = ""
    private var prewarmEmotionMode: String = ""
    private var prewarmJob: Job? = null
    private var prewarmAttemptedForEpToken: String = ""
    private var prewarmNoNextEp = false
    private var prewarmStage1Ready = false
    private var prewarmComplete = false
    private var prewarmPreparing = false
    private var prewarmReadyUntilSec = 0.0
    private val prewarmCoveredRanges = ArrayList<DoubleArray>()
    private val prewarmCues = ArrayList<HsAiSubtitleCue>()
    private val prewarmAudioFilesByKey = ConcurrentHashMap<String, File>()
    private val prewarmDownloadingAudioKeys = Collections.synchronizedSet(HashSet<String>())
    private var prewarmPlaylistText: String? = null
    private var prewarmPlaylistUrl: String? = null
    private var prewarmSubmittedPlaylist = false
    private val prewarmUploadedBatchKeys = Collections.synchronizedSet(HashSet<String>())
    private val prewarmUploadedAudioRelayWindows = Collections.synchronizedSet(HashSet<String>())
    private var prewarmAudioRelayStage1Uploaded = false
    private val prewarmPrefetchJobs = Collections.synchronizedSet(HashSet<Job>())
    private val prewarmHlsRelayJobs = Collections.synchronizedSet(HashSet<Job>())

    private val tickRunnable = object : Runnable {
        override fun run() {
            onPlaybackTick()
            if (movieSettings.isActive) {
                mainHandler.postDelayed(this, tickIntervalMs)
            }
        }
    }

    fun getSingleVoiceChoices(): List<HsAiVoiceOption> =
        (hubConfig?.voices?.takeIf { it.isNotEmpty() } ?: HsAiDefaultVoices.builtinList)
            .filterNot { it.id.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true) }

    fun getVoiceChoices(): List<HsAiVoiceOption> =
        listOf(HsAiDefaultVoices.autoMultiOption) + getSingleVoiceChoices()

    fun effectiveMultiVoicePair(settings: HsAiMovieSettings = movieSettings): Pair<String, String> {
        val choices = getSingleVoiceChoices()
        val ids = choices.map { it.id }.toSet()
        val maleId = listOf(settings.multiMaleVoice, hubConfig?.multiMaleVoice.orEmpty())
            .firstOrNull { it.isNotBlank() && it in ids }
            ?: choices.firstOrNull { it.gender.equals("male", ignoreCase = true) }?.id
            ?: choices.firstOrNull()?.id
            ?: "anhkhoi"
        val femaleId = listOf(settings.multiFemaleVoice, hubConfig?.multiFemaleVoice.orEmpty())
            .firstOrNull { it.isNotBlank() && it in ids }
            ?: choices.firstOrNull { it.id != maleId && it.gender.equals("female", ignoreCase = true) }?.id
            ?: choices.firstOrNull { it.id != maleId }?.id
            ?: choices.firstOrNull()?.id
            ?: "ngochuyen"
        return maleId to femaleId
    }

    private fun applyFetchedHubConfig(fetched: HsAiHubConfig?) {
        if (fetched == null) return
        hubConfig = fetched
        HsAiDubPreferences.setDefaultVoiceId(appContext, fetched.defaultVoiceId)
    }

    fun effectiveVoiceId(): String {
        val raw = HsAiDubPreferences.effectiveVoiceId(appContext, movieSettings)
        if (raw.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true)) {
            return HsAiDefaultVoices.AUTO_MULTI_VOICE_ID
        }
        val choices = hubConfig?.voices?.takeIf { it.isNotEmpty() } ?: return raw
        if (choices.any { it.id == raw }) return raw
        val hubDef = hubConfig?.defaultVoiceId.orEmpty()
        return choices.firstOrNull { it.id == hubDef }?.id ?: choices.first().id
    }

    fun currentMediaId(): String = currentMediaId

    fun prefetchConfigAsync() {
        scope.launch {
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            applyFetchedHubConfig(HsAiDubApiClient.getConfig(serverUrl))
        }
    }

    fun onMediaLoaded(episode: ResultEpisode?, fallbackUrl: String) {
        val mediaId = resolveMediaId(episode, fallbackUrl)
        val epToken = "${mediaId}|${episode?.id ?: 0}|$fallbackUrl"
        if (epToken == currentEpisodeToken && movieSettings.isActive) {
            overlayView?.applyStyle(
                movieSettings.neonText,
                movieSettings.maskHardsubBox,
                movieSettings.subFontScalePercent,
                movieSettings.subBottomPercent,
                movieSettings.subBgOpacityPercent,
            )
            applyConfiguredOriginalVolume()
            return
        }
        val loadedSettings = HsAiDubSettingsRepository.loadAndSync(appContext, mediaId) { cloudSettings ->
            if (currentMediaId != mediaId || host.isSettingsDialogOpen()) return@loadAndSync
            val cur = movieSettings
            val changed = cloudSettings.dubEnabled != cur.dubEnabled ||
                cloudSettings.subVisible != cur.subVisible ||
                cloudSettings.voiceId != cur.voiceId ||
                cloudSettings.multiMaleVoice != cur.multiMaleVoice ||
                cloudSettings.multiFemaleVoice != cur.multiFemaleVoice ||
                cloudSettings.emotionMode != cur.emotionMode ||
                cloudSettings.sourceMode != cur.sourceMode ||
                cloudSettings.ocrRegionMode != cur.ocrRegionMode ||
                cloudSettings.duckingEnabled != cur.duckingEnabled ||
                cloudSettings.originalVolumePercent != cur.originalVolumePercent ||
                cloudSettings.voiceSpeedPercent != cur.voiceSpeedPercent ||
                cloudSettings.neonText != cur.neonText ||
                cloudSettings.maskHardsubBox != cur.maskHardsubBox ||
                cloudSettings.syncDelayMs != cur.syncDelayMs
            if (changed) {
                updateSettings(cloudSettings, skipCloudPush = true)
            } else if (cloudSettings.updatedAtMs > cur.updatedAtMs) {
                movieSettings = cur.copy(updatedAtMs = cloudSettings.updatedAtMs)
            }
        }
        val expectedPrewarmVoice = HsAiDubPreferences.effectiveVoiceId(appContext, loadedSettings)
        val candEp = prewarmCandidate?.episode
        val matchesPrewarmEpisode = prewarmSession != null && (
            (episode != null && episode.id != 0 && candEp != null && episode.id == candEp.id) ||
                (prewarmEpisodeToken.isNotBlank() && prewarmEpisodeToken == epToken)
            )
        val matchesPrewarmSettings = loadedSettings.isActive &&
            expectedPrewarmVoice == prewarmVoiceId &&
            loadedSettings.emotionMode.wireValue == prewarmEmotionMode &&
            loadedSettings.sourceMode != HsAiSourceMode.FILE
        if (matchesPrewarmEpisode && matchesPrewarmSettings) {
            promotePrewarmToForeground(episode, fallbackUrl, mediaId, epToken, loadedSettings)
            return
        }

        stopSession(clearStatus = true)
        currentMediaId = mediaId
        currentEpisodeToken = epToken
        autoRecoveredPoisonedCache = false
        forceBottomOcrRecovery = false
        movieSettings = loadedSettings
        overlayView?.applyStyle(
            movieSettings.neonText,
            movieSettings.maskHardsubBox,
            movieSettings.subFontScalePercent,
            movieSettings.subBottomPercent,
            movieSettings.subBgOpacityPercent,
        )
        host.onActiveStateChanged(movieSettings.isActive)
        applyConfiguredOriginalVolume()

        if (movieSettings.isActive) {
            startOrRestartSession(forceRefresh = false)
        }
    }

    fun onStreamUrlDiscoveredInWebView() {
        if (!movieSettings.isActive) return
        val discoveredUrl = host.currentStreamUrl().trim()
        val preloadedText = host.currentPreloadedHlsPlaylistText().trim()
        if (discoveredUrl.isBlank() && preloadedText.isBlank()) return
        val alreadyTargetingUrl = discoveredUrl.isNotBlank() && (
            discoveredUrl == sessionStartedStreamUrl ||
                discoveredUrl == sessionAttemptedStreamUrl ||
                discoveredUrl == sessionResolvedStreamUrl
            )
        val hasPreloadedUpgrade = preloadedText.isNotBlank() &&
            session?.hlsRelay == null &&
            cues.isEmpty()
        val isConnecting = sessionJob?.isActive == true
        val shouldStartRealSession = when {
            waitingForWebViewStream -> true
            hasPreloadedUpgrade -> !isConnecting || (sessionAttemptedStreamUrl.isBlank() && discoveredUrl.isNotBlank())
            session == null && !isConnecting -> true
            isConnecting -> !alreadyTargetingUrl && sessionAttemptedStreamUrl.isNotBlank()
            sessionStartedStreamUrl.isBlank() && session?.hlsRelay == null -> true
            else -> !alreadyTargetingUrl
        }
        if (shouldStartRealSession) {
            startOrRestartSession(forceRefresh = false)
        }
    }

    private fun preparePreloadedWebViewPlaylist(rawText: String, baseUrl: String): String {
        val clean = rawText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!clean.startsWith("#EXTM3U") || !clean.contains("#EXTINF:")) return ""
        val sanitized = KKPhimHlsSanitizer.sanitizePlaylist(clean, baseUrl)
        return if (baseUrl.startsWith("http://", true) || baseUrl.startsWith("https://", true)) {
            HsAiHlsRelayHelper.absolutizeMediaPlaylist(sanitized, baseUrl)
        } else {
            sanitized
        }
    }

    fun previewOriginalVolume(duckingEnabled: Boolean, volumePercent: Int) {
        val clamped = (volumePercent.coerceIn(0, 100)) / 100f
        if (movieSettings.dubEnabled && duckingEnabled) {
            host.setOriginalVideoVolume(true, clamped)
        } else {
            host.setOriginalVideoVolume(false, 1.0f)
        }
    }

    fun previewVoiceSpeed(speedPercent: Int) {
        val mult = HsAiDubPreferences.sanitizeVoiceSpeedPercent(speedPercent) / 100f
        val hostSpd = host.playbackSpeed().coerceIn(0.75f, 1.6f)
        dubAudioPlayer.updatePlaybackSpeed(mult * hostSpd)
    }

    fun enqueueFullEpisodePredub(
        workingSettings: HsAiMovieSettings,
        onResult: (Boolean, String) -> Unit,
    ) {
        scope.launch {
            try {
                val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
                val identity = buildIdentityPayload()
                val rawStreamUrl = host.currentStreamUrl().trim()
                val referer = host.currentReferer()
                val streamHeaders = host.currentStreamHeaders()
                val subs = host.availableSubtitles()

                var inlineCuesJson: JSONArray? = null
                var hlsPlaylistUrl = ""
                var hlsPlaylistText = ""
                var resolvedVideoUrl = rawStreamUrl

                val preloadedRaw = if (host.isWebViewMode()) host.currentPreloadedHlsPlaylistText().trim() else ""
                val preloadedSanitized = if (preloadedRaw.isNotBlank()) {
                    preparePreloadedWebViewPlaylist(preloadedRaw, rawStreamUrl.ifBlank { referer })
                } else {
                    ""
                }

                when (workingSettings.sourceMode) {
                    HsAiSourceMode.FILE -> {
                        if (workingSettings.customFileUri.isNotBlank()) {
                            val parsed = HsAiSubtitleParser.loadFromUri(appContext, workingSettings.customFileUri)
                            if (parsed.isNotEmpty()) {
                                inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                            }
                        }
                    }

                    HsAiSourceMode.SUB -> {
                        val target = pickTargetSubtitle(subs, workingSettings.selectedTrackUrl)
                        if (target != null) {
                            val parsed = resolveSubtitleCues(target)
                            if (parsed.isNotEmpty()) {
                                inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                            }
                        }
                    }

                    else -> {
                        if (preloadedSanitized.isNotBlank()) {
                            hlsPlaylistUrl = rawStreamUrl.ifBlank { referer }
                            hlsPlaylistText = preloadedSanitized
                            resolvedVideoUrl = hlsPlaylistUrl
                        } else if (rawStreamUrl.isM3u8Url()) {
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
                            }
                        }
                    }
                }

                if (hlsPlaylistText.isBlank() && resolvedVideoUrl.isBlank() && inlineCuesJson == null) {
                    mainHandler.post {
                        onResult(false, "Hãy đợi video phát 1–2 giây để bắt luồng rồi bấm lại nhé!")
                    }
                    return@launch
                }

                val effVoice = HsAiDubPreferences.effectiveVoiceId(appContext, workingSettings)
                val pair = effectiveMultiVoicePair(workingSettings)
                val payload = JSONObject()
                    .put("bvid", identity.bvid)
                    .put("cid", identity.cid)
                    .put("page", identity.page)
                    .put("platform", identity.platform)
                    .put("title", identity.title)
                    .put("epLabel", "Tập ${identity.page}")
                    .put("pageUrl", referer.ifBlank { rawStreamUrl })
                    .put("videoUrl", resolvedVideoUrl)
                    .put("streamReferer", referer)
                    .put("sourceMode", workingSettings.sourceMode.wireValue)
                    .put("voiceId", effVoice)
                    .put("multiMaleVoice", pair.first)
                    .put("multiFemaleVoice", pair.second)
                if (hlsPlaylistUrl.isNotBlank() && hlsPlaylistText.isNotBlank()) {
                    payload.put("hlsPlaylistUrl", hlsPlaylistUrl)
                    payload.put("hlsPlaylistText", hlsPlaylistText)
                }
                if (inlineCuesJson != null) {
                    payload.put("inlineCues", inlineCuesJson)
                }

                val (created, errMsg) = HsAiDubApiClient.enqueueClientPredub(serverUrl, payload)
                if (created != null) {
                    HsAiPredubBackgroundBooster.startMonitoring(
                        appContext = appContext,
                        serverUrl = serverUrl,
                        created = created,
                        defaultHeaders = streamHeaders,
                        defaultReferer = referer,
                    )
                    mainHandler.post {
                        overlayView?.showStatus("Đã xếp hàng đúc sẵn trọn tập 0s trên Server!", 4500L)
                        onResult(true, "Đã gửi lên Server đúc sẵn 0s! Thoát ra ngoài Server vẫn chạy tiếp.")
                    }
                } else {
                    mainHandler.post {
                        onResult(false, errMsg.ifBlank { "Không gửi được yêu cầu đúc sẵn lên Server." })
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                mainHandler.post {
                    onResult(false, t.message ?: "Lỗi gửi yêu cầu đúc sẵn 0s")
                }
            }
        }
    }

    private fun applyConfiguredOriginalVolume() {
        val s = movieSettings
        val shouldApply = s.dubEnabled && s.duckingEnabled
        mainHandler.post {
            host.setOriginalVideoVolume(
                duckActive = shouldApply,
                originalVolumeFraction = if (shouldApply) s.originalVolumeFraction else 1.0f,
            )
        }
    }

    fun previewSubtitleStyle(
        neonText: Boolean,
        maskHardsubBox: Boolean,
        subFontScalePercent: Int,
        subBottomPercent: Int,
        subBgOpacityPercent: Int,
    ) {
        overlayView?.applyStyle(
            neonText,
            maskHardsubBox,
            subFontScalePercent,
            subBottomPercent,
            subBgOpacityPercent,
        )
    }

    fun updateSettings(
        newSettings: HsAiMovieSettings,
        restartSession: Boolean = false,
        forceRefresh: Boolean = false,
        skipCloudPush: Boolean = false,
    ) {
        val prev = movieSettings
        val safeSpeedPct = HsAiDubPreferences.sanitizeVoiceSpeedPercent(newSettings.voiceSpeedPercent)
        val safeFsc = HsAiDubPreferences.sanitizeSubFontScalePercent(newSettings.subFontScalePercent)
        val safeBot = HsAiDubPreferences.sanitizeSubBottomPercent(newSettings.subBottomPercent)
        val safeOp = HsAiDubPreferences.sanitizeSubBgOpacityPercent(newSettings.subBgOpacityPercent)
        val stampedSettings = if (skipCloudPush) {
            newSettings.copy(
                voiceSpeedPercent = safeSpeedPct,
                subFontScalePercent = safeFsc,
                subBottomPercent = safeBot,
                subBgOpacityPercent = safeOp,
            )
        } else {
            newSettings.copy(
                voiceSpeedPercent = safeSpeedPct,
                subFontScalePercent = safeFsc,
                subBottomPercent = safeBot,
                subBgOpacityPercent = safeOp,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        movieSettings = stampedSettings
        if (!skipCloudPush) {
            HsAiDubPreferences.setDefaultVoiceSpeedPercent(appContext, stampedSettings.voiceSpeedPercent)
            HsAiDubPreferences.setDefaultSubStyle(appContext, stampedSettings.subFontScalePercent, stampedSettings.subBottomPercent, stampedSettings.subBgOpacityPercent)
        }
        if (currentMediaId.isNotBlank()) {
            if (skipCloudPush) {
                HsAiDubPreferences.saveForMovie(appContext, currentMediaId, stampedSettings)
            } else {
                HsAiDubSettingsRepository.save(appContext, currentMediaId, stampedSettings)
            }
        }
        if (prev.voiceSpeedPercent != stampedSettings.voiceSpeedPercent) {
            previewVoiceSpeed(stampedSettings.voiceSpeedPercent)
        }
        overlayView?.applyStyle(
            stampedSettings.neonText,
            stampedSettings.maskHardsubBox,
            stampedSettings.subFontScalePercent,
            stampedSettings.subBottomPercent,
            stampedSettings.subBgOpacityPercent,
        )
        host.onActiveStateChanged(stampedSettings.isActive)

        if (!stampedSettings.isActive) {
            stopSession(clearStatus = true)
            return
        }

        if (!stampedSettings.dubEnabled) {
            dubAudioPlayer.stop(clearActiveCue = true)
            resumeHostIfPausedByBuffer()
        }
        applyConfiguredOriginalVolume()

        if (!stampedSettings.subVisible) {
            overlayView?.setSubtitleText("")
        }

        val voiceOrEmotionChanged = prev.voiceId != stampedSettings.voiceId ||
            prev.emotionMode != stampedSettings.emotionMode ||
            (stampedSettings.voiceId.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true) && (
                prev.multiMaleVoice != stampedSettings.multiMaleVoice ||
                    prev.multiFemaleVoice != stampedSettings.multiFemaleVoice
                ))
        val ocrRegionChanged = prev.ocrRegionMode != stampedSettings.ocrRegionMode
        val sourceChanged = prev.sourceMode != stampedSettings.sourceMode ||
            prev.selectedTrackUrl != stampedSettings.selectedTrackUrl ||
            prev.customFileUri != stampedSettings.customFileUri
        val becameActive = !prev.isActive && stampedSettings.isActive

        if (becameActive || restartSession || forceRefresh || sourceChanged) {
            startOrRestartSession(forceRefresh = forceRefresh)
        } else if (ocrRegionChanged && session != null) {
            forceBottomOcrRecovery = false
            pendingOcrRescan = true
            sessionSyncRev = 0L
            sessionSyncEpoch = ""
            sessionKnownUntil = 0.0
            readyUntilSec = 0.0
            coveredRanges.clear()
            val cutSec = currentCuePositionSec() - 0.5
            cues.removeAll { it.hardsubOcr && it.startSec >= cutSec }
            isAwaitingSeekTranslation = true
            isServerPreparing = true
            wantsAutoResumeWhenReady = true
            isPausedByBuffer = true
            if (!host.isSettingsDialogOpen()) {
                host.setPausedForBuffering(true)
            }
            overlayView?.showStatus("Đang quét lại vùng phụ đề Vietsub...")
            scheduleDebouncedPoll(60L, priority = 1)
        } else if (voiceOrEmotionChanged) {
            destroyPrewarmSession(cancelOnServer = true)
            voiceEpoch += 1
            sessionSyncRev = 0L
            sessionSyncEpoch = ""
            sessionKnownUntil = 0.0
            wantsAutoResumeWhenReady = true
            isPausedByBuffer = true
            if (!host.isSettingsDialogOpen()) {
                host.setPausedForBuffering(true)
            }
            cancelPrefetchJobs()
            lastCueSpokenKey = null
            lastAppliedCueSpeed = 0f
            resetSpokenHistory()
            playedCueKeys.clear()
            dubAudioPlayer.stop(clearActiveCue = true)
            audioFilesByKey.clear()
            audioFetchFailCounts.clear()
            failedAudioKeys.clear()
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

    fun startOrRestartSession(
        forceRefresh: Boolean = false,
        preserveBufferedMedia: Boolean = false,
        cancelPreviousOnServer: Boolean = true,
    ) {
        if (!movieSettings.isActive) return
        if (!preserveBufferedMedia) {
            destroyPrewarmSession(cancelOnServer = true)
            sessionAutoRecoverStreak = 0
        }
        val myGen = ++generation
        if (!preserveBufferedMedia) {
            voiceEpoch += 1
        }
        seekEpoch += 1
        sessionSyncRev = 0L
        sessionSyncEpoch = ""
        sessionKnownUntil = 0.0
        pendingOcrRescan = false
        waitingForWebViewStream = false
        isConnectingSession = false
        if (!preserveBufferedMedia) {
            isAwaitingSeekTranslation = false
            wantsAutoResumeWhenReady = false
            wasPauseDispatchedForHold = false
            coveredRanges.clear()
        }
        sessionStartedStreamUrl = ""
        sessionAttemptedStreamUrl = ""
        sessionResolvedStreamUrl = ""
        val previousSession = session
        session = null
        sessionJob?.cancel()
        pollJob?.cancel()
        debouncePollJob?.cancel()
        heartbeatJob?.cancel()
        if (!preserveBufferedMedia) {
            cancelPrefetchJobs()
        }
        cancelHlsRelayJobs()
        if (!preserveBufferedMedia) {
            dubAudioPlayer.stop(clearActiveCue = true)
            cues.clear()
            playedCueKeys.clear()
            audioFilesByKey.clear()
            audioFetchFailCounts.clear()
            failedAudioKeys.clear()
            downloadingAudioKeys.clear()
            readyUntilSec = 0.0
            sessionDurationSec = 0.0
            coveredRanges.clear()
        }
        uploadedBatchKeys.clear()
        uploadedAudioRelayWindows.clear()
        audioRelayStage1Uploaded = false
        submittedClientPlaylist = false
        isServerPreparing = true
        isComplete = false
        isConnectingSession = true
        val effPosAtStart = currentCuePositionSec()
        val shouldHoldHost = !preserveBufferedMedia || shouldHoldPlaybackForBuffer(
            dubEnabled = movieSettings.dubEnabled,
            hasSession = true,
            isComplete = false,
            isServerPreparing = true,
            readyUntilSec = getCoveredUntil(effPosAtStart),
            effectiveSec = effPosAtStart,
            cues = cues,
            hasCachedAudio = { getValidCachedAudioFile(audioCacheKey(it)) != null },
            subVisible = movieSettings.subVisible,
            isConnecting = true,
            isAwaitingSeek = isAwaitingSeekTranslation,
            isCurrentlyHolding = isPausedByBuffer || wantsAutoResumeWhenReady,
            playedCueKeys = playedCueKeys,
        )
        if (!preserveBufferedMedia) {
            isAwaitingSeekTranslation = false
        }
        if (shouldHoldHost) {
            wantsAutoResumeWhenReady = true
            isPausedByBuffer = true
            if (!host.isSettingsDialogOpen()) {
                wasPauseDispatchedForHold = true
                host.setPausedForBuffering(true)
            }
        }
        if (!preserveBufferedMedia) {
            lastCueSpokenKey = null
            resetSpokenHistory()
            lastRenderedSubtitle = ""
            lastPositionSec = 0.0
            lastMappedPositionSec = 0.0
        }
        pollFailureCount = 0
        // Keep recorded ExoPlayer chunk/PTS state across session restarts for the same media, only clear old playlist if stream changed.

        applyConfiguredOriginalVolume()

        if (cancelPreviousOnServer && previousSession != null) {
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            scope.launch(Dispatchers.IO) {
                HsAiDubApiClient.cancelSession(serverUrl, previousSession.sessionId, previousSession.token)
            }
        }

        startTickLoop()
        overlayView?.showStatus(
            if (preserveBufferedMedia) {
                "Đang tự động khôi phục phiên dịch AI..."
            } else {
                "Đang kết nối Suri AI (${HsAiDubPreferences.DEFAULT_SERVER_URL.substringAfter("://").substringBefore('.')})..."
            },
        )

        sessionJob = scope.launch {
            try {
                val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
                if (hubConfig == null) {
                    applyFetchedHubConfig(HsAiDubApiClient.getConfig(serverUrl))
                }
                if (!isActive || myGen != generation || !movieSettings.isActive) return@launch

                val identity = buildIdentityPayload()
                val rawStreamUrl = host.currentStreamUrl().trim()
                val referer = host.currentReferer()
                val preloadedRawPlaylist = if (host.isWebViewMode()) {
                    host.currentPreloadedHlsPlaylistText().trim()
                } else {
                    ""
                }
                val preloadedMediaPlaylist = if (preloadedRawPlaylist.isNotBlank()) {
                    preparePreloadedWebViewPlaylist(
                        preloadedRawPlaylist,
                        rawStreamUrl.ifBlank { referer },
                    )
                } else {
                    ""
                }
                val hasUsablePreloadedPlaylist = preloadedMediaPlaylist.isNotBlank()
                sessionAttemptedStreamUrl = rawStreamUrl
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

                    HsAiSourceMode.OCR, HsAiSourceMode.OCR_TRANSLATE -> {
                        enableAsr = true
                        if (hasUsablePreloadedPlaylist) {
                            overlayView?.showStatus(
                                if (chosenMode == HsAiSourceMode.OCR_TRANSLATE) {
                                    "Đang nạp phân đoạn HLS để quét chữ & dịch AI..."
                                } else {
                                    "Đang nạp danh sách phân đoạn HLS để quét Vietsub..."
                                },
                            )
                            val plUrl = rawStreamUrl.ifBlank { referer }
                            hlsPlaylistUrl = plUrl
                            hlsPlaylistText = preloadedMediaPlaylist
                            hlsTimeMapper.setPlaylist(preloadedMediaPlaylist)
                            resolvedVideoUrl = plUrl.takeIf { it.isNotBlank() }
                            forceClientHlsRelay = true
                        } else if (rawStreamUrl.isM3u8Url()) {
                            overlayView?.showStatus(
                                if (chosenMode == HsAiSourceMode.OCR_TRANSLATE) {
                                    "Đang nạp phân đoạn HLS để quét chữ & dịch AI..."
                                } else {
                                    "Đang nạp danh sách phân đoạn HLS để quét Vietsub..."
                                },
                            )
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
                        if (hasUsablePreloadedPlaylist) {
                            val plUrl = rawStreamUrl.ifBlank { referer }
                            hlsPlaylistUrl = plUrl
                            hlsPlaylistText = preloadedMediaPlaylist
                            hlsTimeMapper.setPlaylist(preloadedMediaPlaylist)
                            resolvedVideoUrl = plUrl.takeIf { it.isNotBlank() }
                            forceClientHlsRelay = true
                        } else if (rawStreamUrl.isM3u8Url()) {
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
                        } else if (hasUsablePreloadedPlaylist) {
                            enableAsr = true
                            overlayView?.showStatus("Đang quét luồng phim & tách Vietsub AI...")
                            val plUrl = rawStreamUrl.ifBlank { referer }
                            hlsPlaylistUrl = plUrl
                            hlsPlaylistText = preloadedMediaPlaylist
                            hlsTimeMapper.setPlaylist(preloadedMediaPlaylist)
                            resolvedVideoUrl = plUrl.takeIf { it.isNotBlank() }
                            forceClientHlsRelay = true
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

                if ((chosenMode == HsAiSourceMode.OCR || chosenMode == HsAiSourceMode.OCR_TRANSLATE || chosenMode == HsAiSourceMode.AUDIO) &&
                    host.isWebViewMode() &&
                    rawStreamUrl.isBlank() &&
                    !hasUsablePreloadedPlaylist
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
                val effVoice = effectiveVoiceId()
                val multiPair = if (effVoice == HsAiDefaultVoices.AUTO_MULTI_VOICE_ID) effectiveMultiVoicePair() else null
                val payload = JSONObject()
                    .put("bvid", identity.bvid)
                    .put("cid", identity.cid)
                    .put("page", identity.page)
                    .put("platform", identity.platform)
                    .put("title", identity.title)
                    .put("url", referer.ifBlank { rawStreamUrl })
                    .put("streamReferer", referer)
                    .put("sourceMode", chosenMode.wireValue)
                    .put("voice", effVoice)
                    .put("emotionMode", movieSettings.emotionMode.wireValue)
                    .put("enableAsr", enableAsr)
                    .put("duration", durSec)
                    .put("initialFrom", initPosSec)
                if (multiPair != null) {
                    payload.put("maleVoice", multiPair.first)
                    payload.put("femaleVoice", multiPair.second)
                }
                if (forceRefresh) payload.put("forceRefresh", true)
                val ocrRegionJson = when {
                    forceBottomOcrRecovery -> """{"x":0.05,"y":0.76,"w":0.90,"h":0.22}"""
                    else -> movieSettings.ocrRegionMode.regionJson
                }
                if (!ocrRegionJson.isNullOrBlank()) {
                    payload.put("ocrRegion", JSONObject(ocrRegionJson))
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
                if (created.durationSec > 0.0) {
                    sessionDurationSec = maxOf(sessionDurationSec, created.durationSec)
                }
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
                val rawTargetWindow = hubConfig?.bufferTargetSeconds ?: 120.0
                val targetWindow = if (lowResourceDevice) minOf(rawTargetWindow, 60.0) else rawTargetWindow
                val isRescan = pendingOcrRescan
                val activeOcrJson = when {
                    forceBottomOcrRecovery -> """{"x":0.05,"y":0.76,"w":0.90,"h":0.22}"""
                    else -> movieSettings.ocrRegionMode.regionJson ?: if (isRescan) """{"x":0.0,"y":0.72,"w":1.0,"h":0.28}""" else null
                }

                val reqPair = if (requestedVoice == HsAiDefaultVoices.AUTO_MULTI_VOICE_ID) effectiveMultiVoicePair() else null
                val resp = HsAiDubApiClient.getSegments(
                    serverUrl = serverUrl,
                    sessionId = activeSession.sessionId,
                    token = activeSession.token,
                    fromSec = fromSec,
                    voiceId = requestedVoice,
                    maleVoice = reqPair?.first.orEmpty(),
                    femaleVoice = reqPair?.second.orEmpty(),
                    emotionMode = requestedEmotion,
                    targetSeconds = targetWindow,
                    includeAudio = movieSettings.dubEnabled,
                    priority = nextPriority,
                    ocrRegionJson = activeOcrJson,
                    rescanOcr = isRescan,
                    sinceRev = if (!isRescan) sessionSyncRev else 0L,
                    knownUntil = if (!isRescan) sessionKnownUntil else 0.0,
                    revEpoch = if (!isRescan) sessionSyncEpoch else "",
                )
                if (!isActive || targetGen != generation || !movieSettings.isActive) break
                if (isRescan && resp != null) {
                    pendingOcrRescan = false
                }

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

                if (resp?.sessionExpired == true) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (!isConnectingSession && sessionAutoRecoverStreak < 6 && nowMs - lastSessionAutoRecoverMs >= 4_000L) {
                        lastSessionAutoRecoverMs = nowMs
                        sessionAutoRecoverStreak += 1
                        mainHandler.post {
                            if (isActive && targetGen == generation && movieSettings.isActive) {
                                overlayView?.showStatus("Đang tự động khôi phục phiên dịch AI...", 2500L)
                                startOrRestartSession(
                                    forceRefresh = false,
                                    preserveBufferedMedia = true,
                                    cancelPreviousOnServer = false,
                                )
                            }
                        }
                        break
                    }
                    delay(2000L)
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
                sessionAutoRecoverStreak = 0

                if (resp.preparationError.isNotBlank() && cues.isEmpty()) {
                    overlayView?.showStatus(resp.preparationError, 5000L)
                    resumeHostIfPausedByBuffer()
                    delay(3000L)
                    continue
                }

                val badHardsubCount = resp.subtitles.count { it.hardsubOcr && isHallucinatedOcrText(it.textVi) }
                val cleanSubtitles = resp.subtitles
                    .filterNot { it.hardsubOcr && isHallucinatedOcrText(it.textVi) }
                    .map { cue ->
                        if (movieSettings.dubEnabled && !cue.inlineAudioBase64.isNullOrBlank() && !cue.audioUrl.isNullOrBlank()) {
                            val saved = HsAiDubApiClient.saveInlineAudioToCache(appContext, serverUrl, cue.audioUrl, cue.inlineAudioBase64)
                            if (saved != null) {
                                if (cue.audioDurationSec > 0.05) {
                                    dubAudioPlayer.rememberAudioDurationSec(saved, cue.audioDurationSec)
                                }
                                audioFilesByKey[audioCacheKey(cue)] = saved
                            }
                            cue.copy(inlineAudioBase64 = null)
                        } else if (cue.inlineAudioBase64 != null) {
                            cue.copy(inlineAudioBase64 = null)
                        } else {
                            cue
                        }
                    }
                if (shouldTriggerPoisonedCacheRecovery(
                        alreadyRecovered = autoRecoveredPoisonedCache,
                        existingCuesCount = cues.size,
                        playedCuesCount = playedCueKeys.size,
                        cleanIncomingCount = cleanSubtitles.size,
                        badHardsubCount = badHardsubCount,
                        totalIncomingCount = resp.subtitles.size,
                    )
                ) {
                    autoRecoveredPoisonedCache = true
                    if (movieSettings.ocrRegionMode != HsAiOcrRegionMode.AUTO) {
                        forceBottomOcrRecovery = true
                    }
                    mainHandler.post {
                        if (isActive && targetGen == generation && movieSettings.isActive) {
                            startOrRestartSession(forceRefresh = true)
                        }
                    }
                    break
                }
                mergeIncomingCues(cleanSubtitles)
                if (movieSettings.dubEnabled &&
                    resp.audioUntil > posSec + 5.0 &&
                    cues.any { it.endSec > posSec && it.endSec <= resp.audioUntil - 0.2 && !it.silentCue && !it.audioReady }
                ) {
                    sessionSyncRev = 0L
                    sessionKnownUntil = 0.0
                }
                if (resp.rev > 0L && resp.revEpoch.isNotBlank()) {
                    if (resp.revEpoch != sessionSyncEpoch) {
                        sessionSyncEpoch = resp.revEpoch
                        sessionSyncRev = resp.rev
                        sessionKnownUntil = resp.windowEnd
                    } else {
                        sessionSyncRev = maxOf(sessionSyncRev, resp.rev)
                        if (resp.windowEnd > 0.0) {
                            sessionKnownUntil = maxOf(sessionKnownUntil, resp.windowEnd)
                        }
                    }
                }
                if (resp.hlsSyncAnchors.isNotEmpty()) {
                    hlsTimeMapper.ingestServerSyncAnchors(resp.hlsSyncAnchors)
                }
                if (resp.durationSec > 0.0) {
                    sessionDurationSec = maxOf(sessionDurationSec, resp.durationSec)
                }
                if (!resp.complete && resp.readyUntil >= fromSec) {
                    val covBefore = getCoveredUntil(posSec)
                    if (covBefore.isFinite() && covBefore > resp.readyUntil + 0.25) {
                        clampCoveredRangesAt(posSec, resp.readyUntil)
                    }
                }
                if (resp.readyUntil > fromSec) {
                    addCoveredRange(fromSec, resp.readyUntil)
                }
                val covAtPos = getCoveredUntil(posSec)
                readyUntilSec = if (!resp.complete && resp.readyUntil >= fromSec) {
                    resp.readyUntil
                } else if (covAtPos.isFinite()) {
                    maxOf(resp.readyUntil, covAtPos)
                } else {
                    resp.readyUntil
                }
                isServerPreparing = resp.preparing
                isComplete = resp.complete
                if (!resp.preparing || cleanSubtitles.isNotEmpty() || resp.readyUntil >= posSec + 4.5) {
                    isAwaitingSeekTranslation = false
                }

                val curSeekEpoch = seekEpoch
                resp.hlsRelay?.let { pumpHlsRelayAsync(activeSession, it, targetGen, curSeekEpoch) }
                resp.audioRelay?.let { pumpAudioRelayAsync(activeSession, it, targetGen) }

                if (movieSettings.dubEnabled) {
                    prefetchUpcomingAudio(cues, posSec, targetGen)
                }
                mainHandler.post {
                    if (isActive && targetGen == generation) {
                        onPlaybackTick()
                    }
                }

                val bufferedAheadSec = resp.readyUntil - posSec
                val urgentRelay = resp.audioRelay != null ||
                    (resp.hlsRelay != null && (resp.hlsRelay.mode == "playlist" || bufferedAheadSec < HEALTHY_BUFFER_AHEAD_SEC))
                val hasHealthyBufferAhead = bufferedAheadSec >= HEALTHY_BUFFER_AHEAD_SEC && !urgentRelay

                if (!isPausedByBuffer && !wantsAutoResumeWhenReady &&
                    ((resp.complete && cues.all { !movieSettings.dubEnabled || it.silentCue || isCueAudioCachedOrSkipped(it) }) ||
                        hasHealthyBufferAhead)
                ) {
                    nextPriority = 2
                } else if (isPausedByBuffer || wantsAutoResumeWhenReady || bufferedAheadSec < HEALTHY_BUFFER_AHEAD_SEC || resp.preparing) {
                    nextPriority = 1
                }

                val delayMs = if (hasHealthyBufferAhead) {
                    resp.retryAfterMs.coerceIn(1500L, 3500L)
                } else if (resp.preparing || urgentRelay) {
                    resp.retryAfterMs.coerceIn(450L, 1200L)
                } else {
                    resp.retryAfterMs.coerceIn(1500L, 3500L)
                }
                val prewarmAllowance = currentPrewarmAllowance(posSec)
                if (prewarmAllowance == PrewarmAllowance.NONE) {
                    if (prewarmJob?.isActive == true || prewarmPrefetchJobs.isNotEmpty() || prewarmHlsRelayJobs.isNotEmpty()) {
                        suspendPrewarmWork()
                    }
                } else {
                    maybeSchedulePrewarmPump()
                }
                withTimeoutOrNull(delayMs) {
                    pollWakeupSignal.receive()
                }
            }
        }
    }

    private fun startHeartbeatLoop(targetGen: Int) {
        heartbeatJob = scope.launch {
            while (isActive && targetGen == generation && movieSettings.isActive) {
                delay(25_000L)
                val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
                session?.let { s ->
                    HsAiDubApiClient.sendHeartbeat(serverUrl, s.sessionId, s.token)
                }
                prewarmSession?.let { ps ->
                    HsAiDubApiClient.sendHeartbeat(serverUrl, ps.sessionId, ps.token)
                }
            }
        }
    }

    private fun sortAndPrunePendingHlsRelays(curPosSec: Double) {
        synchronized(pendingHlsRelayBatches) {
            pendingHlsRelayBatches.removeAll { b ->
                !b.fastStart && b.endSec > 0.0 && b.endSec < curPosSec - 4.0
            }
            pendingHlsRelayBatches.sortWith(
                compareByDescending<HsAiRelayBatch> { it.fastStart }
                    .thenByDescending { it.endSec >= curPosSec - 0.5 }
                    .thenBy { maxOf(0.0, it.startSec - curPosSec) },
            )
        }
    }

    private fun pumpHlsRelayQueueSingleFlight(
        activeSession: HsAiSessionCreated,
        targetGen: Int,
        targetSeekEpoch: Int,
    ) {
        if (hlsRelayPumpJob?.isActive == true || inFlightHlsRelayKey != null) return
        val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
        lateinit var pumpJob: Job
        pumpJob = scope.launch {
            try {
                while (isActive && targetGen == generation && targetSeekEpoch == seekEpoch && movieSettings.isActive) {
                    val curPos = currentCuePositionSec()
                    val nextBatch = synchronized(pendingHlsRelayBatches) {
                        sortAndPrunePendingHlsRelays(curPos)
                        var picked: HsAiRelayBatch? = null
                        while (pendingHlsRelayBatches.isNotEmpty()) {
                            val candidate = pendingHlsRelayBatches.removeAt(0)
                            if (candidate.batchKey.isBlank() ||
                                uploadedBatchKeys.contains(candidate.batchKey) ||
                                candidate.batchKey == inFlightHlsRelayKey
                            ) {
                                continue
                            }
                            picked = candidate
                            break
                        }
                        picked
                    } ?: break

                    inFlightHlsRelayKey = nextBatch.batchKey
                    var normalizedFile: File? = null
                    try {
                        val normalized = HsAiHlsRelayHelper.fetchAndNormalizeRelayBatchToFile(
                            context = appContext,
                            batch = nextBatch,
                            defaultHeaders = host.currentStreamHeaders(),
                            webViewBytesFetcher = if (host.isWebViewMode()) host::webViewFetchBytes else null,
                            onSegmentPts = { segIdx, pts0, dur ->
                                hlsTimeMapper.recordSegmentPts(segIdx, pts0, dur)
                            },
                        )
                        if (normalized == null || normalized.byteLength <= 0L) {
                            continue
                        }
                        normalizedFile = normalized.file
                        if (!isActive || targetGen != generation || targetSeekEpoch != seekEpoch || !movieSettings.isActive) {
                            break
                        }
                        val nextRelay = HsAiDubApiClient.uploadHlsBatchFile(
                            serverUrl = serverUrl,
                            sessionId = activeSession.sessionId,
                            token = activeSession.token,
                            batchKey = nextBatch.batchKey,
                            file = normalized.file,
                            segPtsHeader = normalized.segPtsHeader,
                        )
                        if (nextRelay != null && isActive && targetGen == generation && targetSeekEpoch == seekEpoch) {
                            uploadedBatchKeys.add(nextBatch.batchKey)
                            if (nextRelay.mode == "segments" && nextRelay.batches.isNotEmpty()) {
                                enqueueHlsRelayBatches(nextRelay.batches, currentCuePositionSec())
                            }
                            val nowPos = currentCuePositionSec()
                            if (cues.isEmpty() || nextBatch.fastStart || (readyUntilSec - nowPos) < HEALTHY_BUFFER_AHEAD_SEC) {
                                pollWakeupSignal.trySend(Unit)
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } finally {
                        normalizedFile?.let { runCatching { it.delete() } }
                        if (inFlightHlsRelayKey == nextBatch.batchKey) {
                            inFlightHlsRelayKey = null
                        }
                    }
                }
            } finally {
                if (hlsRelayPumpJob === pumpJob) {
                    hlsRelayPumpJob = null
                }
                activeHlsRelayJobs.remove(pumpJob)
            }
        }
        hlsRelayPumpJob = pumpJob
        activeHlsRelayJobs.add(pumpJob)
    }

    private fun enqueueHlsRelayBatches(batches: List<HsAiRelayBatch>, curPosSec: Double) {
        synchronized(pendingHlsRelayBatches) {
            val existingKeys = pendingHlsRelayBatches.mapTo(HashSet()) { it.batchKey }
            for (batch in batches) {
                val key = batch.batchKey
                if (key.isBlank() ||
                    uploadedBatchKeys.contains(key) ||
                    key == inFlightHlsRelayKey ||
                    !existingKeys.add(key)
                ) {
                    continue
                }
                pendingHlsRelayBatches.add(batch)
            }
            sortAndPrunePendingHlsRelays(curPosSec)
        }
    }

    private fun pumpHlsRelayAsync(
        activeSession: HsAiSessionCreated,
        instruction: HsAiHlsRelayInstruction,
        targetGen: Int,
        targetSeekEpoch: Int = seekEpoch,
    ) {
        if (targetGen != generation || targetSeekEpoch != seekEpoch || !movieSettings.isActive) return
        val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
        if (instruction.mode == "playlist" && !submittedClientPlaylist && instruction.m3u8Url.isNotBlank()) {
            submittedClientPlaylist = true
            lateinit var relayJob: Job
            relayJob = scope.launch {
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
            }
            activeHlsRelayJobs.add(relayJob)
            relayJob.invokeOnCompletion { activeHlsRelayJobs.remove(relayJob) }
            return
        }

        if (instruction.mode == "segments" && instruction.batches.isNotEmpty()) {
            enqueueHlsRelayBatches(instruction.batches, currentCuePositionSec())
            pumpHlsRelayQueueSingleFlight(activeSession, targetGen, targetSeekEpoch)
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

    private fun pumpAudioPrefetchQueue(targetGen: Int, targetVoiceEpoch: Int) {
        if (!movieSettings.dubEnabled || !movieSettings.isActive || targetGen != generation || targetVoiceEpoch != voiceEpoch) return
        val maxConcurrent = if (lowResourceDevice) 2 else MAX_CONCURRENT_AUDIO_DOWNLOADS
        val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
        val expectedVoice = effectiveVoiceId()
        val expectedEmotion = movieSettings.emotionMode.wireValue
        val anchorSec = currentCuePositionSec()

        while (downloadingAudioKeys.size < maxConcurrent) {
            val nextEntry = synchronized(pendingAudioPrefetchCues) {
                val it = pendingAudioPrefetchCues.entries.iterator()
                var bestKey: String? = null
                var bestCue: HsAiSubtitleCue? = null
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.endSec <= anchorSec - 0.5 ||
                        getValidCachedAudioFile(e.key) != null ||
                        failedAudioKeys.contains(e.key) ||
                        downloadingAudioKeys.contains(e.key)
                    ) {
                        it.remove()
                        continue
                    }
                    if (bestCue == null || e.value.startSec < bestCue.startSec) {
                        bestKey = e.key
                        bestCue = e.value
                    }
                }
                if (bestKey != null && bestCue != null) {
                    pendingAudioPrefetchCues.remove(bestKey)
                    bestKey to bestCue
                } else {
                    null
                }
            } ?: break

            val (key, cue) = nextEntry
            if (!downloadingAudioKeys.add(key)) continue
            val url = cue.audioUrl ?: run {
                downloadingAudioKeys.remove(key)
                continue
            }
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
                        audioFetchFailCounts.remove(key)
                        if (cue.audioDurationSec > 0.05) {
                            dubAudioPlayer.rememberAudioDurationSec(file, cue.audioDurationSec)
                        } else {
                            withContext(Dispatchers.IO) {
                                dubAudioPlayer.probeAudioDurationSec(file)
                            }
                        }
                        audioFilesByKey[key] = file
                        mainHandler.post {
                            if (!isActive || targetGen != generation) return@post
                            if (!dubAudioPlayer.isSpeaking() || isPausedByBuffer || wantsAutoResumeWhenReady) {
                                onPlaybackTick()
                            } else {
                                val nowSec = currentCuePositionSec() - (movieSettings.syncDelayMs / 1000.0)
                                val nextReady = cues.firstOrNull { c ->
                                    !c.silentCue &&
                                        !playedCueKeys.contains(cueIdentityKey(c)) &&
                                        c.endSec > nowSec - 0.3 &&
                                        getValidCachedAudioFile(audioCacheKey(c)) != null
                                }
                                if (nextReady != null) {
                                    dubAudioPlayer.preloadNextCue(getValidCachedAudioFile(audioCacheKey(nextReady)))
                                }
                            }
                        }
                    } else if (file == null &&
                        isActive &&
                        targetGen == generation &&
                        targetVoiceEpoch == voiceEpoch &&
                        expectedVoice == effectiveVoiceId() &&
                        expectedEmotion == movieSettings.emotionMode.wireValue
                    ) {
                        val fails = (audioFetchFailCounts[key] ?: 0) + 1
                        audioFetchFailCounts[key] = fails
                        if (fails == 2) {
                            sessionSyncRev = 0L
                            sessionKnownUntil = 0.0
                        }
                        if (fails >= 3) {
                            failedAudioKeys.add(key)
                            mainHandler.post {
                                if (isActive && targetGen == generation && (isPausedByBuffer || wantsAutoResumeWhenReady)) {
                                    onPlaybackTick()
                                }
                            }
                        }
                    }
                } finally {
                    downloadingAudioKeys.remove(key)
                    if (isActive && targetGen == generation && targetVoiceEpoch == voiceEpoch) {
                        pumpAudioPrefetchQueue(targetGen, targetVoiceEpoch)
                    }
                }
            }
            prefetchJobs.add(job)
            job.invokeOnCompletion { prefetchJobs.remove(job) }
        }
    }

    private fun getValidCachedAudioFile(key: String): File? {
        val file = audioFilesByKey[key] ?: return null
        if (!file.isFile || file.length() <= 128L) {
            audioFilesByKey.remove(key, file)
            return null
        }
        return file
    }

    private fun isCueAudioCachedOrSkipped(cue: HsAiSubtitleCue): Boolean {
        val k = audioCacheKey(cue)
        return getValidCachedAudioFile(k) != null || failedAudioKeys.contains(k)
    }

    private fun resolveTotalDurationSec(): Double {
        val hostDurRaw = ((host.durationMs() ?: 0L) / 1000.0).takeIf { it.isFinite() && it > 1.0 } ?: 0.0
        val mappedHostDur = if (hostDurRaw > 1.0 && hlsTimeMapper.hasPlaylist()) {
            hlsTimeMapper.mapPlayerTimeToCueTime(hostDurRaw)
        } else {
            hostDurRaw
        }
        return maxOf(sessionDurationSec, mappedHostDur)
    }

    private fun isCueVoiceCompatible(cueVoiceId: String, expectedVoice: String): Boolean {
        if (cueVoiceId.isBlank() || cueVoiceId == expectedVoice) return true
        if (expectedVoice.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true)) {
            return true
        }
        val choices = hubConfig?.voices
        if (choices.isNullOrEmpty()) return true
        return choices.none { it.id == expectedVoice }
    }

    private fun prefetchUpcomingAudio(incoming: List<HsAiSubtitleCue>, currentSec: Double, targetGen: Int) {
        val expectedVoice = effectiveVoiceId()
        val targetVoiceEpoch = voiceEpoch
        val windowSec = if (lowResourceDevice) 60.0 else MAX_PREFETCH_WINDOW_SEC
        val maxCues = if (lowResourceDevice) 14 else MAX_PREFETCH_CUES
        val upcoming = incoming
            .filter {
                it.endSec > currentSec - 0.5 &&
                    it.startSec <= currentSec + windowSec &&
                    it.audioReady &&
                    !it.silentCue &&
                    !it.audioUrl.isNullOrBlank() &&
                    isCueVoiceCompatible(it.voiceId, expectedVoice)
            }
            .sortedBy { it.startSec }
            .take(maxCues)

        synchronized(pendingAudioPrefetchCues) {
            pendingAudioPrefetchCues.entries.removeAll { it.value.endSec <= currentSec - 0.5 }
            for (cue in upcoming) {
                val key = audioCacheKey(cue)
                if (getValidCachedAudioFile(key) != null || failedAudioKeys.contains(key) || downloadingAudioKeys.contains(key)) continue
                pendingAudioPrefetchCues[key] = cue
            }
        }
        pumpAudioPrefetchQueue(targetGen, targetVoiceEpoch)
    }

    private fun mergeIncomingCues(incoming: List<HsAiSubtitleCue>) {
        mergeIncomingCuesInto(cues, incoming, playedCueKeys)
    }

    private fun computeCueTriggerStart(cue: HsAiSubtitleCue, cueIdx: Int, audioFile: File?): Double {
        val cachedDur = if (cue.audioDurationSec <= 0.05 && audioFile != null) {
            dubAudioPlayer.getCachedAudioDurationSec(audioFile)
        } else {
            0.0
        }
        return computeCueTriggerStart(cues, cueIdx, cue, cachedDur, movieSettings.voiceSpeedMultiplier)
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

    private fun clampCoveredRangesAt(curSec: Double, maxEndSec: Double) {
        if (isComplete) return
        val t = maxOf(0.0, curSec)
        val cap = maxOf(0.0, maxEndSec)
        val next = ArrayList<DoubleArray>(coveredRanges.size)
        for (r in coveredRanges) {
            if (r[0] <= t + 0.8 && r[1] >= t - 0.5 && r[1] > cap + 0.25) {
                if (cap > r[0] + 0.05) {
                    next += doubleArrayOf(r[0], cap)
                }
            } else {
                next += r
            }
        }
        coveredRanges.clear()
        coveredRanges.addAll(next)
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
            sessionSyncRev = 0L
            sessionSyncEpoch = ""
            sessionKnownUntil = 0.0
            suspendPrewarmWork()
            cancelHlsRelayJobs()
            dubAudioPlayer.stop(clearActiveCue = true)
            lastCueSpokenKey = null
            lastAppliedCueSpeed = 0f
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
                hasCachedAudio = ::isCueAudioCachedOrSkipped,
                subVisible = settings.subVisible,
                isConnecting = isConnectingSession,
                isAwaitingSeek = false,
                isCurrentlyHolding = true,
                playedCueKeys = playedCueKeys,
                totalDurationSec = resolveTotalDurationSec(),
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
            hasCachedAudio = ::isCueAudioCachedOrSkipped,
            subVisible = settings.subVisible,
            isConnecting = isConnectingSession,
            isAwaitingSeek = isAwaitingSeekTranslation,
            isCurrentlyHolding = isPausedByBuffer || wantsAutoResumeWhenReady,
            playedCueKeys = playedCueKeys,
            totalDurationSec = resolveTotalDurationSec(),
            imminentWindowSec = if (lowResourceDevice) 2.4 else HOLD_ENTER_IMMINENT_SEC,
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
            if (prewarmJob?.isActive == true || prewarmPrefetchJobs.isNotEmpty() || prewarmHlsRelayJobs.isNotEmpty()) {
                suspendPrewarmWork()
            }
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
            applyConfiguredOriginalVolume()
            return
        }

        applyConfiguredOriginalVolume()

        if (dubAudioPlayer.isSpeaking()) return

        if (session != null) {
            val effVoice = effectiveVoiceId()
            var needsPrefetch = false
            for (i in cues.indices) {
                val it = cues[i]
                if (it.endSec > effectiveSec - 0.5 &&
                    it.startSec <= effectiveSec + 18.0 &&
                    it.audioReady &&
                    !it.silentCue &&
                    !it.audioUrl.isNullOrBlank() &&
                    isCueVoiceCompatible(it.voiceId, effVoice)
                ) {
                    val ck = audioCacheKey(it)
                    if (getValidCachedAudioFile(ck) == null &&
                        !failedAudioKeys.contains(ck) &&
                        !downloadingAudioKeys.contains(ck)
                    ) {
                        needsPrefetch = true
                        break
                    }
                }
            }
            if (needsPrefetch) {
                prefetchUpcomingAudio(cues, effectiveSec, generation)
            }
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
                val cached = getValidCachedAudioFile(audioCacheKey(c))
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

            if (shouldSkipOverflowedDueCue(dueCues, cue, effectiveSec) { other ->
                    getValidCachedAudioFile(audioCacheKey(other)) != null
                }
            ) {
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
            val cachedFile = getValidCachedAudioFile(cueKey) ?: run {
                if (failedAudioKeys.contains(cueKey)) {
                    playedCueKeys.add(idKey)
                } else if (cue.audioReady && !cue.audioUrl.isNullOrBlank()) {
                    prefetchUpcomingAudio(cues, effectiveSec, generation)
                }
                continue
            }
            val backlogQueueSize = dueCues.count { (_, dc) ->
                dc !== cue &&
                    !dc.silentCue &&
                    !playedCueKeys.contains(cueIdentityKey(dc)) &&
                    getValidCachedAudioFile(audioCacheKey(dc)) != null
            }
            val clipDur = if (cue.audioDurationSec > 0.05) {
                cue.audioDurationSec
            } else {
                dubAudioPlayer.getCachedAudioDurationSec(cachedFile)
            }
            val rawTargetSpeed = computeAdaptiveDubSpeed(
                cues = cues,
                cueIdx = idx,
                cue = cue,
                clipDurSec = clipDur,
                currentVideoSec = effectiveSec,
                backlogQueueSize = backlogQueueSize,
                baseVideoSpeed = host.playbackSpeed(),
                lowResourceDevice = lowResourceDevice,
                userVoiceSpeed = settings.voiceSpeedMultiplier,
            )
            val hostBaseFloor = settings.voiceSpeedMultiplier * host.playbackSpeed().coerceIn(0.75f, 1.6f)
            val targetSpeed = if (lastAppliedCueSpeed > 0f && backlogQueueSize <= 1 && (effectiveSec - cue.startSec) < 0.85) {
                rawTargetSpeed.coerceIn(maxOf(hostBaseFloor, lastAppliedCueSpeed - 0.10f), lastAppliedCueSpeed + 0.12f)
            } else {
                rawTargetSpeed
            }
            lastAppliedCueSpeed = targetSpeed
            val started = dubAudioPlayer.playCue(
                file = cachedFile,
                cue = cue,
                targetSpeed = targetSpeed,
                knownClipDurSec = clipDur,
            )
            if (!started) {
                audioFilesByKey.remove(cueKey, cachedFile)
                prefetchUpcomingAudio(cues, effectiveSec, generation)
                continue
            }
            playedCueKeys.add(idKey)
            lastCueSpokenKey = cueKey
            lastSpokenAudioUrl = cue.audioUrl
            lastSpokenNormText = normalizeSubtitleForDedup(cue.textVi)
            lastSpokenEndSec = cue.endSec
            val nextCue = cues.getOrNull(idx + 1)
            val nextFile = nextCue?.let { getValidCachedAudioFile(audioCacheKey(it)) }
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
            hasCachedAudio = ::isCueAudioCachedOrSkipped,
            subVisible = settings.subVisible,
            isConnecting = isConnectingSession,
            isAwaitingSeek = isAwaitingSeekTranslation,
            isCurrentlyHolding = isPausedByBuffer || wantsAutoResumeWhenReady,
            playedCueKeys = playedCueKeys,
            totalDurationSec = resolveTotalDurationSec(),
            imminentWindowSec = if (lowResourceDevice) 2.4 else HOLD_ENTER_IMMINENT_SEC,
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
        suspendPrewarmWork()
        dubAudioPlayer.pause()
        applyConfiguredOriginalVolume()
    }

    fun stopSession(clearStatus: Boolean = true) {
        destroyPrewarmSession(cancelOnServer = true)
        generation += 1
        voiceEpoch += 1
        seekEpoch += 1
        sessionSyncRev = 0L
        sessionSyncEpoch = ""
        sessionKnownUntil = 0.0
        pendingOcrRescan = false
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
        lastAppliedCueSpeed = 0f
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
        audioFetchFailCounts.clear()
        failedAudioKeys.clear()
        downloadingAudioKeys.clear()
        sessionDurationSec = 0.0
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
        synchronized(pendingAudioPrefetchCues) { pendingAudioPrefetchCues.clear() }
        val jobs = synchronized(prefetchJobs) { prefetchJobs.toList().also { prefetchJobs.clear() } }
        jobs.forEach { it.cancel() }
    }

    private fun cancelHlsRelayJobs() {
        synchronized(pendingHlsRelayBatches) { pendingHlsRelayBatches.clear() }
        inFlightHlsRelayKey = null
        hlsRelayPumpJob = null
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

    private fun buildIdentityPayload(): SessionIdentity =
        buildIdentityForEpisode(host.currentEpisode(), host.currentLoadResponse(), currentMediaId)

    private fun buildIdentityForEpisode(
        ep: ResultEpisode?,
        loadResp: LoadResponse?,
        fallbackMediaKey: String,
    ): SessionIdentity {
        val title = listOfNotNull(
            ep?.headerName?.takeIf { it.isNotBlank() },
            ep?.name?.takeIf { it.isNotBlank() && it != ep.headerName },
        ).joinToString(" - ").ifBlank { loadResp?.name ?: "HS Stream" }

        val dataJson = runCatching { JSONObject(ep?.data.orEmpty()) }.getOrNull()
        val providerId = dataJson?.optString("providerId").orEmpty()
        val slug = dataJson?.optString("settingsId").orEmpty().ifBlank { dataJson?.optString("mediaId").orEmpty() }
        val epId = dataJson?.optString("episodeId").orEmpty()
        val epNum = (ep?.episode ?: 1).coerceAtLeast(1)
        val safeFallbackKey = fallbackMediaKey.ifBlank { resolveMediaId(ep, host.currentStreamUrl()) }

        return when (providerId) {
            HsBuiltInProviderIdentity.KKPHIM -> {
                val safeSlug = slug.ifBlank { shortHash(safeFallbackKey) }
                SessionIdentity(
                    platform = "kkphim",
                    bvid = "kk_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.YANHH3D -> {
                val safeSlug = slug.ifBlank { shortHash(safeFallbackKey) }
                SessionIdentity(
                    platform = "yanhh3d",
                    bvid = "yan_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.NGUONC -> {
                val safeSlug = slug.ifBlank { shortHash(safeFallbackKey) }
                SessionIdentity(
                    platform = "nguonc",
                    bvid = "ngc_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.VSMOV -> {
                val safeSlug = slug.ifBlank { shortHash(safeFallbackKey) }
                SessionIdentity(
                    platform = "vsmov",
                    bvid = "vsm_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.PHIMHDC -> {
                val safeSlug = slug.ifBlank { shortHash(safeFallbackKey) }
                SessionIdentity(
                    platform = "phimhdc",
                    bvid = "hdc_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.HHTQ -> {
                val safeSlug = slug.ifBlank { shortHash(safeFallbackKey) }
                SessionIdentity(
                    platform = "hhtq",
                    bvid = "hhtq_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.PHIMAI -> {
                val safeSlug = slug.ifBlank { shortHash(safeFallbackKey) }
                SessionIdentity(
                    platform = "phimai",
                    bvid = "pai_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            HsBuiltInProviderIdentity.PHIMLONGTIENG -> {
                val safeSlug = slug.ifBlank { shortHash(safeFallbackKey) }
                SessionIdentity(
                    platform = "phimlongtieng",
                    bvid = "plt_$safeSlug",
                    cid = epId.ifBlank { "tap-$epNum" },
                    page = epNum,
                    title = title,
                )
            }

            else -> {
                val baseHash = shortHash(safeFallbackKey.ifBlank { host.currentStreamUrl() })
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

    private fun suspendPrewarmWork() {
        prewarmGeneration += 1
        prewarmJob?.cancel()
        prewarmJob = null
        val prefetches = synchronized(prewarmPrefetchJobs) { prewarmPrefetchJobs.toList().also { prewarmPrefetchJobs.clear() } }
        prefetches.forEach { it.cancel() }
        val relays = synchronized(prewarmHlsRelayJobs) { prewarmHlsRelayJobs.toList().also { prewarmHlsRelayJobs.clear() } }
        relays.forEach { it.cancel() }
        prewarmDownloadingAudioKeys.clear()
        prewarmState = when {
            prewarmComplete -> PrewarmLifecycleState.COMPLETE
            prewarmStage1Ready -> PrewarmLifecycleState.STAGE1_HOLDING
            prewarmState == PrewarmLifecycleState.FAILED -> PrewarmLifecycleState.FAILED
            else -> PrewarmLifecycleState.IDLE
        }
    }

    private fun resetPrewarmLocalFields() {
        prewarmState = PrewarmLifecycleState.IDLE
        prewarmCandidate = null
        prewarmEpisodeToken = ""
        prewarmSession = null
        prewarmVoiceId = ""
        prewarmEmotionMode = ""
        prewarmAttemptedForEpToken = ""
        prewarmNoNextEp = false
        prewarmStage1Ready = false
        prewarmComplete = false
        prewarmPreparing = false
        prewarmReadyUntilSec = 0.0
        prewarmCoveredRanges.clear()
        prewarmCues.clear()
        prewarmAudioFilesByKey.clear()
        prewarmDownloadingAudioKeys.clear()
        prewarmPlaylistText = null
        prewarmPlaylistUrl = null
        prewarmSubmittedPlaylist = false
        prewarmUploadedBatchKeys.clear()
        prewarmUploadedAudioRelayWindows.clear()
        prewarmAudioRelayStage1Uploaded = false
    }

    private fun destroyPrewarmSession(cancelOnServer: Boolean = true) {
        suspendPrewarmWork()
        val active = prewarmSession
        resetPrewarmLocalFields()
        if (cancelOnServer && active != null) {
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            CoroutineScope(Dispatchers.IO).launch {
                HsAiDubApiClient.cancelSession(serverUrl, active.sessionId, active.token)
            }
        }
    }

    private fun currentPrewarmAllowance(posSec: Double = currentCuePositionSec()): PrewarmAllowance =
        if (lowResourceDevice) {
            PrewarmAllowance.NONE
        } else {
            shouldAllowNextEpisodePrewarm(
                isActive = movieSettings.isActive,
                isConnecting = isConnectingSession,
                isAwaitingSeek = isAwaitingSeekTranslation,
                isPausedByBuffer = isPausedByBuffer,
                isHostPlaying = host.isPlaying(),
                foregroundHasSession = session != null,
                foregroundComplete = isComplete,
                foregroundPreparing = isServerPreparing,
                foregroundReadyUntilSec = readyUntilSec,
                foregroundEffectiveSec = posSec - (movieSettings.syncDelayMs / 1000.0),
                foregroundPendingAudioDownloads = downloadingAudioKeys.size,
                foregroundActiveHlsRelayJobs = activeHlsRelayJobs.size,
            )
        }

    private fun maybeSchedulePrewarmPump() {
        if (!movieSettings.isActive || session == null) return
        if (movieSettings.sourceMode == HsAiSourceMode.FILE) return
        if (prewarmNoNextEp || prewarmState == PrewarmLifecycleState.COMPLETE || prewarmState == PrewarmLifecycleState.FAILED) {
            return
        }
        if (prewarmJob?.isActive == true) return
        if (currentPrewarmAllowance() == PrewarmAllowance.NONE) return
        val targetGen = generation
        val myPreGen = ++prewarmGeneration
        prewarmJob = scope.launch {
            runPrewarmLoop(targetGen, myPreGen)
        }
    }

    private suspend fun runPrewarmLoop(targetGen: Int, myPreGen: Int) {
        val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
        if (prewarmCandidate == null && prewarmAttemptedForEpToken != currentEpisodeToken) {
            prewarmState = PrewarmLifecycleState.RESOLVING
            prewarmAttemptedForEpToken = currentEpisodeToken
            val cand = runCatching { host.resolveNextEpisodeCandidate() }.getOrNull()
            if (!currentCoroutineContext().isActive || targetGen != generation || myPreGen != prewarmGeneration || !movieSettings.isActive) return
            val curEp = host.currentEpisode()
            val sameEpisode = cand != null && curEp != null && cand.episode.id != 0 && cand.episode.id == curEp.id
            if (cand == null || cand.streamUrl.isBlank() || sameEpisode) {
                prewarmNoNextEp = true
                prewarmState = PrewarmLifecycleState.IDLE
                return
            }
            prewarmCandidate = cand
            val nextMediaId = resolveMediaId(cand.episode, cand.streamUrl)
            prewarmEpisodeToken = "${nextMediaId}|${cand.episode.id}|${cand.streamUrl}"
        }

        val cand = prewarmCandidate ?: return
        if (prewarmSession == null) {
            if (!createPrewarmSession(serverUrl, cand, targetGen, myPreGen)) return
        }

        while (currentCoroutineContext().isActive && targetGen == generation && myPreGen == prewarmGeneration && movieSettings.isActive) {
            val activePre = prewarmSession ?: break
            val allowance = currentPrewarmAllowance()
            if (allowance == PrewarmAllowance.NONE) {
                prewarmState = when {
                    prewarmComplete -> PrewarmLifecycleState.COMPLETE
                    prewarmStage1Ready -> PrewarmLifecycleState.STAGE1_HOLDING
                    else -> PrewarmLifecycleState.IDLE
                }
                return
            }
            val stage2Unlocked = allowance == PrewarmAllowance.STAGE2_FULL
            if (!stage2Unlocked && prewarmStage1Ready) {
                prewarmState = PrewarmLifecycleState.STAGE1_HOLDING
                delay(2000L)
                continue
            }

            prewarmState = if (stage2Unlocked) PrewarmLifecycleState.STAGE2_ACTIVE else PrewarmLifecycleState.STAGE1_ACTIVE
            val targetSec = if (stage2Unlocked) {
                maxOf(PREWARM_STAGE1_LIMIT_SEC, hubConfig?.bufferTargetSeconds ?: 185.0)
            } else {
                PREWARM_STAGE1_LIMIT_SEC
            }
            val prePair = if (prewarmVoiceId == HsAiDefaultVoices.AUTO_MULTI_VOICE_ID) effectiveMultiVoicePair() else null
            val resp = HsAiDubApiClient.getSegments(
                serverUrl = serverUrl,
                sessionId = activePre.sessionId,
                token = activePre.token,
                fromSec = 0.0,
                voiceId = prewarmVoiceId,
                maleVoice = prePair?.first.orEmpty(),
                femaleVoice = prePair?.second.orEmpty(),
                emotionMode = prewarmEmotionMode,
                targetSeconds = targetSec,
                includeAudio = movieSettings.dubEnabled,
                priority = 3,
            )
            if (!currentCoroutineContext().isActive || targetGen != generation || myPreGen != prewarmGeneration || !movieSettings.isActive) return
            if (resp == null) {
                delay(PREWARM_DEFERRED_DELAY_MS)
                continue
            }
            if (resp.sessionExpired) {
                prewarmSession = null
                prewarmSubmittedPlaylist = false
                prewarmUploadedBatchKeys.clear()
                prewarmUploadedAudioRelayWindows.clear()
                prewarmAudioRelayStage1Uploaded = false
                delay(1200L)
                continue
            }
            if (resp.preparationError.isNotBlank() && prewarmCues.isEmpty()) {
                prewarmState = PrewarmLifecycleState.FAILED
                return
            }

            val cleanSubs = resp.subtitles.filterNot { it.hardsubOcr && isHallucinatedOcrText(it.textVi) }
            mergeIncomingCuesInto(prewarmCues, cleanSubs)
            if (resp.readyUntil > 0.0) {
                addRangeInto(prewarmCoveredRanges, 0.0, resp.readyUntil)
                prewarmReadyUntilSec = maxOf(prewarmReadyUntilSec, resp.readyUntil)
            }
            prewarmPreparing = resp.preparing
            prewarmComplete = resp.complete
            prewarmStage1Ready = resp.stage1Ready || resp.complete || resp.readyUntil >= PREWARM_STAGE1_LIMIT_SEC - 5.0

            resp.hlsRelay?.let { pumpPrewarmHlsRelayAsync(activePre, it, cand, targetGen, myPreGen) }
            resp.audioRelay?.let { pumpPrewarmAudioRelayAsync(activePre, it, cand, targetGen, myPreGen) }
            if (movieSettings.dubEnabled) {
                prefetchPrewarmOpeningAudio(cleanSubs, targetGen, myPreGen)
            }

            if (prewarmComplete) {
                prewarmState = PrewarmLifecycleState.COMPLETE
                return
            }
            if (resp.deferred) {
                delay(PREWARM_DEFERRED_DELAY_MS)
                continue
            }
            if (!stage2Unlocked && prewarmStage1Ready) {
                prewarmState = PrewarmLifecycleState.STAGE1_HOLDING
                delay(2000L)
                continue
            }
            delay(if (resp.preparing) PREWARM_IDLE_PUMP_DELAY_MS else 2500L)
        }
    }

    private suspend fun createPrewarmSession(
        serverUrl: String,
        cand: NextEpisodeCandidate,
        targetGen: Int,
        myPreGen: Int,
    ): Boolean {
        if (currentPrewarmAllowance() == PrewarmAllowance.NONE) return false
        val identity = buildIdentityForEpisode(
            ep = cand.episode,
            loadResp = cand.loadResponse ?: host.currentLoadResponse(),
            fallbackMediaKey = currentMediaId.ifBlank { resolveMediaId(cand.episode, cand.streamUrl) },
        )
        var chosenMode = movieSettings.sourceMode
        var inlineCuesJson: JSONArray? = null
        var subtitleUrl: String? = null
        var enableAsr = false
        var playlistUrl: String? = null
        var playlistText: String? = null
        val resolvedVideoUrl = cand.streamUrl

        when (chosenMode) {
            HsAiSourceMode.FILE -> return false
            HsAiSourceMode.SUB -> {
                val target = pickTargetSubtitle(cand.subtitles, "") ?: run {
                    prewarmNoNextEp = true
                    return false
                }
                val parsed = resolveSubtitleCues(target)
                if (parsed.isNotEmpty()) {
                    inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                } else {
                    subtitleUrl = target.url
                }
            }
            HsAiSourceMode.OCR, HsAiSourceMode.OCR_TRANSLATE, HsAiSourceMode.AUDIO -> {
                enableAsr = true
                if (resolvedVideoUrl.isM3u8Url()) {
                    val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                        m3u8Url = resolvedVideoUrl,
                        referer = cand.referer,
                        headers = cand.streamHeaders,
                        webViewTextFetcher = null,
                    )
                    if (resolved != null) {
                        playlistUrl = resolved.playlistUrl
                        playlistText = resolved.playlistText
                    }
                }
            }
            HsAiSourceMode.AUTO -> {
                val autoSub = pickTargetSubtitle(cand.subtitles, "")
                if (autoSub != null) {
                    val parsed = resolveSubtitleCues(autoSub)
                    if (parsed.isNotEmpty()) {
                        inlineCuesJson = HsAiSubtitleParser.toInlineCuesJson(parsed)
                    } else {
                        subtitleUrl = autoSub.url
                    }
                } else if (resolvedVideoUrl.isM3u8Url()) {
                    enableAsr = true
                    val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                        m3u8Url = resolvedVideoUrl,
                        referer = cand.referer,
                        headers = cand.streamHeaders,
                        webViewTextFetcher = null,
                    )
                    if (resolved != null) {
                        playlistUrl = resolved.playlistUrl
                        playlistText = resolved.playlistText
                    }
                } else {
                    enableAsr = true
                    chosenMode = HsAiSourceMode.AUDIO
                }
            }
        }

        if (currentPrewarmAllowance() == PrewarmAllowance.NONE ||
            targetGen != generation ||
            myPreGen != prewarmGeneration ||
            !movieSettings.isActive
        ) {
            return false
        }

        val voice = effectiveVoiceId()
        val emotion = movieSettings.emotionMode.wireValue
        val preMultiPair = if (voice == HsAiDefaultVoices.AUTO_MULTI_VOICE_ID) effectiveMultiVoicePair() else null
        val payload = JSONObject()
            .put("bvid", identity.bvid)
            .put("cid", identity.cid)
            .put("page", identity.page)
            .put("platform", identity.platform)
            .put("title", identity.title)
            .put("url", cand.referer.ifBlank { resolvedVideoUrl })
            .put("streamReferer", cand.referer)
            .put("sourceMode", chosenMode.wireValue)
            .put("voice", voice)
            .put("emotionMode", emotion)
            .put("enableAsr", enableAsr)
            .put("duration", 0.0)
            .put("initialFrom", 0.0)
            .put("videoUrl", playlistUrl ?: resolvedVideoUrl)
            .put("isPrewarm", true)
        if (preMultiPair != null) {
            payload.put("maleVoice", preMultiPair.first)
            payload.put("femaleVoice", preMultiPair.second)
        }
        session?.sessionId?.takeIf { it.isNotBlank() }?.let { payload.put("parentSessionId", it) }
        if (!subtitleUrl.isNullOrBlank()) payload.put("subtitleUrl", subtitleUrl)
        if (inlineCuesJson != null) payload.put("inlineCues", inlineCuesJson)
        if (!playlistText.isNullOrBlank()) {
            payload.put("hlsPlaylistUrl", playlistUrl ?: resolvedVideoUrl)
            payload.put("hlsPlaylistText", playlistText)
        }

        val created = HsAiDubApiClient.createSession(serverUrl, payload)
        if (created == null) {
            prewarmState = PrewarmLifecycleState.FAILED
            return false
        }
        if (targetGen != generation || myPreGen != prewarmGeneration || !movieSettings.isActive) {
            CoroutineScope(Dispatchers.IO).launch {
                HsAiDubApiClient.cancelSession(serverUrl, created.sessionId, created.token)
            }
            return false
        }

        prewarmSession = created
        prewarmVoiceId = voice
        prewarmEmotionMode = emotion
        prewarmPlaylistUrl = playlistUrl
        prewarmPlaylistText = playlistText
        prewarmSubmittedPlaylist = !playlistText.isNullOrBlank()
        created.hlsRelay?.let { pumpPrewarmHlsRelayAsync(created, it, cand, targetGen, myPreGen) }
        created.audioRelay?.let { pumpPrewarmAudioRelayAsync(created, it, cand, targetGen, myPreGen) }
        return true
    }

    private fun pumpPrewarmHlsRelayAsync(
        activePre: HsAiSessionCreated,
        instruction: HsAiHlsRelayInstruction,
        cand: NextEpisodeCandidate,
        targetGen: Int,
        myPreGen: Int,
    ) {
        lateinit var relayJob: Job
        relayJob = scope.launch {
            if (targetGen != generation || myPreGen != prewarmGeneration || !movieSettings.isActive) return@launch
            if (currentPrewarmAllowance() == PrewarmAllowance.NONE) return@launch
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            if (instruction.mode == "playlist" && !prewarmSubmittedPlaylist && instruction.m3u8Url.isNotBlank()) {
                prewarmSubmittedPlaylist = true
                val resolved = HsAiHlsRelayHelper.resolveSanitizedVariantPlaylist(
                    m3u8Url = instruction.m3u8Url,
                    referer = instruction.referer.ifBlank { cand.referer },
                    headers = cand.streamHeaders,
                    webViewTextFetcher = null,
                )
                if (resolved != null && isActive && targetGen == generation && myPreGen == prewarmGeneration) {
                    prewarmPlaylistUrl = resolved.playlistUrl
                    prewarmPlaylistText = resolved.playlistText
                    val followUp = HsAiDubApiClient.submitHlsPlaylist(
                        serverUrl = serverUrl,
                        sessionId = activePre.sessionId,
                        token = activePre.token,
                        playlistUrl = resolved.playlistUrl,
                        playlistText = resolved.playlistText,
                    )
                    if (followUp != null && isActive && targetGen == generation && myPreGen == prewarmGeneration) {
                        pumpPrewarmHlsRelayAsync(activePre, followUp, cand, targetGen, myPreGen)
                    }
                }
                return@launch
            }

            if (instruction.mode == "segments" && instruction.batches.isNotEmpty()) {
                for (batch in instruction.batches) {
                    if (!isActive || targetGen != generation || myPreGen != prewarmGeneration || !movieSettings.isActive) break
                    if (currentPrewarmAllowance() == PrewarmAllowance.NONE) break
                    if (!prewarmUploadedBatchKeys.add(batch.batchKey)) continue
                    var normalizedFile: File? = null
                    try {
                        val normalized = HsAiHlsRelayHelper.fetchAndNormalizeRelayBatchToFile(
                            context = appContext,
                            batch = batch,
                            defaultHeaders = cand.streamHeaders,
                            webViewBytesFetcher = null,
                            onSegmentPts = { _, _, _ -> },
                        )
                        if (normalized == null || normalized.byteLength <= 0L) {
                            prewarmUploadedBatchKeys.remove(batch.batchKey)
                            continue
                        }
                        normalizedFile = normalized.file
                        if (!isActive || targetGen != generation || myPreGen != prewarmGeneration || !movieSettings.isActive) {
                            prewarmUploadedBatchKeys.remove(batch.batchKey)
                            break
                        }
                        val nextRelay = HsAiDubApiClient.uploadHlsBatchFile(
                            serverUrl = serverUrl,
                            sessionId = activePre.sessionId,
                            token = activePre.token,
                            batchKey = batch.batchKey,
                            file = normalized.file,
                            segPtsHeader = normalized.segPtsHeader,
                        )
                        if (nextRelay != null && isActive && targetGen == generation && myPreGen == prewarmGeneration) {
                            pumpPrewarmHlsRelayAsync(activePre, nextRelay, cand, targetGen, myPreGen)
                        } else if (nextRelay == null) {
                            prewarmUploadedBatchKeys.remove(batch.batchKey)
                        }
                    } catch (ce: CancellationException) {
                        prewarmUploadedBatchKeys.remove(batch.batchKey)
                        throw ce
                    } finally {
                        normalizedFile?.let { runCatching { it.delete() } }
                    }
                }
            }
        }
        prewarmHlsRelayJobs.add(relayJob)
        relayJob.invokeOnCompletion { prewarmHlsRelayJobs.remove(relayJob) }
    }

    private fun pumpPrewarmAudioRelayAsync(
        activePre: HsAiSessionCreated,
        instruction: HsAiAudioRelayInstruction,
        cand: NextEpisodeCandidate,
        targetGen: Int,
        myPreGen: Int,
    ) {
        scope.launch {
            if (targetGen != generation || myPreGen != prewarmGeneration || !movieSettings.isActive) return@launch
            if (currentPrewarmAllowance() == PrewarmAllowance.NONE) return@launch
            val mediaUrl = instruction.mediaUrl.ifBlank { cand.streamUrl }
            if (mediaUrl.isBlank()) return@launch
            val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
            val referer = instruction.referer.ifBlank { cand.referer }
            if (!prewarmAudioRelayStage1Uploaded) {
                prewarmAudioRelayStage1Uploaded = true
                val slice = HsAiHlsRelayHelper.fetchMediaSlice(
                    mediaUrl = mediaUrl,
                    referer = referer,
                    startByte = 0L,
                    endByte = instruction.stage1Bytes.coerceAtLeast(380_000L),
                ) ?: return@launch
                if (targetGen != generation || myPreGen != prewarmGeneration) return@launch
                HsAiDubApiClient.uploadAudioRelay(
                    serverUrl = serverUrl,
                    sessionId = activePre.sessionId,
                    token = activePre.token,
                    stage = "1",
                    mimeType = "audio/mp4",
                    totalBytes = 0L,
                    offsetSec = 0.0,
                    buffer = slice,
                )
            }
        }
    }

    private fun prefetchPrewarmOpeningAudio(
        incoming: List<HsAiSubtitleCue>,
        targetGen: Int,
        myPreGen: Int,
    ) {
        val serverUrl = HsAiDubPreferences.getServerUrl(appContext)
        val expectedVoice = prewarmVoiceId
        val expectedEmotion = prewarmEmotionMode
        val openingCues = incoming.filter {
            it.startSec <= PREWARM_PROMOTION_HEAD_SEC &&
                it.audioReady &&
                !it.silentCue &&
                !it.audioUrl.isNullOrBlank() &&
                (it.voiceId.isBlank() || it.voiceId == expectedVoice)
        }.take(PREWARM_PROMOTION_MAX_FILES)

        for (cue in openingCues) {
            if (currentPrewarmAllowance() == PrewarmAllowance.NONE) break
            val key = "${cue.voiceId}:$expectedEmotion:${cue.audioUrl.orEmpty()}"
            if (prewarmAudioFilesByKey.containsKey(key) || !prewarmDownloadingAudioKeys.add(key)) continue
            val url = cue.audioUrl ?: continue
            lateinit var job: Job
            job = scope.launch {
                try {
                    val file = HsAiDubApiClient.fetchCachedAudioFile(appContext, serverUrl, url)
                    if (file != null && isActive && targetGen == generation && myPreGen == prewarmGeneration) {
                        if (cue.audioDurationSec <= 0.0) {
                            withContext(Dispatchers.IO) {
                                dubAudioPlayer.probeAudioDurationSec(file)
                            }
                        }
                        prewarmAudioFilesByKey[key] = file
                    }
                } finally {
                    prewarmDownloadingAudioKeys.remove(key)
                }
            }
            prewarmPrefetchJobs.add(job)
            job.invokeOnCompletion { prewarmPrefetchJobs.remove(job) }
        }
    }

    private fun promotePrewarmToForeground(
        episode: ResultEpisode?,
        fallbackUrl: String,
        mediaId: String,
        epToken: String,
        loadedSettings: HsAiMovieSettings,
    ) {
        prewarmGeneration += 1
        prewarmJob?.cancel()
        prewarmJob = null
        synchronized(prewarmPrefetchJobs) { prewarmPrefetchJobs.toList().also { prewarmPrefetchJobs.clear() } }.forEach { it.cancel() }
        synchronized(prewarmHlsRelayJobs) { prewarmHlsRelayJobs.toList().also { prewarmHlsRelayJobs.clear() } }.forEach { it.cancel() }

        val promotedSession = prewarmSession ?: return
        val promotedCues = prewarmCues.toList()
        val promotedAudio = HashMap(prewarmAudioFilesByKey)
        val promotedRanges = prewarmCoveredRanges.map { it.clone() }
        val promotedReadyUntil = prewarmReadyUntilSec
        val promotedComplete = prewarmComplete
        val promotedPreparing = prewarmPreparing
        val promotedPlaylistText = prewarmPlaylistText
        val promotedSubmittedPlaylist = prewarmSubmittedPlaylist
        val promotedBatchKeys = prewarmUploadedBatchKeys.toList()
        val promotedAudioWindows = prewarmUploadedAudioRelayWindows.toList()
        val promotedAudioStage1 = prewarmAudioRelayStage1Uploaded
        resetPrewarmLocalFields()

        // Clean up Episode 1 foreground session (prewarmSession is already detached so it stays alive).
        stopSession(clearStatus = true)

        val myGen = ++generation
        currentMediaId = mediaId
        currentEpisodeToken = epToken
        autoRecoveredPoisonedCache = false
        forceBottomOcrRecovery = false
        movieSettings = loadedSettings
        overlayView?.applyStyle(
            movieSettings.neonText,
            movieSettings.maskHardsubBox,
            movieSettings.subFontScalePercent,
            movieSettings.subBottomPercent,
            movieSettings.subBgOpacityPercent,
        )
        host.onActiveStateChanged(movieSettings.isActive)
        applyConfiguredOriginalVolume()

        session = promotedSession
        sessionStartedStreamUrl = fallbackUrl
        sessionAttemptedStreamUrl = fallbackUrl
        sessionResolvedStreamUrl = fallbackUrl
        isConnectingSession = false
        isAwaitingSeekTranslation = false
        cues.addAll(promotedCues)
        audioFilesByKey.putAll(promotedAudio)
        coveredRanges.addAll(promotedRanges)
        readyUntilSec = promotedReadyUntil
        isComplete = promotedComplete
        isServerPreparing = !promotedComplete && promotedPreparing
        submittedClientPlaylist = promotedSubmittedPlaylist
        uploadedBatchKeys.addAll(promotedBatchKeys)
        uploadedAudioRelayWindows.addAll(promotedAudioWindows)
        audioRelayStage1Uploaded = promotedAudioStage1
        if (!promotedPlaylistText.isNullOrBlank()) {
            hlsTimeMapper.setPlaylist(promotedPlaylistText)
            host.syncExistingExoHlsState()
        }

        val startSec = currentCuePositionSec()
        val needsHold = shouldHoldPlaybackForBuffer(
            dubEnabled = movieSettings.dubEnabled,
            hasSession = true,
            isComplete = isComplete,
            isServerPreparing = isServerPreparing,
            readyUntilSec = getCoveredUntil(startSec),
            effectiveSec = startSec - (movieSettings.syncDelayMs / 1000.0),
            cues = cues,
            hasCachedAudio = { getValidCachedAudioFile(audioCacheKey(it)) != null },
            subVisible = movieSettings.subVisible,
            isConnecting = false,
            isAwaitingSeek = false,
        )
        if (needsHold) {
            isPausedByBuffer = true
            wantsAutoResumeWhenReady = true
            if (!host.isSettingsDialogOpen()) {
                wasPauseDispatchedForHold = true
                host.setPausedForBuffering(true)
            }
            overlayView?.showStatus("Đang hoàn thiện thuyết minh AI...")
        } else {
            isPausedByBuffer = false
            wantsAutoResumeWhenReady = true
            wasPauseDispatchedForHold = false
            overlayView?.showStatus("Sẵn sàng thuyết minh AI (Đã tải trước)", 2200L)
        }

        startTickLoop()
        startPollingLoop(myGen, initialPriority = 1)
        startHeartbeatLoop(myGen)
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
        private const val HEALTHY_BUFFER_AHEAD_SEC = 14.0
        internal const val HOLD_ENTER_IMMINENT_SEC = 2.8
        internal const val HOLD_RESUME_WINDOW_SEC = 6.5
        internal const val HOLD_RESUME_FIRST_CUE_SEC = 8.0
        internal const val HOLD_RESUME_MIN_CUES = 2
        internal const val HOLD_RESUME_COVERAGE_SEC = 4.5
        internal const val HOLD_ENTER_COVERAGE_SEC = 2.4
        internal const val MAX_PREFETCH_WINDOW_SEC = 90.0
        internal const val MAX_PREFETCH_CUES = 20
        internal const val MAX_CONCURRENT_AUDIO_DOWNLOADS = 4
        internal const val MAX_CONCURRENT_HLS_RELAY_UPLOADS = 1
        internal const val PREWARM_MIN_FOREGROUND_AHEAD_SEC = 75.0
        internal const val PREWARM_STAGE1_LIMIT_SEC = 185.0
        internal const val PREWARM_PROMOTION_HEAD_SEC = 60.0
        internal const val PREWARM_PROMOTION_MAX_FILES = 8
        private const val PREWARM_IDLE_PUMP_DELAY_MS = 1800L
        private const val PREWARM_DEFERRED_DELAY_MS = 4500L
        internal const val MAX_PRE_SHIFT_SEC = 0.20
        private const val MIN_TURN_GAP_SEC = 0.04
        internal const val MAX_DRIFT_SEC = 8.5
        internal const val CUE_OVERFLOW_TOLERANCE_SEC = 4.8

        internal fun shouldSkipOverflowedDueCue(
            dueCues: List<Pair<Int, HsAiSubtitleCue>>,
            cue: HsAiSubtitleCue,
            effectiveSec: Double,
            isCachedReady: (HsAiSubtitleCue) -> Boolean,
        ): Boolean {
            if (dueCues.size < 4) return false
            val hasNewerReadyDue = dueCues.any { (_, other) ->
                other.startSec > cue.startSec &&
                    !other.silentCue &&
                    isCachedReady(other)
            }
            return hasNewerReadyDue && effectiveSec > maxOf(cue.endSec + CUE_OVERFLOW_TOLERANCE_SEC, cue.startSec + 6.2)
        }

        internal fun shouldTriggerPoisonedCacheRecovery(
            alreadyRecovered: Boolean,
            existingCuesCount: Int,
            playedCuesCount: Int,
            cleanIncomingCount: Int,
            badHardsubCount: Int,
            totalIncomingCount: Int,
        ): Boolean = !alreadyRecovered &&
            existingCuesCount < 6 &&
            playedCuesCount == 0 &&
            cleanIncomingCount == 0 &&
            badHardsubCount >= 3 &&
            totalIncomingCount == badHardsubCount

        internal fun shouldAllowNextEpisodePrewarm(
            isActive: Boolean,
            isConnecting: Boolean,
            isAwaitingSeek: Boolean,
            isPausedByBuffer: Boolean,
            isHostPlaying: Boolean,
            foregroundHasSession: Boolean,
            foregroundComplete: Boolean,
            foregroundPreparing: Boolean,
            foregroundReadyUntilSec: Double,
            foregroundEffectiveSec: Double,
            foregroundPendingAudioDownloads: Int,
            foregroundActiveHlsRelayJobs: Int,
        ): PrewarmAllowance {
            if (!isActive || isConnecting || isAwaitingSeek || isPausedByBuffer || !isHostPlaying || !foregroundHasSession) {
                return PrewarmAllowance.NONE
            }
            val ep1FullyDone = foregroundComplete &&
                !foregroundPreparing &&
                foregroundPendingAudioDownloads == 0 &&
                foregroundActiveHlsRelayJobs == 0
            if (ep1FullyDone) {
                return PrewarmAllowance.STAGE2_FULL
            }
            val aheadSec = foregroundReadyUntilSec - foregroundEffectiveSec
            return if (aheadSec >= PREWARM_MIN_FOREGROUND_AHEAD_SEC) {
                PrewarmAllowance.STAGE1_HEAD
            } else {
                PrewarmAllowance.NONE
            }
        }

        private fun addRangeInto(ranges: MutableList<DoubleArray>, startSec: Double, endSec: Double) {
            val s = maxOf(0.0, startSec)
            val e = maxOf(s, endSec)
            if (!s.isFinite() || !e.isFinite() || e <= s + 0.05) return
            ranges += doubleArrayOf(s, e)
            ranges.sortBy { it[0] }
            val merged = ArrayList<DoubleArray>(ranges.size)
            for (r in ranges) {
                if (merged.isEmpty() || r[0] > merged.last()[1] + 0.6) {
                    merged += doubleArrayOf(r[0], r[1])
                } else {
                    merged.last()[1] = maxOf(merged.last()[1], r[1])
                }
            }
            ranges.clear()
            ranges.addAll(merged)
        }

        internal fun companionCueIdentityKey(cue: HsAiSubtitleCue): String =
            cue.cueId.takeIf { it.isNotBlank() } ?: "${cue.startSec}:${cue.endSec}"

        internal fun computeCueTriggerStart(
            cues: List<HsAiSubtitleCue>,
            cueIdx: Int,
            cue: HsAiSubtitleCue,
            probedAudioDurSec: Double = 0.0,
            userVoiceSpeed: Float = 1.0f,
        ): Double {
            val start = cue.startSec
            if (cue.silentCue) return start
            val safeUserSpeed = userVoiceSpeed.coerceIn(0.8f, 2.0f).toDouble()
            val rawAudioDur = when {
                cue.audioDurationSec > 0.05 -> cue.audioDurationSec
                probedAudioDurSec > 0.05 -> probedAudioDurSec
                else -> 0.0
            }
            if (rawAudioDur <= 0.1) return start
            val audioDur = rawAudioDur / safeUserSpeed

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
                        nextC.audioDurationSec / safeUserSpeed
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
            lowResourceDevice: Boolean = false,
            userVoiceSpeed: Float = 1.0f,
        ): Float {
            val safeUserSpeed = userVoiceSpeed.coerceIn(0.8f, 2.0f).toDouble()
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

            var chainRate = 0.0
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

            val calmBacklogThreshold = if (lowResourceDevice) 0.95 else 0.8
            val relRate: Double = if (
                (audioDuration / safeUserSpeed) <= effectiveSlot + 0.12 &&
                (chainRate / safeUserSpeed) <= 1.04 &&
                backlogDelay < calmBacklogThreshold &&
                backlogQueueSize < 2 &&
                !hasRecFloor
            ) {
                safeUserSpeed
            } else {
                var cap: Double
                var desired: Double
                if (backlogDelay < calmBacklogThreshold && backlogQueueSize < 2) {
                    if (hasTightNext && ((audioDuration / safeUserSpeed) > effectiveSlot + 0.05 || (chainRate / safeUserSpeed) > 1.04)) {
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
                cap = if (lowResourceDevice) {
                    maxOf(safeUserSpeed, minOf(cap, 1.42))
                } else {
                    maxOf(cap, safeUserSpeed)
                }
                minOf(cap, maxOf(safeUserSpeed, desired))
            }
            val clampedHost = baseVideoSpeed.coerceIn(0.75f, 1.6f)
            val autoMax = if (lowResourceDevice) 1.42f else 1.75f
            val maxSpeed = maxOf(autoMax, safeUserSpeed.toFloat() * clampedHost).coerceAtMost(2.25f)
            return (relRate.toFloat() * clampedHost).coerceIn(0.75f, maxSpeed)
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
            if (s.length >= 5 && (nonWordChars.toDouble() / s.length) > 0.55 && words.size <= 3) return true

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
            if (adjDups >= 3) return true
            if (wFold.size >= 5 && (wFold.toSet().size.toDouble() / wFold.size) <= 0.45) return true
            if (wFold.size >= 5) {
                val collapseCnt = wFold.count { it in OCR_COLLAPSE_WORDS }
                if ((collapseCnt.toDouble() / wFold.size) >= 0.85 &&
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
            isCurrentlyHolding: Boolean = true,
            playedCueKeys: Set<String> = emptySet(),
            totalDurationSec: Double = 0.0,
            imminentWindowSec: Double = HOLD_ENTER_IMMINENT_SEC,
        ): Boolean {
            if ((!dubEnabled && !subVisible) || (!hasSession && !isConnecting) || isComplete) return false
            if (isConnecting || !hasSession || isAwaitingSeek) return true
            val isPlayable = { c: HsAiSubtitleCue -> c.silentCue || (c.audioReady && c.audioUrl.isNullOrBlank()) || (c.audioReady && !c.audioUrl.isNullOrBlank() && hasCachedAudio(c)) }
            val knownDur = if (totalDurationSec.isFinite() && totalDurationSec > 1.0) totalDurationSec else 0.0
            val effectiveEnd = if (knownDur > 0.0) maxOf(0.0, knownDur - 0.35) else Double.POSITIVE_INFINITY
            val reqResumeCov = minOf(effectiveSec + HOLD_RESUME_COVERAGE_SEC, effectiveEnd)
            val reqEnterCov = minOf(effectiveSec + HOLD_ENTER_COVERAGE_SEC, effectiveEnd)
            val reqNearResume = minOf(effectiveSec + 1.0, effectiveEnd)
            val reqNearEnter = minOf(effectiveSec + 0.8, effectiveEnd)

            if (knownDur > 0.0 && effectiveSec >= knownDur - 0.5) {
                val hasPendingAtTail = cues.any {
                    it.endSec > effectiveSec + 0.05 &&
                        !it.silentCue &&
                        !playedCueKeys.contains(companionCueIdentityKey(it)) &&
                        (dubEnabled && !isPlayable(it))
                }
                if (!hasPendingAtTail) return false
            }

            if (!dubEnabled) {
                if (isCurrentlyHolding) {
                    val hasUpcomingSub = cues.any { it.endSec > effectiveSec + 0.05 && it.startSec <= effectiveSec + HOLD_RESUME_FIRST_CUE_SEC }
                    return !hasUpcomingSub && readyUntilSec < reqResumeCov
                }
                val hasUpcomingSub = cues.any { it.endSec > effectiveSec + 0.05 && it.startSec <= effectiveSec + 4.0 }
                return !hasUpcomingSub && readyUntilSec < reqEnterCov
            }

            if (isCurrentlyHolding) {
                val upcoming = cues
                    .filter {
                        it.endSec > effectiveSec + 0.05 &&
                            it.startSec <= effectiveSec + HOLD_RESUME_FIRST_CUE_SEC &&
                            !it.silentCue &&
                            !playedCueKeys.contains(companionCueIdentityKey(it))
                    }
                    .sortedBy { it.startSec }
                if (upcoming.isNotEmpty()) {
                    if (!isPlayable(upcoming[0])) return true
                    val runway = upcoming.filter { it.startSec <= effectiveSec + HOLD_RESUME_WINDOW_SEC }.take(HOLD_RESUME_MIN_CUES)
                    return runway.any { !isPlayable(it) }
                }
                return (isServerPreparing || readyUntilSec < reqNearResume) &&
                    readyUntilSec < reqResumeCov
            }

            val imminentMissing = cues.any {
                it.endSec > effectiveSec + 0.05 &&
                    it.startSec <= effectiveSec + imminentWindowSec &&
                    !it.silentCue &&
                    !playedCueKeys.contains(companionCueIdentityKey(it)) &&
                    !isPlayable(it)
            }
            if (imminentMissing) return true

            val hasAnyUpcomingCue = cues.any {
                it.endSec > effectiveSec + 0.05 &&
                    it.startSec <= effectiveSec + HOLD_RESUME_FIRST_CUE_SEC &&
                    !it.silentCue
            }
            if (!hasAnyUpcomingCue) {
                return readyUntilSec < reqEnterCov
            }
            return false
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
            if (!cue.audioUrl.isNullOrBlank() && cue.audioUrl == lastSpokenAudioUrl && cue.startSec <= lastSpokenEndSec + 0.45) {
                return true
            }
            val norm = normalizeSubtitleForDedup(cue.textVi)
            return norm.isNotEmpty() &&
                norm == lastSpokenNormText &&
                cue.startSec <= lastSpokenEndSec + 0.45
        }
    }
}
