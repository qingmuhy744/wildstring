package com.wildstring.app

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.data.BookAudioChapter
import com.wildstring.app.ui.BookPlaybackState
import com.wildstring.app.ui.BookPlayerActions
import com.wildstring.app.ui.BookPlayerChapterList
import com.wildstring.app.ui.classicDarkColors
import com.wildstring.app.ui.classicLightColors
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Component fixtures only. No account, player service, renderer discovery or media requests. */
class BookPlayerActionsTest {
    @get:Rule val compose = createComposeRule()
    private val dark = InstrumentationRegistry.getArguments().getString("auditTheme") == "dark"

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
                MaterialTheme(colorScheme = if (dark) classicDarkColors else classicLightColors) {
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
            MaterialTheme(colorScheme = if (dark) classicDarkColors else classicLightColors) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.TopCenter) {
                        Surface(
                            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            BookPlayerChapterList(
                                chapters, activeIndex = played, playing = played >= 0,
                                modifier = Modifier.padding(16.dp).heightIn(max = 480.dp),
                                onEdit = if (editable) ({ edited = it }) else null,
                                onSelect = { played = it },
                            )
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
        search.performTextReplacement("21")
        search.performImeAction()
        compose.onNodeWithText(uiString(R.string.books_no_matching_chapters)).assertIsDisplayed()
        compose.onNodeWithText(uiString(R.string.books_show_hidden_chapters, 1)).performClick()
        compose.onNodeWithText(hidden.title).performClick()
        compose.onNodeWithText(uiString(R.string.books_locate_chapter)).performClick()
        compose.onNodeWithText(hidden.title).assertIsDisplayed().assertIsSelected()
    }
}
