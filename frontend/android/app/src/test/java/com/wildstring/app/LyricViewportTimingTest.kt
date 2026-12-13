package com.wildstring.app

import com.wildstring.app.data.LyricLine
import com.wildstring.app.data.LyricWord
import com.wildstring.app.data.Lyrics
import com.wildstring.app.ui.activeLyricIndex
import com.wildstring.app.ui.nextLyricUpdateDelayMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricViewportTimingTest {
    @Test fun plainOrEmptyLyricsNeverScheduleUpdates() {
        val plain = Lyrics("plain", listOf(LyricLine(null, "Line 1"), LyricLine(null, "Line 2")))
        val empty = Lyrics("synced", emptyList())

        assertEquals(-1, activeLyricIndex(plain, 1_500L))
        assertNull(nextLyricUpdateDelayMs(plain, 1_500L, wordSweepAllowed = true))
        assertEquals(-1, activeLyricIndex(empty, 0L))
        assertNull(nextLyricUpdateDelayMs(empty, 0L, wordSweepAllowed = true))
    }

    @Test fun lineSyncedLyricsSleepUntilNextLineTransitionAndStopOnLastLine() {
        val synced = Lyrics(
            "synced",
            listOf(
                LyricLine(0L, "来自测试接口的歌词"),
                LyricLine(5_000L, "下一行测试歌词"),
            ),
        )

        assertEquals(0, activeLyricIndex(synced, 1_500L))
        assertEquals(3_500L, nextLyricUpdateDelayMs(synced, 1_500L, wordSweepAllowed = true))
        assertEquals(16L, nextLyricUpdateDelayMs(synced, 4_995L, wordSweepAllowed = true))
        assertEquals(1, activeLyricIndex(synced, 5_000L))
        assertNull(nextLyricUpdateDelayMs(synced, 5_000L, wordSweepAllowed = true))
    }

    @Test fun wordSyncedLyricsSweepAt60HzOnlyDuringActiveWordSpanAndObeyReducedMotion() {
        val wordSynced = Lyrics(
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
        )

        assertEquals(400L, nextLyricUpdateDelayMs(wordSynced, 100L, wordSweepAllowed = true))
        assertEquals(16L, nextLyricUpdateDelayMs(wordSynced, 500L, wordSweepAllowed = true))
        assertEquals(16L, nextLyricUpdateDelayMs(wordSynced, 1_250L, wordSweepAllowed = true))
        assertEquals(3_500L, nextLyricUpdateDelayMs(wordSynced, 1_500L, wordSweepAllowed = true))

        assertEquals(4_500L, nextLyricUpdateDelayMs(wordSynced, 500L, wordSweepAllowed = false))
        assertEquals(3_750L, nextLyricUpdateDelayMs(wordSynced, 1_250L, wordSweepAllowed = false))
    }
}
