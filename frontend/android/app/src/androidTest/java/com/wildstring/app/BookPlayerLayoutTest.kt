package com.wildstring.app

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.wildstring.app.data.BookAudioChapter
import com.wildstring.app.data.BookSummary
import com.wildstring.app.ui.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BookPlayerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun capture(name: String) {
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        val frame = compose.onRoot().captureToImage().asAndroidBitmap()
        File(output).mkdirs()
        File(output, "$name.png").outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
        frame.recycle()
    }

    private fun assertOrdered(vararg tags: String) {
        val minimum = with(compose.density) { 48.dp.toPx() } - 1f
        val controls = tags.map { tag ->
            val target = compose.onNodeWithTag(tag).assertIsDisplayed().assertHasClickAction()
                .fetchSemanticsNode().touchBoundsInRoot
            assertTrue("$tag touch target: $target", target.width >= minimum && target.height >= minimum)
            target
        }
        controls.zipWithNext { left, right ->
            assertTrue("Overlapping or reversed controls: $controls", left.right <= right.left + 1f)
            assertEquals(left.center.y, right.center.y, 1f)
        }
    }

    @Test fun bookCoverPullFollowsTheFingerAndReturnsToMini() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val resolver = compose.activity.contentResolver
        val originalScale = Settings.Global.getString(resolver, Settings.Global.ANIMATOR_DURATION_SCALE) ?: "1.0"
        fun systemAnimations(scale: String) {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand("settings put global animator_duration_scale $scale"),
            ).use { it.readBytes() }
            compose.waitUntil(5_000) { ValueAnimator.areAnimatorsEnabled() == (scale.toFloat() > 0f) }
        }
        PodcastCastFixture().use { fixture ->
            try {
                // Release emulators start with animations disabled. Check both system policies.
                systemAnimations("1.0")
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null } }
                compose.runOnIdle {
                    vm.settings.appearance("light")
                    vm.settings.interfaceAnimations(true)
                    vm.bookPlayback.open(BookSummary("cast_book", "山野录音手记", null, listOf("林晓"), "fixture-books", false, true), autoplay = false)
                }
                compose.waitUntil(10_000) { vm.bookPlayback.positionMs.value == 2_000L }
                val mini = compose.onNodeWithTag("book-mini-player-open")
                val cover = compose.onNodeWithTag("book-player-cover")
                val clock = compose.mainClock
                val miniTop = compose.onNodeWithTag("book-mini-player-cover", true).fetchSemanticsNode().positionInRoot.y
                clock.autoAdvance = false
                try {
                    mini.performTouchInput { swipe(center, center - Offset(0f, 64.dp.toPx()), 280) }
                    val opening = listOf(miniTop) + List(26) {
                        clock.advanceTimeByFrame()
                        cover.fetchSemanticsNode().positionInRoot.y
                    }
                    val issues = MotionAssertions.continuousCurve("book artwork", opening) +
                        MotionAssertions.staysPut("settled artwork", opening.takeLast(5))
                    assertTrue("$issues $opening", opening.first() - opening.last() > MotionAssertions.MIN_TRAVEL_PX && issues.isEmpty())
                } finally {
                    clock.autoAdvance = true
                }
                compose.waitForIdle()
                val bounds = cover.fetchSemanticsNode().boundsInRoot
                val play = compose.onNodeWithTag("book-audio-play-toggle").fetchSemanticsNode().boundsInRoot
                val smallPull = with(compose.density) { 38.dp.toPx() }
                // The overlay moves at draw time, so layout bounds alone miss the drag.
                fun edges(): Pair<Float, Float> {
                    val frame = compose.onRoot().captureToImage().asAndroidBitmap()
                    fun edge(rect: Rect, x: Int, sampleY: Int): Float {
                        val color = frame.getPixel(x, sampleY)
                        return (rect.top.toInt() - 1..sampleY).first { frame.getPixel(x, it) == color }.toFloat()
                    }
                    val coverX = bounds.center.x.toInt()
                    val bg = frame.getPixel(coverX, (bounds.top.toInt() - 4).coerceAtLeast(0))
                    val bgR = android.graphics.Color.red(bg)
                    val bgG = android.graphics.Color.green(bg)
                    val bgB = android.graphics.Color.blue(bg)
                    fun differsFromBg(pixel: Int): Boolean = maxOf(
                        kotlin.math.abs(android.graphics.Color.red(pixel) - bgR),
                        kotlin.math.abs(android.graphics.Color.green(pixel) - bgG),
                        kotlin.math.abs(android.graphics.Color.blue(pixel) - bgB),
                    ) >= 8
                    val coverTop = ((bounds.top.toInt() - 2).coerceAtLeast(0)..(bounds.bottom.toInt() + smallPull.toInt()).coerceAtMost(frame.height - 1))
                        .first { differsFromBg(frame.getPixel(coverX, it)) }.toFloat()
                    val playTop = edge(play, (play.left + play.width * 0.25f).toInt(), (play.top + play.height * 0.65f).toInt())
                    frame.recycle()
                    return coverTop to playTop
                }
                clock.autoAdvance = false
                try {
                    val start = edges()
                    cover.performTouchInput { down(center); moveBy(Offset(0f, smallPull), 200) }
                    clock.advanceTimeByFrame()
                    val pulled = edges()
                    assertTrue("Cover did not follow the drag: $start -> $pulled", pulled.first - start.first > MotionAssertions.MIN_TRAVEL_PX)
                    cover.performTouchInput { advanceEventTime(200); up() }
                    val frames = listOf(pulled) + List(34) { clock.advanceTimeByFrame(); edges() }
                    val coverY = frames.map { it.first }
                    val playY = frames.map { it.second }
                    val problems = MotionAssertions.continuousCurve("book cover return", coverY) +
                        MotionAssertions.movesTogether("book cover and play", coverY, playY) +
                        MotionAssertions.staysPut("book cover at rest", coverY.takeLast(6))
                    assertTrue("$problems $frames", problems.isEmpty())
                    assertEquals(start, frames.last())
                } finally {
                    clock.autoAdvance = true
                }
                cover.performTouchInput { swipeDown() }
                compose.waitUntil(5_000) { !cover.isDisplayed() }
                mini.assertIsDisplayed().performClick()
                cover.assertIsDisplayed()
                assertEquals(2_000L, vm.bookPlayback.positionMs.value)
                compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label)).performTouchInput {
                    swipe(Offset(width * 0.3f, centerY), Offset(width * 0.75f, centerY), 320)
                }
                compose.waitUntil(5_000) { vm.bookPlayback.positionMs.value > 3_000L }
                cover.assertIsDisplayed()
                compose.onNodeWithTag("book-player-open-detail").performTouchInput {
                    swipe(center, center + Offset(0f, smallPull * 3f), 300)
                }
                compose.waitUntil(5_000) { !cover.isDisplayed() }
                mini.assertIsDisplayed()
                for ((scale, appEnabled) in listOf("1.0" to false, "0.0" to true)) {
                    systemAnimations(scale)
                    compose.runOnIdle { vm.settings.interfaceAnimations(appEnabled) }
                    mini.performClick()
                    cover.assertIsDisplayed()
                    clock.autoAdvance = false
                    try {
                        cover.performTouchInput { swipeDown() }
                        clock.advanceTimeByFrame()
                        cover.assertDoesNotExist()
                        mini.assertIsDisplayed()
                    } finally {
                        clock.autoAdvance = true
                    }
                }
            } finally {
                systemAnimations(originalScale)
                compose.runOnIdle {
                    vm.settings.interfaceAnimations(true)
                    vm.bookPlayback.stopAndClose()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test fun transcriptSearchKeepsThePausedPositionAcrossChapters() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
        PodcastCastFixture().use { fixture ->
            try {
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null } }
                compose.runOnIdle {
                    vm.settings.appearance(theme)
                    vm.bookPlayback.open(BookSummary("cast_book", "山野录音手记", null, listOf("林晓"), "fixture-books", false, true), autoplay = false)
                }
                compose.waitUntil(10_000) { vm.bookPlayback.positionMs.value == 2_000L }
                compose.onNodeWithTag("book-mini-player-open").performClick()
                compose.onNodeWithTag("book-tab-1").performClick()
                val open = compose.onNodeWithTag("book-transcript-search")
                compose.waitUntil(5_000) { open.isDisplayed() }
                val touch = open.fetchSemanticsNode().touchBoundsInRoot
                val minimum = with(compose.density) { 48.dp.roundToPx() }
                assertTrue("Search touch area $touch", touch.height >= minimum && touch.width >= minimum)
                open.performTouchInput { click() }
                val input = compose.onNodeWithTag("book-transcript-search-input")
                compose.waitUntil(5_000) { input.isDisplayed() }
                input.performTextInput("山间的声音")
                input.performImeAction()
                val hit = compose.onNodeWithTag("book-transcript-hit-0")
                compose.waitUntil(5_000) { hit.isDisplayed() }
                compose.onNodeWithTag("book-search-status").assertTextEquals(uiString(R.string.book_search_hybrid))
                val wide = compose.activity.resources.displayMetrics.run { widthPixels / density >= 840f }
                if (wide) {
                    val cover = compose.onNodeWithTag("book-player-cover").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertTrue(cover.right < hit.fetchSemanticsNode().boundsInRoot.left)
                }
                auditShot("book-transcript-search")
                hit.assertTextContains(uiString(R.string.book_search_semantic_match, "松林里有鸟鸣。")).performClick()
                compose.waitUntil(5_000) { vm.bookPlayback.state.value.index == 1 && vm.bookPlayback.positionMs.value == 1_250L }
                assertFalse(vm.bookPlayback.state.value.playing)
                input.assertDoesNotExist()
                val back = compose.onNodeWithTag("book-playback-return")
                compose.waitUntil(5_000) { back.isDisplayed() }
                back.performClick()
                compose.waitUntil(5_000) { vm.bookPlayback.state.value.index == 0 && vm.bookPlayback.positionMs.value == 2_000L }
                assertFalse(vm.bookPlayback.state.value.playing)
            } finally {
                compose.runOnIdle {
                    vm.bookPlayback.stopAndClose()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test fun bookTransportKeepsItsColumnAndStopRequiresConfirmation() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val book = BookSummary("layout", "沿着河岸一路向北走，直到看见旧城钟楼和最后一盏灯", null,
            listOf("合成作者"), "fixture", false, true)
        val state = BookPlaybackState(
            book = book, index = 1, speed = 1.25f, sleepMinutes = 15,
            chapters = List(24) { BookAudioChapter(it, it, 0, 4_210_000, title = "第 ${it + 1} 章 · 回声与归途") },
        )
        var expanded by mutableStateOf(false)
        var playbackError by mutableStateOf<String?>(null)
        var dark by mutableStateOf(false)
        var chaptersOpen by mutableStateOf(false)
        var castRequests = 0
        val cast = { castRequests++; Unit }
        compose.runOnIdle {
            compose.activity.setContent {
                CompositionLocalProvider(LocalDarkAppearance provides dark, LocalAssistantModels provides listOf(JsonObject())) {
                    MaterialTheme(colorScheme = if (dark) darkColors else lightColors) {
                        Surface(Modifier.fillMaxSize()) {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                val wide = maxWidth >= 840.dp && maxHeight >= 480.dp
                                if (expanded) {
                                    BookAudioPlayerScreen(vm, state.copy(error = playbackError), wide, chaptersOpen, cast,
                                        { chaptersOpen = it }, { expanded = false }, {})
                                } else Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.BottomCenter) {
                                    BookMiniPlayer(vm, state, onCast = cast, onChapters = { chaptersOpen = true; expanded = true },
                                        expand = { expanded = true })
                                }
                            }
                        }
                    }
                }
            }
        }
        val wide = compose.activity.resources.displayMetrics.run { widthPixels / density >= 840f }
        for (theme in listOf(false, true)) {
            compose.runOnIdle { dark = theme }
            val name = if (theme) "dark" else "light"
            assertOrdered("book-mini-player-toggle", "mini-player-cast", "book-mini-player-chapters")
            capture("book-mini-$name")
            compose.onNodeWithTag("mini-player-cast").performClick()
            compose.onNodeWithTag("book-mini-player-open").performClick()
            assertOrdered("book-audio-collapse", "player-cast-button", "book-audio-sleep", "book-audio-more")
            assertOrdered("book-audio-prev", "book-audio-rewind", "book-audio-play-toggle", "book-audio-forward", "book-audio-next")
            val header = compose.onNodeWithTag("book-player-header").fetchSemanticsNode().boundsInRoot
            assertOrdered("book-tab-0", "book-tab-1", "book-tab-2")
            val first = compose.onNodeWithTag("book-tab-0").assertIsSelected()
                .assertTextEquals(uiString(if (wide) R.string.books_chapters else R.string.pod_player_tab_cover))
                .fetchSemanticsNode().boundsInRoot
            val last = compose.onNodeWithTag("book-tab-2").fetchSemanticsNode().boundsInRoot
            if (!wide) {
                assertEquals(header.center.x, (first.left + last.right) / 2, 1f)
                if (first.top < header.bottom) {
                    assertOrdered("player-cast-button", "book-tab-0", "book-tab-1", "book-tab-2", "book-audio-sleep")
                }
            }
            val play = compose.onNodeWithTag("book-audio-play-toggle").fetchSemanticsNode().boundsInRoot
            val cover = compose.onNodeWithTag("book-player-cover").fetchSemanticsNode().boundsInRoot
            assertTrue(cover.height > cover.width)
            assertEquals(header.center.x, play.center.x, 1f)
            assertEquals(header.center.x, cover.center.x, 1f)
            if (wide) {
                val pane = compose.onNodeWithTag("book-player-chapters-pane").fetchSemanticsNode().boundsInRoot
                assertTrue(header.right < pane.left)
                compose.onNodeWithTag("book-player-chapter-list").performTouchInput { swipeDown() }
                compose.onNodeWithTag("book-player-cover").assertIsDisplayed()
                assertTrue("Navigation stays at the safe left margin", header.left <= with(compose.density) { 24.dp.toPx() } + 1f)
                compose.onNodeWithTag("book-player-chapters-open").assertDoesNotExist()
            } else {
                compose.onNodeWithTag("book-player-chapters-open").assertIsDisplayed()
            }
            capture("book-player-$name")
            compose.runOnIdle { playbackError = uiString(R.string.pb_err_book_generic) }
            compose.onNodeWithText(uiString(R.string.retry)).assertIsDisplayed().assertHasClickAction()
            assertEquals(play, compose.onNodeWithTag("book-audio-play-toggle").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            assertTrue(compose.onNodeWithTag("playback-error").fetchSemanticsNode().boundsInRoot.bottom <= play.top)
            compose.runOnIdle { playbackError = null }
            compose.onNodeWithTag("playback-error").assertDoesNotExist()
            compose.onNodeWithTag("player-cast-button").performClick()
            compose.onNodeWithTag("book-audio-sleep").assertIsSelected().performClick()
            compose.onNodeWithText(uiString(R.string.close)).performClick()
            compose.onNodeWithTag("book-audio-stop").assertDoesNotExist()
            compose.onNodeWithTag("book-audio-more").performClick()
            compose.onNodeWithTag("book-audio-stop").performClick()
            compose.onNodeWithText(uiString(R.string.books_stop_listening_confirm)).assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.cancel)).performClick()
            compose.onNodeWithTag("book-audio-collapse").performClick()
        }
        compose.runOnIdle { assertEquals(4, castRequests) }
        compose.onNodeWithTag("book-mini-player-chapters").performClick()
        compose.onNodeWithTag("book-player-chapter-list").assertIsDisplayed()
        if (!wide) androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("book-audio-more").performClick()
        compose.onNodeWithTag("book-audio-stop").performClick()
        compose.onNode(hasText(uiString(R.string.books_stop_listening)) and hasClickAction()).performClick()
        compose.onNodeWithTag("book-mini-player").assertIsDisplayed()
    }
}
