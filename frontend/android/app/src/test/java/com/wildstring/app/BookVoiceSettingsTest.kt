package com.wildstring.app

import android.app.Application
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.wildstring.app.data.Api
import com.wildstring.app.data.ReaderCompute
import com.wildstring.app.data.ReaderEngine
import com.wildstring.app.data.ReaderVoice
import com.wildstring.app.data.ReadingPreferences
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.ui.BookVoiceSettings
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class BookVoiceSettingsTest {
    private val store get() = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("book-voice-test", Context.MODE_PRIVATE)
    private val writes = mutableListOf<JsonObject>()
    private var remote = ReadingPreferences(voice = ReaderVoice.Calm, target = "en")
    private var writeError: HttpException? = null

    private fun CoroutineScope.open(book: String, default: ReaderEngine): BookVoiceSettings {
        val api = Proxy.newProxyInstance(Api::class.java.classLoader, arrayOf(Api::class.java)) { _, method, args ->
            when (method.name) {
                "readingPreferences" -> remote.json()
                "saveReadingPreferences" -> (args[2] as JsonObject).also {
                    writes.add(it)
                    writeError?.let { error -> throw error }
                }
                else -> error("Unexpected ${method.name}")
            }
        } as Api
        val compute = ReaderCompute(
            { api }, book, RequestOwner("scope"),
            { _, _ -> error("Unexpected speech") },
            { _, _ -> error("Unexpected translation") },
        )
        return BookVoiceSettings(compute, store, book, default, this)
    }

    @Test fun bookModeSurvivesRemoteUpdatesWithoutSendingItsOwnPut() = runBlocking {
        val settings = open("river", ReaderEngine.Worker)
        settings.load()
        assertEquals(remote.copy(mode = ReaderEngine.Worker), settings.value)
        settings.save(settings.value.copy(mode = ReaderEngine.Local))
        assertTrue(writes.isEmpty())
        assertFalse(store.contains("voice-pending:river"))
        assertEquals(ReaderEngine.Worker, open("island", ReaderEngine.Worker).value.mode)

        settings.save(settings.value.copy(speed = 1.25f))
        assertEquals(setOf("voice_id", "speed", "target_lang"), writes.single().keySet())
        assertEquals(1.25f, writes.single()["speed"].asFloat, 0f)
        assertEquals(ReaderEngine.Local, settings.value.mode)

        remote = ReadingPreferences(voice = ReaderVoice.Deep, speed = 1.5f)
        val reopened = open("river", ReaderEngine.Auto)
        assertEquals(ReaderEngine.Local, reopened.value.mode)
        reopened.load()
        assertEquals(remote.copy(mode = ReaderEngine.Local), reopened.value)
        assertEquals(1, writes.size)
    }

    @Test fun rejectedMandarinVoicesSurviveReopeningAndSyncAfterServerUpgrade() = runBlocking {
        writeError = HttpException(Response.error<JsonObject>(422, """{"detail":"invalid_request"}""".toResponseBody()))
        val settings = open("river", ReaderEngine.Auto)
        settings.load()
        for (voice in listOf(
            ReaderVoice.LiteraryMale, ReaderVoice.LiteraryFemale, ReaderVoice.BroadcastMale, ReaderVoice.BroadcastFemale,
        )) {
            val local = remote.copy(voice = voice, speed = 1.5f)
            settings.save(local)
            assertFalse(settings.syncFailed)
            val reopened = open("river", ReaderEngine.Auto)
            reopened.load()
            assertEquals(local, reopened.value)
            assertFalse(reopened.syncFailed)
        }
        writeError = HttpException(Response.error<JsonObject>(422, "".toResponseBody()))
        val withoutDetail = open("river", ReaderEngine.Auto)
        withoutDetail.load()
        assertFalse(withoutDetail.syncFailed)
        assertEquals(settings.value, withoutDetail.value)
        writeError = null
        open("river", ReaderEngine.Auto).load()
        assertEquals(settings.value.json(), writes.last())
        assertFalse(store.contains("voice-pending:river"))
    }

    @Test fun originalVoiceRejectionsAndOtherHttpFailuresRemainVisible() = runBlocking {
        val settings = open("river", ReaderEngine.Auto)
        settings.load()
        writeError = HttpException(Response.error<JsonObject>(422, """{"detail":"invalid_request"}""".toResponseBody()))
        settings.save(remote.copy(voice = ReaderVoice.Warm))
        assertTrue(settings.syncFailed)
        writeError = HttpException(Response.error<JsonObject>(403, """{"detail":"permission_denied"}""".toResponseBody()))
        settings.save(remote.copy(voice = ReaderVoice.LiteraryMale))
        assertTrue(settings.syncFailed)
    }
}
