package com.wildstring.app.ui

import com.wildstring.app.data.PdfStroke
import kotlin.math.sqrt
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/** Split at eraser-circle intersections, including the middle of a two-point straight highlight. */
internal fun PdfStroke.cut(x: Float, y: Float, radius: Float, w: Float, h: Float): List<PdfStroke> {
    val fragments = mutableListOf<PdfStroke>()
    val part = mutableListOf<List<Float>>()
    val sizes = widths?.let { mutableListOf<Float>() }
    fun finish() {
        if (part.isNotEmpty()) fragments.add(copy(points = part.toList(), widths = sizes?.toList()))
        part.clear()
        sizes?.clear()
    }
    fun add(i: Int) {
        part.add(points[i])
        sizes?.add(checkNotNull(widths)[i])
    }
    fun boundary(i: Int, t: Float) {
        val a = points[i - 1]
        val b = points[i]
        part.add(List(2) { a[it] + (b[it] - a[it]) * t })
        if (widths != null) sizes?.add(widths[i - 1] + (widths[i] - widths[i - 1]) * t)
    }
    var px = points.first()[0] * w - x
    var py = points.first()[1] * h - y
    val r2 = radius * radius
    if (px * px + py * py >= r2) add(0)
    var changed = part.isEmpty()
    for (i in 1..points.lastIndex) {
        val nx = points[i][0] * w - x
        val ny = points[i][1] * h - y
        val dx = nx - px
        val dy = ny - py
        val length2 = dx * dx + dy * dy
        val dot = px * dx + py * dy
        val discriminant = dot * dot - length2 * (px * px + py * py - r2)
        if (discriminant > 0f && length2 > 0f) {
            val root = sqrt(discriminant)
            val enter = (-dot - root) / length2
            val leave = (-dot + root) / length2
            if (enter < 1f && leave > 0f) {
                changed = true
                if (enter > 0f) boundary(i, enter)
                finish()
                if (leave < 1f) boundary(i, leave)
            }
        }
        if (nx * nx + ny * ny >= r2) add(i)
        px = nx
        py = ny
    }
    if (!changed) return listOf(this)
    finish()
    return fragments
}

/** A selection owns whole strokes on one page, including lines whose endpoints lie outside. */
internal class InkSelection(val indices: Set<Int>, strokes: List<PdfStroke>) {
    val bounds: Rect
    init {
        var left = 1f
        var right = 0f
        var top = 1f
        var bottom = 0f
        indices.forEach { id ->
            for ((x, y) in strokes[id].points) {
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
            }
        }
        bounds = Rect(left, top, right, bottom)
    }

    fun clamp(delta: Offset) = Offset(delta.x.coerceIn(-bounds.left, 1f - bounds.right),
        delta.y.coerceIn(-bounds.top, 1f - bounds.bottom))

    fun translated(strokes: List<PdfStroke>, delta: Offset, duplicate: Boolean = false): List<PdfStroke> {
        val by = clamp(delta)
        fun shifted(stroke: PdfStroke) = stroke.copy(points = stroke.points.map { (x, y) ->
            listOf((x + by.x).coerceIn(0f, 1f), (y + by.y).coerceIn(0f, 1f))
        })
        return if (duplicate) strokes + indices.sorted().map { shifted(strokes[it]) }
        else strokes.mapIndexed { i, stroke -> if (i in indices) shifted(stroke) else stroke }
    }
}

internal fun selectInk(strokes: List<PdfStroke>, polygon: List<Offset>): InkSelection? {
    if (polygon.size < 3) return null
    val box = Rect(polygon.minOf { it.x }, polygon.minOf { it.y }, polygon.maxOf { it.x }, polygon.maxOf { it.y })
    if (box.isEmpty) return null
    fun side(a: Offset, b: Offset, c: Offset) =
        (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)
    fun hit(p: Offset, q: Offset): Boolean {
        if (maxOf(p.x, q.x) < box.left || minOf(p.x, q.x) > box.right ||
            maxOf(p.y, q.y) < box.top || minOf(p.y, q.y) > box.bottom) return false
        var inside = false
        var a = polygon.last()
        for (b in polygon) {
            if ((a.y > q.y) != (b.y > q.y) && q.x < a.x + (q.y - a.y) * (b.x - a.x) / (b.y - a.y)) inside = !inside
            if (maxOf(p.x, q.x) >= minOf(a.x, b.x) && minOf(p.x, q.x) <= maxOf(a.x, b.x) &&
                maxOf(p.y, q.y) >= minOf(a.y, b.y) && minOf(p.y, q.y) <= maxOf(a.y, b.y) &&
                side(a, b, p) * side(a, b, q) <= 0f && side(p, q, a) * side(p, q, b) <= 0f) return true
            a = b
        }
        return inside
    }
    val ids = strokes.indices.filterTo(mutableSetOf()) { index ->
        var previous: Offset? = null
        strokes[index].points.any { (x, y) ->
            val next = Offset(x, y)
            val found = hit(previous ?: next, next)
            previous = next
            found
        }
    }
    return if (ids.isEmpty()) null else InkSelection(ids, strokes)
}
