package com.lagradost.cloudstream3.hs.providers

import org.json.JSONArray
import org.json.JSONObject

internal data class KKPhimEpisodeData(
    val name: String?,
    val id: String?,
    val streamUrl: String?,
    val embedUrl: String?,
)

internal data class KKPhimServerData(
    val name: String,
    val episodes: List<KKPhimEpisodeData>,
)

internal data class KKPhimDetail(
    val movie: JSONObject,
    val servers: List<KKPhimServerData>,
) {
    val playableEpisodes: List<KKPhimEpisodeData>
        get() = servers.flatMap(KKPhimServerData::episodes)

    /** KKPHIM's `single` type remains a movie even when several language servers exist. */
    val isSeries: Boolean
        get() = movie.optString("type") != "single"
}

/** Normalizes both the legacy `/phim` and current `/v1/api/phim` response shapes. */
internal object KKPhimDetailParser {
    fun parse(root: JSONObject): KKPhimDetail? {
        val data = root.optJSONObject("data") ?: root
        val movie = data.optJSONObject("item")
            ?: root.optJSONObject("movie")
            ?: root.optJSONObject("item")
            ?: return null
        val rawServers = movie.optJSONArray("episodes")
            ?: data.optJSONArray("episodes")
            ?: root.optJSONArray("episodes")
            ?: JSONArray()

        val servers = rawServers.objects().mapIndexedNotNull { serverIndex, server ->
            val episodes = (server.optJSONArray("server_data") ?: server.optJSONArray("items") ?: JSONArray())
                .objects()
                .mapNotNull { row ->
                    val streamUrl = row.nonBlankString("link_m3u8") ?: row.nonBlankString("m3u8")
                    val embedUrl = row.nonBlankString("link_embed") ?: row.nonBlankString("embed")
                    if (streamUrl == null && embedUrl == null) return@mapNotNull null
                    KKPhimEpisodeData(
                        name = row.nonBlankString("name"),
                        id = row.nonBlankString("slug"),
                        streamUrl = streamUrl,
                        embedUrl = embedUrl,
                    )
                }
            if (episodes.isEmpty()) return@mapIndexedNotNull null
            KKPhimServerData(
                name = server.nonBlankString("server_name") ?: "Máy chủ ${serverIndex + 1}",
                episodes = episodes,
            )
        }
        return KKPhimDetail(movie = movie, servers = servers)
    }

    private fun JSONArray.objects(): List<JSONObject> =
        (0 until length()).mapNotNull(::optJSONObject)

    private fun JSONObject.nonBlankString(key: String): String? =
        optString(key).trim().takeIf(String::isNotBlank)
}
