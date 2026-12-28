package com.wildstring.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.sqrt

/** Split normalized [InkSample] stroke at eraser-circle intersections. */
internal fun List<InkSample>.cut(
    x: Float,
    y: Float,
    radius: Float,
    w: Float,
    h: Float,
): List<List<InkSample>> {
    if (isEmpty()) return emptyList()
    val fragments = mutableListOf<List<InkSample>>()
    val part = mutableListOf<InkSample>()
    fun finish() {
        if (part.isNotEmpty()) fragments.add(part.toList())
        part.clear()
    }
    fun boundary(i: Int, t: Float) {
        val a = this[i - 1]
        val b = this[i]
        part.add(
            InkSample(
                x = a.x + (b.x - a.x) * t,
                y = a.y + (b.y - a.y) * t,
                timeMs = a.timeMs + ((b.timeMs - a.timeMs) * t).toLong(),
                pressure = a.pressure + (b.pressure - a.pressure) * t,
            )
        )
    }
    var px = first().x * w - x
    var py = first().y * h - y
    val r2 = radius * radius
    if (px * px + py * py >= r2) part.add(first())
    var changed = part.isEmpty()
    for (i in 1..lastIndex) {
        val nx = this[i].x * w - x
        val ny = this[i].y * h - y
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
        if (nx * nx + ny * ny >= r2) part.add(this[i])
        px = nx
        py = ny
    }
    if (!changed) return listOf(this)
    finish()
    return fragments
}

/** A selection owns whole strokes on one page, including lines whose endpoints lie outside. */
internal class InkSelection(val indices: Set<Int>, sampleGroups: List<List<InkSample>>) {
    val bounds: Rect

    init {
        var left = 1f
        var right = 0f
        var top = 1f
        var bottom = 0f
        indices.forEach { id ->
            for (p in sampleGroups[id]) {
                left = minOf(left, p.x)
                right = maxOf(right, p.x)
                top = minOf(top, p.y)
                bottom = maxOf(bottom, p.y)
            }
        }
        bounds = if (left <= right && top <= bottom) Rect(left, top, right, bottom) else Rect.Zero
    }

    fun clamp(delta: Offset) = Offset(
        delta.x.coerceIn(-bounds.left, 1f - bounds.right),
        delta.y.coerceIn(-bounds.top, 1f - bounds.bottom),
    )

    fun translateSamples(groups: List<List<InkSample>>, delta: Offset): Map<Int, List<InkSample>> {
        val by = clamp(delta)
        return indices.associateWith { id ->
            groups[id].map { s ->
                s.copy(x = (s.x + by.x).coerceIn(0f, 1f), y = (s.y + by.y).coerceIn(0f, 1f))
            }
        }
    }
}

internal fun selectInk(sampleGroups: List<List<InkSample>>, polygon: List<Offset>): InkSelection? {
    if (polygon.size < 3) return null
    val box = Rect(
        polygon.minOf { it.x },
        polygon.minOf { it.y },
        polygon.maxOf { it.x },
        polygon.maxOf { it.y },
    )
    if (box.isEmpty) return null
    fun side(a: Offset, b: Offset, c: Offset) =
        ((b.x - a.x) * (c.y - a.y)) - ((b.y - a.y) * (c.x - a.x))
    fun hit(p: Offset, q: Offset): Boolean {
        if (maxOf(p.x, q.x) < box.left || minOf(p.x, q.x) > box.right ||
            maxOf(p.y, q.y) < box.top || minOf(p.y, q.y) > box.bottom
        ) return false
        var inside = false
        var a = polygon.last()
        for (b in polygon) {
            val aAbove = a.y > q.y
            val bAbove = b.y > q.y
            if (aAbove != bAbove && q.x < a.x + (((q.y - a.y) * (b.x - a.x)) / (b.y - a.y))) {
                inside = !inside
            }
            if (maxOf(p.x, q.x) >= minOf(a.x, b.x) && minOf(p.x, q.x) <= maxOf(a.x, b.x) &&
                maxOf(p.y, q.y) >= minOf(a.y, b.y) && minOf(p.y, q.y) <= maxOf(a.y, b.y) &&
                side(a, b, p) * side(a, b, q) <= 0f && side(p, q, a) * side(p, q, b) <= 0f
            ) return true
            a = b
        }
        return inside
    }
    val ids = sampleGroups.indices.filterTo(mutableSetOf()) { index ->
        var previous: Offset? = null
        sampleGroups[index].any { s ->
            val next = Offset(s.x, s.y)
            val found = hit(previous ?: next, next)
            previous = next
            found
        }
    }
    return ids.takeIf { it.isNotEmpty() }?.let { InkSelection(it, sampleGroups) }
}

internal fun List<InkSample>.touchesEraser(
    pageX: Float, pageY: Float, radius: Float, width: Float, height: Float,
): Boolean {
    if (isEmpty()) return false
    var last = first()
    return any { point ->
        val dx = (point.x - last.x) * width
        val dy = (point.y - last.y) * height
        val ax = pageX - (last.x * width)
        val ay = pageY - (last.y * height)
        last = point
        val squaredLength = (dx * dx) + (dy * dy)
        val projection = (ax * dx) + (ay * dy)
        val t = (projection / squaredLength.coerceAtLeast(.01f)).coerceIn(0f, 1f)
        kotlin.math.hypot(ax - (t * dx), ay - (t * dy)) <= radius
    }
}
