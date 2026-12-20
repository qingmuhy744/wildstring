package com.wildstring.app.ui

/** A miss stays ordinary ink. Only count full passes between opposite outer quarters. */
internal fun scratchEraseIndices(
    strokeTools: List<String>,
    sampleGroups: List<List<InkSample>>,
    scribble: List<InkSample>,
    aspect: Float,
): Set<Int>? {
    if (sampleGroups.isEmpty() || scribble.size < 5) return null
    val left = scribble.minOf { it.x }
    val right = scribble.maxOf { it.x }
    val top = scribble.minOf { it.y }
    val bottom = scribble.maxOf { it.y }
    val width = right - left
    if (width < .025f || (bottom - top) * aspect > width * .5f) return null

    var side = 0
    var passes = 0
    for (p in scribble) {
        val next = when {
            p.x <= left + width * .25f -> -1
            p.x >= right - width * .25f -> 1
            else -> continue
        }
        if (side != 0 && next != side) passes++
        side = next
    }
    if (passes < 4) return null

    // Keep long annotations and strokes extending well beyond the scratched word.
    val margin = minOf(width * .5f, .05f) / aspect
    val hits = sampleGroups.indices.filterTo(mutableSetOf()) { index ->
        if (strokeTools[index] != "pen") return@filterTo false
        val path = sampleGroups[index]
        if (path.isEmpty()) return@filterTo false
        if (path.any { s ->
                s.x < left - width * .2f || s.x > right + width * .2f ||
                    s.y < top - margin || s.y > bottom + margin
            }
        ) return@filterTo false
        if (path.maxOf { it.x } - path.minOf { it.x } > .1f ||
            (path.maxOf { it.y } - path.minOf { it.y }) * aspect > .1f
        ) return@filterTo false

        var previous = path.first()
        path.any { current ->
            val hit = (1..scribble.lastIndex).any { i ->
                crosses(previous, current, scribble[i - 1], scribble[i])
            }
            previous = current
            hit
        }
    }
    return hits.takeIf { it.isNotEmpty() }
}

private fun crosses(a: InkSample, b: InkSample, c: InkSample, d: InkSample): Boolean {
    if (maxOf(a.x, b.x) < minOf(c.x, d.x) || maxOf(c.x, d.x) < minOf(a.x, b.x)) return false
    if (maxOf(a.y, b.y) < minOf(c.y, d.y) || maxOf(c.y, d.y) < minOf(a.y, b.y)) return false
    fun side(p: InkSample, q: InkSample, r: InkSample): Float {
        val cross1 = (q.x - p.x) * (r.y - p.y)
        val cross2 = (q.y - p.y) * (r.x - p.x)
        return cross1 - cross2
    }
    return side(a, b, c) * side(a, b, d) <= 0f && side(c, d, a) * side(c, d, b) <= 0f
}
