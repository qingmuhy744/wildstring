package com.wildstring.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.wildstring.app.data.LyricLine
import com.wildstring.app.data.LyricSize
import com.wildstring.app.data.LyricWord
import com.wildstring.app.data.Lyrics
import com.wildstring.app.data.formatTime
import com.wildstring.app.ui.LyricViewport
import com.wildstring.app.ui.darkColors
import com.wildstring.app.ui.lightColors
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class BilingualLyricTest {
    @get:Rule val compose = createComposeRule()
    private val position = mutableLongStateOf(0L)
    private val seeks = mutableListOf<Long>()

    private fun show(lyrics: Lyrics, lyricSize: LyricSize = LyricSize.MEDIUM) {
        compose.setContent { MaterialTheme {
            LyricViewport(lyrics, position.longValue, { seeks += it }, {},
                Modifier.width(360.dp).height(400.dp), lyricSize = lyricSize)
        } }
    }

    private fun layout(tag: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    @Test fun bilingualLyricsAndSeekPreviewShareTheSameLineBreaks() {
        val source = "The last ferry glides across the harbour in the rain"
        val samples = listOf(
            LyricLine(0, "沿着石阶走到岸边", romanization = "yan zhe shi jie zou dao an bian"),
            LyricLine(4_000, "A wind from the sea", translation = "海上吹来一阵风"),
            LyricLine(8_000, "城市的倒影随波摇晃", romanization = "cheng shi de dao ying sui bo yao huang"),
            LyricLine(12_000, source, translation = "末班渡轮缓缓驶进港湾",
                words = source.split(' ').mapIndexed { i, word -> LyricWord(12_000L + i * 400, 12_400L + i * 400, word) }),
            LyricLine(16_000, "远处的灯塔亮了起来", romanization = "yuan chu de deng ta liang le qi lai"),
            LyricLine(20_000, "A hundred windows open to the night", translation = "无数扇窗向着夜色打开"),
            LyricLine(24_000, "风里还有晚归的人", romanization = "feng li hai you wan gui de ren"),
            LyricLine(28_000, "Only the water remembers", translation = "只有潮水还记得"),
        )
        val lyrics = Lyrics("synced", samples + samples.map { it.copy(timeMs = it.timeMs!! + 32_000, words = null) })
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme")
        fun captureLyrics(name: String) {
            if (theme == null) return
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val image = compose.onNodeWithTag("lyrics-viewport").captureToImage().asAndroidBitmap()
            context.openFileOutput("$theme-lyrics-$name.png", 0).use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        position.longValue = 13_750
        compose.setContent {
            MaterialTheme(colorScheme = if (theme == "dark") darkColors else lightColors) {
                Surface(Modifier.fillMaxSize()) {
                    BoxWithConstraints(Modifier.safeDrawingPadding().padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
                        val height = if (maxWidth >= 800.dp) maxHeight - 88.dp else maxHeight * .60f
                        LyricViewport(lyrics, position.longValue, { seeks += it }, {},
                            Modifier.widthIn(max = 558.dp).fillMaxWidth().height(height))
                    }
                }
            }
        }
        compose.onNodeWithTag("lyric-row-3").assertIsSelected()
        compose.onNodeWithTag("lyric-line-3").assertTextEquals(source)
        val before = layout("lyric-line-3")
        assertEquals(samples[3].words!!.size, before.layoutInput.text.spanStyles.size)
        val widths = (0 until before.lineCount).map { before.getLineRight(it) - before.getLineLeft(it) }
        assertTrue("Avoid leaving a single short word on the last line", widths.min() > widths.max() * .45f)
        val translation = layout("lyric-translation-3")
        assertTrue(before.layoutInput.style.fontSize.value > translation.layoutInput.style.fontSize.value)
        for (text in listOf(before, translation)) {
            assertFalse("Clipped height for ${text.layoutInput.text}", text.didOverflowHeight)
            for (i in 0 until text.lineCount) {
                val lineWidth = text.getLineRight(i) - text.getLineLeft(i)
                assertTrue("Line $i needs $lineWidth px in ${text.size} for ${text.layoutInput.text}",
                    lineWidth <= text.size.width + 1f && !text.isLineEllipsized(i))
            }
        }
        captureLyrics("bilingual")
        compose.onNodeWithTag("lyric-scroll").performTouchInput {
            swipe(center, center - Offset(0f, 80.dp.toPx()), durationMillis = 520)
        }
        val after = layout("lyric-line-3")
        assertEquals((0 until before.lineCount).map(before::getLineStart), (0 until after.lineCount).map(after::getLineStart))
        val time = compose.onNodeWithTag("lyric-seek-time").fetchSemanticsNode()
        val target = lyrics.lines.indexOfFirst { formatTime(it.timeMs!!) == time.config[SemanticsProperties.Text].single().text }
        assertTrue("Dragging previews a later line", target > 3)
        compose.onNodeWithTag("lyric-row-$target").assertIsNotSelected()
        val confirm = compose.onNodeWithTag("lyric-seek-confirm").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            .fetchSemanticsNode().boundsInRoot
        val candidate = compose.onNodeWithTag("lyric-line-$target").fetchSemanticsNode().boundsInRoot
        assertTrue(time.boundsInRoot.right <= candidate.left && candidate.right <= confirm.left)
        compose.onNodeWithTag("lyric-row-3").assertIsSelected()
        val resume = compose.onNodeWithTag("lyric-resume-follow").assertIsDisplayed()
        val content = compose.onNodeWithTag("lyric-content").fetchSemanticsNode().boundsInRoot
        assertTrue(resume.fetchSemanticsNode().boundsInRoot.bottom <= content.top)
        captureLyrics("browse")
        resume.performClick()
        compose.onNodeWithTag("lyric-seek-preview").assertDoesNotExist()
        compose.onNodeWithTag("lyric-romanization-toggle")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            .assertIsNotSelected().performClick().assertIsSelected()
        compose.runOnIdle { position.longValue = 16_000 }
        compose.onNodeWithTag("lyric-romanization-4").assertIsDisplayed()
        val active = compose.onNodeWithTag("lyric-row-4").assertIsSelected().fetchSemanticsNode().boundsInRoot
        assertEquals(content.center.y, active.center.y, 2f)
        assertTrue(layout("lyric-line-3").layoutInput.text.spanStyles.isEmpty())
        assertEquals(translation.layoutInput.style.fontSize, layout("lyric-romanization-4").layoutInput.style.fontSize)
        captureLyrics("romanization")
        compose.runOnIdle { assertTrue(seeks.isEmpty()) }
    }

    @Test fun lyricSizePresetsChangeTheRenderedTypography() {
        val lyrics = Lyrics("synced", listOf(LyricLine(0, "A lyric line that is long enough to measure")))
        val lyricSize = androidx.compose.runtime.mutableStateOf(LyricSize.SMALL)
        compose.setContent { MaterialTheme {
            LyricViewport(lyrics, position.longValue, { seeks += it }, {},
                Modifier.width(360.dp).height(400.dp), lyricSize = lyricSize.value)
        } }
        val small = compose.onNodeWithTag("lyric-line-0").fetchSemanticsNode().boundsInRoot.height
        compose.runOnIdle { lyricSize.value = LyricSize.LARGE }
        val large = compose.onNodeWithTag("lyric-line-0").fetchSemanticsNode().boundsInRoot.height
        assertTrue("large lyric preset must render taller text", large > small)
    }

    @Test fun shortLyricsKeepEmptyBeatsAndWordOnlyLinesCenteredAsOneBlock() {
        show(Lyrics("synced", listOf(
            LyricLine(0, "序曲"),
            LyricLine(1_000, ""),
            LyricLine(2_000, "", words = listOf(LyricWord(2_000, 3_000, "海风"))),
            LyricLine(3_000, "尾声"),
        )))
        compose.onNodeWithTag("lyric-line-1").assertContentDescriptionEquals(uiString(R.string.lib_mgmt_interlude))
        compose.onNodeWithTag("lyric-line-2").assertTextEquals("海风")
        val first = compose.onNodeWithTag("lyric-row-0").fetchSemanticsNode().boundsInRoot
        val last = compose.onNodeWithTag("lyric-row-3").fetchSemanticsNode().boundsInRoot
        val viewport = compose.onNodeWithTag("lyric-content").fetchSemanticsNode().boundsInRoot
        assertEquals(viewport.center.y, (first.top + last.bottom) / 2, 1f)
        compose.runOnIdle { position.longValue = 2_500 }
        compose.onNodeWithTag("lyric-line-2").assertTextEquals("海风")
        compose.onNodeWithTag("lyric-row-2").assertIsSelected()
        assertEquals(first, compose.onNodeWithTag("lyric-row-0").fetchSemanticsNode().boundsInRoot)
    }

    private fun languageFixture(): Lyrics {
        val name = InstrumentationRegistry.getArguments().getString("lyricFixture")
        val source = if (name != null) {
            require(name.matches(Regex("[a-z0-9_-]+\\.json")))
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.resolve(name).readText()
        } else """{"kind":"synced","source":"fixture","lines":[
          {"time_ms":1000,"text":"Synthetic English sentence","translation":"合成中文译文",
           "romanization":"he cheng", "words":[{"start_ms":1000,"end_ms":2000,"text":"Synthetic English sentence"}]},
          {"time_ms":3000,"text":"A second synthetic sentence","translation":"第二句合成译文"}] }"""
        return Gson().fromJson(source, Lyrics::class.java)
    }

    @Test fun translationFollowsSourceAndCanBeHiddenWithoutSeeking() {
        val lyrics = languageFixture()
        val index = lyrics.lines.indexOfFirst { !it.translation.isNullOrBlank() }
        assertTrue("fixture needs an aligned translation", index >= 0)
        position.longValue = lyrics.lines[index].timeMs ?: 0L
        show(lyrics)
        compose.onNodeWithTag("lyric-line-$index").assertIsDisplayed()
        compose.onNodeWithTag("lyric-translation-$index").assertIsDisplayed()
        val original = compose.onNodeWithTag("lyric-line-$index").fetchSemanticsNode().boundsInRoot
        val translated = compose.onNodeWithTag("lyric-translation-$index").fetchSemanticsNode().boundsInRoot
        assertTrue("The source belongs above its translation", original.bottom <= translated.top)
        val toolbar = compose.onNodeWithTag("lyric-language-toolbar").fetchSemanticsNode().boundsInRoot
        val content = compose.onNodeWithTag("lyric-content").fetchSemanticsNode().boundsInRoot
        assertTrue("Language controls must not overlap scrolling lyrics", toolbar.bottom <= content.top)
        compose.onNodeWithTag("lyric-translation-toggle").performClick()
        compose.onNodeWithTag("lyric-translation-$index").assertDoesNotExist()
        compose.onNodeWithTag("lyric-translation-toggle").performClick()
        compose.onNodeWithTag("lyric-translation-$index").assertIsDisplayed()
        if (!lyrics.lines[index].romanization.isNullOrBlank()) {
            compose.onNodeWithTag("lyric-romanization-$index").assertDoesNotExist()
            compose.onNodeWithTag("lyric-romanization-toggle").performClick()
            compose.onNodeWithTag("lyric-romanization-$index").assertIsDisplayed()
        }
        compose.runOnIdle { assertTrue(seeks.isEmpty()) }
        if (InstrumentationRegistry.getArguments().getString("lyricScreenshot") == "true") {
            val destination = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.resolve("lyric-languages-preview.png")
            destination.outputStream().use { output ->
                compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
            }
        }
    }

    @Test fun adjacentLineFollowsInOneContinuousMotionWithoutAMidwayStop() {
        compose.mainClock.autoAdvance = false
        position.longValue = 5_000L
        show(Lyrics("synced", (0..19).map { LyricLine(it * 1000L, "合成歌词第 $it 行") }))
        compose.mainClock.advanceTimeBy(2_000)
        val center = compose.onNodeWithTag("lyrics-viewport").fetchSemanticsNode().boundsInRoot.center.y
        compose.runOnIdle { position.longValue = 6_000L }
        val distances = mutableListOf<Float>()
        repeat(110) {
            compose.mainClock.advanceTimeByFrame()
            distances += compose.onNodeWithTag("lyric-line-6").fetchSemanticsNode().boundsInRoot.center.y - center
        }
        assertTrue("active line ends at the viewport center", abs(distances.last()) < 2f)
        var moving = false
        var stoppedFrames = 0
        distances.zipWithNext().forEach { (before, after) ->
            val step = abs(after - before)
            if (step > .5f) moving = true
            stoppedFrames = if (moving && abs(after) > 4f && step < .08f) stoppedFrames + 1 else 0
            assertTrue("scrolling must not stop midway and then start a second centering animation", stoppedFrames < 3)
        }
        compose.runOnIdle { assertTrue(seeks.isEmpty()) }
    }

    @Test fun wrappedBilingualDestinationCanBeReachedDirectlyAfterALargeSeek() {
        val lyrics = Lyrics("synced", (0..19).map { index ->
            LyricLine(index * 1000L, "A longer synthetic sentence that wraps onto more than one line $index",
                translation = "较长的合成中文译文也会自动换行，和原文一起居中。")
        })
        show(lyrics)
        compose.runOnIdle { position.longValue = 18_000L }
        compose.onNodeWithTag("lyric-line-18").assertIsDisplayed()
        compose.onNodeWithTag("lyric-translation-18").assertIsDisplayed()
        val viewport = compose.onNodeWithTag("lyric-content").fetchSemanticsNode().boundsInRoot
        val row = compose.onNodeWithTag("lyric-row-18").fetchSemanticsNode().boundsInRoot
        assertTrue("variable-height destination is centered in the same animation", abs(row.center.y - viewport.center.y) < 3f)
    }
}
