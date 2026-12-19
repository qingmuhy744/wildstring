package com.wildstring.app.ui

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.core.content.edit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal enum class PageTurn { Both, Tap, Swipe }

internal data class PdfGestures(
    val turn: PageTurn = PageTurn.Both,
    val edgePercent: Int = 22,
    val swipeDp: Int = 56,
    val zoomPercent: Int = 5,
    val linePercent: Int = 80,
) {
    fun tap(fraction: Float): Int? {
        val edge = edgePercent / 100f
        return when {
            fraction in edge..(1f - edge) -> 0
            turn == PageTurn.Swipe -> null
            fraction < edge -> -1
            else -> 1
        }
    }

    fun swipe(dx: Float, dy: Float, canPan: Boolean): Int? {
        if (turn == PageTurn.Tap || canPan || abs(dx) < swipeDp || abs(dx) < abs(dy) * 1.5f) return null
        return if (dx < 0) 1 else -1
    }

    fun snap(zoom: Float, widthZoom: Float): Float? {
        if (zoomPercent == 0) return null
        val target = if (abs(zoom / widthZoom - 1f) < abs(zoom - 1f)) widthZoom else 1f
        val margin = zoomPercent / 100f
        return target.takeIf { zoom in (target * (1f - margin))..(target * (1f + margin)) }
    }
}

internal enum class MarkerMode { Hold, Auto, Free }

internal data class PdfBrush(val tool: String, val color: Int, val width: Float)

internal class PdfPens(private val store: SharedPreferences) {
    private fun brush(tool: String, rgb: Int, width: Float) = PdfBrush(
        tool, store.getInt("$tool.rgb", rgb), store.getFloat("$tool.width", width),
    )
    private var pen by mutableStateOf(brush("pen", 0x2455AB, 2.5f))
    private var marker by mutableStateOf(brush("marker", 0xFFB400, 16f))
    var tool by mutableStateOf("pen")
    val current get() = if (tool == "marker") marker else pen
    var mode by mutableStateOf(MarkerMode.valueOf(store.getString("mode", null) ?: MarkerMode.Hold.name))
        private set
    var snapText by mutableStateOf(store.getBoolean("snapText", true))
        private set
    var delayMs by mutableIntStateOf(store.getInt("delayMs", 350))
        private set
    var gestures by mutableStateOf(PdfGestures().let {
        PdfGestures(
            PageTurn.valueOf(store.getString("turn", null) ?: it.turn.name),
            store.getInt("edge", it.edgePercent), store.getInt("swipe", it.swipeDp),
            store.getInt("zoom", it.zoomPercent), store.getInt("line", it.linePercent),
        )
    })
        private set

    fun update(value: PdfGestures) {
        gestures = value
        store.edit {
            putString("turn", value.turn.name)
            putInt("edge", value.edgePercent)
            putInt("swipe", value.swipeDp)
            putInt("zoom", value.zoomPercent)
            putInt("line", value.linePercent)
        }
    }
    var collapsed by mutableStateOf(false)
    var settings by mutableStateOf(false)
    var x by mutableFloatStateOf(0f)
    var y by mutableFloatStateOf(.5f)

    fun configure(
        brush: PdfBrush = current, trigger: MarkerMode = mode, text: Boolean = snapText,
        delay: Int = delayMs,
    ) {
        if (brush.tool == "marker") marker = brush else pen = brush
        mode = trigger
        snapText = text
        delayMs = delay
        store.edit {
            putInt("${brush.tool}.rgb", brush.color)
            putFloat("${brush.tool}.width", brush.width)
            putString("mode", mode.name)
            putBoolean("snapText", snapText)
            putInt("delayMs", delayMs)
        }
    }
}

/** Use horizontal overlap and starting height only. Never extend the user's selection sideways. */
internal fun markerHeight(start: Float, end: Float, y: Float, lines: List<List<Float>>, radius: Float): Float {
    val from = min(start, end)
    val to = max(start, end)
    var nearest = Float.MAX_VALUE
    var result = y
    for ((left, top, right, bottom) in lines) {
        val height = bottom - top
        val center = (top + bottom) / 2
        val distance = abs(y - center)
        if (height > .06f || distance >= nearest || distance > height * radius) continue
        if (min(right, to) - max(left, from) < (to - from) * .5f) continue
        result = center
        nearest = distance
    }
    return result
}
