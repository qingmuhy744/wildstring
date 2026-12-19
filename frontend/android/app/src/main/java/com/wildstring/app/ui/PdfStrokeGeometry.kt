package com.wildstring.app.ui

import com.wildstring.app.data.PdfStroke
import kotlin.math.sqrt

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
