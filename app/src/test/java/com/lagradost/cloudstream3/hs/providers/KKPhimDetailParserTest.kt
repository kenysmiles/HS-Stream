package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KKPhimDetailParserTest {
    @Test
    fun `parses NGUONC server items with embed only playback`() {
        val detail = requireNotNull(KKPhimDetailParser.parse(JSONObject("""
            {"movie":{"episodes":[{"server_name":"Vietsub","items":[
                {"name":"1","slug":"tap-1","embed":"https://embed.streamc.xyz/embed.php?hash=sample"}
            ]}]}}
        """.trimIndent())))
        val episode = detail.servers.single().episodes.single()
        assertEquals("tap-1", episode.id)
        assertEquals("https://embed.streamc.xyz/embed.php?hash=sample", episode.embedUrl)
        assertEquals(null, episode.streamUrl)
    }

    @Test
    fun `parses legacy detail response with root episodes`() {
        val detail = KKPhimDetailParser.parse(JSONObject(legacyDetail))

        assertNotNull(detail)
        assertEquals("Legacy Series", detail?.movie?.optString("name"))
        assertEquals(1, detail?.servers?.size)
        assertEquals(2, detail?.servers?.single()?.episodes?.size)
        assertTrue(detail?.isSeries == true)
    }

    @Test
    fun `parses v1 detail response with episodes inside item`() {
        val detail = KKPhimDetailParser.parse(JSONObject(v1Detail))

        assertNotNull(detail)
        assertEquals("V1 Series", detail?.movie?.optString("name"))
        assertEquals("Vietsub", detail?.servers?.single()?.name)
        assertEquals("https://cdn.example/episode-1.m3u8", detail?.servers?.single()?.episodes?.single()?.streamUrl)
        assertTrue(detail?.isSeries == true)
    }

    @Test
    fun `single movie with duplicate language servers stays a movie`() {
        val detail = KKPhimDetailParser.parse(JSONObject(singleMovie))

        assertNotNull(detail)
        assertFalse(detail?.isSeries ?: true)
        assertEquals(2, detail?.servers?.size)
        assertEquals(2, detail?.playableEpisodes?.size)
    }

    @Test
    fun `drops rows without a stream or embed url`() {
        val detail = KKPhimDetailParser.parse(JSONObject(v1DetailWithEmptyRow))

        assertNotNull(detail)
        assertTrue(detail?.playableEpisodes?.isEmpty() == true)
    }

    @Test
    fun `maps single movies to the CloudStream movie contract`() = runBlocking {
        val detail = requireNotNull(KKPhimDetailParser.parse(JSONObject(singleMovie)))

        val response = KKPhimProvider().buildLoadResponse(
            "https://phimapi.com/phim/one-movie",
            "one-movie",
            detail,
        )

        assertTrue(response is MovieLoadResponse)
        assertEquals(2, JSONObject((response as MovieLoadResponse).dataUrl).getJSONArray("streams").length())
    }

    @Test
    fun `maps episodic titles to the CloudStream series contract`() = runBlocking {
        val detail = requireNotNull(KKPhimDetailParser.parse(JSONObject(legacyDetail)))

        val response = KKPhimProvider().buildLoadResponse(
            "https://phimapi.com/phim/legacy-series",
            "legacy-series",
            detail,
        )

        assertTrue(response is TvSeriesLoadResponse)
        assertEquals(2, (response as TvSeriesLoadResponse).episodes.size)
    }

    private companion object {
        val legacyDetail = """
            {
              "status": true,
              "movie": {"_id":"legacy-id","name":"Legacy Series","slug":"legacy-series","type":"series"},
              "episodes": [{
                "server_name":"Vietsub",
                "server_data":[
                  {"name":"Tập 1","slug":"tap-1","link_m3u8":"https://cdn.example/1.m3u8","link_embed":""},
                  {"name":"Tập 2","slug":"tap-2","link_m3u8":"https://cdn.example/2.m3u8","link_embed":""}
                ]
              }]
            }
        """.trimIndent()

        val v1Detail = """
            {
              "status":"success",
              "data":{"item":{
                "_id":"v1-id","name":"V1 Series","slug":"v1-series","type":"series",
                "episodes":[{"server_name":"Vietsub","server_data":[
                  {"name":"Tập 1","slug":"tap-1","link_m3u8":"https://cdn.example/episode-1.m3u8","link_embed":""}
                ]}]
              }}
            }
        """.trimIndent()

        val singleMovie = """
            {
              "status":"success",
              "data":{"item":{
                "_id":"movie-id","name":"One Movie","slug":"one-movie","type":"single",
                "episodes":[
                  {"server_name":"Vietsub","server_data":[{"name":"Full","slug":"full-sub","link_m3u8":"https://cdn.example/sub.m3u8"}]},
                  {"server_name":"Lồng tiếng","server_data":[{"name":"Full","slug":"full-dub","link_embed":"https://embed.example/dub"}]}
                ]
              }}
            }
        """.trimIndent()

        val v1DetailWithEmptyRow = """
            {
              "status":"success",
              "data":{"item":{
                "_id":"empty-id","name":"Empty","slug":"empty","type":"series",
                "episodes":[{"server_name":"Vietsub","server_data":[{"name":"Tập 1","slug":"tap-1"}]}]
              }}
            }
        """.trimIndent()
    }
}
