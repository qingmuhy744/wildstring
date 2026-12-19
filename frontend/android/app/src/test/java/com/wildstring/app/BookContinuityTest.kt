package com.wildstring.app

import com.wildstring.app.data.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookContinuityTest {
    private val source = BookCarrierProgress("第一章 旧桥", .75, updatedAt = 200.0)
    private val audio = listOf(
        BookAudioChapter(0, 0, 0, 10_000, title = "序"),
        BookAudioChapter(1, 0, 10_000, 20_000, startBookMs = 10_000, title = "第一章：旧桥"),
    )
    private val manifest = BookManifest(
        listOf(
            BookChapter(0, "第一章 旧桥", isGroup = true, targetSpineIndex = 1),
            BookChapter(1, "序"),
            BookChapter(2, "第一章：旧桥", startGlobalChar = 10),
        ),
        "fixture",
        totalChars = 20,
    )

    @Test fun chapterLabelsUseLocalTimeOrAnOverallPercentage() {
        assertEquals("第一章 旧桥", source.location(listening = false))
        assertEquals("第二章 · 12:36", source.copy(chapterTitle = "第二章", chapterPositionMs = 756000).location(true))
        assertEquals("75%", source.copy(chapterTitle = " ").location(true))
        assertEquals("75%", source.copy(chapterTitle = null).location(false))
    }

    @Test fun suggestOnlyFromANewerAndDistinctSource() {
        assertTrue(source.canAlignTo(null))
        assertFalse(source.canAlignTo(source.copy(updatedAt = 201.0, overallRatio = .3)))
        assertFalse(source.canAlignTo(source.copy(updatedAt = 199.0, chapterTitle = "第一章：旧桥", overallRatio = .74)))
        assertTrue(source.canAlignTo(source.copy(updatedAt = 199.0, overallRatio = .4)))
        assertTrue(source.canAlignTo(source.copy(updatedAt = 199.0, chapterTitle = "不同")))
    }

    @Test fun matchByTitleThenIndexThenPositionAndSkipHiddenOrGroupChapters() {
        assertEquals(BookAlignment(1, ChapterMatch.Title), audio.alignListening(source.copy(spineIndex = 0)))
        assertEquals(BookAlignment(2, ChapterMatch.Title), manifest.alignReading(source.copy(chapterIndex = 1)))
        val other = source.copy(chapterTitle = "未知章节", chapterIndex = 1, spineIndex = 0)
        assertEquals(BookAlignment(0, ChapterMatch.Index), audio.alignListening(other))
        assertEquals(BookAlignment(1, ChapterMatch.Index), manifest.alignReading(other))
        assertEquals(BookAlignment(1, ChapterMatch.Ratio, 5_000), audio.alignListening(other.copy(spineIndex = 8)))
        assertEquals(BookAlignment(2, ChapterMatch.Ratio, 5), manifest.alignReading(other.copy(chapterIndex = 0)))
        assertNull(audio.map { it.copy(hidden = true) }.alignListening(source))
    }

    @Test fun wholeBookSeeksSkipHiddenChaptersAndKeepChapterBoundaries() {
        val chapters = listOf(audio[0], audio[1].copy(hidden = true), audio[1].copy(index = 2))
        val timeline = BookTimeline(chapters)
        assertEquals(20_000L, timeline.total)
        assertEquals(0 to 9999L, timeline.locate(9999))
        assertEquals(2 to 0L, timeline.locate(10000))
        assertEquals(2 to 3400L, timeline.locate(timeline.elapsed(2, 3400)))
        assertEquals(2 to 10000L, timeline.locate(timeline.total))
        assertFalse(BookTimeline(chapters.take(2)).available)
    }

    @Test fun offsetsCountUnicodeCodePointsAcrossParagraphs() {
        val blocks = listOf(BookBlock(0, "p", "🌉桥边", imageKey = null), BookBlock(1, "p", "河畔", imageKey = null))
        assertEquals(1 to 1, blocks.readingOffset(4))
        assertEquals(1 to 2, blocks.readingOffset(5))
    }
}
