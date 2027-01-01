package com.wildstring.app.data

import com.google.gson.annotations.SerializedName

// The shelf already owns the summaries and progress. A title page only supplies their positions.
data class BookTitleEntry(
    val id: String?,
    val book: BookRef?,
    @SerializedName("series_name") val seriesName: String?,
) {
    data class BookRef(val id: String)
}

internal data class BookTitleOrder(
    val entries: List<ShelfGridEntry?>,
    val offsets: List<Int>,
    val groups: List<BrowseGroup>,
) {
    fun positionAt(offset: Int) = offsets.indexOfFirst { it >= offset }
}

/** Keep unloaded slots in place so scrolling works in both directions after a long jump.
 * Exact tag filtering is local. It can remove entries, but never changes a server jump offset. */
internal fun BrowseIndex.titleOrder(
    pages: Map<Int, BookTitleEntry>,
    visible: List<BookSummary>,
): BookTitleOrder {
    val books = visible.associateBy { it.id }
    val series = visible.groupBy { normalizeSeriesKey(it.seriesName) }
    val entries = ArrayList<ShelfGridEntry?>(total)
    val offsets = ArrayList<Int>(total)
    val rail = groups.map { group ->
        val start = group.offset ?: return@map group
        val before = entries.size
        for (offset in start until start + group.count) {
            val slot = pages[offset]
            val id = slot?.book?.id ?: slot?.id
            val entry = when {
                slot == null -> null
                id != null -> ShelfGridEntry.Book(books[id] ?: continue)
                else -> {
                    val key = normalizeSeriesKey(slot.seriesName) ?: continue
                    val members = series[key] ?: continue
                    if (members.size == 1) ShelfGridEntry.Book(members.single())
                    else ShelfGridEntry.Series(summarizeSeriesGroup(key, members))
                }
            }
            entries.add(entry)
            offsets.add(offset)
        }
        val count = entries.size - before
        group.copy(offset = start.takeIf { count > 0 }, count = count)
    }
    return BookTitleOrder(entries, offsets, rail)
}
