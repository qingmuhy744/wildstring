package com.wildstring.app.data

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val separators = Regex("""[\s\p{P}\p{Z}]+""")
private fun chapterKey(title: String?) =
    Normalizer.normalize(title.orEmpty(), Normalizer.Form.NFKC).lowercase().replace(separators, "")

internal fun BookCarrierProgress.canAlignTo(target: BookCarrierProgress?): Boolean =
    target == null || updatedAt > target.updatedAt &&
        (abs(overallRatio - target.overallRatio) >= 0.03 || chapterKey(chapterTitle) != chapterKey(target.chapterTitle))

internal val BookCarrierProgress.percent: Int get() = (overallRatio * 100).roundToInt()
internal fun BookCarrierProgress.location(listening: Boolean): String {
    val title = chapterTitle?.takeIf { it.isNotBlank() } ?: return "$percent%"
    return if (listening) "$title · ${formatTime(chapterPositionMs)}" else title
}

internal enum class ChapterMatch { Title, Index, Ratio }

internal data class BookAlignment(val index: Int, val match: ChapterMatch, val offset: Long = 0L)

private inline fun <T> List<T>.matchChapter(
    source: BookCarrierProgress,
    sourceIndex: Int?,
    title: (T) -> String,
    index: (T) -> Int,
): BookAlignment? {
    val key = chapterKey(source.chapterTitle)
    if (key.isNotEmpty()) {
        firstOrNull { chapterKey(title(it)) == key }?.let { return BookAlignment(index(it), ChapterMatch.Title) }
    }
    return firstOrNull { index(it) == sourceIndex }?.let { BookAlignment(index(it), ChapterMatch.Index) }
}

internal fun List<BookAudioChapter>.alignListening(source: BookCarrierProgress): BookAlignment? {
    val visible = filterNot { it.hidden }
    visible.matchChapter(source, source.spineIndex, { it.title }, { it.index })?.let { return it }
    val last = lastOrNull() ?: return null
    val position = (source.overallRatio * (last.startBookMs + last.resolvedDurationMs)).roundToLong()
    val chapter = visible.lastOrNull { it.startBookMs <= position } ?: visible.firstOrNull() ?: return null
    return BookAlignment(chapter.index, ChapterMatch.Ratio, (position - chapter.startBookMs).coerceIn(0, chapter.resolvedDurationMs))
}

internal fun BookManifest.alignReading(source: BookCarrierProgress): BookAlignment? {
    val order = readingOrder().toSet()
    val readable = chapters.filter { it.index in order }
    readable.matchChapter(source, source.chapterIndex, { it.title }, { it.index })?.let { return it }
    if (totalChars == 0) return null
    val position = (source.overallRatio * totalChars).toLong()
    val chapter = readable.lastOrNull { it.startGlobalChar <= position } ?: readable.firstOrNull() ?: return null
    return BookAlignment(chapter.index, ChapterMatch.Ratio, (position - chapter.startGlobalChar).coerceAtLeast(0))
}

// The server uses Unicode code points, including when one character takes two UTF-16 units.
internal fun List<BookBlock>.readingOffset(offset: Long): Pair<Int, Int> {
    var remaining = offset
    for (block in this) {
        val length = block.text.codePointCount(0, block.text.length)
        if (remaining <= length || block === last()) return block.index to minOf(length, remaining.toInt())
        remaining -= length
    }
    return 0 to 0
}
