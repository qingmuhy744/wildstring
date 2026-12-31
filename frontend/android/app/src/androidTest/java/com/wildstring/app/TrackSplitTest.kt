package com.wildstring.app

import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.data.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TrackSplitTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(tag: String) = node(tag).also { n -> compose.waitUntil(10_000) { n.isDisplayed() } }
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun control(tag: String): SemanticsNodeInteraction {
        node("split-list").performScrollToNode(hasTestTag(tag))
        return node(tag).performScrollTo().assertIsDisplayed()
    }

    @Test fun previewDoesNotEnterTheQueueAndSplitCanBeUndone() {
        AlbumFixture().use { f ->
            val master = f.tracks.single().copy(title = "海边散步 / 山谷回声")
            f.tracks = listOf(master)
            val requests = CopyOnWriteArrayList<Pair<String, JsonObject>>()
            val scopes = CopyOnWriteArrayList<String?>()
            val reports = CopyOnWriteArrayList<String>()
            val streams = CopyOnWriteArrayList<Boolean>()
            val api = "/api/v1/manage/tracks/song-one"
            val wave = List(120) { i -> if (i in 51..59) 0f else (.14 + .78 * abs(sin(i * .13) * sin(i * 13.0))).toFloat() }
            f.handler = { request ->
                val path = request.requestUrl!!.encodedPath
                if (path == "/api/v1/listening") reports += request.body.readUtf8()
                if (path == "/api/v1/tracks/song-one/stream") streams += (request.getHeader("Cookie") != null)
                if (!path.startsWith("$api/") || request.method != "POST") null else {
                    val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                    requests += path to body
                    scopes += request.getHeader("X-Wildstring-Library")
                    when (path) {
                        "$api/split/analyze" -> {
                            val automatic = !body.has("expected_parts")
                            f.json(SplitAnalysis(master.id, master.title, 12_000, "subtrack", wave,
                                if (automatic) "silence" else "medley",
                                listOf(SplitSegment("海边散步", null, 0, if (automatic) 5100 else 5500, 1, 1, 1),
                                    SplitSegment("山谷回声", null, if (automatic) 6000 else 5500, 12000, 1, 2, 2)),
                                if (automatic) listOf(TrimmedSilence(5100, 6000, 900)) else emptyList()))
                        }
                        "$api/split" -> if (body.text("numbering") == "sequential") {
                            f.json(mapOf("detail" to "split_track_number_occupied")).setResponseCode(409)
                        } else {
                            val children = body.objects("segments").mapIndexed { index, part ->
                                master.copy(id = "part-$index", title = part.text("title"), version = part.text("version"),
                                    partNumber = index + 1, splitSourceId = master.id, durationMs = 6000)
                            }
                            val ids = children.map { it.id }
                            val group = TrackSplitGroup(master.copy(splitChildren = ids), ids)
                            f.tracks = listOf(children.first().copy(splitGroup = group), children.last())
                            f.json(SplitResult(master.id, children))
                        }
                        "$api/unsplit" -> {
                            f.tracks = listOf(master)
                            f.json(UnsplitResult(master.id, 2))
                        }
                        else -> null
                    }
                }
            }
            val vm = f.open(compose)
            try {
                val wide = compose.activity.resources.configuration.screenWidthDp >= 840
                node("track-action-0").performClick()
                node("song-action-${uiString(R.string.track_split_title)}").performScrollTo().performClick()
                await(if (wide) "split-dialog" else "split-sheet")
                await("split-waveform")
                assertTrue(requests.single().second.size() == 0)
                val overview = node("split-overview").fetchSemanticsNode().boundsInRoot
                val list = node("split-list").fetchSemanticsNode().boundsInRoot
                if (wide) assertTrue(overview.right <= list.left) else assertTrue(overview.left >= list.left)
                node("split-silence").assertExists()
                auditShot("split-analysis", settle = true)
                node("split-expected-2").performScrollTo().performClick()
                compose.waitUntil(10_000) { requests.size == 2 && !exists("split-silence") }
                assertEquals(2L, requests.last().second.number("expected_parts"))
                node("split-number-sequential").performScrollTo().performClick()
                await("split-submit").performClick()
                await("split-error").assertTextEquals(uiString(R.string.split_occupied))
                assertEquals("sequential", requests.last().second.text("numbering"))
                node("split-number-part").performScrollTo().performClick()

                control("split-end-0-minus-500").performClick()
                control("split-end-0").assertTextContains("5000")
                control("split-end-0-plus-1000").performClick()
                control("split-end-0").assertTextContains("6000")
                control("split-start-1").assertTextContains("6000")
                control("split-title-0").performTextReplacement("海边散步（现场）")
                control("split-version-0").performTextReplacement("纯享版")
                node("split-version-0").performImeAction()
                compose.waitForIdle()
                control("split-preview-end-0").assertIsEnabled()
                auditShot("split-fine-tune", settle = true)
                compose.runOnIdle {
                    vm.play(listOf(master.copy(id = "other", title = "正在听的歌"), master.copy(id = "next")))
                }
                compose.waitUntil(10_000) { vm.state.value.playing && vm.state.value.current?.id == "other" }
                val queue = vm.state.value.queue
                control("split-preview-end-0").performClick()
                compose.waitUntil(10_000) { exists("split-clip-playing") && !vm.state.value.playing }
                val begin = SystemClock.elapsedRealtime()
                auditShot("split-preview", settle = true)
                compose.waitUntil(10_000) { !exists("split-clip-playing") && !exists("split-clip-buffering") }
                val elapsed = SystemClock.elapsedRealtime() - begin
                assertTrue("Six second cut preview lasted $elapsed ms", elapsed in 5000L..7500L)
                assertTrue(streams.isNotEmpty() && streams.all { it })
                assertTrue(reports.none { "song-one" in it })
                assertEquals(queue, vm.state.value.queue)
                assertEquals("other", vm.state.value.current?.id)
                assertFalse(vm.state.value.playing)

                node("split-submit").assertIsEnabled().performClick()
                await("split-group-0")
                val sent = requests.last().second
                assertEquals("$api/split", requests.last().first)
                assertEquals("subtrack", sent.text("numbering"))
                val parts = sent.objects("segments")
                assertEquals("海边散步（现场）", parts.first().text("title"))
                assertEquals("纯享版", parts.first().text("version"))
                assertEquals(6000L, parts.first().number("end_ms"))
                assertEquals(6000L, parts.last().number("start_ms"))
                compose.onNodeWithText("01.1", useUnmergedTree = true).assertIsDisplayed()
                node("split-group-0").performClick()
                await("play-mother-0")
                auditShot("split-group", settle = true)
                node("play-mother-0").performClick()
                compose.waitUntil(10_000) { vm.state.value.current?.id == master.id && vm.state.value.playing }
                compose.runOnIdle { vm.pausePlayback() }
                node("track-action-0").performClick()
                node("song-action-${uiString(R.string.unsplit_title)}").assertExists()
                node("song-action-${uiString(R.string.track_split_title)}").assertDoesNotExist()
                compose.onNodeWithContentDescription(uiString(R.string.track_actions_close)).performClick()
                await("split-group-0").performClick()
                await("unsplit-0").performClick()
                assertEquals(4, requests.size)
                await("unsplit-confirm")
                auditShot("split-undo", settle = true)
                node("unsplit-confirm").performClick()
                compose.waitUntil(10_000) { vm.state.value.tracks.singleOrNull()?.id == master.id && !exists("split-group-0") }
                assertEquals("$api/unsplit", requests.last().first)
                assertEquals(5, requests.size)
                assertTrue(scopes.all { it == "music-one" })
            } finally {
                compose.runOnIdle {
                    vm.controller?.stop()
                    vm.controller?.clearMediaItems()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }
}
