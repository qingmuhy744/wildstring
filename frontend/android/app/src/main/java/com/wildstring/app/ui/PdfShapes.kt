package com.wildstring.app.ui

import kotlin.math.*

/** Match a deliberately held stroke in page units. Ambiguous strokes stay freehand. */
internal fun tidyStroke(points: List<List<Float>>, aspect: Float): List<List<Float>>? {
    if (points.size < 2) return null
    val (x, y) = points.first()
    val (endX, endY) = points.last()
    val dx = endX - x
    val dy = (endY - y) * aspect
    val span = hypot(dx, dy)
    if (span > .025f && points.all { abs((it[0] - x) * dy - (it[1] - y) * aspect * dx) < .085f * span * span }) {
        val end = when {
            abs(dy) < .12f * span -> listOf(endX, y)
            abs(dx) < .12f * span -> listOf(x, endY)
            else -> points.last()
        }
        return listOf(points.first(), end)
    }
    val left = points.minOf { it[0] }
    val right = points.maxOf { it[0] }
    val top = points.minOf { it[1] }
    val bottom = points.maxOf { it[1] }
    val w = right - left
    val h = bottom - top
    if (min(w, h * aspect) < .02f) return null
    if (span > .25f * max(w, h * aspect)) {
        // An arrow goes out to the tip, back along a wing and through the tip to the other wing.
        val tipIndex = points.indices.maxBy { hypot(points[it][0] - x, (points[it][1] - y) * aspect) }
        if (tipIndex !in 1..points.size - 4) return null
        val tip = points[tipIndex]
        val vx = tip[0] - x
        val vy = (tip[1] - y) * aspect
        val d = vx * vx + vy * vy
        if ((0..tipIndex).any { abs((points[it][0] - x) * vy - (points[it][1] - y) * aspect * vx) > d * .08f }) return null
        val wings = points.drop(tipIndex + 1)
        if (wings.any { hypot(it[0] - tip[0], (it[1] - tip[1]) * aspect) > sqrt(d) * .45f }) return null
        val offsets = wings.map { ((it[0] - x) * vy - (it[1] - y) * aspect * vx) / d }
        if (offsets.min() > -.055f || offsets.max() < .055f) return null
        fun wing(k: Float) = listOf((tip[0] - .2f * vx + k * vy).coerceIn(0f, 1f),
            (tip[1] - (.2f * vy + k * vx) / aspect).coerceIn(0f, 1f))
        return listOf(points.first(), tip, wing(.1f), tip, wing(-.1f))
    }
    val corners = listOf(listOf(left, top), listOf(right, top), listOf(right, bottom), listOf(left, bottom))
    if (corners.all { c -> points.any { abs(it[0] - c[0]) < w * .1f && abs(it[1] - c[1]) < h * .1f } } &&
        points.all { min(abs(it[0] - left), abs(it[0] - right)) < w * .14f ||
            min(abs(it[1] - top), abs(it[1] - bottom)) < h * .14f }) return corners + listOf(corners.first())
    if (points.size < 8 || points.any {
        abs(hypot((it[0] - left) / w - .5f, (it[1] - top) / h - .5f) - .5f) > .09f
    }) return null
    return (0..64).map {
        val angle = (it % 64) * PI / 32
        listOf(left + w * (.5f + .5f * cos(angle).toFloat()), top + h * (.5f + .5f * sin(angle).toFloat()))
    }
}
