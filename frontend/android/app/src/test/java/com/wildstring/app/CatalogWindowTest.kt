package com.wildstring.app

import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.TrackSelection
import com.wildstring.app.ui.activeEdition
import com.wildstring.app.ui.withCatalogTracks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CatalogWindowTest {
    private fun page(offset: Int, total: Int = 1300) = CatalogPage(tracks =
        (offset until minOf(offset + 50, total)).map { Track("song-$it", "歌曲 $it", listOf("艺人"), "专辑", 180000) }, total = total)

    @Test fun selectAllIsLocalAndExclusionsSurviveUnloadedPages() = runBlocking {
        val small = page(0, 2)
        val all = TrackSelection(all = true)
        assertEquals(small.tracks, all.resolve(CatalogWindow(mapOf(0 to small)), 2) { error("No request needed") })
        val large = page(0, 257)
        val filtered = all.toggle(large.tracks[1])
        assertEquals(256, filtered.count(257))
        assertTrue(filtered.contains("song-200"))
        assertFalse(filtered.contains("song-1"))
        val tracks = filtered.resolve(CatalogWindow(mapOf(0 to large)), 257) {
            (0..250 step 50).flatMap { page(it, 257).tracks }
        }
        assertEquals(256, tracks.size)
        assertEquals("song-256", tracks.last().id)
        assertFalse(tracks.any { it.id == "song-1" })
    }

    @Test fun editionSelectionFollowsTheRowAcrossQueuePagesAndSelectAll() = runBlocking {
        val tracks = page(0, 3).tracks
        val live = tracks[1].copy(id = "live", version = "现场")
        val primary = tracks[1].copy(alternates = listOf(live))
        val rows = listOf(tracks.first(), primary, tracks.last())
        val editions = mapOf(primary.id to live.id)
        assertEquals(listOf("song-0", "live", "song-2"), rows.map { it.activeEdition(editions).id })
        assertEquals("live", primary.copy().activeEdition(editions).id)
        assertEquals("song-1", primary.activeEdition(emptyMap()).id)
        assertEquals("song-1", tracks[1].activeEdition(editions).id)
        val selection = TrackSelection(all = true).toggle(live)
        assertEquals(listOf(tracks.first(), tracks.last()), selection.resolve(CatalogWindow(), 3, editions) { rows })
    }

    @Test fun favoritesFollowPhysicalEditionsAcrossWindowRefreshAndRollback() {
        val original = page(50, 52)
        val live = original.tracks.first().copy(id = "live", version = "现场")
        val primary = original.tracks.first().copy(alternates = listOf(live), loved = true)
        val folded = original.copy(tracks = listOf(primary, original.tracks.last()))
        val window = CatalogWindow(mapOf(50 to folded, 0 to page(0, 52)))
        val state = MusicState(title = "", albumEditions = mapOf(primary.id to live.id))
        val liked = state.withCatalogTracks(window) { if (it == live.id) true else null }
        assertTrue(liked.tracks[50].loved)
        assertEquals(live.id, liked.tracks[50].id)
        assertEquals(liked.tracks[50], liked.window.trackAt(50)!!.alternates.single())
        assertFalse(window.trackAt(50)!!.alternates.single().loved)
        assertFalse(liked.tracks[51].loved)

        val rolledBack = liked.withCatalogTracks(liked.window) { if (it == live.id) false else null }
        assertEquals(live, rolledBack.tracks[50])
        assertEquals(primary, rolledBack.window.trackAt(50))
        val refreshed = rolledBack.withCatalogTracks(window.withPage(50, original)) { if (it == primary.id) true else null }
        assertEquals(primary.id, refreshed.tracks[50].id)
        assertTrue(refreshed.tracks[50].loved)
        assertEquals(refreshed.tracks[50], refreshed.window.trackAt(50))
    }

    @Test fun albumMetadataIsIndependentAndOmitsMissingSeparators() {
        val album = com.google.gson.Gson().fromJson(
            """{"id":"a","title":"月","artists":[],"release_date":"1999-08","genres":["爵士","摇滚"],
                "tags":["收藏"],"description":"专辑简介","metadata_version":3}""", Album::class.java)
        assertEquals("1999 · 爵士 / 摇滚", album.metadataLine)
        assertEquals("1999 · 青山 · 爵士 / 摇滚", album.copy(label = "青山").metadataLine)
        assertEquals("专辑简介", album.description)
        assertEquals(3L, album.metadataVersion)
        assertEquals("", Album("b", "旧版", emptyList(), 0, null).metadataLine)
    }

    @Test fun alphabetJumpAndEarlierPagesKeepAbsolutePositions() {
        val window = CatalogWindow().withPage(0, page(0)).withPage(1000, page(1000)).withPage(950, page(950))
        assertEquals("song-1027", window.trackAt(1027)?.id)
        assertEquals("song-999", window.trackAt(999)?.id)
        assertNull(window.trackAt(500))
        assertEquals(1300, window.total)
    }

    @Test fun albumAndArtistJumpsUseServerOffsetsAcrossGridColumnChanges() {
        val album = Album("album-100", "A", listOf("Artist"), 1, null)
        val artist = Artist("artist-100", "Artist", 1, null)
        val albums = CatalogWindow().withPage(100, CatalogPage(albums = listOf(album), total = 101))
        val artists = CatalogWindow().withPage(100, CatalogPage(artists = listOf(artist), total = 101))
        assertEquals(album, albums.albumAt(100))
        assertEquals(artist, artists.artistAt(100))
        assertNull(albums.albumAt(99))
        assertNull(artists.artistAt(99))
    }

    @Test fun evictedPagesRemainMissingWithoutRenumberingOtherRows() {
        var window = CatalogWindow()
        for (offset in 0 until 1300 step 50) window = window.withPage(offset, page(offset))
        assertEquals(24, window.pages.size)
        assertNull(window.trackAt(0))
        assertEquals("song-1299", window.trackAt(1299)?.id)
        window = window.withPage(0, page(0))
        assertEquals("song-0", window.trackAt(0)?.id)
        assertEquals(1300, window.total)
    }

    @Test fun changedCollectionCannotSilentlyMergeIntoExistingWindow() {
        val window = CatalogWindow().withPage(0, page(0))
        assertThrows(IllegalArgumentException::class.java) { window.withPage(50, page(50, 1299)) }
    }

    @Test fun indexIsOnlyAvailableForNameOrderedCatalogs() {
        for (kind in listOf("albums", "artists", "tracks")) {
            val query = CatalogQuery(tab = "library", kind = kind)
            assertTrue(query.indexed)
            assertFalse(query.copy(order = "desc").indexed)
        }
        val query = CatalogQuery(tab = "library", kind = "tracks")
        assertTrue(query.copy(collection = "artists", collectionId = "artist").indexed)
        assertFalse(query.copy(sort = "play_count").indexed)
        assertFalse(query.copy(kind = "recent").indexed)
        assertFalse(query.copy(collection = "albums", collectionId = "album").indexed)
        assertFalse(query.copy(collection = "artists", collectionId = "artist", albumFilter = "album").indexed)
        assertFalse(query.copy(collection = "playlists", collectionId = "favorites").indexed)
    }
    @Test fun librarySelectionHasAnIndependentCatalogCacheIdentity() {
        val all = CatalogQuery(tab = "library", kind = "tracks")
        assertNotEquals(all.key, all.copy(libraryId = "classical").key)
        assertNotEquals(all.copy(libraryId = "pop").key, all.copy(libraryId = "classical").key)
    }

}
