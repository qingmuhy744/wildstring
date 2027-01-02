package com.wildstring.app

import com.google.gson.JsonObject
import com.wildstring.app.data.Api
import com.wildstring.app.data.BookBlock
import com.wildstring.app.data.ParagraphAudio
import com.wildstring.app.data.ReaderCompute
import com.wildstring.app.data.ReaderEngine
import com.wildstring.app.data.compute
import com.wildstring.app.data.ReaderVoice
import com.wildstring.app.data.ReadingPreferences
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.data.SpeechRequest
import com.wildstring.app.ui.paragraphError
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class ReaderComputeTest {
    private val block = BookBlock(index = 3, tag = "p", text = "Hello world", imageKey = null)
    private val owner = RequestOwner("scope")

    private fun apiProxy(handle: (String, Array<Any?>) -> Any?): Api =
        Proxy.newProxyInstance(Api::class.java.classLoader, arrayOf(Api::class.java)) { _, method, args ->
            handle(method.name, args ?: emptyArray())
        } as Api

    private fun httpError(code: Int, detail: String): HttpException =
        HttpException(
            Response.error<JsonObject>(
                code,
                """{"detail":"$detail"}""".toResponseBody("application/json".toMediaType()),
            ),
        )

    @Test
    fun preferencesSerializeThreeFieldsWithoutEngineMode() {
        val prefs = ReadingPreferences(voice = ReaderVoice.Deep, speed = 1.25f, target = "en")
        val json = prefs.json()
        assertEquals("deep_narrator", json["voice_id"].asString)
        assertEquals(1.25f, json["speed"].asFloat, 0.0001f)
        assertEquals("en", json["target_lang"].asString)
        assertFalse(json.has("engine_mode"))
        assertEquals(prefs, ReadingPreferences.parse(json))
        assertEquals(json, prefs.copy(mode = ReaderEngine.Local).json())
        json.addProperty("engine_mode", "worker")
        assertEquals(ReaderEngine.Auto, ReadingPreferences.parse(json).mode)
    }

    @Test fun unknownVoiceKeepsTheBooksSpeedAndTranslationTarget() {
        val prefs = ReadingPreferences(speed = 1.25f, target = "en")
        val json = prefs.json().apply { addProperty("voice_id", "future_voice") }
        assertEquals(prefs, ReadingPreferences.parse(json))
        json.remove("voice_id")
        assertEquals(prefs, ReadingPreferences.parse(json))
    }

    @Test fun explicitModesDoNotCrossEnginesAndAutoOnlyFallsBackForAvailability() = runBlocking {
        val offline: suspend () -> String = { throw IOException() }
        val forbidden = httpError(403, "permission_denied")
        assertEquals("local", ReaderEngine.Local.compute({ error("unexpected request") }) { "local" })
        assertEquals("worker", ReaderEngine.Worker.compute({ "worker" }) { error("unexpected inference") })
        assertEquals("worker", ReaderEngine.Auto.compute({ "worker" }) { error("unexpected inference") })
        assertEquals("local", ReaderEngine.Auto.compute(offline) { "local" })
        assertEquals("local", ReaderEngine.Auto.compute({ throw httpError(503, "tts_worker_unavailable") }) { "local" })
        assertEquals("local", ReaderEngine.Auto.compute({ throw httpError(503, "translation_provider_unavailable") }) { "local" })
        val denied = runCatching { ReaderEngine.Auto.compute({ throw forbidden }) { error("viewer cache miss") } }.exceptionOrNull()
        assertEquals(forbidden, denied)
        assertEquals(R.string.narration_permission_denied, denied!!.paragraphError())
        assertTrue(runCatching { ReaderEngine.Worker.compute(offline) { error("unexpected inference") } }.exceptionOrNull() is IOException)
    }

    @Test fun autoUsesTheSelectedLocalVoiceOnlyForLegacyVoiceRejections() = runBlocking {
        var failure = httpError(422, "invalid_request")
        val api = apiProxy { method, args ->
            assertEquals("paragraphSpeech", method)
            assertEquals("zh_female_2", (args[2] as SpeechRequest).voice)
            throw failure
        }
        val compute = ReaderCompute(
            { api }, "b1", owner,
            speech = { _, voice -> File("${voice.id}.wav") },
            translate = { _, _ -> error("unexpected translation") },
        )
        val prefs = ReadingPreferences(voice = ReaderVoice.BroadcastFemale)
        val local = compute.audio(0, block, prefs) as ParagraphAudio.Local
        assertEquals("zh_female_2.wav", local.file.name)
        val worker = prefs.copy(mode = ReaderEngine.Worker)
        assertEquals(failure, runCatching { compute.audio(0, block, worker) }.exceptionOrNull())
        failure = httpError(422, "ebook_block_too_large")
        val error = runCatching { compute.audio(0, block, prefs) }.exceptionOrNull()
        assertEquals(failure, error)
        assertEquals(R.string.narration_block_too_large, error!!.paragraphError())
    }

    @Test
    fun readyPollsQueuedThenFetchesAudio() = runBlocking {
        var calls = 0
        val sample = byteArrayOf(1, 2, 3, 4)
        val compute = ReaderCompute(
            api = {
                apiProxy { name, _ ->
                    when (name) {
                        "paragraphSpeech" -> {
                            calls++
                            JsonObject().apply {
                                if (calls == 1) addProperty("status", "queued")
                                else {
                                    addProperty("status", "ready")
                                    addProperty("cache_key", "ck1")
                                }
                            }
                        }
                        "paragraphAudio" -> sample.toResponseBody("audio/wav".toMediaType())
                        else -> error("Unexpected $name")
                    }
                }
            },
            book = "b1",
            owner = owner,
            speech = { _, _ -> error("unexpected local speech") },
            translate = { _, _ -> error("unexpected local translation") },
            maxWaitMs = 5_000L,
        )
        val audio = compute.audio(0, block, ReadingPreferences())
        assertEquals(2, calls)
        assertArrayEquals(sample, (audio as ParagraphAudio.Original).bytes)
    }

    @Test
    fun readyTimesOutWhenServerStaysQueued() {
        val compute = ReaderCompute(
            api = {
                apiProxy { name, _ ->
                    when (name) {
                        "paragraphTranslation" -> JsonObject().apply { addProperty("status", "queued") }
                        else -> error("Unexpected $name")
                    }
                }
            },
            book = "b1",
            owner = owner,
            speech = { _, _ -> error("unexpected local speech") },
            translate = { _, _ -> error("unexpected local translation") },
            maxWaitMs = 100L,
        )
        assertThrows(IOException::class.java) {
            runBlocking { compute.translation(0, block, ReadingPreferences(target = "zh-CN")) }
        }
    }

    @Test
    fun errorMappingCoversD6PermissionBlockSizeAndOfflineWorker() {
        assertEquals(R.string.narration_permission_denied, httpError(403, "permission_denied").paragraphError())
        assertEquals(R.string.books_read_denied, httpError(404, "book_not_found").paragraphError())
        assertEquals(R.string.narration_block_too_large, httpError(422, "ebook_block_too_large").paragraphError())
        assertEquals(R.string.narration_no_worker, httpError(503, "tts_worker_unavailable").paragraphError())
        assertEquals(R.string.narration_quota, httpError(429, "quota_exceeded").paragraphError())
        assertTrue(httpError(502, "ebook_worker_failed").paragraphError() == R.string.narration_failed)
    }
}
