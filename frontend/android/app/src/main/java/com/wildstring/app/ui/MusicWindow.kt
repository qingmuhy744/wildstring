package com.wildstring.app.ui

import com.wildstring.app.data.CatalogWindow
import com.wildstring.app.data.Track
import com.wildstring.app.playback.MUSIC_QUEUE_LIMIT
import kotlin.math.abs

/** Resolve a physical ID against the current folded row, including after a queue page reload. */
internal fun Track.activeEdition(editions: Map<String, String>): Track {
    val selected = editions[id] ?: return this
    return alternates.firstOrNull { it.id == selected } ?: this
}

/** Keep folded rows used by playback and the visible edition used by actions in sync. */
internal fun MusicState.withCatalogTracks(value: CatalogWindow, favorite: (String) -> Boolean?): MusicState {
    fun update(track: Track): Track {
        val loved = favorite(track.id) ?: track.loved
        if (track.alternates.isEmpty() && loved == track.loved) return track
        return track.copy(loved = loved, alternates = track.alternates.map(::update))
    }
    val pages = value.pages.toSortedMap().mapValues { (_, page) ->
        page.copy(tracks = page.tracks.map(::update), addedTracks = page.addedTracks?.map(::update))
    }
    return copy(
        window = CatalogWindow(pages),
        tracks = pages.values.flatMap { page -> page.tracks.map { it.activeEdition(albumEditions) } },
        addedTracks = pages.values.flatMap { it.addedTracks.orEmpty() },
    )
}

/** Keep some history in the direction we came from, using all spare slots at either end. */
internal fun musicWindow(total: Int, index: Int, capacity: Int = MUSIC_QUEUE_LIMIT, backward: Boolean = false): IntRange {
    val size = minOf(total, capacity)
    val history = size / 4
    val start = (index - if (backward) size - history - 1 else history).coerceIn(0, total - size)
    return start until start + size
}

internal fun musicQueueRemovals(queue: List<QueueRow>, current: Int, automatic: Set<String>, count: Int): List<Int>? {
    val excess = queue.size + count - MUSIC_QUEUE_LIMIT
    if (excess <= 0) return emptyList()
    return queue.indices.filter { it != current && queue[it].entryId in automatic }
        .sortedWith(compareByDescending<Int> { abs(it - current) }.thenByDescending { it })
        .take(excess).takeIf { it.size == excess }
}
