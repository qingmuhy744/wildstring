package com.wildstring.app

import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.canSplit
import com.wildstring.app.ui.isSplit
import com.wildstring.app.ui.validSplit
import org.junit.Assert.*
import org.junit.Test

class AudioSplitTest {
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
        assertEquals(setOf("title", "start_ms", "end_ms"), body.objects("segments").first().keySet())
        assertEquals("Live", body.objects("segments").last().text("version"))
    }
}
