package com.wildstring.app.ui

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.CatalogQuery
import com.wildstring.app.data.PodcastPublisher

/** A page owns the surfaces opened from it. Popping a detail reveals its exact source,
 * including a player opened on top of settings or the assistant. */
// Compose emits $stable on both superclass and subclass, so use a sealed interface (CodeQL alert 471).
internal sealed interface LibraryPage : NavKey {
    val id: Long
    var query: CatalogQuery
    val layers: NavBackStack<LibraryLayer>
    val lyrics: MutableState<Boolean>
    val queue: MutableState<Boolean>

    class Catalog(
        override val id: Long,
        query: CatalogQuery,
        val libraryFilter: Boolean = false,
    ) : LibraryPage {
        override var query by mutableStateOf(query)
        override val layers = NavBackStack<LibraryLayer>(LibraryLayer.Browser)
        override val lyrics = mutableStateOf(false)
        override val queue = mutableStateOf(false)
    }

    class Podcasts(override val id: Long) : LibraryPage {
        override var query by mutableStateOf(CatalogQuery("podcast", "podcast", AppLanguage.string(R.string.nav_podcast)))
        override val layers = NavBackStack<LibraryLayer>(LibraryLayer.Browser)
        override val lyrics = mutableStateOf(false)
        override val queue = mutableStateOf(false)
        val panes = NavBackStack<PodcastPane>(PodcastPane.Subscriptions)
        val selectedId get() = (panes.last() as? PodcastPane.Show)?.id

        fun open(target: PodcastPane) {
            val origin = panes.indexOfFirst { it.contentKey == target.contentKey }
            if (origin >= 0) panes.subList(origin + 1, panes.size).clear()
            else if (target is PodcastPane.Show && panes.last() is PodcastPane.Show) panes[panes.lastIndex] = target
            else panes.add(target)
        }
    }

    class Shelf(override val id: Long) : LibraryPage {
        override var query by mutableStateOf(CatalogQuery("books", "books", AppLanguage.string(R.string.nav_books)))
        override val layers = NavBackStack<LibraryLayer>(LibraryLayer.Browser)
        override val lyrics = mutableStateOf(false)
        override val queue = mutableStateOf(false)
    }
}

internal sealed interface PodcastPane : NavKey {
    val contentKey: String
    object Subscriptions : PodcastPane { override val contentKey = "subscriptions" }
    data class Show(val id: String) : PodcastPane { override val contentKey = "podcast:$id" }
    data class Publisher(val publisher: PodcastPublisher) : PodcastPane {
        override val contentKey = "publisher:${publisher.id}"
    }
}

internal sealed interface LibraryLayer : NavKey {
    sealed interface Screen : LibraryLayer
    object Browser : Screen
    object Assistant : Screen
    object Workbench : Screen
    data class Settings(val section: SettingsSection? = null) : Screen
    class Player(val feature: String? = null) : LibraryLayer
    class BookPlayer(chapters: Boolean) : LibraryLayer {
        var chapters by mutableStateOf(chapters)
    }
}

/** ViewModel-owned Navigation 3 stacks survive window changes. The start tab also forms
 * the back path from every other root. Each visit has its own saveable entry identity. */
internal class LibraryNavigation {
    private var nextId = 0L
    private fun personal() = LibraryPage.Catalog(++nextId, CatalogQuery("profile", "profile", AppLanguage.string(R.string.nav_profile)))

    private fun roots() = listOf(
        LibraryPage.Catalog(++nextId, CatalogQuery()),
        LibraryPage.Catalog(++nextId, CatalogQuery("library", "albums", AppLanguage.string(R.string.nav_music))),
        LibraryPage.Podcasts(++nextId),
        LibraryPage.Shelf(++nextId),
    ).associate { it.query.tab to NavBackStack<LibraryPage>(it) }

    var stacks by mutableStateOf(roots())
        private set
    var selected by mutableStateOf("search")
        private set
    val stack get() = stacks.getValue(selected)
    val page get() = stack.last()
    val podcastPage get() = stacks.getValue("podcast").first() as LibraryPage.Podcasts
    val layers get() = page.layers
    val screen get() = layers.last { it is LibraryLayer.Screen } as LibraryLayer.Screen
    val depth get() = stack.lastIndex
    val filteringLibrary get() = (page as? LibraryPage.Catalog)?.libraryFilter == true

    fun select(tab: String) {
        // Explicit tab selection dismisses cross-tab shortcuts (avatar and book links).
        while (page.query.tab != selected) stack.removeAt(stack.lastIndex)
        if (page.query.libraryId != null) {
            toRoot()
            page.query = page.query.copy(libraryId = null)
        }
        stack.forEach { it.layers.subList(1, it.layers.size).clear() }
        selected = tab
    }

    fun open(query: CatalogQuery, libraryFilter: Boolean = false) {
        // Keep the root even after a long chain of artist / album links.
        if (depth >= 20) stack.removeAt(1)
        stack.add(LibraryPage.Catalog(++nextId, query, libraryFilter))
    }

    fun openPersonalPage() {
        if (page.query.tab != "profile") stack.add(personal())
    }

    fun openBook() {
        if (page.query.tab != "books") stack.add(LibraryPage.Shelf(++nextId))
    }

    fun openPlayer(feature: String? = null, showQueue: Boolean = false) {
        stack.forEach { it.layers.removeAll { layer -> layer is LibraryLayer.Player } }
        page.lyrics.value = false
        page.queue.value = showQueue
        layers.add(LibraryLayer.Player(feature))
    }

    fun pop() {
        if (layers.size > 1) layers.removeAt(layers.lastIndex)
        else if (page is LibraryPage.Podcasts && podcastPage.panes.size > 1) podcastPage.panes.removeAt(podcastPage.panes.lastIndex)
        else if (depth > 0) stack.removeAt(stack.lastIndex)
        else selected = "search"
    }

    fun toRoot() {
        stack.subList(1, stack.size).clear()
        page.layers.subList(1, page.layers.size).clear()
    }

    fun reset() {
        selected = "search"
        stacks = roots()
    }

    fun resetCatalog(query: CatalogQuery) {
        // Permission changes invalidate saved catalog entries, including predictive previews.
        val layers = layers.drop(1)
        stacks = roots()
        if (query.tab == "profile") {
            openPersonalPage()
        } else {
            selected = query.tab
            page.query = query.copy(libraryId = null)
            if (query.libraryId != null) open(query, libraryFilter = true)
        }
        this.layers.addAll(layers)
    }

    fun forgetPlaylist(id: String) {
        stacks.values.forEach { pages ->
            pages.removeAll { it.query.collection == "playlists" && it.query.collectionId == id }
        }
    }
}
