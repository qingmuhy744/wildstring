package com.wildstring.app

import com.google.gson.JsonParser
import com.wildstring.app.data.*
import com.wildstring.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class ArchiveNavigationTest {
    @Test fun readAccessAndMusicEditingDoNotGrantWorkbenchAccess() {
        val viewer = MusicState(title = "", account = Account("1", "viewer"))
        assertFalse(viewer.canUseWorkbench())
        assertTrue(viewer.copy(account = viewer.account!!.copy(profile = "owner")).canUseWorkbench())
        for (kind in listOf("music", "book", "podcast")) for (role in LibraryRole.entries) {
            val space = SharingSpace(kind, "id", kind, role, displayed = true, requireConfirmation = false)
            val state = viewer.copy(sharing = SharingState(Sharing(listOf(space))))
            assertEquals(role == LibraryRole.Manager || (kind != "music" && role == LibraryRole.Editor),
                state.canUseWorkbench())
        }
    }

    @Test fun archiveLinksKeepZeroBasedReadingCoordinatesAndDoNotConfuseSecondsWithMilliseconds() {
        fun hit(s: String) = JsonParser.parseString(s).asJsonObject
        assertNull(hit("""{"kind":"podcast"}""").archivePositionMs())
        assertEquals(0L, hit("""{"kind":"podcast","start_sec":0}""").archivePositionMs())
        assertEquals(7215L, hit("""{"kind":"lyrics","start_ms":7215}""").archivePositionMs())
        val spoken = hit("""{"kind":"note","format":"audiobook","start_sec":7.215}""")
        assertEquals("audiobook", spoken.archiveMedia())
        assertEquals(7215L, spoken.archivePositionMs())
        for (kind in listOf("ebook", "note")) {
            assertEquals(ArchiveAnchor(29), hit("""{"kind":"$kind","format":"pdf","page":29}""").archiveAnchor())
            assertEquals(ArchiveAnchor(2, 3, 4), hit("""{"kind":"$kind","format":"ebook","spine_index":2,"block_index":3,"char_offset":4}""").archiveAnchor())
        }
    }
}
