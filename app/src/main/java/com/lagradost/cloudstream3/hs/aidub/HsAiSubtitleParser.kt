package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ParsedSubtitleCue(
    val startSec: Double,
    val endSec: Double,
    val text: String,
)

object HsAiSubtitleParser {
    private val assOverrideRegex = Regex("""\{[^}]*\}""")
    private val htmlTagRegex = Regex("""<[^>]+>""")
    private val speakerMarkerRegex = Regex("""^\s*(?:>{2,}|&gt;{2,})\s*""")
    private val timecodeRangeRegex = Regex(
        """(\d{1,2}:)?(\d{1,2}):(\d{1,2})(?:[.,](\d{1,3}))?\s*-->\s*(\d{1,2}:)?(\d{1,2}):(\d{1,2})(?:[.,](\d{1,3}))?"""
    )

    suspend fun loadFromUri(context: Context, uriString: String): List<ParsedSubtitleCue> =
        withContext(Dispatchers.IO) {
            val uri = Uri.parse(uriString)
            val raw = context.contentResolver.openInputStream(uri)?.use { stream ->
                stream.readBytes().toString(Charsets.UTF_8)
            }.orEmpty()
            parseSubtitleText(raw, uriString)
        }

    suspend fun loadFromUrl(url: String, headers: Map<String, String> = emptyMap()): List<ParsedSubtitleCue> =
        withContext(Dispatchers.IO) {
            val clean = url.trim()
            if (clean.isBlank()) return@withContext emptyList()
            val response = runCatching {
                app.get(clean, headers = headers, timeout = 15, allowRedirects = true)
            }.getOrNull() ?: return@withContext emptyList()
            if (!response.okhttpResponse.isSuccessful) return@withContext emptyList()
            parseSubtitleText(response.text, clean)
        }

    fun toInlineCuesJson(cues: List<ParsedSubtitleCue>): JSONArray = JSONArray().apply {
        cues.forEach { cue ->
            put(
                JSONObject()
                    .put("start", cue.startSec)
                    .put("end", cue.endSec)
                    .put("text", cue.text)
            )
        }
    }

    fun parseSubtitleText(rawText: String, fileNameOrUrl: String = ""): List<ParsedSubtitleCue> {
        val text = rawText.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return emptyList()

        val lowerHint = fileNameOrUrl.lowercase()
        if (text.startsWith("{") || lowerHint.endsWith(".json") || lowerHint.contains("fmt=json3")) {
            val jsonCues = parseJsonSubtitles(text)
            if (jsonCues.isNotEmpty()) return jsonCues
        }

        if (lowerHint.endsWith(".ass") || lowerHint.endsWith(".ssa") ||
            (text.contains("[Events]") && text.contains("Dialogue:"))
        ) {
            val assCues = parseAssSubtitles(text)
            if (assCues.isNotEmpty()) return assCues
        }

        return parseSrtOrVttSubtitles(text)
    }

    private fun parseJsonSubtitles(text: String): List<ParsedSubtitleCue> {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<ParsedSubtitleCue>()

        // YouTube json3 format
        val events = obj.optJSONArray("events")
        if (events != null) {
            for (i in 0 until events.length()) {
                val ev = events.optJSONObject(i) ?: continue
                val segs = ev.optJSONArray("segs") ?: continue
                val sb = StringBuilder()
                for (j in 0 until segs.length()) {
                    sb.append(segs.optJSONObject(j)?.optString("utf8").orEmpty())
                }
                val cleanText = cleanCueText(sb.toString())
                if (cleanText.isEmpty()) continue
                val startSec = ev.optDouble("tStartMs", 0.0) / 1000.0
                val durSec = ev.optDouble("dDurationMs", 2500.0).coerceAtLeast(300.0) / 1000.0
                out += ParsedSubtitleCue(startSec, startSec + durSec, cleanText)
            }
            if (out.isNotEmpty()) return normalizeCues(out)
        }

        // Bilibili subtitle JSON format
        val body = obj.optJSONArray("body")
        if (body != null) {
            for (i in 0 until body.length()) {
                val item = body.optJSONObject(i) ?: continue
                val cleanText = cleanCueText(item.optString("content"))
                if (cleanText.isEmpty()) continue
                val startSec = item.optDouble("from", 0.0)
                val endSec = item.optDouble("to", startSec + 2.0).coerceAtLeast(startSec + 0.3)
                out += ParsedSubtitleCue(startSec, endSec, cleanText)
            }
            if (out.isNotEmpty()) return normalizeCues(out)
        }

        return emptyList()
    }

