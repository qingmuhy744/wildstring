package com.wildstring.app

import com.wildstring.app.data.*
import com.wildstring.app.ui.transcriptionAction
import com.wildstring.app.ui.canSeekSpeech
import com.wildstring.app.cast.ActiveCastTarget
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import org.junit.Assert.*
import org.junit.Test

class PodcastTranscriptTest {
    @Test fun onlyConfirmedServerLinesLinkToAUniqueSpeaker() {
        val rows = listOf(ServerTranscriptSegment(0.0, 1.0, "林川", "自动"),
            ServerTranscriptSegment(1.0, 2.0, "林川", "已确认", "p"))
        assertEquals(listOf(null, "p"), rows.toTranscriptLines()!!.map { it.personId })
    }

    @Test fun transcriptionUsesTaskPermissionEvenWhenEditingIsAllowed() {
        val available = EpisodeTranscriptResponse(canTranscribe = true, transcriptionAvailable = true)
        assertEquals(R.string.pod_speech_start, available.transcriptionAction())
        assertEquals(R.string.pod_speech_running, available.copy(status = "running").transcriptionAction())
        assertEquals(R.string.pod_speech_queued, available.copy(status = "queued", transcriptionAvailable = false).transcriptionAction())
        assertNull(available.copy(status = "ready").transcriptionAction())
        assertNull(available.copy(status = "queued", canTranscribe = false).transcriptionAction())
        assertNull(available.copy(canTranscribe = false).transcriptionAction())
        assertNull(available.copy(transcriptionAvailable = false).transcriptionAction())
    }

    @Test fun speechUsesThePublicEndpointWithExactIdentityAndFractionalTime() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create(networkGson())).build().create(Api::class.java)
            for (person in listOf(null, "lin")) {
                server.enqueue(MockResponse().setBody("""{"items":[{"person_id":"lin","name":"林川","podcast_id":"p","podcast_title":"海","episode_id":"e","episode_title":"潮","start":7.625,"end":9,"text":"城市"}],"has_more":true}"""))
                val page = api.podcastSpeech(person, if (person == null) "林川" else null, "城市", 30, 30, RequestOwner("listener"))
                val url = server.takeRequest().requestUrl!!
                assertEquals("/api/v1/podcasts/people/search", url.encodedPath)
                assertEquals("城市", url.queryParameter("q"))
                assertEquals("30", url.queryParameter("offset"))
                assertEquals(person, url.queryParameter("person_id"))
                assertEquals(if (person == null) "林川" else null, url.queryParameter("name"))
                assertTrue(page.hasMore)
                assertEquals(7625L, page.items.single().startMs)
            }
        }
    }

    @Test fun speechRequiresAnOutputThatCanSeek() {
        assertTrue(null.canSeekSpeech())
        assertFalse(ActiveCastTarget.Bridge(CastDevice()).canSeekSpeech())
        assertTrue(ActiveCastTarget.Bridge(CastDevice(capabilities = CastCapabilities(canSeek = true))).canSeekSpeech())
    }

    private val segment = """{"id":"1","start":0.125,"end":4.5,"speaker":"S01","text":" 早上好。 "}"""

    @Test fun mossSecondsAreSortedWithoutDroppingOverlappingSpeakers() {
        val rows = readPodcastTranscript("""[{"start":2,"end":5,"speaker":"嘉宾","text":"好！"},$segment]""".byteInputStream())
        assertEquals(listOf(TranscriptSegment(125, 4500, "S01", "早上好。"), TranscriptSegment(2000, 5000, "嘉宾", "好！")), rows)
    }

    @Test fun invalidFilesAndInvalidRowsCannotReplacePartOfATranscript() {
        for (json in listOf("[]", "{}", "[$segment] extra", "[$segment,{}]", "[$segment,]", "[null]",
            "[$segment]".replace("0.125", "-1"), "[$segment]".replace("4.5", "0.125"),
            "[$segment]".replace("4.5", "1e400"), "[$segment]".replace("0.125", "\"0\""),
            "[$segment]".replace("早上好。", ""), "[$segment]".replace("\"S01\"", "null"))) {
            assertTrue(json, runCatching { readPodcastTranscript(json.byteInputStream()) }.isFailure)
        }
    }

    @Test fun fiveMebibyteLimitCountsBytesEvenWithoutFileMetadata() {
        val input = "[$segment]".toByteArray().copyOf(5 * 1024 * 1024)
        input.fill(32, "[$segment]".toByteArray().size)
        assertEquals(1, readPodcastTranscript(input.inputStream()).size)
        assertThrows(TranscriptTooLarge::class.java) { readPodcastTranscript((input + 32.toByte()).inputStream()) }
    }
}
