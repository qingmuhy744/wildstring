package com.wildstring.app

import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import com.google.gson.Gson
import com.wildstring.app.data.*
import com.wildstring.app.ui.*
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Switching between Cover and Article must move the reading area and the controls along one
 * continuous curve, and the screen must be still once it has landed.
 *
 * The tests step the Compose clock one frame at a time and measure the real layout and pixels, so
 * a second step shows up as numbers instead of depending on how the animation looks: a control row
 * dropping out when its exit animation ends, a container that trails the controls and drags the
 * content with it, or a row that re-spaces its buttons when a finished item is removed.
 */
class PodcastTabTransitionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val published = "2026-11-12T12:00:00Z"

    /** The buttons of the bottom row that are on screen in both modes. */
    private val steadyButtons = listOf("podcast-rewind", "podcast-play-pause", "podcast-forward")

    /**
     * Edges of the reading area (the content slot), the control bar and the header, the left edge of
     * each [steadyButtons] entry, and how many pixels of the control bar changed since the last frame
     * (-1 while its size is changing).
     */
    private data class Frame(
        val time: Int, val top: Float, val bottom: Float, val controlsTop: Float, val headerBottom: Float,
        val buttonsLeft: List<Float>, val changedPixels: Int,
    )

    private fun bounds(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    private fun controlsImage(): Bitmap? = runCatching {
        val full = compose.onAllNodesWithTag("podcast-controls-full").fetchSemanticsNodes().isNotEmpty()
        compose.onNodeWithTag(if (full) "podcast-controls-full" else "podcast-controls-compact")
            .captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
    }.getOrNull()

    private fun changedPixels(before: Bitmap?, after: Bitmap?): Int {
        if (before == null || after == null || before.width != after.width || before.height != after.height) return -1
        val a = IntArray(after.width * after.height).also { after.getPixels(it, 0, after.width, 0, 0, after.width, after.height) }
        val b = IntArray(a.size).also { before.getPixels(it, 0, before.width, 0, 0, before.width, before.height) }
        return a.indices.count { a[it] != b[it] }
    }

    private fun record(frames: Int): List<Frame> = buildList {
        var previous: Bitmap? = null
        repeat(frames) { index ->
            compose.mainClock.advanceTimeByFrame()
            val slot = bounds("podcast-view-slot")
            val controls = bounds("podcast-controls-full") ?: bounds("podcast-controls-compact")
            val header = bounds("podcast-player-header")
            val hearts = compose.onAllNodesWithTag("podcast-episode-favorite").fetchSemanticsNodes()
            assertEquals("One favorite throughout tab transition, frame $index", 1, hearts.size)
            val buttons = steadyButtons.map { bounds(it)?.left }
            val image = controlsImage()
            if (slot != null && controls != null && header != null && buttons.all { it != null }) {
                add(Frame((index + 1) * 16, slot.top, slot.bottom, controls.top, header.bottom, buttons.map { it!! }, changedPixels(previous, image)))
            }
            previous = image
        }
    }

    private fun table(frames: List<Frame>) = frames.joinToString("\n") {
        "t=%3dms top=%7.1f bottom=%7.1f controlsTop=%7.1f headerBottom=%6.1f buttons=%s changedPx=%d".format(
            it.time, it.top, it.bottom, it.controlsTop, it.headerBottom, it.buttonsLeft.joinToString("/") { x -> "%.0f".format(x) }, it.changedPixels,
        )
    }

    /** Problems a viewer would notice in a switch that is meant to be one continuous movement. */
    private fun continuityProblems(frames: List<Frame>): List<String> = buildList {
        if (abs(frames.last().bottom - frames.first().bottom) <= 1f) add("The reading area must change height during the switch")
        // The reading area hangs from a fixed header and moves together with the control bar.
        addAll(MotionAssertions.staysPut("reading area's top edge", frames.map { it.top }))
        addAll(MotionAssertions.staysPut("header", frames.map { it.headerBottom }, tolerancePx = 1f))
        addAll(MotionAssertions.movesTogether("reading area and the controls", frames.map { it.bottom }, frames.map { it.controlsTop }))
        // One continuous movement for the reading area, the control bar and each steady button.
        addAll(MotionAssertions.continuousCurve("bottom edge", frames.map { it.bottom }))
        addAll(MotionAssertions.continuousCurve("controls", frames.map { it.controlsTop }))
        steadyButtons.forEachIndexed { index, tag ->
            addAll(MotionAssertions.continuousCurve(tag.removePrefix("podcast-") + " button", frames.map { it.buttonsLeft[index] }, maxShare = 0.30f))
        }
        // It lands within the designed 240 ms plus the 60 ms entry delay, and is then still: no flash.
        addAll(MotionAssertions.landsAndStays("reading area", frames.map { it.time }, frames.map { it.bottom }, frames.map { it.changedPixels }))
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
        ).use { it.readBytes().toString(Charsets.UTF_8) }

    private fun withPlayer(
        animations: Boolean, systemScale: String = "1.0", wide: Boolean = false, largeEnglish: Boolean = false, body: () -> Unit,
    ) {
        val resolver = compose.activity.contentResolver
        val originalScale = runCatching {
            Settings.Global.getString(resolver, Settings.Global.ANIMATOR_DURATION_SCALE)
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "null" } ?: "1.0"
        val targetScale = systemScale.toFloat()
        val targetEnabled = targetScale > 0f
        shell("settings put global animator_duration_scale $systemScale")
        compose.waitUntil(5_000) {
            abs(Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, -1f) - targetScale) < 0.01f &&
                ValueAnimator.areAnimatorsEnabled() == targetEnabled
        }
        compose.waitForIdle()
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val episode = PodcastEpisode(
            "transition-episode", "transition-show", "transition-guid", "把时间留给声音：一次长途旅行的记录",
            description = (1..35).joinToString("") { "<p>第 $it 段。在路上听见城市与远方的故事，慢慢整理沿途的观察。本期从日常生活出发，聊一聊声音、旅行，以及那些值得记住的片刻。</p>" },
            audioUrl = "https://example.invalid/synthetic.mp3", durationSeconds = 2345, pubDate = published,
        )
        val show = PodcastSummary("transition-show", "合成声音档案", feedUrl = "https://example.invalid/feed", author = "合成主播", followed = true)
        val track = episode.toTrack(show)
        MockWebServer().use { server ->
            val cover = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).let { bitmap ->
                android.graphics.Canvas(bitmap).drawColor(android.graphics.Color.rgb(98, 110, 80))
                ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
            }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path?.endsWith("/transcript") == true -> MockResponse().setBody(
                        """{"status":"ready","transcript":{"segments":[
                            {"start":0,"end":8,"speaker":"主持人","text":"在路上，你听见了什么？"},
                            {"start":8,"end":21,"speaker":"嘉宾","text":"傍晚，我们听见一列慢车经过河岸。"}
                        ]}}""",
                    )
                    request.path?.contains("/episodes/transition-episode") == true -> MockResponse().setHeader("Content-Type", "application/json").setBody(Gson().toJson(episode))
                    request.path?.contains("/cover") == true -> MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(cover))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val serverUrl = server.url("/").toString()
            compose.runOnIdle {
                vm.repository.session.configure(serverUrl, true)
                vm.repository.session.write("wildstring_session=transition; Path=/; Max-Age=3600")
                vm.repository.session.bindAccount(Account("transition-user", "transition-user"))
                vm.settings.bindAccount(vm.repository.session.activeServerId, "transition-user")
                vm.settings.interfaceAnimations(animations)
                vm.repository.rememberPlaybackTrack(track)
                val resources = if (largeEnglish) compose.activity.createConfigurationContext(
                    Configuration(compose.activity.resources.configuration).apply { setLocale(Locale.ENGLISH) },
                ).resources else compose.activity.resources
                compose.activity.setContent {
                    val density = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides if (largeEnglish) Density(density.density, 2f) else density,
                        LocalResources provides resources,
                        LocalDarkAppearance provides largeEnglish,
                    ) {
                        MaterialTheme(colorScheme = if (largeEnglish) darkColors else lightColors) {
                            // Exercise the narrowest two-pane window with the longest labels.
                            val width = when {
                                !wide -> 360.dp
                                largeEnglish -> 840.dp
                                else -> Dp.Infinity
                            }
                            Surface(Modifier.fillMaxSize()) {
                                BoxWithConstraints(Modifier.wrapContentWidth().widthIn(max = width).fillMaxSize()) {
                                    PodcastPlayerScreen(vm, MusicState(current = track, duration = track.durationMs), wide = maxWidth >= 840.dp, dragEnabled = true,
                                        onBack = {}, onDismiss = {}, onDragOffset = { _, _ -> }, onQueue = {}, onSleep = {}, onCast = {})
                                }
                            }
                        }
                    }
                }
            }
            try {
                compose.waitUntil(10_000) { runBlocking { vm.repository.cachedPodcastEpisode(episode.id) } != null }
                body()
            } finally {
                compose.mainClock.autoAdvance = true
                compose.runOnIdle { vm.settings.interfaceAnimations(true); vm.repository.session.invalidate() }
                shell("settings put global animator_duration_scale $originalScale")
                val restoreEnabled = (originalScale.toFloatOrNull() ?: 1f) > 0f
                compose.waitUntil(5_000) { ValueAnimator.areAnimatorsEnabled() == restoreEnabled }
            }
        }
    }

    private fun switchTo(tab: String, frames: Int): List<Frame> {
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag(tab).performClick()
        val recorded = record(frames)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        return recorded
    }

    @Test fun timedArticleScrollsOnlyOnRequestAndRespectsReducedMotion() {
        val timed = "00:00 开场\n" + "手动浏览的段落\n".repeat(60) + "1:02:03 结语"
        val description = mutableStateOf(timed)
        val position = mutableLongStateOf(0L)
        val motion = mutableStateOf(true)
        compose.runOnIdle {
            compose.activity.setContent {
                MaterialTheme(colorScheme = lightColors) {
                    PodcastArticleViewport(rememberScrollState(), motion.value) { body, onBounds ->
                        PodcastArticleText(description.value, body, 7200_000, { position.longValue }, onBounds) {
                            fail("Returning to the paragraph must not seek audio")
                        }
                    }
                }
            }
        }
        fun offset() = compose.onNodeWithTag("podcast-article").fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()
        compose.onNodeWithTag("podcast-jump-section").assertDoesNotExist()
        compose.runOnIdle { position.longValue = 3723_000L }
        compose.onNodeWithTag("podcast-jump-section").assertIsDisplayed()
        assertEquals(0f, offset(), 1f)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("podcast-jump-section").performClick()
        val offsets = List(25) { compose.mainClock.advanceTimeByFrame(); offset() }
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("podcast-jump-section").assertDoesNotExist()
        assertTrue(offsets.last() > 0f)
        if (ValueAnimator.areAnimatorsEnabled()) {
            val problems = MotionAssertions.continuousCurve("article scroll", listOf(0f) + offsets) +
                MotionAssertions.staysPut("landed article", offsets.takeLast(5))
            assertTrue(problems.joinToString("\n") + offsets, problems.isEmpty())
        }

        compose.runOnIdle { position.longValue = 0L; motion.value = false }
        assertEquals(offsets.last(), offset(), 1f)
        compose.onNodeWithTag("podcast-jump-section").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("podcast-jump-section").performClick()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0f, offset(), 1f)
        compose.mainClock.autoAdvance = true

        compose.runOnIdle { position.longValue = 3723_000L }
        compose.onNodeWithTag("podcast-jump-section").assertIsDisplayed()
        compose.runOnIdle { description.value = "无时间码的文章\n".repeat(65) }
        compose.onNodeWithTag("podcast-jump-section").assertDoesNotExist()
    }

    @Test fun coverToArticleMovesAsOneContinuousCurve() = withPlayer(animations = true) {
        compose.onNodeWithTag("podcast-cover-tab").performClick()
        compose.onNodeWithTag("podcast-controls-full").assertIsDisplayed()
        compose.waitForIdle()
        val frames = switchTo("podcast-article-tab", 45)
        assertTrue("The reading area never appeared", frames.size > 15)
        val problems = continuityProblems(frames)
        assertTrue(problems.joinToString("\n") + "\n" + table(frames), problems.isEmpty())
    }

    @Test fun articleToCoverMovesAsOneContinuousCurve() = withPlayer(animations = true) {
        compose.onNodeWithTag("podcast-article-tab").performClick()
        compose.onNodeWithTag("podcast-controls-compact").assertIsDisplayed()
        compose.waitForIdle()
        val frames = switchTo("podcast-cover-tab", 45)
        assertTrue("The cover never appeared", frames.size > 15)
        val problems = continuityProblems(frames)
        assertTrue(problems.joinToString("\n") + "\n" + table(frames), problems.isEmpty())
    }

    private fun assertImmediateSwitch() {
        compose.onNodeWithTag("podcast-cover-tab").performClick()
        compose.onNodeWithTag("podcast-controls-full").assertIsDisplayed()
        compose.waitForIdle()
        for (tab in listOf("podcast-article-tab", "podcast-cover-tab")) {
            val frames = switchTo(tab, 12)
            assertEquals("Missing a frame\n" + table(frames), 12, frames.size)
            val issues = buildList {
                addAll(MotionAssertions.staysPut("top", frames.map { it.top }, 0f))
                addAll(MotionAssertions.staysPut("bottom", frames.map { it.bottom }, 0f))
                addAll(MotionAssertions.staysPut("controls", frames.map { it.controlsTop }, 0f))
                steadyButtons.forEachIndexed { index, name ->
                    addAll(MotionAssertions.staysPut(name, frames.map { it.buttonsLeft[index] }, 0f))
                }
            }
            assertTrue("$issues\n" + table(frames), issues.isEmpty())
            compose.onNodeWithTag(tab).assertIsSelected()
        }
    }

    @Test fun switchingWithAnimationsOffLandsImmediately() = withPlayer(animations = false) { assertImmediateSwitch() }

    @Test fun switchingWithSystemReducedMotionLandsImmediately() = withPlayer(animations = true, systemScale = "0.0") {
        assertImmediateSwitch()
    }

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 5_000)
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        directory.mkdirs()
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    @Test fun wideWindowShowsCoverArticleAndFullControlsTogether() = withPlayer(animations = true, wide = true) {
        val width = compose.activity.resources.displayMetrics.run { widthPixels / density }
        assumeTrue("Needs a window of at least 840dp; this one is %.0fdp".format(width), width >= 840f)
        compose.waitForIdle()
        compose.onNodeWithTag("podcast-article-surface").assertIsDisplayed()
        compose.onNodeWithTag("podcast-controls-full").assertIsDisplayed()
        compose.onNodeWithTag("podcast-cover-tab").assertDoesNotExist()
        compose.onNodeWithTag("podcast-view-slot").assertDoesNotExist()
        val date = compose.onNodeWithText(formatShortPubDate(published))
        compose.waitUntil(5_000) { date.isDisplayed() }
        val article = compose.onNodeWithTag("podcast-article-surface").fetchSemanticsNode().boundsInRoot
        val controls = compose.onNodeWithTag("podcast-controls-full").fetchSemanticsNode().boundsInRoot
        val header = bounds("podcast-player-header")!!
        val notes = bounds("podcast-article-tab")!!
        val transcript = bounds("podcast-transcript-tab")!!
        assertTrue("Reading tabs belong inside the reading column",
            article.contains(notes.center) && article.contains(transcript.center) && notes.bottom <= bounds("podcast-article")!!.top)
        assertEquals("Both reading tabs have equal width", notes.width, transcript.width, 1f)
        assertEquals("Reading tabs form a continuous touch target", notes.right, transcript.left, 0f)
        assertTrue("Date stays clear of both tabs", transcript.right <= date.fetchSemanticsNode().boundsInRoot.left)
        assertTrue("Sleep belongs above the transport", header.contains(bounds("podcast-sleep-timer")!!.center))
        assertTrue("Navigation stays at the safe left margin", header.left <= with(compose.density) { 24.dp.toPx() } + 1f)
        assertEquals("Transport stays centered under the toolbar", controls.center.x, header.center.x, 1f)
        assertTrue(header.right < article.left)
        assertTrue("The controls must sit beside the article, not under it", controls.right <= article.left + 1f)
        compose.onNodeWithTag("podcast-article-tab").assertIsSelected()
        capture("podcast-wide")
        val fixed = steadyButtons + listOf(
            "podcast-article-surface", "podcast-cover-slot", "podcast-controls-full", "podcast-player-header",
            "podcast-article-tab", "podcast-transcript-tab",
        )
        val baseline = fixed.associateWith { bounds(it)!! }
        val dateBounds = date.fetchSemanticsNode().boundsInRoot
        fun indicator() = bounds("podcast-reading-indicator")!!
        compose.mainClock.autoAdvance = false
        val before = indicator()
        assertEquals(notes.center.x, before.center.x, 1f)
        compose.onNodeWithTag("podcast-transcript-tab").performClick()
        val frames = listOf(before) + List(25) { frame ->
            compose.mainClock.advanceTimeByFrame()
            baseline.forEach { (tag, expected) -> assertEquals("$tag at frame $frame", expected, bounds(tag)) }
            assertEquals("Date at frame $frame", dateBounds, date.fetchSemanticsNode().boundsInRoot)
            indicator()
        }
        compose.mainClock.autoAdvance = true
        val left = frames.map { it.left }
        val right = frames.map { it.right }
        val problems = MotionAssertions.continuousCurve("reading indicator", left) +
            MotionAssertions.movesTogether("indicator edges", left, right, tolerancePx = 0f) +
            MotionAssertions.staysPut("landed indicator", left.takeLast(6), tolerancePx = 0f)
        assertTrue(problems.joinToString("\n") + left, problems.isEmpty())
        assertEquals(transcript.center.x, frames.last().center.x, 1f)
        compose.onNodeWithTag("podcast-transcript-tab").assertIsSelected()
        compose.onNodeWithTag("podcast-article-tab").assertIsNotSelected()
        compose.waitUntil(5_000) { compose.onNodeWithTag("transcript-line-0").isDisplayed() }
        capture("podcast-wide-transcript")
    }

    @Test fun wideReadingTabsFitLargeEnglishAndSwitchImmediatelyWithoutMotion() =
        withPlayer(animations = false, wide = true, largeEnglish = true) {
            assumeTrue(compose.activity.resources.displayMetrics.run { widthPixels / density >= 840f })
            val date = compose.onNodeWithText(formatShortPubDate(published))
            compose.waitUntil(5_000) { date.isDisplayed() }
            val notes = compose.onNodeWithTag("podcast-article-tab")
            val transcript = compose.onNodeWithTag("podcast-transcript-tab")
            val dateBounds = date.fetchSemanticsNode().boundsInRoot
            capture("podcast-wide-large-en-dark")
            val targets = listOf(notes, transcript).map { tab ->
                tab.assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp)
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
                val layouts = mutableListOf<TextLayoutResult>()
                tab.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                // Compose rebuilds the semantics paragraph at the row's available width, which can exceed
                // the text's measured width. Compare the label itself, allowing one pixel for rounding.
                val label = layout.layoutInput.text.text
                val required = layout.multiParagraph.intrinsics.maxIntrinsicWidth
                assertTrue("$label needs ${required}px, has ${layout.size.width}px", required <= layout.size.width + 1f)
                assertEquals("$label must stay on one line", 1, layout.lineCount)
                assertFalse("$label clipped vertically", layout.didOverflowHeight)
                assertFalse("$label shortened", layout.isLineEllipsized(0))
                tab.fetchSemanticsNode().boundsInRoot.also { assertFalse(it.overlaps(dateBounds)) }
            }
            assertEquals(targets[0].width, targets[1].width, 1f)
            assertTrue(dateBounds.bottom <= bounds("podcast-article")!!.top)
            // Enter keyboard input mode before focusing a selectable tab.
            compose.waitForKeyWindow(notes)
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_TAB)
            compose.waitForIdle()
            notes.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            notes.performKeyInput { pressKey(Key.DirectionRight) }
            transcript.assertIsFocused().assertIsNotSelected()
            compose.mainClock.autoAdvance = false
            transcript.performKeyInput { pressKey(Key.Enter) }
            compose.mainClock.advanceTimeByFrame()
            transcript.assertIsSelected()
            assertEquals(targets[1].center.x, bounds("podcast-reading-indicator")!!.center.x, 1f)
            compose.mainClock.autoAdvance = true
            compose.waitUntil(5_000) { compose.onNodeWithTag("transcript-line-0").isDisplayed() }
            assertEquals(dateBounds, date.fetchSemanticsNode().boundsInRoot)
            capture("podcast-wide-transcript-large-en-dark")
            for (time in listOf(0L, 8_000L)) {
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNode(
                    hasText(formatTime(time)) and hasAnyAncestor(hasTestTag("transcript-line-0")),
                    useUnmergedTree = true,
                ).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertEquals("Timestamp must fit on a single line", 1, layout.lineCount)
                assertFalse(layout.isLineEllipsized(0))
            }
            notes.performMouseInput { click() }
            notes.assertIsSelected()
            compose.onNodeWithTag("podcast-article").assertIsDisplayed()
        }

    @Test fun coverArticlePillIsHorizontallyCentredAndActionsSitOnTheRight() = withPlayer(animations = true) {
        compose.waitForIdle()
        val header = bounds("podcast-player-header")!!
        val cover = bounds("podcast-cover-tab")!!
        val transcript = bounds("podcast-transcript-tab")!!
        val back = bounds("podcast-back")!!
        val sleep = bounds("podcast-sleep-timer")!!
        val cast = bounds("player-cast-button")!!
        assertTrue("Tabs must fit between actions on a phone", abs(cover.center.y - back.center.y) <= 1f)
        assertTrue("Cast overlaps cover", cast.right <= cover.left)
        val pillCenter = (cover.left + transcript.right) / 2f
        val headerCenter = (header.left + header.right) / 2f
        assertTrue("Pill centre %.1f vs header centre %.1f".format(pillCenter, headerCenter), abs(pillCenter - headerCenter) <= 3f)
        val edge = back.width / 2
        assertTrue("Back button is not at the left edge", back.left - header.left in 0f..edge)
        assertTrue("Sleep timer is not at the right edge", header.right - sleep.right in 0f..edge)
        val backCenter = (back.left + back.right) / 2f
        val sleepCenter = (sleep.left + sleep.right) / 2f
        assertTrue("Header actions are not symmetric", abs((backCenter - header.left) - (header.right - sleepCenter)) <= 2f)
        assertTrue("Sleep overlaps tabs", sleep.left >= transcript.right)
        compose.onNodeWithTag("podcast-article-tab").performClick()
        compose.waitForIdle()
        assertEquals(cover, bounds("podcast-cover-tab"))
        assertTrue("Favorite overlaps tabs", bounds("podcast-episode-favorite")!!.left >= transcript.right)
    }
}