    private fun parseAssSubtitles(text: String): List<ParsedSubtitleCue> {
        val out = mutableListOf<ParsedSubtitleCue>()
        var textFieldIndex = 9
        text.split(Regex("\r?\n")).forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("Format:", ignoreCase = true) && line.contains("Text", ignoreCase = true)) {
                val cols = line.substringAfter(':').split(',')
                val idx = cols.indexOfFirst { it.trim().equals("Text", ignoreCase = true) }
                if (idx >= 0) textFieldIndex = idx
                return@forEach
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) return@forEach
            val body = line.substringAfter(':')
            val parts = body.split(',', limit = textFieldIndex + 1)
            if (parts.size <= textFieldIndex) return@forEach
            val startSec = parseTimestampSec(parts[1].trim()) ?: return@forEach
            val endSec = parseTimestampSec(parts[2].trim()) ?: return@forEach
            val rawDialogue = parts[textFieldIndex]
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
                .replace(assOverrideRegex, "")
            val cleanText = cleanCueText(rawDialogue)
            if (cleanText.isNotEmpty() && endSec > startSec) {
                out += ParsedSubtitleCue(startSec, endSec, cleanText)
            }
        }
        return normalizeCues(out)
    }

    private fun parseSrtOrVttSubtitles(text: String): List<ParsedSubtitleCue> {
        val out = mutableListOf<ParsedSubtitleCue>()
        val lines = text.split(Regex("\r?\n"))
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            val match = timecodeRangeRegex.find(line)
            if (match == null) {
                i += 1
                continue
            }
            val startSec = matchTimestampGroup(match, 1)
            val endSec = matchTimestampGroup(match, 5)
            i += 1
            val body = StringBuilder()
            while (i < lines.size) {
                val cur = lines[i].trim()
                if (cur.isEmpty()) break
                if (timecodeRangeRegex.containsMatchIn(cur)) break
                if (cur.all(Char::isDigit) && i + 1 < lines.size && timecodeRangeRegex.containsMatchIn(lines[i + 1])) {
                    break
                }
                if (body.isNotEmpty()) body.append(' ')
                body.append(cur)
                i += 1
            }
            val cleanText = cleanCueText(body.toString())
            if (cleanText.isNotEmpty() && startSec != null && endSec != null && endSec > startSec) {
                out += ParsedSubtitleCue(startSec, endSec, cleanText)
            }
            i += 1
        }
        return normalizeCues(out)
    }

    private fun matchTimestampGroup(m: MatchResult, startGroup: Int): Double? {
        val hasHours = !m.groupValues[startGroup].isEmpty()
        val p1 = if (hasHours) m.groupValues[startGroup].trimEnd(':').toDoubleOrNull() ?: 0.0 else 0.0
        val p2 = m.groupValues[startGroup + 1].toDoubleOrNull() ?: return null
        val p3 = m.groupValues[startGroup + 2].toDoubleOrNull() ?: return null
        val msStr = m.groupValues[startGroup + 3].padEnd(3, '0').take(3)
        val ms = (msStr.toDoubleOrNull() ?: 0.0) / 1000.0
        return if (hasHours) {
            p1 * 3600.0 + p2 * 60.0 + p3 + ms
        } else {
            p2 * 60.0 + p3 + ms
        }
    }

    private fun parseTimestampSec(raw: String): Double? {
        val parts = raw.trim().split(':')
        if (parts.size < 2 || parts.size > 3) return null
        val secPart = parts.last().replace(',', '.')
        val sec = secPart.toDoubleOrNull() ?: return null
        return when (parts.size) {
            2 -> (parts[0].toDoubleOrNull() ?: return null) * 60.0 + sec
            else -> (parts[0].toDoubleOrNull() ?: return null) * 3600.0 +
                (parts[1].toDoubleOrNull() ?: return null) * 60.0 + sec
        }
    }

    internal fun cleanCueText(raw: String): String =
        raw.replace(assOverrideRegex, "")
            .replace(htmlTagRegex, "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(speakerMarkerRegex, "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun normalizeCues(cues: List<ParsedSubtitleCue>): List<ParsedSubtitleCue> =
        cues.sortedWith(compareBy<ParsedSubtitleCue> { it.startSec }.thenBy { it.endSec })
}

