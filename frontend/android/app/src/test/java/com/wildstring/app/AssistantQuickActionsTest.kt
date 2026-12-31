package com.wildstring.app

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.data.*
import com.wildstring.app.ui.WildStringApp
import com.wildstring.app.update.AppUpdater
import java.util.concurrent.ConcurrentLinkedQueue
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37], application = Application::class, qualifiers = "zh-rCN-w390dp-h800dp-port",
    instrumentedPackages = ["com.wildstring.app.data.SessionStore", "com.wildstring.app.playback.AudioCache"],
    shadows = [BookPlaybackSyncConflictTest.MemorySessionKey::class],
)
class AssistantQuickActionsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun albumPreviewSavesAndUndoesInPlaceThenContinuesTheSameConversation() {
        val library = ScreenLibrary()
        val album = library.home.albums.first()
        val sent = ConcurrentLinkedQueue<Pair<String, JsonObject>>()
        val playlist = jsonBody("name" to "河边漫步", "track_ids" to jsonStrings(listOf("track-0")))
        fun draft(status: String, version: Int) = jsonBody(
            "id" to "mix", "kind" to "playlist", "status" to status, "version" to version,
            "payload" to playlist, "revertible" to (status == "applied"), "title" to "新歌单",
        )
        val conversation = JsonParser.parseString("""{
            "id":"thread","model_role":"chat","connection_id":"first",
            "messages":[{"id":"reply","role":"assistant","content":"按专辑风格挑选。","run_id":"run"}],
            "runs":[{"id":"run","status":"succeeded","draft_ids":["mix"]}]
        }""")
        library.response = { path, request ->
            request.body?.let { body ->
                val json = Buffer().apply { body.writeTo(this) }.readUtf8()
                sent += path to JsonParser.parseString(json).asJsonObject
            }
            when (path) {
                "agent/access" -> jsonBody("enabled" to true)
                "agent/connections" -> mapOf("items" to listOf(jsonBody(
                    "id" to "first", "name" to "对话", "model" to "model", "enabled" to true,
                )), "total" to 1)
                "albums/${album.id}" -> album
                "albums/${album.id}/tracks" -> Page(library.tracks, library.tracks.size, 50, 0)
                "tracks/track-0" -> library.tracks.first()
                "agent/conversations" -> if (request.method == "POST") jsonBody("id" to "thread") else jsonBody("total" to 0)
                "agent/conversations/thread", "agent/conversations/thread/messages" -> conversation
                "agent/notifications" -> jsonBody("total" to 0)
                "agent/drafts/mix" -> draft("pending", 1)
                "agent/drafts/mix/accept" -> draft("applied", 2)
                "agent/drafts/mix/revert" -> draft("reverted", 3)
                else -> null
            }
        }
        val vm = compose.runOnUiThread { library.createViewModel(compose.activity) }
        compose.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.librariesSupported && !vm.state.value.loading
        }
        compose.runOnUiThread {
            vm.settings.interfaceAnimations(false)
            vm.navigate("library")
            vm.openAlbum(album)
        }
        val updater = AppUpdater(compose.activity.application)
        compose.setContent { WildStringApp(vm, updater) }
        val quick = compose.onNodeWithTag("assistant-quick")
        compose.waitUntil(10_000) { quick.isDisplayed() }
        quick.performClick()
        compose.onNodeWithText("补全专辑简介草案").assertDoesNotExist()
        compose.onNodeWithText("相似歌单").performClick()
        val save = compose.onNodeWithTag("reply-save")
        compose.waitUntil(10_000) { save.isDisplayed() }
        compose.onNodeWithText("试听播放").assertHasClickAction()
        compose.onNodeWithText("河边漫步").assertIsDisplayed()
        compose.onNodeWithTag("agent-chat-input").assertDoesNotExist()
        assertEquals(listOf("agent/conversations", "agent/conversations/thread/messages"), sent.map { it.first })
        assertTrue(sent.all { it.second.text("model_role") == "chat" && !it.second.has("connection_id") })
        save.performClick()
        val undo = compose.onNodeWithTag("reply-undo")
        compose.waitUntil(10_000) { undo.isDisplayed() }
        undo.performClick()
        compose.waitUntil(10_000) { compose.onNodeWithText("已撤销").isDisplayed() }
        assertEquals(1L, sent.single { it.first.endsWith("/accept") }.second.number("version"))
        assertEquals(2L, sent.single { it.first.endsWith("/revert") }.second.number("version"))
        compose.onNodeWithTag("quick-continue").performClick()
        val input = compose.onNodeWithTag("agent-chat-input")
        compose.waitUntil(10_000) { input.isDisplayed() && compose.onNodeWithText("按专辑风格挑选。").isDisplayed() }
        compose.onNodeWithTag("ai-connection-choice").assertTextContains("自动选择").performClick()
        compose.onNodeWithTag("ai-connection-first").performClick()
        compose.onNodeWithTag("ai-connection-choice").assertTextContains("对话 · model")
        input.performTextInput("再来一首")
        compose.onNodeWithTag("agent-chat-send").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            sent.count { it.first.endsWith("/messages") } == 2
        }
        assertEquals(1, sent.count { it.first == "agent/conversations" })
        assertEquals("first", sent.last().second.text("connection_id"))
    }
}
