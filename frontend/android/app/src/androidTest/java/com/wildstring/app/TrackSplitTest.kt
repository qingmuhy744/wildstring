package com.wildstring.app

import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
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

    private fun medley(source: Track) = SplitAnalysis(source.id, source.title, 12_000, "subtrack",
        List(120) { i -> (.14 + .78 * abs(sin(i * .13) * sin(i * 13.0))).toFloat() }, "medley",
        listOf(SplitSegment("海边散步", startMs = 0, endMs = 6_000),
            SplitSegment("山谷回声", startMs = 6_000, endMs = 12_000)), emptyList())

    @Test fun fadePresetsAreIndependent() {
        AlbumFixture().use { f ->
            val source = f.tracks.single().copy(title = "海边散步 / 山谷回声")
            f.tracks = listOf(source)
            val requests = CopyOnWriteArrayList<JsonObject>()
            val split = "/api/v1/manage/tracks/${source.id}/split"
            f.handler = { request ->
                when (request.requestUrl!!.encodedPath) {
                    "$split/analyze" -> f.json(medley(source))
                    split -> {
                        requests += JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        f.json(mapOf("detail" to "invalid_split_fade")).setResponseCode(422)
                    }
                    else -> null
                }
            }
            val vm = f.open(compose)
            try {
                node("track-action-0").performClick()
                node("song-action-${uiString(R.string.track_split_title)}").performScrollTo().performClick()
                val waveform = await("split-waveform")
                val wide = exists("split-dialog")
                val below = node(if (wide) "split-overview" else "split-list")
                val gap = below.fetchSemanticsNode().boundsInRoot.top - waveform.fetchSemanticsNode().boundsInRoot.bottom
                val expected = if (wide) 24.dp else 8.dp
                assertTrue("Gap below waveform was ${gap}px", gap >= with(compose.density) { expected.toPx() } - 1f)
                node("split-reencode-hint").assertDoesNotExist()
                fun pick(tag: String, ms: Int) {
                    val pill = control(tag)
                    val touch = pill.fetchSemanticsNode().touchBoundsInRoot
                    val minimum = with(compose.density) { 48.dp.roundToPx() }
                    assertTrue("$tag touch bounds $touch", touch.width >= minimum && touch.height >= minimum)
                    pill.performClick()
                    await("$tag-$ms").performClick()
                }
                pick("split-fade-in-0", 3000)
                node("split-reencode-hint").assertIsDisplayed()
                pick("split-fade-out-0", 5000)
                node("split-submit").assertIsNotEnabled()
                compose.onNodeWithText(uiString(R.string.track_split_invalid_fade)).assertIsDisplayed()
                pick("split-fade-out-0", 1500)
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    node("split-list").performScrollToIndex(if (wide) 0 else 1)
                    control("split-fade-in-0").assertTextEquals(uiString(R.string.track_split_fade_in, "3s"))
                    control("split-fade-out-0").assertTextEquals(uiString(R.string.track_split_fade_out, "1.5s"))
                    node("split-reencode-hint").assertTextEquals(uiString(R.string.track_split_reencode))
                    auditShot("wave9g-split-$theme", settle = true)
                }
                control("split-fade-in-1").assertIsNotSelected()
                pick("split-fade-in-1", 1000)
                node("split-submit").assertIsEnabled().performClick()
                await("split-error").assertTextEquals(uiString(R.string.track_split_invalid_fade))
                val parts = requests.single().objects("segments")
                assertEquals(listOf(3000L, 1000L), parts.map { it.get("fade_in_ms").asLong })
                assertEquals(listOf(1500L, 0L), parts.map { it.get("fade_out_ms").asLong })
                pick("split-fade-in-1", 0)
                node("split-error").assertDoesNotExist()
                pick("split-fade-in-0", 0)
                node("split-reencode-hint").assertIsDisplayed()
                pick("split-fade-out-0", 0)
                node("split-reencode-hint").assertDoesNotExist()
                node("split-close").performClick()
                compose.waitUntil(5_000) { !exists("split-waveform") }
            } finally {
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test fun dragCutAndPreview() {
        AlbumFixture().use { f ->
            val source = f.tracks.single()
            f.handler = { request ->
                if (request.requestUrl!!.encodedPath.endsWith("/split/analyze")) f.json(medley(source)) else null
            }
            val vm = f.open(compose)
            try {
                node("track-action-0").performClick()
                node("song-action-${uiString(R.string.track_split_title)}").performScrollTo().performClick()
                val waveform = await("split-waveform")
                waveform.assertHeightIsAtLeast(48.dp).performTouchInput {
                    down(center + Offset(23.dp.toPx(), 0f))
                    moveTo(centerRight)
                }
                node("split-drag-time").assertTextEquals(formatTime(7_000) + ".000")
                waveform.performTouchInput { up() }
                control("split-start-1").assertTextContains("7000")
                control("split-end-0").assertTextContains("7000").performTextReplacement("6000")
                node("split-end-0").performImeAction()
                await("split-waveform").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                    formatTime(6_000) + ".000, " + formatTime(7_000) + ".000"))
                control("split-preview-end-0").assertIsEnabled()
                compose.runOnIdle { vm.play(listOf(source.copy(id = "other", title = "正在听的歌"))) }
                compose.waitUntil(10_000) { vm.state.value.playing && vm.state.value.current?.id == "other" }
                node("split-preview-end-0").performClick()
                fun position() = waveform.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current
                compose.waitUntil(10_000) { !vm.state.value.playing && exists("split-clip-playing") && position() != null }
                val start = checkNotNull(position())
                assertTrue("Preview should start around 3s, got $start", start in 3_000f..4_500f)
                compose.waitUntil(3_000) { (position() ?: 0f) > start + 500 }
                waveform.assertIsDisplayed()
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                auditShot("wave9f-split")
                val audio = instrumentation.targetContext.getSystemService(AudioManager::class.java)
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    audio.dispatchMediaKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PLAY))
                }
                compose.waitUntil(3_000) { vm.state.value.playing && !exists("split-clip-playing") && position() == null }
                assertEquals("other", vm.state.value.current?.id)
                node("split-close").performClick()
                compose.waitUntil(5_000) { !exists("split-waveform") }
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
                auditShot("split-preview")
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
