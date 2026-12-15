package com.wildstring.app

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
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

    @Test fun bookTransportKeepsItsColumnAndStopRequiresConfirmation() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val book = BookSummary("layout", "沿着河岸一路向北走，直到看见旧城钟楼和最后一盏灯", null,
            listOf("合成作者"), "fixture", false, true)
        val state = BookPlaybackState(
            book = book, index = 1, speed = 1.25f, sleepMinutes = 15,
            chapters = List(24) { BookAudioChapter(it, it, 0, 4_210_000, title = "第 ${it + 1} 章 · 回声与归途") },
        )
        var expanded by mutableStateOf(false)
        var dark by mutableStateOf(false)
        var chaptersOpen by mutableStateOf(false)
        var castRequests = 0
        val cast = { castRequests++; Unit }
        compose.runOnIdle {
            compose.activity.setContent {
                CompositionLocalProvider(LocalDarkAppearance provides dark) {
                    MaterialTheme(colorScheme = if (dark) classicDarkColors else classicLightColors) {
                        Surface(Modifier.fillMaxSize()) {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                val wide = maxWidth >= 840.dp && maxHeight >= 480.dp
                                if (expanded) {
                                    BookAudioPlayerScreen(vm, state, wide, chaptersOpen, cast,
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
            val play = compose.onNodeWithTag("book-audio-play-toggle").fetchSemanticsNode().boundsInRoot
            val cover = compose.onNodeWithTag("book-player-cover").fetchSemanticsNode().boundsInRoot
            assertTrue(cover.height > cover.width)
            assertEquals(header.center.x, play.center.x, 1f)
            assertEquals(header.center.x, cover.center.x, 1f)
            if (wide) {
                val pane = compose.onNodeWithTag("book-player-chapters-pane").fetchSemanticsNode().boundsInRoot
                assertTrue(header.right < pane.left)
                assertTrue(header.width <= with(compose.density) { PlayerColumnMaxWidth.toPx() } + 1f)
                compose.onNodeWithTag("book-player-chapters-open").assertDoesNotExist()
            } else {
                compose.onNodeWithTag("book-player-chapters-open").assertIsDisplayed()
            }
            capture("book-player-$name")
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
