package com.wildstring.app.ui

import com.wildstring.app.data.BookChapter
import com.wildstring.app.data.BookManifest
import com.wildstring.app.data.RequestOwner

/** Only the current selection is trusted. Reopening a book rechecks its manifest in the background. */
internal class BookDirectories {
    private val recent = LinkedHashMap<Pair<String, String>, BookDirectory>()

    fun select(owner: RequestOwner, id: String): BookDirectory {
        val profile = owner.profile ?: return BookDirectory(owner, id)
        val key = profile to id
        val previous = recent.remove(key)
        val current = BookDirectory(owner, id, previous?.manifest, previous?.outline)
        if (recent.size >= 4) recent.remove(recent.keys.first())
        recent[key] = current
        return current
    }

    fun clear() = recent.clear()
}

internal class BookDirectory(
    val owner: RequestOwner,
    val id: String,
    manifest: BookManifest? = null,
    outline: List<BookChapter>? = null,
) {
    var manifest = manifest
        private set
    var outline = outline
        private set
    private var verified = false

    fun accept(next: BookManifest) {
        if (manifest?.cacheKey != next.cacheKey) outline = null
        manifest = next
        verified = true
    }

    fun discard() {
        manifest = null
        outline = null
        verified = false
    }

    suspend fun load(fetch: suspend () -> BookManifest): BookManifest {
        if (!verified) accept(fetch())
        return checkNotNull(manifest)
    }

    suspend fun bookmarks(fetch: suspend (String) -> List<BookChapter>): List<BookChapter> =
        outline ?: fetch(checkNotNull(manifest).sha256).also { outline = it }
}
