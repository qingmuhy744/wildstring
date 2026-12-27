package com.wildstring.app

import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import com.wildstring.app.data.Api
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.data.jsonBody
import com.wildstring.app.ui.*
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class LongTextInputTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun content(body: @Composable () -> Unit) {
        val dark = InstrumentationRegistry.getArguments().getString("auditTheme") == "dark"
        compose.runOnIdle {
            compose.activity.setContent {
                MaterialTheme(colorScheme = if (dark) darkColors else lightColors) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.safeDrawingPadding().padding(16.dp)) { body() }
                    }
                }
            }
        }
    }

    private fun exceedLimit(field: String, action: String, limit: Int): Pair<String, String> {
        val input = compose.onNodeWithTag(field)
        val prefix = "风".repeat(limit - 2) + "🌊"
        val sentence = "海边的风很轻。"
        input.performTextInput(prefix)
        input.performTextInput(sentence)
        input.assertTextContains(prefix + sentence)
        compose.onNodeWithTag(action).assertIsNotEnabled()
        compose.onNodeWithText(uiString(R.string.draft_too_long, limit), useUnmergedTree = true).assertIsDisplayed()
        auditShot("$field-over-limit")
        // Remove a few characters at the beginning, keeping the emoji and dictated ending.
        return (prefix + sentence) to (prefix.drop(sentence.length - 1) + sentence)
    }

    @Test fun listeningQuestionCanBeCorrectedToTheExactUnicodeLimit() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val model = jsonBody("id" to "test", "name" to "Test", "model" to "test", "enabled" to true)
        content {
            CompositionLocalProvider(LocalAssistantModels provides listOf(model)) {
                ListeningRecap(vm, "book", BookPlaybackState()) {}
            }
        }
        val (_, corrected) = exceedLimit("book-recap-question", "book-recap-load", 500)
        compose.onNodeWithTag("book-recap-question").performTextReplacement(corrected)
        compose.onNodeWithTag("book-recap-question").assertTextContains(corrected)
        compose.onNodeWithTag("book-recap-load").assertIsEnabled()
        compose.onNodeWithText(uiString(R.string.draft_too_long, 500), useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun stickyKeepsTheFullLocalDraftAndRetriesOnlyTheCorrectedText() {
        val local = compose.activity.getSharedPreferences("test-long-sticky", Context.MODE_PRIVATE)
        val writes = CopyOnWriteArrayList<String>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "GET") return MockResponse().setBody("[]")
                    writes += JsonParser.parseString(request.body.readUtf8()).asJsonObject["text"].asString
                    return if (writes.size == 1) MockResponse().setResponseCode(503)
                        else MockResponse().setBody("""{"version":1}""")
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val api = Retrofit.Builder().baseUrl(server.url("/")).addConverterFactory(GsonConverterFactory.create())
                .build().create(Api::class.java)
            val notes = PdfStickies("book", api, RequestOwner(null), local)
            val pens = PdfPens(local)
            notes.place(0, 0.5f, 0.5f, stylus = false)
            val pin = requireNotNull(notes.editor)
            try {
                content { notes.SyncAndEdit(false, pens, Modifier) }
                fun waitForEditor(open: Boolean) = compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("sticky-text").fetchSemanticsNodes().isNotEmpty() == open
                }
                waitForEditor(true)
                val (draft, corrected) = exceedLimit("sticky-text", "sticky-save", 8000)
                compose.onNodeWithTag("sticky-close").performClick()
                compose.onNodeWithText(uiString(R.string.sticky_keep)).performClick()
                waitForEditor(false)
                assertTrue(writes.isEmpty())
                compose.runOnIdle { notes.editor = pin }
                waitForEditor(true)
                val input = compose.onNodeWithTag("sticky-text")
                input.assertTextContains(draft)
                input.performTextReplacement(corrected)
                val save = compose.onNodeWithTag("sticky-save")
                save.assertIsEnabled().performClick()
                compose.waitUntil(10_000) {
                    writes.isNotEmpty() && compose.onAllNodes(hasTestTag("sticky-save") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                input.assertTextContains(corrected)
                save.performClick()
                waitForEditor(false)
                assertEquals(listOf(corrected, corrected), writes.toList())
                assertFalse(local.contains("draft:${pin.id}"))
            } finally {
                local.edit().clear().apply()
            }
        }
    }
}
