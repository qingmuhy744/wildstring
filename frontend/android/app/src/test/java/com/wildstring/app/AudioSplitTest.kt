package com.wildstring.app

import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.canSplit
import com.wildstring.app.ui.isSplit
import com.wildstring.app.ui.needsSplitReencodeHint
import com.wildstring.app.ui.splitCuts
import com.wildstring.app.ui.validSplit
import org.junit.Assert.*
import org.junit.Test

class AudioSplitTest {
    @Test fun dragMovesBothSharedEdgesButPreservesTheOtherSideOfAGap() {
        val a = SplitSegment("one", startMs = 0, endMs = 6_000)
        val b = SplitSegment("two", startMs = 6_000, endMs = 12_000)
        val parts = listOf(a, b)
        val cut = splitCuts(parts, 12_000).single()
        assertEquals(listOf(a.copy(endMs = 5_000), b.copy(startMs = 5_000)), cut.move(parts, 0))
        assertEquals(listOf(a.copy(endMs = 7_000), b.copy(startMs = 7_000)), cut.move(parts, 12_000))

        val gap = listOf(a.copy(endMs = 5_100), b)
        val (end, start) = splitCuts(gap, 12_000)
        assertEquals(parts, end.move(gap, 7_000))
        assertEquals(listOf(gap.first(), b.copy(startMs = 5_100)), start.move(gap, 0))
        assertEquals(listOf(gap.first(), b.copy(startMs = 6_501)), start.move(gap, 6_501))
    }

    @Test fun onlyManagersOfTheLocalSourceCanSplitAvailableMusic() {
        val track = Track("t", "Duet", listOf("Duo"), "Live", 42_000, libraryId = "room")
        val manager = MusicLibrary("room", "Room", role = LibraryRole.Manager, storageBackend = "local")
        val state = MusicState(title = "", libraries = listOf(manager))
        assertTrue(state.canSplit(track))
        assertFalse(state.canSplit(track.copy(libraryId = "other")))
        assertFalse(state.canSplit(track.copy(status = "unreadable")))
        for (other in listOf(manager.copy(enabled = false), manager.copy(storageBackend = "gdrive"),
            manager.copy(role = LibraryRole.Editor), manager.copy(role = LibraryRole.Viewer))) {
            assertFalse(state.copy(libraries = listOf(other)).canSplit(track))
        }
        assertFalse(track.isSplit)
        assertTrue(track.copy(splitChildren = listOf("p")).isSplit)
        assertTrue(track.copy(splitSourceId = "master").isSplit)
    }

    @Test fun sharedCutsAllowGapsButNotOverlapsOrShortParts() {
        val a = SplitSegment("one", startMs = 0, endMs = 5000)
        val b = SplitSegment("two", startMs = 5000, endMs = 11000)
        assertTrue(validSplit(listOf(a, b), 11000))
        assertTrue(validSplit(listOf(a, b.copy(startMs = 6000)), 11000))
        for (bad in listOf(b.copy(startMs = 4999), b.copy(startMs = 6001), b.copy(endMs = 11001),
            b.copy(title = " "), b.copy(version = "v".repeat(81)))) {
            assertFalse(validSplit(listOf(a, bad), 11000))
        }
        assertFalse(validSplit(listOf(b, a), 11000))
        for (count in listOf(1, 12, 13)) {
            val parts = List(count) { i -> a.copy(startMs = 5000L * i, endMs = 5000L * (i + 1)) }
            assertEquals(count == 12, validSplit(parts, 65_000L))
        }
        val body = splitBody("sequential", listOf(a.copy(trackNumber = 9, partNumber = 1), b.copy(version = " Live ")))
        assertEquals("sequential", body.text("numbering"))
        val first = body.objects("segments").first()
        assertEquals(setOf("title", "start_ms", "end_ms", "fade_in_ms", "fade_out_ms"), first.keySet())
        assertEquals(0L, first.get("fade_in_ms").asLong)
        assertEquals(0L, first.get("fade_out_ms").asLong)
        assertEquals("Live", body.objects("segments").last().text("version"))
    }

    @Test fun eachFadeFitsItsOwnSegmentAfterEditingACut() {
        val a = SplitSegment("one", startMs = 0, endMs = 6_000, fadeInMs = 1_000, fadeOutMs = 5_000)
        val b = SplitSegment("two", startMs = 6_000, endMs = 36_000, fadeInMs = 15_000, fadeOutMs = 15_000)
        val parts = listOf(a, b)
        assertTrue(validSplit(parts, 36_000))
        assertFalse(validSplit(splitCuts(parts, 36_000).single().move(parts, 5_999), 36_000))
        for (bad in listOf(-1L, 15_001L)) {
            assertFalse(validSplit(listOf(a, b.copy(fadeInMs = bad, fadeOutMs = 0)), 36_000))
            assertFalse(validSplit(listOf(a, b.copy(fadeOutMs = bad, fadeInMs = 0)), 36_000))
        }
    }

    @Test fun reencodeHintChecksTheCodecAndAllSegments() {
        val track = Track("t", "Medley", listOf("Duo"), "Live", 12_000, format = "m4a")
        val a = SplitSegment("one", startMs = 0, endMs = 6_000)
        val b = SplitSegment("two", startMs = 6_000, endMs = 12_000)
        assertFalse(track.needsSplitReencodeHint(listOf(a, b)))
        val faded = listOf(a, b.copy(fadeOutMs = 1_500))
        assertTrue(track.needsSplitReencodeHint(faded))
        assertTrue(track.copy(codec = "aac").needsSplitReencodeHint(listOf(a.copy(fadeInMs = 1_000), b)))
        assertFalse(track.copy(codec = "alac").needsSplitReencodeHint(faded))
        for (format in listOf("MP3", "mp4", "ogg", "opus")) {
            assertTrue(track.copy(format = format).needsSplitReencodeHint(faded))
        }
        assertFalse(track.copy(format = "flac").needsSplitReencodeHint(faded))
    }
}
