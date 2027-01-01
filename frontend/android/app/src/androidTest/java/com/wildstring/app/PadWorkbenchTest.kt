package com.wildstring.app

import android.app.UiAutomation
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.wildstring.app.data.*
import com.wildstring.app.ui.LibraryLayer
import com.wildstring.app.ui.MusicViewModel
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class PadWorkbenchTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun await(tag: String): SemanticsNodeInteraction {
        val node = compose.onNodeWithTag(tag, useUnmergedTree = true)
        compose.waitUntil(15_000) { node.isDisplayed() }
        return node
    }

    private fun tap(tag: String) {
        val node = await(tag)
        val rect = node.fetchSemanticsNode().touchBoundsInRoot
        val size = with(compose.density) { 48.dp.roundToPx() }
        assertTrue("$tag has $rect", rect.width >= size && rect.height >= size)
        node.performTouchInput { click() }
    }

    @Test fun reviewAndIdentifySpeakersWithoutReplacingTheMainQueue() = runWorkbench(rotate = false)

    @Test fun rotateWithSpeakerDraft() {
        val config = compose.activity.resources.configuration
        assumeTrue(config.screenWidthDp >= 840 && config.screenHeightDp < 840)
        runWorkbench(rotate = true)
    }

    private fun checkRotation(vm: MusicViewModel, theme: String) {
        tap("workbench-speakers")
        tap("workbench-speaker-v")
        await("workbench-speaker-v").assertIsSelected()
        val name = await("workbench-name").assertIsEnabled()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        name.performClick().assertIsFocused()
        automation.waitForIdle(350, 5_000)
        name.performTextReplacement("Robin")
        name.assertTextContains("Robin")
        await("workbench-save").assertIsEnabled()
        // Change appearance with an existing draft, then resize the same Activity.
        compose.runOnIdle { vm.settings.appearance(theme) }
        await("appearance-$theme")
        name.assertTextContains("Robin")
        automation.waitForIdle(350, 5_000)
        val original = compose.activity.window.decorView.display.rotation
        try {
            assertTrue(automation.setRotation((original + 1) % 4))
            compose.waitUntil(10_000) { compose.activity.resources.configuration.screenWidthDp < 840 }
            await("workbench-back-to-list")
            compose.runOnIdle { assertEquals(LibraryLayer.Workbench, vm.navigation.layers.last()) }
            compose.onNodeWithTag("nav-workbench").assertDoesNotExist()
            compose.onNodeWithTag("workbench-list").assertDoesNotExist()
            name.assertTextContains("Robin").assertIsDisplayed()
            await("workbench-save").assertIsEnabled()
            auditShot("wave9f-workbench", settle = true)
            tap("workbench-back-to-list")
            await("workbench-speaker-v").assertIsSelected()
            name.assertDoesNotExist()
            tap("workbench-speaker-v")
            name.assertTextContains("Robin")
        } finally {
            automation.setRotation(original)
            automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
        }
        await("workbench-speaker-v").assertIsSelected()
        name.assertTextContains("Robin")
        compose.onNodeWithTag("workbench-back-to-list").assertDoesNotExist()
    }

    private fun runWorkbench(rotate: Boolean) {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val settings = vm.settings.state.value
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
        val wide = compose.activity.resources.displayMetrics.run { widthPixels / density >= 840 }
        val writes = CopyOnWriteArrayList<String>()
        val requests = CopyOnWriteArrayList<String>()
        val long = "InterruptedBroadcast".repeat(85)
        val status = mutableMapOf("a" to "pending", "b" to "pending")
        fun draft(id: String) = """{"id":"$id","status":"${status[id]}","version":3,"kind":"metadata",
            "title":"${if (id == "a") "海边来信" else long}","preview_digest":"snapshot-$id",
            "before":{"title":"海边来信","artists":["林间"]},"payload":{"overrides":{"title":"海边来信（现场）","artists":["林间","楚云"]}},
            "evidence":[{"source":"节目单","summary":"${if (id == "a") "原版节目单记载了现场嘉宾。" else long}"}],
            "revertible":${status[id] == "applied"}}"""
        var version = 4
        var name = "Speaker 1"
        var person: String? = null
        val host = if (rotate) """{"speaker_id":"host","name":"主持人","segments":[]},""" else ""
        fun speakers() = """{"transcript_version":$version,"people":[{"id":"p","name":"Lin"}],
            "speakers":[$host{"speaker_id":"v","name":"$name","person_id":${Gson().toJson(person)},"clip":{"start":2.125,"end":10},
            "segments":[{"start":1.0,"text":"开场"},{"start":2.125,"end":10,"text":"欢迎来到山野录音室。今天，我们一起沿着海岸线出发。"}]}]}"""
        PodcastCastFixture().use { fixture ->
            val show = fixture.show.copy(canEdit = true)
            fixture.speech = { request ->
                val path = request.requestUrl!!.encodedPath
                fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                requests.add(path)
                when {
                    path.endsWith("/auth/status") -> json(Gson().toJson(AuthStatus(true, request.getHeader("Cookie") != null,
                        Account("workbench", "cast", profile = "owner"))))
                    path.endsWith("/agent/notifications") -> json("""{"items":[],"total":0,"unread_count":0}""")
                    path.endsWith("/agent/drafts") -> json("""{"items":[${draft("a")},${draft("b")}],"total":2}""")
                    path.contains("/agent/drafts/") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        val op = path.substringAfterLast('/')
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        writes.add("$id/$op/${body.number("version")}")
                        if (request.method != "POST" ||
                            (op == "apply" && (body.text("idempotency_key").isBlank() || status[id] != "approved")) ||
                            (op in listOf("apply", "approve") && body.text("preview_digest") != "snapshot-$id")
                        ) json("{}").setResponseCode(409)
                        else {
                            status[id] = when (op) {
                                "approve" -> "approved"
                                "apply" -> "applied"
                                "revert" -> "reverted"
                                else -> "rejected"
                            }
                            json(draft(id))
                        }
                    }
                    path.endsWith("/podcasts") -> json(Gson().toJson(listOf(show.copy(id = "private", canEdit = false), show)))
                    path.endsWith("/podcasts/studio") -> json(Gson().toJson(PodcastDetail(show, fixture.episodes)))
                    path.endsWith("/episode-0/speakers") -> json("""{"detail":"podcast_transcript_not_found"}""").setResponseCode(404)
                    path.endsWith("/episode-1/speakers") -> {
                        if (request.method == "PATCH") {
                            val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val change = body.objects("changes").single()
                            writes.add("${change.text("action")}/${body.number("transcript_version")}/${change.text("speaker_id")}")
                            person = change.text("person_id").ifBlank { null }
                            name = if (person == "p") "Lin" else change.text("name")
                            version++
                        }
                        json(speakers())
                    }
                    else -> null
                }
            }
            try {
                val initialTheme = if (!rotate) theme else if (theme == "dark") "light" else "dark"
                compose.runOnIdle { vm.settings.appearance(initialTheme) }
                await("appearance-$initialTheme")
                compose.runOnIdle { vm.settings.interfaceAnimations(false) }
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null } }
                if (!wide) {
                    compose.onNodeWithTag("nav-workbench").assertDoesNotExist()
                    assertFalse(requests.any { it.endsWith("/agent/drafts") || it.endsWith("/speakers") })
                    return
                }
                tap("nav-workbench")
                await("workbench-draft-a").assertIsSelected()
                val left = await("workbench-list").fetchSemanticsNode().boundsInRoot
                val right = await("workbench-detail").fetchSemanticsNode().boundsInRoot
                assertTrue(left.right <= right.left && left.width > 0 && right.width > left.width)
                if (rotate) {
                    checkRotation(vm, theme)
                    assertTrue(writes.isEmpty())
                    compose.runOnIdle { vm.back() }
                    compose.waitUntil(5_000) { !compose.onNodeWithTag("workbench").isDisplayed() }
                    return
                }
                compose.onNodeWithText("海边来信（现场）").assertIsDisplayed()
                auditShot("workbench-drafts", settle = true)
                tap("workbench-apply")
                compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("workbench-draft-b") and isSelected()
                    and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("workbench-comparison").performTouchInput { swipeUp() }
                val apply = await("workbench-apply").fetchSemanticsNode().boundsInRoot
                assertTrue(apply.right <= right.right && apply.bottom <= right.bottom)
                auditShot("workbench-long", settle = true)
                tap("workbench-reject")
                await("workbench-empty").assertTextEquals(uiString(R.string.agent_ws_empty_drafts_pending)).assertIsDisplayed()
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                auditShot("workbench-empty", settle = true)
                tap("workbench-history")
                tap("workbench-draft-a")
                tap("workbench-revert")
                compose.waitUntil(15_000) { writes.size == 4 && !compose.onNodeWithTag("workbench-revert").isDisplayed() }
                assertEquals(listOf("a/approve/3", "a/apply/3", "b/reject/3", "a/revert/3"), writes.toList())
                compose.runOnIdle {
                    vm.play(listOf("first", "second").map { Track(it, it, listOf("Band"), null, 12_000) }, autoplay = false)
                }
                fun queue() = compose.runOnIdle {
                    val controller = checkNotNull(vm.controller)
                    List(controller.mediaItemCount) { controller.getMediaItemAt(it).mediaId }
                }
                compose.waitUntil(15_000) { queue().size == 2 }
                val initial = queue()
                val queueWrites = fixture.queueWrites
                tap("workbench-speakers")
                await("workbench-speaker-v")
                assertFalse(requests.any { it.endsWith("/podcasts/private") || it.endsWith("/episode-1/stream") })
                compose.onNodeWithText("林间的回声").assertIsDisplayed()
                compose.onNodeWithText("欢迎来到山野录音室。今天，我们一起沿着海岸线出发。").assertIsDisplayed()
                auditShot("workbench-speakers", settle = true)
                tap("workbench-preview")
                await("workbench-playing")
                val start = SystemClock.elapsedRealtime()
                await("workbench-idle")
                val previewMs = SystemClock.elapsedRealtime() - start
                assertTrue("Preview ran for $previewMs ms", previewMs in 4_000L..6_500L)
                assertTrue(requests.any { it.endsWith("/episode-1/stream") })
                assertEquals(initial, queue())
                assertEquals(queueWrites, fixture.queueWrites)
                assertTrue(fixture.writes.isEmpty())
                await("workbench-name").performTextReplacement("Robin")
                // Let the IME resize the pane before measuring the touch coordinates.
                compose.waitForIdle()
                InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 5_000)
                compose.onNodeWithTag("workbench-save").assertIsEnabled().assertIsDisplayed()
                auditShot("workbench-name-input", settle = true)
                tap("workbench-save")
                compose.waitUntil(10_000) { compose.onNode(hasTestTag("workbench-speaker-v") and hasText("Robin")).isDisplayed() }
                tap("workbench-person")
                tap("workbench-person-p")
                tap("workbench-save")
                compose.waitUntil(10_000) { compose.onNode(hasTestTag("workbench-speaker-v") and hasText("Lin")).isDisplayed() }
                assertEquals(listOf("rename/4/v", "bind/5/v"), writes.takeLast(2))
                tap("workbench-preview")
                await("workbench-playing")
                tap("workbench-drafts")
                await("workbench-history")
                compose.onNodeWithTag("workbench-playing", useUnmergedTree = true).assertDoesNotExist()
                assertEquals(initial, queue())
                compose.runOnIdle { vm.back() }
                compose.waitUntil(10_000) { !compose.onNodeWithTag("workbench").isDisplayed() }
            } finally {
                compose.runOnIdle {
                    vm.controller?.clearMediaItems()
                    vm.settings.appearance(settings.appearance)
                }
                compose.runOnIdle { vm.settings.interfaceAnimations(settings.interfaceAnimations) }
            }
        }
    }
}
