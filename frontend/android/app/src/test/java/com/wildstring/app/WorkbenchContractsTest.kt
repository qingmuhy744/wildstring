package com.wildstring.app

import com.google.gson.JsonParser
import com.wildstring.app.data.*
import com.wildstring.app.ui.readySpeakers
import com.wildstring.app.ui.speakerChange
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class WorkbenchContractsTest {
    @Test fun speakerEditsUseTheDisplayedTranscriptVersionAndOneExplicitIdentity() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val owner = RequestOwner("editor")
            val client = OkHttpClient.Builder().addInterceptor(OriginGuard({ server.url("/") }, { owner.profile })).build()
            val api = Retrofit.Builder().baseUrl(server.url("/")).client(client)
                .addConverterFactory(GsonConverterFactory.create(networkGson())).build().create(Api::class.java)
            val path = "/api/v1/podcasts/episodes/ep/speakers"
            fun response(version: Int) = MockResponse().setBody("""
                {"transcript_version":$version,"people":[{"id":"p","name":"Lin"}],"speakers":[
                  {"speaker_id":"0:1","name":"S1","person_id":null,"clip":{"start":6.625,"end":11},
                   "segments":[{"start":1,"end":2,"text":"First"},{"start":6.625,"end":11,"text":"Representative"}]}]}
            """)
            server.enqueue(response(7))
            val page = checkNotNull(api.readySpeakers("ep", owner))
            val speaker = page.speakers.single()
            assertEquals("Representative", speaker.excerpt!!.text)
            assertEquals(6.625, speaker.clip!!.start, 0.0)
            val get = server.takeRequest()
            assertEquals("GET", get.method)
            assertEquals(path, get.path)
            var version = page.version
            for (person in listOf(null, page.people.single().id)) {
                server.enqueue(response(version.toInt() + 1))
                val next = api.updateEpisodeSpeakers("ep", speakerChange(version, speaker, "  Robin  ", person), owner)
                val patch = server.takeRequest()
                assertEquals("PATCH", patch.method)
                assertEquals("android", patch.getHeader("X-Wildstring-Client"))
                assertEquals(path, patch.path)
                val body = JsonParser.parseString(patch.body.readUtf8()).asJsonObject
                assertEquals(version, body.number("transcript_version"))
                val change = body.objects("changes").single()
                assertEquals("0:1", change.text("speaker_id"))
                assertFalse(change.has("remember"))
                if (person == null) {
                    assertEquals("rename", change.text("action"))
                    assertEquals("Robin", change.text("name"))
                    assertFalse(change.has("person_id"))
                } else {
                    assertEquals("bind", change.text("action"))
                    assertEquals("p", change.text("person_id"))
                    assertFalse(change.has("name"))
                }
                assertEquals(version + 1, next.version)
                version = next.version
            }
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"podcast_transcript_not_found"}"""))
            assertNull(api.readySpeakers("missing", owner))
            for (code in listOf(403, 404)) {
                server.enqueue(MockResponse().setResponseCode(code).setBody("""{"detail":"episode_not_found"}"""))
                try {
                    api.readySpeakers("denied", owner)
                    fail("Access errors must not be treated as missing transcripts")
                } catch (error: HttpException) {
                    assertEquals(code, error.code())
                }
            }
        }
    }
}
