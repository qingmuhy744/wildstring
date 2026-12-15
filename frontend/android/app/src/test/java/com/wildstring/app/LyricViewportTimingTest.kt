package com.wildstring.app

import com.wildstring.app.data.LyricLine
import com.wildstring.app.data.LyricWord
import com.wildstring.app.data.Lyrics
import com.wildstring.app.ui.LyricTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricViewportTimingTest {
    @Test fun aGapSleepsUntilTheNextWordOrLineAndOverlapsStayActive() {
        val timeline = LyricTimeline(Lyrics("synced", listOf(
            LyricLine(0, "测试", listOf(
                LyricWord(900, 1_000, "试"), LyricWord(0, 300, "测"), LyricWord(200, 500, "测"),
            )),
            LyricLine(1_500, "下一句"),
        )))
        assertEquals(16L, timeline.nextDelayMs(350, true))
        assertEquals(400L, timeline.nextDelayMs(500, true))
        assertEquals(16L, timeline.nextDelayMs(900, true))
        assertEquals(500L, timeline.nextDelayMs(1_000, true))
        assertEquals(1_000L, timeline.nextDelayMs(500, false))
    }

    @Test fun sweepReadsNoSourceLinesAfterBuildingTimeline() {
        for (count in listOf(100, 500, 2_000)) {
            var reads = 0
            val lines = object : AbstractList<LyricLine>() {
                override val size = count
                override fun get(index: Int): LyricLine {
                    reads++
                    val t = index * 1_000L
                    return LyricLine(t, "词", listOf(LyricWord(t, t + 900, "词")))
                }
            }
            val timeline = LyricTimeline(Lyrics("synced", lines))
            assertEquals(count, reads)
            var interval = -1
            for (index in listOf(0, count / 2, count - 1, 0)) {
                val t = index * 1_000L + 100
                interval = timeline.interval(t, interval)
                assertEquals(index, timeline.line(interval))
                assertEquals(16L, timeline.nextDelayMs(t, true, interval))
                assertEquals(interval, timeline.interval(t + 16, interval))
            }
            assertEquals(count, reads)
        }
    }

    @Test fun tiesUntimedLinesAndSeekingKeepOriginalOrder() {
        val timeline = LyricTimeline(Lyrics("synced", listOf(
            LyricLine(100, "first"), LyricLine(null, "text"), LyricLine(100, "second"),
            LyricLine(600, "later"), LyricLine(400, "last"),
        )))
        val last = timeline.interval(800)
        assertEquals(4, timeline.line(last))
        assertEquals(2, timeline.line(timeline.interval(100, last)))
        assertEquals(-1, timeline.line(timeline.interval(99, last)))
        assertEquals(300L, timeline.nextDelayMs(100, false))
    }

    @Test fun plainOrEmptyLyricsNeverScheduleUpdates() {
        val plain = LyricTimeline(Lyrics("plain", listOf(LyricLine(null, "Line 1"), LyricLine(null, "Line 2"))))
        val empty = LyricTimeline(Lyrics("synced", emptyList()))

        assertEquals(-1, plain.line(plain.interval(1_500L)))
        assertNull(plain.nextDelayMs(1_500L, wordSweepAllowed = true))
        assertEquals(-1, empty.line(empty.interval(0L)))
        assertNull(empty.nextDelayMs(0L, wordSweepAllowed = true))
    }

    @Test fun lineSyncedLyricsSleepUntilNextLineTransitionAndStopOnLastLine() {
        val synced = LyricTimeline(Lyrics(
            "synced",
            listOf(
                LyricLine(0L, "来自测试接口的歌词"),
                LyricLine(5_000L, "下一行测试歌词"),
            ),
        ))

        assertEquals(0, synced.line(synced.interval(1_500L)))
        assertEquals(3_500L, synced.nextDelayMs(1_500L, wordSweepAllowed = true))
        assertEquals(16L, synced.nextDelayMs(4_995L, wordSweepAllowed = true))
        assertEquals(1, synced.line(synced.interval(5_000L)))
        assertNull(synced.nextDelayMs(5_000L, wordSweepAllowed = true))
    }

    @Test fun wordSyncedLyricsSweepAt60HzOnlyDuringActiveWordSpanAndObeyReducedMotion() {
        val wordSynced = LyricTimeline(Lyrics(
            "synced",
            listOf(
                LyricLine(
                    0L,
                    "Hello world",
                    words = listOf(
                        LyricWord(startMs = 500L, endMs = 1_000L, text = "Hello "),
                        LyricWord(startMs = 1_000L, endMs = 1_500L, text = "world"),
                    ),
                ),
                LyricLine(5_000L, "Next line"),
            ),
        ))

        assertEquals(400L, wordSynced.nextDelayMs(100L, wordSweepAllowed = true))
        assertEquals(16L, wordSynced.nextDelayMs(500L, wordSweepAllowed = true))
        assertEquals(16L, wordSynced.nextDelayMs(1_250L, wordSweepAllowed = true))
        assertEquals(3_500L, wordSynced.nextDelayMs(1_500L, wordSweepAllowed = true))

        assertEquals(4_500L, wordSynced.nextDelayMs(500L, wordSweepAllowed = false))
        assertEquals(3_750L, wordSynced.nextDelayMs(1_250L, wordSweepAllowed = false))
    }
}
