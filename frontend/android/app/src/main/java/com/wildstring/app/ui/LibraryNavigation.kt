package com.wildstring.app.ui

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
internal sealed class LibraryPage(val id: Long, query: CatalogQuery) : NavKey {
    var query by mutableStateOf(query)
    val layers = NavBackStack<LibraryLayer>(LibraryLayer.Browser)
    val lyrics = mutableStateOf(false)
    val queue = mutableStateOf(false)

    class Catalog(id: Long, query: CatalogQuery, val libraryFilter: Boolean = false) : LibraryPage(id, query)
    class Radio(id: Long) : LibraryPage(id, CatalogQuery("podcast", "podcast", AppLanguage.string(R.string.vm_title_podcast))) {
        val panes = NavBackStack<RadioPane>(RadioPane.Subscriptions)
        val selectedId get() = (panes.last() as? RadioPane.Show)?.id

        fun open(target: RadioPane) {
            val origin = panes.indexOfFirst { it.contentKey == target.contentKey }
            if (origin >= 0) panes.subList(origin + 1, panes.size).clear()
            else if (target is RadioPane.Show && panes.last() is RadioPane.Show) panes[panes.lastIndex] = target
            else panes.add(target)
        }
    }

    class Shelf(id: Long) : LibraryPage(id, CatalogQuery("books", "books", AppLanguage.string(R.string.vm_title_books)))
}

internal sealed interface RadioPane : NavKey {
    val contentKey: String
    object Subscriptions : RadioPane { override val contentKey = "subscriptions" }
    data class Show(val id: String) : RadioPane { override val contentKey = "podcast:$id" }
    data class Publisher(val publisher: PodcastPublisher) : RadioPane {
        override val contentKey = "publisher:${publisher.id}"
    }
}

internal sealed interface LibraryLayer : NavKey {
    sealed interface Screen : LibraryLayer
    object Browser : Screen
    object Assistant : Screen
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
    private fun personal() = LibraryPage.Catalog(++nextId, CatalogQuery("mine", "playlists", AppLanguage.string(R.string.vm_title_mine)))

    private fun roots() = listOf(
        LibraryPage.Catalog(++nextId, CatalogQuery()),
        LibraryPage.Catalog(++nextId, CatalogQuery("library", "albums", AppLanguage.string(R.string.vm_title_music))),
        LibraryPage.Radio(++nextId),
        LibraryPage.Shelf(++nextId),
        personal(),
    ).associate { it.query.tab to NavBackStack<LibraryPage>(it) }

    var stacks by mutableStateOf(roots())
        private set
    var selected by mutableStateOf("search")
        private set
    val stack get() = stacks.getValue(selected)
    val page get() = stack.last()
    val radio get() = stacks.getValue("podcast").first() as LibraryPage.Radio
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
        if (page.query.tab != "mine") stack.add(personal())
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
        else if (page is LibraryPage.Radio && radio.panes.size > 1) radio.panes.removeAt(radio.panes.lastIndex)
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
        selected = query.tab
        page.query = query.copy(libraryId = null)
        if (query.libraryId != null) open(query, libraryFilter = true)
        this.layers.addAll(layers)
    }

    fun forgetPlaylist(id: String) {
        stacks.values.forEach { pages ->
            pages.removeAll { it.query.collection == "playlists" && it.query.collectionId == id }
        }
    }
}
