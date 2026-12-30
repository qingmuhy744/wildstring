package com.wildstring.app

import com.wildstring.app.data.CatalogQuery
import com.wildstring.app.data.PodcastPublisher
import com.wildstring.app.ui.LibraryLayer
import com.wildstring.app.ui.LibraryNavigation
import com.wildstring.app.ui.PodcastPane
import org.junit.Assert.*
import org.junit.Test

class LibraryNavigationTest {
    private val album = CatalogQuery(tab = "library", kind = "tracks", collection = "albums", collectionId = "river")
    private val nav = LibraryNavigation()

    @Test fun switchingTabsDismissesPhoneShortcutsButKeepsTheUnderlyingAlbum() {
        nav.select("library")
        nav.open(album)
        val source = nav.page
        nav.openPersonalPage()
        nav.openBook()
        nav.select("podcast")
        nav.select("library")
        assertSame(source, nav.page)
        nav.pop()
        assertEquals("albums", nav.page.query.kind)
        nav.pop()
        assertEquals("search", nav.page.query.tab)
    }

    @Test fun playerAndDetailsReturnToTheirActualCallerInReverseOrder() {
        nav.select("library")
        nav.layers.add(LibraryLayer.Assistant)
        nav.layers.add(LibraryLayer.Settings())
        nav.openPlayer(showQueue = true)
        val player = nav.layers.last()
        nav.open(album)
        nav.pop()
        assertSame(player, nav.layers.last())
        assertTrue(nav.page.queue.value)
        nav.pop()
        assertTrue(nav.screen is LibraryLayer.Settings)
        nav.pop()
        assertEquals(LibraryLayer.Assistant, nav.screen)
        nav.pop()
        assertEquals(LibraryLayer.Browser, nav.screen)
    }

    @Test fun revisitingAPublisherFromAnotherShowKeepsOneBackPathToItsSource() {
        nav.select("podcast")
        val studio = PodcastPublisher("studio", "电台", 2)
        nav.podcastPage.open(PodcastPane.Show("original"))
        nav.podcastPage.open(PodcastPane.Publisher(studio))
        nav.podcastPage.open(PodcastPane.Show("related"))
        nav.podcastPage.open(PodcastPane.Publisher(studio.copy(podcastCount = 3)))
        nav.pop()
        assertEquals("original", nav.podcastPage.selectedId)
        nav.pop()
        assertEquals(PodcastPane.Subscriptions, nav.podcastPage.panes.single())
    }

    @Test fun profileIsNotARootAfterPermissionRefresh() {
        nav.select("library")
        nav.page.query = nav.page.query.copy(kind = "playlists")
        nav.openPersonalPage()
        nav.openPersonalPage()
        assertEquals(1, nav.depth)
        assertEquals("profile", nav.page.query.kind)
        nav.pop()
        assertEquals("playlists", nav.page.query.kind)
        nav.openPersonalPage()
        nav.resetCatalog(nav.page.query)
        assertEquals("profile", nav.page.query.kind)
        nav.pop()
        assertEquals("albums", nav.page.query.kind)
    }

    @Test fun changingLibraryAccessDiscardsOldPreviewsAndLogoutDiscardsAllSurfaces() {
        nav.select("library")
        nav.open(album)
        val previous = nav.page
        nav.select("books")
        nav.layers.add(LibraryLayer.Settings())
        nav.resetCatalog(nav.page.query)
        assertTrue(nav.screen is LibraryLayer.Settings)
        nav.select("library")
        assertNotEquals(previous.id, nav.page.id)
        assertNull(nav.page.query.collectionId)
        nav.openPersonalPage()
        nav.openPlayer()
        nav.reset()
        assertEquals("search", nav.page.query.tab)
        assertEquals(LibraryLayer.Browser, nav.layers.single())
        nav.select("library")
        assertEquals("albums", nav.page.query.kind)
    }
}
