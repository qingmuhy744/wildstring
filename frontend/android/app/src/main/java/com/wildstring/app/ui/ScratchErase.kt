package com.wildstring.app.ui

import com.wildstring.app.data.PdfStroke

/** A miss stays ordinary ink. Only count full passes between opposite outer quarters. */
internal fun scratchErase(
    strokes: List<PdfStroke>,
    points: List<List<Float>>,
    aspect: Float,
): List<PdfStroke>? {
    if (strokes.isEmpty() || points.size < 5) return null
    val left = points.minOf { it[0] }
    val right = points.maxOf { it[0] }
    val top = points.minOf { it[1] }
    val bottom = points.maxOf { it[1] }
    val width = right - left
    if (width < .025f || (bottom - top) * aspect > width * .5f) return null

    var side = 0
    var passes = 0
    for ((x) in points) {
        val next = when {
            x <= left + width * .25f -> -1
            x >= right - width * .25f -> 1
            else -> continue
        }
        if (side != 0 && side != next) passes++
        side = next
    }
    if (passes < 4) return null

    // Keep long annotations and strokes extending well beyond the scratched word.
    val margin = minOf(width * .5f, .05f) / aspect
    val remaining = strokes.filterNot { stroke ->
        if (stroke.tool != "pen") return@filterNot false
        val path = stroke.points
        if (path.any { (x, y) -> x < left - width * .2f || x > right + width * .2f ||
                y < top - margin || y > bottom + margin }) return@filterNot false
        if (path.maxOf { it[0] } - path.minOf { it[0] } > .1f ||
            (path.maxOf { it[1] } - path.minOf { it[1] }) * aspect > .1f) return@filterNot false

        var previous = path.first()
        path.any { current ->
            val hit = (1..points.lastIndex).any { i ->
                crosses(previous, current, points[i - 1], points[i])
            }
            previous = current
            hit
        }
    }
    return remaining.takeIf { it.size < strokes.size }
}

private fun crosses(a: List<Float>, b: List<Float>, c: List<Float>, d: List<Float>): Boolean {
    for (i in 0..1) {
        if (maxOf(a[i], b[i]) < minOf(c[i], d[i]) || maxOf(c[i], d[i]) < minOf(a[i], b[i])) return false
    }
    fun side(p: List<Float>, q: List<Float>, r: List<Float>) =
        (q[0] - p[0]) * (r[1] - p[1]) - (q[1] - p[1]) * (r[0] - p[0])
    return side(a, b, c) * side(a, b, d) <= 0f && side(c, d, a) * side(c, d, b) <= 0f
}
