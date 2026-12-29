package com.wildstring.app

import com.google.gson.JsonParser
import com.wildstring.app.data.*
import com.wildstring.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class RecommendationContractsTest {
    @Test fun homeResumesOnlyUnfinishedVisibleMusicAndIgnoresTheTemporaryLibraryFilter() {
        val remote = Track("remote", "Remote", listOf("A"), null, 60000, libraryId = "a")
        val local = remote.copy(id = "local", libraryId = "b")
        val state = MusicState(
            home = HomeRecommendations(resumeTrack = remote, positionMs = 3000), current = local, duration = 60000,
            librariesSupported = true, selectedLibraryId = "a",
            libraries = listOf(MusicLibrary("a", "A", displayed = true), MusicLibrary("b", "B", displayed = true)),
        )
        assertEquals(local, state.homeTrack(8000))
        assertEquals(remote, state.homeTrack(0))
        assertEquals(remote, state.homeTrack(60000))
        assertEquals(remote, state.copy(current = local.copy(id = "podcast_ep_1")).homeTrack(8000))
        assertEquals(remote, state.copy(libraries = state.libraries.take(1)).homeTrack(8000))
        assertNull(state.copy(libraries = emptyList()).homeTrack(8000))
        assertFalse(state.copy(libraries = emptyList()).hasHomeMusic)
        val batch = DailyRecommendations(items = listOf(RecommendationItem(remote), RecommendationItem(local)))
        assertEquals(batch, batch.authorizedFor(state))
    }

    @Test fun localIsExplicitAndExternalModelUseRequiresSeparateConsent() {
        val gson = networkGson()
        val body = JsonParser.parseString(gson.toJson(DiscoveryRequest("摇滚"))).asJsonObject
        assertEquals("local", body["connection_id"].asString)
        val preferences = RecommendationPreferences()
        assertEquals("local", preferences.connectionId); assertFalse(preferences.useAi)
        assertFalse(preferences.externalEnabled); assertFalse(preferences.externalUseAi)
        assertEquals(7, preferences.externalRefreshDays); assertEquals(6, preferences.externalCallLimit)
        assertEquals(setOf("personal", "community", "discovery", "revisit"), preferences.sources.toSet())
        assertFalse("apple_music_charts" in preferences.externalSources)
    }
    @Test fun availableSourcesComeFromTheServer() {
        val gson = networkGson()
        val disabled = gson.fromJson("""{"source_capabilities":{"sources":["personal"],"external_sources":[]}}""", RecommendationPreferences::class.java)
        assertEquals(listOf("personal"), disabled.sourceCapabilities.sources)
        assertTrue(disabled.sourceCapabilities.externalSources.isEmpty())
    }
    @Test fun recommendationPreferencesPreserveIndependentExternalAndLocalSources() {
        val gson = networkGson()
        val value = gson.fromJson("""{
            "version":2,"connection_id":"personal-one","sources":["community","listenbrainz_artists"],
            "external_enabled":true,"external_use_ai":true,"external_sources":["apple_music_charts","lastfm_tags"],
            "external_refresh_days":14,"external_call_limit":8,"lastfm_tags":["funk, soul"],
            "source_capabilities":{"sources":["community","apple_music_charts","listenbrainz_artists"],"external_sources":["apple_music_charts"]}
        }""", RecommendationPreferences::class.java)
        assertTrue("listenbrainz_artists" in value.sourceCapabilities.sources)
        assertEquals(listOf("apple_music_charts"), value.sourceCapabilities.externalSources)
        val saved = value.copy(count = 30).withLastfmTags("funk, soul").writeBody()
        assertFalse(saved.has("source_capabilities"))
        assertFalse(saved.has("use_ai")); assertFalse(saved.has("use_lastfm"))
        assertEquals(2, saved["version"].asInt)
        assertEquals("personal-one", saved["connection_id"].asString)
        assertTrue(saved["external_use_ai"].asBoolean)
        assertEquals("funk, soul", saved["lastfm_tags"].asJsonArray.single().asString)
        assertEquals(14, saved["external_refresh_days"].asInt); assertEquals(8, saved["external_call_limit"].asInt)
        assertEquals(value.externalSources, saved["external_sources"].asJsonArray.map { it.asString })
        assertEquals(value.sources, saved["sources"].asJsonArray.map { it.asString })
    }
    @Test fun oldPreviewSchemaRetainsSafeDefaults() {
        val response = networkGson().fromJson("""{"title":"候选","items":[],"mode":"local"}""", DiscoveryResult::class.java)
        assertEquals(emptyList<RecommendationWarning>(), response.warnings)
        assertEquals(emptyList<RecommendationSourceStatus>(), response.sourceStatus)
    }
    @Test fun personalAiUsageDistinguishesExhaustedFromUnlimited() {
        val exhausted = AiAccess(jsonBody("daily_limit" to 3, "used_today" to 3, "remaining" to 0))
        assertEquals(0L, exhausted.remaining)
        assertEquals("今日已用 3 次 · 每日上限 3 次", aiUsage(exhausted))
        val unlimited = AiAccess(jsonBody("daily_limit" to null, "used_today" to 6, "remaining" to null))
        assertNull(unlimited.remaining)
        assertEquals("今日已用 6 次 · 不限", aiUsage(unlimited))
    }
    @Test fun externalCandidateIdentityIsNeverConvertedToPlayableTrackAndSourceLinksAreHttpsOnly() {
        val value = networkGson().fromJson("""{"id":"batch","status":"ready","items":[{"external_id":"external-hash","name":"库外歌曲","artists":["艺人"],"source_url":"https://www.last.fm/music/artist/song","reason":"真实资料","evidence":[],"local_track":null,"wanted":false}]}""", ExternalMusicResult::class.java)
        assertNull(value.items.single().localTrack)
        assertEquals("external-hash", value.items.single().externalId)
        assertNotNull(musicSourceUrl(value.items.single().sourceUrl))
        assertNotNull(musicSourceUrl("https://music.apple.com/cn/album/title/123?i=456"))
        assertNull(musicSourceUrl("https://music.apple.com.invalid/cn/album/title/123"))
        assertNull(musicSourceUrl(null)); assertNull(musicSourceUrl("javascript:alert(1)")); assertNull(musicSourceUrl("https://user:secret@example.com/path")); assertNull(musicSourceUrl("file:///music/example"))
    }
}
