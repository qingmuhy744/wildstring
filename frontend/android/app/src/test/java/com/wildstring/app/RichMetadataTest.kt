package com.wildstring.app

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.wildstring.app.data.Api
import com.wildstring.app.data.CatalogQuery
import com.wildstring.app.data.Track
import com.wildstring.app.data.networkGson
import com.wildstring.app.ui.simplePlaylistRules
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class RichMetadataTest {
    @Test fun trackParsesRichMetadataWithoutChangingArtistDisplay() {
        val track = networkGson().fromJson(
            """{"id":"one","title":"Song","artists":["A","B"],"duration_ms":12000,"artist_credit":"A featuring B",
                "album_artist_credit":"A","composers":["C"],"lyricists":["L"],"arrangers":["R"],"vocalists":["V"],
                "tags":["伤感"],"genres":["华语流行"],"release_date":"2010-04-20","original_date":"2009",
                "label":"海蝶音乐","catalog_number":"HD-001","description":"A note"}""",
            Track::class.java,
        )
        assertEquals("A / B", track.artist)
        assertEquals("A featuring B", track.artistCredit)
        assertEquals("A", track.albumArtistCredit)
        assertEquals(listOf("C"), track.composers)
        assertEquals(listOf("L"), track.lyricists)
        assertEquals(listOf("R"), track.arrangers)
        assertEquals(listOf("V"), track.vocalists)
        assertEquals(listOf("伤感"), track.tags)
        assertEquals(listOf("华语流行"), track.genres)
        assertEquals("2010-04-20", track.releaseDate)
        assertEquals("2009", track.originalDate)
        assertEquals("海蝶音乐", track.label)
        assertEquals("HD-001", track.catalogNumber)
        assertEquals("A note", track.description)
    }

    @Test fun legacyTracksUseDefaultsInNetworkAndCache() {
        val expected = Track("one", "Song", listOf("A"), null, 12000)
        val legacy = """{"id":"one","title":"Song","artists":["A"],"duration_ms":12000}"""
        for (gson in listOf(networkGson(), Gson())) {
            assertEquals(expected, gson.fromJson(legacy, Track::class.java))
        }
    }

    @Test fun metadataFiltersHaveIndependentCatalogKeysAndKeepTitleIndex() {
        val base = CatalogQuery(kind = "tracks")
        val queries = listOf(base, base.copy(tagFilter = "test"), base.copy(genreFilter = "test"), base.copy(labelFilter = "test"))
        assertEquals(4, queries.map { it.key }.toSet().size)
        assertTrue(queries.all { it.indexed })
        assertEquals(base.key, base.copy(tagFilter = " ").key)
        assertEquals(base.key, queries.last().withoutMetadataFilters().key)
    }

    @Test fun retrofitEncodesMetadataQueriesForTracksAndIndex() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create(networkGson())).build().create(Api::class.java)
            server.enqueue(MockResponse().setBody("""{"items":[],"total":0,"limit":50,"offset":0}"""))
            server.enqueue(MockResponse().setBody("""{"kind":"tracks","total":0,"groups":[]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[],"total":0,"limit":50,"offset":0}"""))
            val tracks = server.url("/api/v1/tracks").toString()
            api.tracks(tracks, "", tag = "伤感", genre = "节奏 & 布鲁斯", label = "A+B")
            api.browseIndex("tracks", "", tag = "伤感", genre = "节奏 & 布鲁斯", label = "A+B")
            api.tracks(tracks, "")
            for (path in listOf("/api/v1/tracks", "/api/v1/browse-index")) {
                val url = server.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!
                assertEquals(path, url.encodedPath)
                assertEquals("伤感", url.queryParameter("tag"))
                assertEquals("节奏 & 布鲁斯", url.queryParameter("genre"))
                assertEquals("A+B", url.queryParameter("label"))
            }
            val unfiltered = server.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!
            assertFalse(unfiltered.queryParameterNames.any { it in setOf("tag", "genre", "label") })
        }
    }

    @Test fun simplePlaylistSupportsMetadataAndExistingRules() {
        assertEquals(
            JsonParser.parseString("""{"all":[{"is":{"loved":true}},{"contains":{"artist":"A"}},{"contains":{"tag":"伤感"}},
                {"contains":{"genre":"华语流行"}},{"notInTheLast":{"lastPlayed":30}}],"sort":"lastPlayed","order":"asc","limit":100}"""),
            simplePlaylistRules(true, "A", " 伤感 ", "华语流行", "30"),
        )
        val tagOnly = simplePlaylistRules(false, "", "伤感", " ", "")
        assertEquals(JsonParser.parseString("""[{"contains":{"tag":"伤感"}}]"""), tagOnly["all"])
    }
}
