package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * App-scoped background booster for Pre-Dub 0s jobs initiated from the player.
 * Lives independently of the player screen so even when the user backs out to browse
 * other movies, locked-IP `.ts` segments continue relaying to the HF Space until done.
 */
object HsAiPredubBackgroundBooster {
    private const val TAG = "HsAiPredubBooster"
    private const val MAX_CONCURRENT_JOBS = 2
    private const val MAX_POLL_CYCLES = 200
    private const val IDLE_POLL_DELAY_MS = 3500L

    private val boosterScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    fun startMonitoring(
        appContext: Context,
        serverUrl: String,
        created: HsAiClientPredubCreated,
        defaultHeaders: Map<String, String> = emptyMap(),
        defaultReferer: String = "",
    ) {
        val jobId = created.jobId.trim()
        val relayToken = created.relayToken.trim()
        if (jobId.isEmpty() || relayToken.isEmpty()) return
        if (activeJobs[jobId]?.isActive == true) return
        if (activeJobs.size >= MAX_CONCURRENT_JOBS) {
            val iter = activeJobs.entries.iterator()
            while (iter.hasNext()) {
                if (!iter.next().value.isActive) iter.remove()
            }
        }
        if (activeJobs.size >= MAX_CONCURRENT_JOBS) {
            Log.w(TAG, "Skipping booster for $jobId: max concurrent jobs reached")
            return
        }

        val ctx = appContext.applicationContext
        val headersSnapshot = LinkedHashMap<String, String>(defaultHeaders).apply {
            if (defaultReferer.isNotBlank() && keys.none { it.equals("Referer", ignoreCase = true) }) {
                put("Referer", defaultReferer)
            }
        }

        val job = boosterScope.launch {
            val uploadedKeys = HashSet<String>()
            try {
                for (cycle in 0 until MAX_POLL_CYCLES) {
                    if (!isActive) break
                    val poll = HsAiDubApiClient.getPredubRelayState(serverUrl, jobId, relayToken)
                    if (poll == null) {
                        delay(IDLE_POLL_DELAY_MS)
                        continue
                    }
                    when (poll.status.lowercase()) {
                        "completed", "failed", "cancelled" -> {
                            Log.d(TAG, "Pre-Dub $jobId finished with status=${poll.status}")
                            return@launch
                        }
                    }

                    val hr = poll.hlsRelay
                    if (hr?.mode == "segments" && hr.batches.isNotEmpty()) {
                        var pushedAny = false
                        for (batch in hr.batches) {
                            if (!isActive) break
                            if (batch.batchKey.isBlank() || uploadedKeys.contains(batch.batchKey)) continue
                            var tmpBatch: NormalizedRelayBatchFile? = null
                            try {
                                tmpBatch = HsAiHlsRelayHelper.fetchAndNormalizeRelayBatchToFile(
                                    context = ctx,
                                    batch = batch,
                                    defaultHeaders = headersSnapshot,
                                    webViewBytesFetcher = null,
                                )
                                if (tmpBatch != null) {
                                    val ok = HsAiDubApiClient.uploadPredubHlsBatchFile(
                                        serverUrl = serverUrl,
                                        jobId = jobId,
                                        relayToken = relayToken,
                                        batchKey = batch.batchKey,
                                        file = tmpBatch.file,
                                        segPtsHeader = tmpBatch.segPtsHeader,
                                    )
                                    if (ok) {
                                        uploadedKeys.add(batch.batchKey)
                                        pushedAny = true
                                    }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Log.w(TAG, "Relay batch ${batch.batchKey} failed for $jobId: ${t.message}")
                            } finally {
                                tmpBatch?.file?.let { runCatching { it.delete() } }
                            }
                        }
                        if (pushedAny) continue
                    }
                    delay(IDLE_POLL_DELAY_MS)
                }
            } finally {
                activeJobs.remove(jobId)
            }
        }
        activeJobs[jobId] = job
    }
}
