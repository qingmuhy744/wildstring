package com.wildstring.app

import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.wildstring.app.data.BrowseGroup
import com.wildstring.app.ui.ALPHABET_RAIL_FADE_MS
import com.wildstring.app.ui.ALPHABET_RAIL_IDLE_DELAY_MS
import com.wildstring.app.ui.AlphabetRail
import com.wildstring.app.ui.CatalogSearch
import com.wildstring.app.ui.PadShelfSearch
import com.wildstring.app.ui.committedQuery
import com.wildstring.app.ui.ListFeedback
import com.wildstring.app.ui.LocalTactileFeedback
import com.wildstring.app.ui.BottomItems
import com.wildstring.app.ui.TactileKind
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CatalogInputGestureTest {
    @get:Rule val compose = createComposeRule()

    @Test fun bottomNavigationOnlyPulsesWhenTheDestinationChanges() {
        val effects = mutableListOf<TactileKind>()
        val events = mutableListOf<String>()
        val current = androidx.compose.runtime.mutableStateOf("search")
        compose.setContent {
            val colors = MaterialTheme.colorScheme
            CompositionLocalProvider(
                LocalTactileFeedback provides { effects += it },
                LocalIndication provides ListFeedback(colors.onSurface, colors.primary),
            ) {
                BottomItems(current.value) { events += it; current.value = it }
            }
        }
        val destinations = listOf("search", "library", "podcast", "books")
        fun bounds() = destinations.map { compose.onNodeWithTag("nav-$it").fetchSemanticsNode().boundsInRoot }
        val initial = bounds()
        assertTrue(initial.all { kotlin.math.abs((it.width - initial.first().width)) <= 1f })
        val labels = listOf(R.string.nav_discover, R.string.nav_music, R.string.nav_radio, R.string.nav_books)
        destinations.zip(labels).forEach { (id, label) ->
            compose.onNodeWithTag("nav-$id").assertContentDescriptionEquals(uiString(label))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
                .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        val radio = compose.onNodeWithTag("nav-podcast")
        val idle = radio.captureToImage().asAndroidBitmap()
        radio.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(120)
        val pressed = radio.captureToImage().asAndroidBitmap()
        radio.performTouchInput { cancel() }
        assertTrue("Pressing a tab must not flash a background", idle.sameAs(pressed))

        radio.performTouchInput { longClick() }
        compose.onNodeWithText(uiString(R.string.nav_radio)).assertIsDisplayed()
        compose.onNodeWithTag("nav-search").assertIsSelected()
        assertEquals(initial, bounds())

        val visits = listOf("library", "library", "podcast", "books", "search")
        visits.forEach {
            compose.onNodeWithTag("nav-$it").performTouchInput { click() }.assertIsSelected()
            assertEquals(initial, bounds())
        }
        compose.runOnIdle {
            assertEquals(visits, events)
            assertEquals(List(4) { TactileKind.Select }, effects)
        }
    }

    @Test fun composingChineseCommitsOnceAndPreservesCursorAndFocus() {
        var query by mutableStateOf("")
        val searches = mutableListOf<String>()
        lateinit var inputView: View
        var keyboard: SoftwareKeyboardController? = null
        compose.setContent { MaterialTheme {
            inputView = LocalView.current
            keyboard = LocalSoftwareKeyboardController.current
            CatalogSearch(query) { query = it; searches += it }
        } }
        compose.onNodeWithTag("catalog-search").performClick()
        // Wait for the real IME lifecycle before this test takes over its connection.
        // Compose idleness alone does not wait for the system keyboard to finish closing.
        awaitKeyboard(inputView, visible = true)
        compose.runOnIdle { keyboard?.hide() }
        awaitKeyboard(inputView, visible = false)
        val connection = compose.runOnIdle { requireNotNull(inputView.onCreateInputConnection(EditorInfo())) }
        compose.runOnIdle { connection.setComposingText("xu", 1) }
        compose.onNodeWithTag("catalog-search").assertTextEquals("xu").assertIsFocused()
        compose.runOnIdle { assertTrue("Uncommitted IME buffer was submitted: $searches", searches.isEmpty()); connection.setComposingText("xusong", 1) }
        compose.runOnIdle { assertTrue("Uncommitted IME buffer was submitted: $searches", searches.isEmpty()); connection.commitText("许嵩", 1) }
        compose.onNodeWithTag("catalog-search").assertTextEquals("许嵩").assertIsFocused()
        compose.runOnIdle { assertEquals(listOf("许嵩"), searches); connection.setSelection(1, 1); connection.setComposingText("hao", 1) }
        compose.onNodeWithTag("catalog-search").assertTextEquals("许hao嵩")
        compose.runOnIdle { assertEquals(listOf("许嵩"), searches); connection.commitText("好", 1) }
        compose.onNodeWithTag("catalog-search").assertTextEquals("许好嵩").assertIsFocused()
        compose.runOnIdle { assertEquals(listOf("许嵩", "许好嵩"), searches) }
        compose.onNodeWithContentDescription(uiString(R.string.clear_search)).performClick()
        compose.onNodeWithTag("catalog-search").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(""))).assertIsFocused()
        compose.runOnIdle { assertEquals("", query) }
    }

    @Test fun shelfFiltersOnlyAfterCompositionAndClearingDoesNotRestoreTheLastWord() {
        lateinit var view: View
        var keyboard: SoftwareKeyboardController? = null
        val queries = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            view = LocalView.current
            keyboard = LocalSoftwareKeyboardController.current
            val field = rememberTextFieldState()
            val query = field.committedQuery()
            LaunchedEffect(query) { queries += query }
            PadShelfSearch(field, notes = true, onUpload = null, uploadEnabled = false, find = remember { mutableStateOf(false) })
        } }
        val search = compose.onNodeWithTag("books-search")
        search.performClick()
        awaitKeyboard(view, visible = true)
        compose.runOnIdle { keyboard?.hide() }
        awaitKeyboard(view, visible = false)
        val connection = compose.runOnIdle { requireNotNull(view.onCreateInputConnection(EditorInfo())) }
        compose.runOnIdle { connection.setComposingText("hai", 1) }
        search.assertTextContains("hai").assertIsFocused()
        compose.runOnIdle { connection.commitText("海边", 1) }
        compose.runOnIdle { connection.setSelection(1, 1); connection.setComposingText("an", 1) }
        search.assertTextContains("海an边")
        compose.runOnIdle {
            assertEquals(listOf("", "海边"), queries)
            connection.commitText("岸", 1)
        }
        search.assertTextContains("海岸边")
        compose.onNodeWithContentDescription(uiString(R.string.clear_search)).performClick()
        compose.runOnIdle { assertEquals(listOf("", "海边", "海岸边", ""), queries) }
    }

    private fun awaitKeyboard(view: View, visible: Boolean) {
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val insets = ViewCompat.getRootWindowInsets(view) ?: return@runOnIdle false
                val ime = WindowInsetsCompat.Type.ime()
                if (visible) {
                    insets.isVisible(ime) && insets.getInsets(ime).bottom > 0
                } else {
                    !insets.isVisible(ime) && insets.getInsets(ime).bottom == 0
                }
            }
        }
    }

    @Test fun imeSearchCommitsPendingCompositionAndEnglishStillSearches() {
        var query by mutableStateOf("")
        lateinit var inputView: View
        var keyboard: SoftwareKeyboardController? = null
        compose.setContent { MaterialTheme {
            inputView = LocalView.current
            keyboard = LocalSoftwareKeyboardController.current
            CatalogSearch(query) { query = it }
        } }
        val editor = compose.onNodeWithTag("catalog-search")
        editor.performClick()
        // The system IME can replace a synthetic InputConnection while it is still attaching.
        awaitKeyboard(inputView, visible = true)
        compose.runOnIdle { keyboard?.hide() }
        awaitKeyboard(inputView, visible = false)
        val connection = compose.runOnIdle { requireNotNull(inputView.onCreateInputConnection(EditorInfo())) }
        compose.runOnIdle { assertTrue(connection.setComposingText("许嵩", 1)) }
        editor.assertTextEquals("许嵩").assertIsFocused()
        compose.runOnIdle { assertEquals("", query) }
        editor.performImeAction()
        compose.runOnIdle { assertEquals("许嵩", query) }
        compose.onNodeWithContentDescription(uiString(R.string.clear_search)).performClick()
        editor.performClick()
        awaitKeyboard(inputView, visible = true)
        editor.performTextInput("Rock")
        compose.runOnIdle { assertEquals("Rock", query) }
        editor.performImeAction()
        awaitKeyboard(inputView, visible = false)
    }

    @Test fun railJumpsBeforeReleaseAndOnlyNewPopulatedLettersProduceFeedback() {
        val keys = listOf("0–9") + ('A'..'Z').map { it.toString() } + "#"
        val starts = mapOf("A" to 10, "M" to 110, "Z" to 160)
        val groups = keys.map { BrowseGroup(it, starts[it], if (it in starts) 10 else 0) }
        val jumps = mutableListOf<Int>()
        val effects = mutableListOf<TactileKind>()
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalTactileFeedback provides { effects += it }) {
                Box(Modifier.width(360.dp).height(560.dp)) {
                    AlphabetRail(groups, "A", Modifier.align(Alignment.CenterEnd).width(48.dp).height(560.dp), jump = { jumps += it })
                }
            }
        } }
        compose.onNodeWithTag("alphabet-0–9").assertIsNotEnabled()
        compose.onNodeWithTag("alphabet-A").assertIsSelected()
        compose.onNodeWithTag("alphabet-rail").performTouchInput {
            down(Offset(center.x, height * 2.5f / 28f))
            moveTo(Offset(center.x, height * 13.5f / 28f), delayMillis = 150)
        }
        compose.onNodeWithTag("alphabet-preview").assertIsDisplayed()
        val firstBubble = compose.onNodeWithTag("alphabet-preview").fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle { assertEquals(listOf(110), jumps); assertEquals(listOf(TactileKind.ScrollTick), effects) }
        compose.onNodeWithTag("alphabet-rail").performTouchInput {
            moveTo(Offset(center.x, height * 13.6f / 28f), delayMillis = 100)
            moveTo(Offset(center.x, height * 14.5f / 28f), delayMillis = 100)
        }
        compose.runOnIdle { assertEquals(listOf(110), jumps); assertEquals(1, effects.size) }
        compose.onNodeWithTag("alphabet-rail").performTouchInput {
            moveTo(Offset(center.x, height * 26.5f / 28f), delayMillis = 150)
        }
        compose.runOnIdle { assertEquals(listOf(110, 160), jumps); assertEquals(2, effects.size) }
        assertTrue(compose.onNodeWithTag("alphabet-preview").fetchSemanticsNode().boundsInRoot.top > firstBubble)
        compose.onNodeWithTag("alphabet-rail").performTouchInput { up() }
        compose.onNodeWithTag("alphabet-preview").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(110, 160), jumps); assertEquals(2, effects.size) }
    }

    @Test fun draggingLiftsNearbyLettersWithoutMovingTheTargetsAndReducedMotionIsStill() {
        val groups = ('A'..'Z').mapIndexed { i, c -> BrowseGroup(c.toString(), i, 1) }
        var motion by mutableStateOf(true)
        compose.setContent { MaterialTheme {
            Box(Modifier.width(360.dp).height(560.dp)) {
                AlphabetRail(groups, "A", Modifier.align(Alignment.CenterEnd).width(48.dp).fillMaxHeight(),
                    jump = {}, motionAllowed = motion)
            }
        } }
        fun edge(tag: String) = compose.onNodeWithTag(tag, true).fetchSemanticsNode().boundsInRoot.left
        val rest = edge("alphabet-visual-N")
        val rail = compose.onNodeWithTag("alphabet-rail")
        compose.mainClock.autoAdvance = false
        rail.performTouchInput {
            down(Offset(center.x, height * 2.5f / 26))
            moveTo(Offset(center.x, height * 13.5f / 26), delayMillis = 100)
        }
        val positions = mutableListOf(rest)
        val targets = mutableListOf<Float>()
        repeat(28) {
            compose.mainClock.advanceTimeByFrame()
            positions += edge("alphabet-visual-N")
            targets += edge("alphabet-N")
        }
        val problems = MotionAssertions.continuousCurve("rail letter", positions) +
            MotionAssertions.staysPut("letter hit area", targets) +
            MotionAssertions.staysPut("settled letter", positions.takeLast(8), 1f)
        assertTrue("Letter motion: $problems, $positions", problems.isEmpty())
        assertTrue("The nearest letter must lift", positions.last() < edge("alphabet-visual-O"))
        assertTrue(edge("alphabet-visual-O") < edge("alphabet-visual-R"))
        compose.runOnIdle { motion = false }
        compose.mainClock.advanceTimeByFrame()
        assertEquals("Reduced motion restores the resting column immediately", rest, edge("alphabet-visual-N"), 1f)
        rail.performTouchInput { moveTo(Offset(center.x, height * 18.5f / 26), delayMillis = 100) }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(rest, edge("alphabet-visual-S"), 1f)
        compose.onNodeWithTag("alphabet-preview").assertIsDisplayed()
        rail.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
    }

    @Test fun railStaysOutsideContentStacksItsLettersAndFadesOnlyWhenIdle() {
        val keys = listOf("0–9") + ('A'..'Z').map { it.toString() } + "#"
        val starts = mapOf("A" to 10, "B" to 20, "C" to 30, "M" to 110, "Z" to 160)
        val groups = keys.map { BrowseGroup(it, starts[it], if (it in starts) 10 else 0) }
        val density = compose.density
        val jumps = mutableListOf<Int>()
        compose.setContent { MaterialTheme {
            Box(Modifier.width(360.dp).height(560.dp)) {
                // The trailing inset and gap extend the touch area up to the content edge.
                Box(Modifier.fillMaxHeight().width(360.dp - 48.dp).testTag("rail-content"))
                // The instrumented host reports animators disabled; this test drives the fade explicitly.
                AlphabetRail(groups, "A", Modifier.align(Alignment.CenterEnd).width(48.dp).fillMaxHeight(), jump = { jumps += it },
                    motionAllowed = true)
            }
        } }
        val rail = compose.onNodeWithTag("alphabet-rail").fetchSemanticsNode().boundsInRoot
        val content = compose.onNodeWithTag("rail-content").fetchSemanticsNode().boundsInRoot
        assertEquals("Touch area must end where content begins", content.right, rail.left, 1f)
        assertEquals(with(density) { 48.dp.toPx() }, rail.width, 1f)
        val a = compose.onNodeWithTag("alphabet-A").fetchSemanticsNode().boundsInRoot
        val m = compose.onNodeWithTag("alphabet-M").fetchSemanticsNode().boundsInRoot
        assertEquals("Monospace letters must share one centre", a.center.x, m.center.x, 1f)
        // The tag is the tappable slot (a whole share of the column); its visual inside is the fixed 14dp box.
        val visual = compose.onNodeWithTag("alphabet-visual-A", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(with(density) { 14.dp.toPx() }, visual.height, 1f)
        assertEquals("The glyph must stay centred in its slot", a.center.y, visual.center.y, 1f)
        assertEquals(with(density) { 28.dp.toPx() }, visual.width, 1f)
        assertEquals("Keep a 4dp gap off the content", with(density) { 4.dp.toPx() }, visual.left - content.right, 1f)
        assertEquals("The trailing 16dp remains tappable", with(density) { 16.dp.toPx() }, a.right - visual.right, 1f)
        compose.onNodeWithTag("alphabet-0–9").assertIsNotEnabled()
        compose.onNodeWithTag("alphabet-A").assertIsSelected()

        // Every point of the column belongs to a letter; only enabled letters jump.
        val b = compose.onNodeWithTag("alphabet-B", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val c = compose.onNodeWithTag("alphabet-C", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // Each slot is taller than its 14dp visual, and neighbouring slots share one edge.
        assertTrue("A slot must be taller than its visual (${b.height} vs ${visual.height})", b.height > visual.height)
        assertEquals("Neighbouring slots must share one edge, with no dead strip", c.top, b.bottom, 1f)
        compose.onNodeWithTag("alphabet-B").assertIsNotSelected()
        compose.onNodeWithTag("alphabet-B").performClick()
        compose.runOnIdle { assertEquals(listOf(20), jumps) }
        // Tapping the rail between two glyphs at the boundary still hits a letter, not a dead strip.
        val before = jumps.size
        val boundary = (b.bottom + c.top) / 2f - rail.top
        compose.onNodeWithTag("alphabet-rail").performTouchInput { click(Offset(1f, boundary)) }
        compose.runOnIdle { assertEquals("A press between letters must still jump", before + 1, jumps.size) }
        compose.onNodeWithTag("alphabet-X").assertIsNotEnabled()

        // The rail rests faded after the idle delay, and a press restores it before any drag is recognised.
        fun state() = compose.onNodeWithTag("alphabet-rail").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.StateDescription)
        assertEquals(uiString(R.string.alphabet_rail_active), state())
        // The idle timer is a coroutine delay: frame-by-frame stepping runs it and the fade together.
        var frame = 0
        while (state() != uiString(R.string.alphabet_rail_idle) && frame < 300) {
            compose.mainClock.advanceTimeByFrame(); frame++
        }
        assertTrue("The rail must fade after ${ALPHABET_RAIL_IDLE_DELAY_MS}ms of no interaction", frame < 300)
        compose.onNodeWithTag("alphabet-rail").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(ALPHABET_RAIL_FADE_MS.toLong())
        assertEquals(uiString(R.string.alphabet_rail_active), state())
        compose.onNodeWithTag("alphabet-rail").performTouchInput { up() }
    }
}
