package com.wildstring.app

import com.wildstring.app.data.Track
import com.wildstring.app.data.formatTime
import com.wildstring.app.playback.estimateBufferedMs
import com.wildstring.app.playback.PlaybackBuffering
import com.wildstring.app.playback.legacyCacheKeyString
import com.wildstring.app.playback.normalizedCacheKeyString
import com.wildstring.app.ui.QueueRow
import com.wildstring.app.ui.musicQueueRemovals
import com.wildstring.app.ui.musicWindow
import com.wildstring.app.ui.shouldRemoveQueueItemForLibraries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackQueueAndBufferingTest {
    @Test fun onlyAnUnchangedBufferForAnEntireReadTimeoutIsStalled() {
        val buffer = PlaybackBuffering(30_000)
        assertFalse(buffer.stalled("a", 0, 0, 0))
        assertFalse(buffer.stalled("a", 0, 0, 29_999))
        assertFalse(buffer.stalled("a", 0, 400, 30_000))
        assertFalse(buffer.stalled("a", 400, 400, 59_000))
        assertTrue(buffer.stalled("a", 400, 400, 89_000))
        assertFalse(buffer.stalled("b", 400, 400, 90_000))
        assertFalse(buffer.stalled(null, 400, 400, 120_000))
        assertFalse(buffer.stalled("b", 400, 400, 150_000))
        assertTrue(buffer.stalled("b", 400, 400, 180_000))
        buffer.reset()
        assertFalse(buffer.stalled("b", 400, 400, 181_000))
    }

    @Test fun automaticWindowKeepsHistoryAndReservesRoomForManualSongs() {
        assertEquals(0..99, musicWindow(257, 5))
        assertEquals(157..256, musicWindow(257, 256))
        assertEquals(135..234, musicWindow(257, 160))
        assertEquals(86..185, musicWindow(257, 160, backward = true))
        assertEquals(136..233, musicWindow(257, 160, capacity = 98))
    }

    @Test fun fullQueueTrimsDistantAutomaticEntriesWithoutTouchingCurrentOrManualDuplicates() {
        val queue = List(100) { QueueRow("entry-$it", "same-song", "Song", "Artist", it) }
        val automatic = queue.dropLast(1).map { it.entryId }.toSet()
        assertEquals(listOf(98, 0, 97), musicQueueRemovals(queue, 49, automatic, 3))
        assertEquals(listOf(0, 1), musicQueueRemovals(queue, 90, automatic, 2))
        assertEquals(null, musicQueueRemovals(queue, 49, automatic, 99))
        assertEquals(null, musicQueueRemovals(queue, 0, emptySet(), 1))
    }

    @Test fun formatTimeUsesHoursWhenOneHourOrLonger() {
        assertEquals("0:00", formatTime(0L))
        assertEquals("1:05", formatTime(65_000L))
        assertEquals("59:59", formatTime(3_599_000L))
        assertEquals("1:00:00", formatTime(3_600_000L))
        assertEquals("14:33:46", formatTime((873L * 60L + 46L) * 1000L))
    }

    @Test fun libraryRefreshDoesNotRemovePermittedOrRestoredQueueItemsByUuidMediaId() {
        val permittedTrack = Track(
            id = "track-1",
            title = "Song 1",
            artists = listOf("Artist"),
            album = "Album",
            durationMs = 180_000L,
            libraryId = "lib-1",
        )
        // Queue MediaItem.mediaId is an entry UUID (never in knownTracks), while extras hold track_id & library_id.
        assertFalse(
            shouldRemoveQueueItemForLibraries(
                trackId = "track-1",
                knownTrack = permittedTrack,
                extraLibraryId = "lib-1",
                allowedLibraries = setOf("lib-1"),
                forbiddenTrackIds = emptySet(),
                revoked = false,
            ),
        )
        // Cold-restored queue items before knownTracks finishes hydrating stay untouched unless a library was revoked.
        assertFalse(
            shouldRemoveQueueItemForLibraries(
                trackId = "track-1",
                knownTrack = null,
                extraLibraryId = "lib-1",
                allowedLibraries = setOf("lib-1"),
                forbiddenTrackIds = emptySet(),
                revoked = false,
            ),
        )
        assertFalse(
            shouldRemoveQueueItemForLibraries(
                trackId = null,
                knownTrack = null,
                extraLibraryId = null,
                allowedLibraries = setOf("lib-1"),
                forbiddenTrackIds = emptySet(),
                revoked = false,
            ),
        )
        // Podcast episodes are never removed by music library access changes.
        assertFalse(
            shouldRemoveQueueItemForLibraries(
                trackId = "podcast_ep_42",
                knownTrack = null,
                extraLibraryId = null,
                allowedLibraries = setOf("lib-1"),
                forbiddenTrackIds = emptySet(),
                revoked = true,
            ),
        )
        // Truly revoked music tracks are removed via forbiddenTrackIds, knownTrack, or extraLibraryId.
        assertTrue(
            shouldRemoveQueueItemForLibraries(
                trackId = "track-2",
                knownTrack = permittedTrack.copy(id = "track-2", libraryId = "lib-revoked"),
                extraLibraryId = "lib-revoked",
                allowedLibraries = setOf("lib-1"),
                forbiddenTrackIds = setOf("track-2"),
                revoked = true,
            ),
        )
        assertTrue(
            shouldRemoveQueueItemForLibraries(
                trackId = "track-3",
                knownTrack = null,
                extraLibraryId = "lib-revoked",
                allowedLibraries = setOf("lib-1"),
                forbiddenTrackIds = emptySet(),
                revoked = true,
            ),
        )
    }

    @Test fun diskCacheBufferEstimationFillsImmediatelyWhenFullyCached() {
        val duration = 300_000L
        assertEquals(0L, estimateBufferedMs(0L, 1000L, 1000L, 0L, false, duration))
        assertEquals(duration, estimateBufferedMs(1_000_000L, 0L, 0L, 0L, true, duration))
        assertEquals(150_000L, estimateBufferedMs(1_000_000L, 500_000L, 0L, 0L, false, duration))
        assertEquals(210_000L, estimateBufferedMs(1_000_000L, 100_000L, 300_000L, 400_000L, false, duration))
    }

    @Test fun normalizedAudioCacheKeyMatchesAcrossLanAndWanRoutes() {
        val lan = "http://192.168.1.10:18780/api/v1/tracks/t1/stream?bitrate_kbps=192&network=wifi"
        val wan = "https://music.example.com/api/v1/tracks/t1/stream?bitrate_kbps=192"
        assertNotEquals(legacyCacheKeyString("profile-1", lan), legacyCacheKeyString("profile-1", wan))
        assertEquals(normalizedCacheKeyString("profile-1", lan), normalizedCacheKeyString("profile-1", wan))
    }
}
