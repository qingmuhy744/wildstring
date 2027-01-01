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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class BookVoiceSettingsTest {
    @Test fun bookModeSurvivesRemoteUpdatesWithoutSendingItsOwnPut() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = context.getSharedPreferences("book-voice-test", Context.MODE_PRIVATE)
        val writes = mutableListOf<JsonObject>()
        var remote = ReadingPreferences(voice = ReaderVoice.Calm, target = "en")
        val api = Proxy.newProxyInstance(Api::class.java.classLoader, arrayOf(Api::class.java)) { _, method, args ->
            when (method.name) {
                "readingPreferences" -> remote.json()
                "saveReadingPreferences" -> (args[2] as JsonObject).also { writes.add(it) }
                else -> error("Unexpected ${method.name}")
            }
        } as Api
        fun open(book: String, default: ReaderEngine): BookVoiceSettings {
            val compute = ReaderCompute(
                { api }, book, RequestOwner("scope"),
                { _, _ -> error("Unexpected speech") },
                { _, _ -> error("Unexpected translation") },
            )
            return BookVoiceSettings(compute, store, book, default, this)
        }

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
}
