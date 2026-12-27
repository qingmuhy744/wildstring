package com.wildstring.app

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.data.BookAudioChapter
import com.wildstring.app.data.BookChapter
import com.wildstring.app.data.ChapterVisit
import com.wildstring.app.ui.ChapterVisits
import com.wildstring.app.ui.EbookContentsRow
import com.wildstring.app.ui.HapticSettings
import com.wildstring.app.ui.LocalDarkAppearance
import com.wildstring.app.ui.LocalTactileFeedback
import com.wildstring.app.ui.TactileKind
import com.wildstring.app.ui.BookPlaybackState
import com.wildstring.app.ui.BookPlayerActions
import com.wildstring.app.ui.BookPlayerChapterList
import com.wildstring.app.ui.BookTabs
import com.wildstring.app.ui.ChapterSearchButton
import com.wildstring.app.ui.darkColors
import com.wildstring.app.ui.lightColors
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Component fixtures only. No account, player service, renderer discovery or media requests. */
class BookPlayerActionsTest {
    @get:Rule val compose = createComposeRule()
    private val dark = InstrumentationRegistry.getArguments().getString("auditTheme") == "dark"

    @Test fun bookTabsKeepEqualTouchTargetsAcrossSelectionsAndLargeText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var selected by mutableIntStateOf(0)
        var large by mutableStateOf(false)
        var ai by mutableStateOf(true)
        compose.setContent {
            val strings = remember(large) {
                context.createConfigurationContext(Configuration(context.resources.configuration).apply {
                    setLocale(if (large) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE)
                }).resources
            }
            CompositionLocalProvider(
                LocalDarkAppearance provides dark,
                LocalDensity provides Density(LocalDensity.current.density, if (large) 2f else 1f),
            ) {
                MaterialTheme(colorScheme = if (dark) darkColors else lightColors) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
                            val labels = listOfNotNull(
                                strings.getString(R.string.pod_player_tab_cover),
                                strings.getString(R.string.pod_player_tab_transcript),
                                if (ai) strings.getString(R.string.book_ask_ai) else null,
                            )
                            BookTabs(labels, selected, { selected = it }, Modifier.width(280.dp))
                        }
                    }
                }
            }
        }
        val tabs = List(3) { compose.onNodeWithTag("book-tab-$it") }
        fun checkTabs(count: Int) = tabs.take(count).map { node ->
            node.assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertFalse("Tab ${layout.layoutInput.text.text} overflows ${layout.size}", layout.hasVisualOverflow)
            assertEquals("Keep ${layout.layoutInput.text.text} on one line", 1, layout.lineCount)
            node.fetchSemanticsNode().boundsInRoot
        }.also { bounds ->
            bounds.zipWithNext { left, right ->
                assertEquals(left.width, right.width, 1f)
                assertEquals(left.right, right.left, 1f)
                assertEquals(left.center.y, right.center.y, 1f)
            }
        }
        for (largeText in listOf(false, true)) {
            compose.runOnIdle { large = largeText }
            val before = checkTabs(3)
            tabs[0].assertIsSelected()
            tabs[1].performClick().assertIsSelected()
            tabs[0].assertIsNotSelected()
            assertEquals(before, checkTabs(3))
            compose.mainClock.advanceTimeBy(320)
            auditShot(if (largeText) "book-tabs-large" else "book-tabs")
            tabs[2].performClick().assertIsSelected()
            tabs[0].performClick()
        }
        compose.runOnIdle { ai = false }
        tabs[2].assertDoesNotExist()
        checkTabs(2)
        compose.mainClock.advanceTimeBy(320)
        auditShot("book-tabs-no-ai")
    }

    @Test fun actionsStayAlignedAcrossRatesLanguagesAndFontScales() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun strings(language: Locale) = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(language) },
        ).resources
        var state by mutableStateOf(BookPlaybackState(speed = 1.25f))
        var locale by mutableStateOf(Locale.SIMPLIFIED_CHINESE)
        var scale by mutableFloatStateOf(1f)
        var compact by mutableStateOf(false)
        var sidePanel by mutableStateOf(false)
        var opened = false
        compose.setContent {
            CompositionLocalProvider(
                LocalResources provides remember(locale) { strings(locale) },
                LocalDensity provides Density(LocalDensity.current.density, scale),
            ) {
                MaterialTheme(colorScheme = if (dark) darkColors else lightColors) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.safeDrawingPadding().padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
                            Box(Modifier.widthIn(max = if (compact) 280.dp else 460.dp)) {
                                BookPlayerActions(
                                    state,
                                    onSpeed = { state = state.copy(speed = it) },
                                    onSeriesAutoplay = { state = state.copy(seriesAutoplay = it) },
                                    onOpenChapters = if (sidePanel) null else ({ opened = true }),
                                )
                            }
                        }
                    }
                }
            }
        }

        val speed = compose.onNodeWithTag("book-audio-speed")
        val series = compose.onNodeWithTag("book-series-autoplay-toggle")
        val chapters = compose.onNodeWithTag("book-player-chapters-open")
        fun checkRow() {
            val (left, middle, right) = listOf(speed, series, chapters).map {
                it.assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                    .fetchSemanticsNode().boundsInRoot
            }
            assertTrue(left.right < middle.left && middle.right < right.left)
            assertEquals(left.center.y, middle.center.y, 1f)
            assertEquals(left.center.y, right.center.y, 1f)
            assertEquals((left.left + right.right) / 2, middle.center.x, 1f)
            val labels = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            repeat(labels.fetchSemanticsNodes().size) { index ->
                val layouts = mutableListOf<TextLayoutResult>()
                labels[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                // The semantics paragraph may span the parent's constraints even for a short label.
                val layout = layouts.single()
                val required = layout.multiParagraph.intrinsics.maxIntrinsicWidth
                val label = layout.layoutInput.text.text
                assertTrue("$label needs ${required}px, has ${layout.size.width}px", required <= layout.size.width + 1f)
                assertFalse("$label clipped vertically", layout.didOverflowHeight)
                assertEquals(label, 1, layout.lineCount)
                assertFalse(label, layout.isLineEllipsized(0))
            }
        }

        checkRow()
        auditShot("book-controls")
        speed.assertTextContains("1.25×").performClick()
        compose.onNodeWithText("1.75×").performClick()
        speed.assertTextContains("1.75×")
        series.assertIsSelected().performClick()
        series.assertIsNotSelected()
        chapters.performClick()
        compose.runOnIdle { assertTrue(opened) }
        for (language in listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH)) for (fontScale in listOf(1f, 2f)) {
            compose.runOnIdle { compact = true; locale = language; scale = fontScale }
            checkRow()
        }
        val english = strings(Locale.ENGLISH)
        series.assertContentDescriptionEquals(english.getString(R.string.books_series_autoplay))
        chapters.assertContentDescriptionEquals(english.getString(R.string.books_chapters))
        auditShot("book-controls-narrow")
        compose.runOnIdle { compact = false; scale = 1f; sidePanel = true }
        chapters.assertDoesNotExist()
        speed.performClick()
        compose.onNodeWithText("1.25×").assertExists()
        compose.runOnIdle { state = state.copy(casting = true) }
        speed.assertTextContains("1×")
        compose.onNodeWithText("1.25×").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1.75f, state.speed, 0f) }
    }

    @Test fun chapterVisitsAndHapticsPreview() {
        var enabled by mutableStateOf(false)
        val effects = mutableListOf<TactileKind>()
        var opened by mutableIntStateOf(-1)
        var old by mutableStateOf(false)
        compose.setContent {
            val visits = ChapterVisits(mapOf(0 to ChapterVisit(completed = true), 2 to ChapterVisit(fraction = .42f)), incompleteHistory = old)
            CompositionLocalProvider(LocalTactileFeedback provides { effects.add(it) }) {
                MaterialTheme(colorScheme = if (dark) darkColors else lightColors) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                            listOf("第一章 远方", "第二章 沿途", "第三章 风景", "第四章 归途").forEachIndexed { index, title ->
                                EbookContentsRow(BookChapter(index, title), visits, index == 2) { opened = it }
                            }
                            HapticSettings(enabled) { enabled = it }
                        }
                    }
                }
            }
        }
        compose.onNodeWithText(uiString(R.string.chapter_finished_reading)).assertIsDisplayed()
        compose.onAllNodesWithText(uiString(R.string.chapter_unread)).assertCountEquals(2)
        compose.onNodeWithText(uiString(R.string.chapter_read_percent, 42)).assertIsSelected().performClick()
        compose.runOnIdle { assertEquals(2, opened); old = true }
        compose.onAllNodesWithText(uiString(R.string.chapter_unknown)).assertCountEquals(2)
        compose.onNodeWithTag("haptics-preview").assertDoesNotExist()
        compose.onNodeWithTag("haptics-toggle").performClick()
        compose.onNodeWithTag("haptics-preview").assertIsDisplayed()
        compose.waitForIdle()
        auditShot("chapter-reading")
        compose.onNodeWithTag("haptics-preview").performClick()
        compose.onNodeWithText(uiString(R.string.haptics_confirm)).assertIsDisplayed()
        compose.waitForIdle()
        auditShot("haptic-preview")
        for (label in listOf(R.string.haptics_tap, R.string.haptics_select, R.string.haptics_confirm)) {
            compose.onNodeWithText(uiString(label)).performClick()
        }
        compose.runOnIdle {
            assertTrue(enabled)
            assertEquals(listOf(TactileKind.Select, TactileKind.ToggleOn, TactileKind.Tap, TactileKind.Select, TactileKind.Confirm), effects)
        }
        compose.onNodeWithText(uiString(R.string.done)).performClick()
        compose.onNodeWithTag("haptics-toggle").performClick()
        compose.onNodeWithTag("haptics-preview").assertDoesNotExist()
    }

    @Test fun chapterMenuRequiresAnExplicitEditAndRespectsReadOnlyMode() {
        val chapters = List(24) { index ->
            val title = when (index) {
                0 -> "序章"
                1 -> "沿着河岸一路向北走，直到看见旧城的钟楼和最后一盏灯"
                else -> "第 ${index + 1} 章"
            }
            BookAudioChapter(index, index, 0, 1_470_000, title = title, hidden = index == 20)
        }
        var editable by mutableStateOf(true)
        var played by mutableIntStateOf(-1)
        var edited: BookAudioChapter? = null
        compose.setContent {
            MaterialTheme(colorScheme = if (dark) darkColors else lightColors) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.TopCenter) {
                        Surface(
                            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            val search = remember { mutableStateOf<TextFieldState?>(null) }
                            Column {
                                ChapterSearchButton(chapters.size, search)
                                BookPlayerChapterList(
                                    chapters, search, activeIndex = played, playing = played >= 0,
                                    positionMs = { 432_000L },
                                    visits = ChapterVisits(mapOf(1 to ChapterVisit(completed = true), 3 to ChapterVisit(positionMs = 50_000))),
                                    modifier = Modifier.padding(16.dp).heightIn(max = 480.dp),
                                    onEdit = if (editable) ({ edited = it }) else null,
                                    onSelect = { played = it },
                                )
                            }
                        }
                    }
                }
            }
        }
        val chapter = chapters[1]
        val more = compose.onNodeWithContentDescription(uiString(R.string.books_chapter_actions, chapter.title))
        val edit = compose.onNodeWithText(uiString(R.string.books_edit_chapter))
        val row = compose.onNodeWithText(chapter.title)
        compose.onNodeWithText(chapters.first().title).performClick().assertIsSelected()
        compose.onNodeWithText(uiString(R.string.chapter_listened, "7:12", "24:30")).assertIsDisplayed()
        compose.onNodeWithText(uiString(R.string.chapter_finished_listening)).assertIsDisplayed()
        auditShot("book-chapters")
        edit.assertDoesNotExist()
        more.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performTouchInput {
            click(Offset(2.dp.toPx(), center.y))
        }
        edit.assertIsDisplayed()
        auditShot("book-chapter-menu")
        androidx.test.espresso.Espresso.pressBack()
        edit.assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, played); assertNull(edited) }
        more.performClick()
        edit.performClick()
        compose.runOnIdle { assertEquals(0, played); assertEquals(chapter, edited); editable = false }
        more.assertDoesNotExist()
        row.performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(chapter.index, played) }
        auditShot("book-chapters-readonly")

        val hidden = chapters[20]
        val search = compose.onNode(hasSetTextAction())
        search.assertDoesNotExist()
        val openSearch = compose.onNodeWithContentDescription(uiString(R.string.books_search_chapters))
        openSearch.performClick()
        search.assertIsFocused().performTextReplacement("21")
        compose.onNodeWithContentDescription(uiString(R.string.books_close_search)).performClick()
        search.assertDoesNotExist()
        row.assertIsDisplayed()
        openSearch.performClick()
        search.assertIsFocused().performTextReplacement("21")
        search.performImeAction()
        compose.onNodeWithText(uiString(R.string.books_no_matching_chapters)).assertIsDisplayed()
        compose.onNodeWithText(uiString(R.string.books_show_hidden_chapters, 1)).performClick()
        compose.onNodeWithText(hidden.title).performClick()
        compose.onNodeWithText(uiString(R.string.books_locate_chapter)).performClick()
        compose.onNodeWithText(hidden.title).assertIsDisplayed().assertIsSelected()
    }
}
