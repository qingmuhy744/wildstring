package com.wildstring.app

import com.wildstring.app.data.*
import org.junit.Assert.*
import org.junit.Test

class CatalogWindowTest {
    private fun page(offset: Int, total: Int = 1300) = CatalogPage(tracks =
        (offset until minOf(offset + 50, total)).map { Track("song-$it", "歌曲 $it", listOf("艺人"), "专辑", 180000) }, total = total)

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
        for (kind in listOf("albums", "artists", "tracks")) {
            val query = CatalogQuery(tab = "library", kind = kind)
            assertTrue(query.indexed)
            assertFalse(query.copy(order = "desc").indexed)
        }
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
        val query = CatalogQuery(tab = "library", kind = "tracks")
        assertTrue(query.indexed)
        assertFalse(query.copy(order = "desc").indexed)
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
