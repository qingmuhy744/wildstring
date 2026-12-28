package com.wildstring.app

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.wildstring.app.data.Api
import com.wildstring.app.data.AuthStatus
import com.wildstring.app.data.CatalogPage
import com.wildstring.app.data.CatalogQuery
import com.wildstring.app.data.Track
import com.wildstring.app.data.networkGson
import com.wildstring.app.ui.simplePlaylistRules
import com.wildstring.app.ui.parseSimplePlaylistRules
import com.wildstring.app.ui.castPairCommand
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
            val cleared = legacy.dropLast(1) + ""","label":null,"catalog_number":null}"""
            val page = gson.fromJson("""{"tracks":[$cleared],"total":1}""", CatalogPage::class.java)
            val restored = page.tracks.single().copy(loved = true)
            assertEquals(expected.copy(loved = true), restored)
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
            JsonParser.parseString("""{"all":[{"is":{"loved":true}},{"contains":{"artist":"A"}},{"contains":{"tag":" 伤感 "}},
                {"contains":{"genre":"华语流行"}},{"notInTheLast":{"lastPlayed":30}}],"sort":"lastPlayed","order":"asc","limit":100}"""),
            simplePlaylistRules(true, "A", " 伤感 ", "华语流行", "30"),
        )
        val defaults = checkNotNull(parseSimplePlaylistRules(simplePlaylistRules(true, "", "", "", "30").toString()))
        assertTrue(defaults.onlyLoved)
        assertEquals("30", defaults.days)
        val tagOnly = simplePlaylistRules(false, "", "伤感", " ", "")
        assertEquals(JsonParser.parseString("""[{"contains":{"tag":"伤感"}}]"""), tagOnly["all"])
    }

    @Test fun simpleModeReadsExistingRulesWithoutDefaults() {
        val initial = """{"all":[{"contains":{"genre":"民谣"}},{"contains":{"tag":"夜晚"}}],
            "sort":"lastPlayed","order":"asc","limit":100}"""
        val simple = checkNotNull(parseSimplePlaylistRules(initial))
        assertEquals("民谣", simple.genre)
        assertEquals("夜晚", simple.tag)
        assertEquals("", simple.artist)
        assertEquals("", simple.days)
        assertFalse(simple.onlyLoved)
        val edited = simplePlaylistRules(simple.onlyLoved, "A & B", simple.tag, simple.genre, simple.days)
        assertEquals(simple.copy(artist = "A & B"), parseSimplePlaylistRules(edited.toString()))
    }

    @Test fun advancedDefinitionsCannotEnterSimpleModeWhenRulesWouldBeLost() {
        val canonical = simplePlaylistRules(true, "A", "夜晚", "民谣", "30").toString()
        for (advanced in listOf(
            canonical.replace("\"all\"", "\"any\""),
            canonical.replace("\"limit\":100", "\"limit\":50"),
            canonical.replace("\"genre\"", "\"composer\""),
            canonical.replace("\"loved\":true", "\"loved\":false"),
            canonical.replace("\"lastPlayed\":30", "\"lastPlayed\":\"30\""),
            canonical.replace("{\"contains\":{\"genre\":\"民谣\"}}", "{\"contains\":{\"tag\":\"民谣\"}}"),
            "invalid",
        )) assertNull(advanced, parseSimplePlaylistRules(advanced))
    }

    @Test fun oldAuthStatusUsesEmptyCapabilities() {
        val gson = networkGson()
        val old = gson.fromJson("""{"configured":true,"authenticated":true}""", AuthStatus::class.java)
        assertEquals(emptyList<String>(), old.capabilities)
        assertFalse(old.supportsRichMetadataFilters)
        val new = gson.fromJson("""{"configured":true,"authenticated":true,"capabilities":["rich_metadata_filters"]}""", AuthStatus::class.java)
        assertTrue(new.supportsRichMetadataFilters)
        assertFalse(new.copy(authenticated = false).supportsRichMetadataFilters)
    }

    @Test fun pairingQuotesEveryArgumentAndSelectsTheInitConfig() {
        val command = castPairCommand("https://example.test/a'b", "fake token'$", "Living Room's \$Speaker")
        assertEquals(
            "wildstring-cast pair --server 'https://example.test/a'\\''b' --token 'fake token'\\''$'" +
                " --name 'Living Room'\\''s \$Speaker' --interface br-lan --config /etc/wildstring-cast/config.toml",
            command,
        )
    }
}
