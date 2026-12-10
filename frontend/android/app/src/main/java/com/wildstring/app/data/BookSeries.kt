package com.wildstring.app.data

import java.text.Normalizer
import java.util.Locale

internal fun normalizeSeriesKey(seriesName: String?): String? =
    seriesName
        ?.let { Normalizer.normalize(it, Normalizer.Form.NFKC).trim() }
        ?.takeIf { it.isNotEmpty() }
        ?.lowercase(Locale.ROOT)

internal fun normalizedNarratorKey(narrators: List<String>?): String =
    narrators
        .orEmpty()
        .mapNotNull(::normalizeSeriesKey)
        .distinct()
        .sorted()
        .joinToString("\u0000")

internal fun BookSummary.latestProgressTimestamp(): Double =
    maxOf(readingProgress?.updatedAt ?: 0.0, listeningProgress?.updatedAt ?: 0.0)

internal fun sortSeriesBooks(books: List<BookSummary>): List<BookSummary> =
    books.sortedWith(
        compareBy<BookSummary>(
            { it.seriesIndex != null },
            { it.seriesIndex ?: 0.0 },
            { it.title.lowercase(Locale.ROOT) },
            { it.id },
        ),
    )

internal data class BookSeriesGroup(
    val key: String,
    val seriesName: String,
    val books: List<BookSummary>,
    val coverBook: BookSummary,
    val hasEbook: Boolean,
    val hasAudiobook: Boolean,
    val authors: List<String>,
    val narrators: List<String>,
    val progressStatus: String?,
    val latestProgressAt: Double,
    val resumeBook: BookSummary?,
)

internal fun summarizeSeriesGroup(key: String, members: List<BookSummary>): BookSeriesGroup {
    val sorted = sortSeriesBooks(members)
    val seriesName = sorted.firstNotNullOfOrNull {
        it.seriesName?.trim()?.takeIf(String::isNotEmpty)
    } ?: key
    val coverBook = sorted.firstOrNull { it.hasCover } ?: sorted.first()
    val authors = sorted.flatMap { it.authors }.map(String::trim).filter(String::isNotEmpty).distinct()
    val narrators = sorted.flatMap { it.narrators.orEmpty() }.map(String::trim).filter(String::isNotEmpty).distinct()
    val statuses = sorted.mapNotNull { it.progressStatus }.toSet()
    val progressStatus = when {
        sorted.any { it.progressStatus == "in_progress" } || ("finished" in statuses && "unread" in statuses) -> "in_progress"
        sorted.isNotEmpty() && sorted.all { it.progressStatus == "finished" } -> "finished"
        else -> "unread"
    }
    val latestProgressAt = sorted.maxOfOrNull { it.latestProgressTimestamp() } ?: 0.0
    val resumeBook = sorted
        .filter { it.resumeKind != null }
        .maxByOrNull { it.latestProgressTimestamp() }
        ?: sorted.firstOrNull { it.progressStatus == "in_progress" }
    return BookSeriesGroup(
        key = key,
        seriesName = seriesName,
        books = sorted,
        coverBook = coverBook,
        hasEbook = sorted.any { it.hasEbook },
        hasAudiobook = sorted.any { it.hasAudiobook },
        authors = authors,
        narrators = narrators,
        progressStatus = progressStatus,
        latestProgressAt = latestProgressAt,
        resumeBook = resumeBook,
    )
}

internal sealed interface ShelfGridEntry {
    data class Series(val group: BookSeriesGroup) : ShelfGridEntry
    data class Book(val book: BookSummary) : ShelfGridEntry
}

internal fun extractSeriesOptions(books: List<BookSummary>, libraryFilter: String?): List<BookSeriesGroup> {
    val scoped = if (libraryFilter == null) books else books.filter { it.libraryId == libraryFilter }
    val byKey = linkedMapOf<String, MutableList<BookSummary>>()
    scoped.forEach { book ->
        val key = normalizeSeriesKey(book.seriesName) ?: return@forEach
        byKey.getOrPut(key) { mutableListOf() }.add(book)
    }
    return byKey
        .map { (key, members) -> summarizeSeriesGroup(key, members) }
        .sortedWith(
            compareBy<BookSeriesGroup>(
                { it.latestProgressAt <= 0.0 },
                { -it.latestProgressAt },
                { it.seriesName.lowercase(Locale.ROOT) },
            ),
        )
}

internal fun buildBookshelfEntries(
    visible: List<BookSummary>,
    groupBySeries: Boolean,
    seriesFilterKey: String?,
): List<ShelfGridEntry> {
    if (seriesFilterKey != null) {
        return sortSeriesBooks(visible.filter { normalizeSeriesKey(it.seriesName) == seriesFilterKey })
            .map(ShelfGridEntry::Book)
    }
    if (!groupBySeries) {
        return visible.map(ShelfGridEntry::Book)
    }
    val grouped = linkedMapOf<String, MutableList<BookSummary>>()
    visible.forEach { book ->
        val key = normalizeSeriesKey(book.seriesName) ?: return@forEach
        grouped.getOrPut(key) { mutableListOf() }.add(book)
    }
    val emittedGroups = hashSetOf<String>()
    val entries = mutableListOf<ShelfGridEntry>()
    visible.forEach { book ->
        val key = normalizeSeriesKey(book.seriesName)
        val members = key?.let { grouped[it] }
        if (key != null && members != null && members.size >= 2) {
            if (emittedGroups.add(key)) {
                entries.add(ShelfGridEntry.Series(summarizeSeriesGroup(key, members)))
            }
        } else {
            entries.add(ShelfGridEntry.Book(book))
        }
    }
    return entries
}

internal fun selectNextSeriesAudiobook(current: BookSummary, candidates: List<BookSummary>): BookSummary? {
    val seriesKey = normalizeSeriesKey(current.seriesName) ?: return null
    val currentIndex = current.seriesIndex ?: return null
    val currentNarrators = normalizedNarratorKey(current.narrators)
    var minIndex = Double.POSITIVE_INFINITY
    var nextBook: BookSummary? = null
    var tied = false
    for (candidate in candidates) {
        val index = candidate.seriesIndex ?: continue
        val candidateSeries = normalizeSeriesKey(candidate.seriesName) ?: continue
        if (
            candidate.id == current.id ||
            candidate.libraryId != current.libraryId ||
            !candidate.hasAudiobook ||
            candidateSeries != seriesKey ||
            index <= currentIndex ||
            normalizedNarratorKey(candidate.narrators) != currentNarrators
        ) {
            continue
        }
        if (index < minIndex) {
            minIndex = index
            nextBook = candidate
            tied = false
        } else if (index == minIndex) {
            tied = true
        }
    }
    return if (tied) null else nextBook
}
