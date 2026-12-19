package com.wildstring.app.ui

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.wildstring.app.R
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

internal enum class Nib(val label: Int, val rgb: Int, val thickness: Float) {
    Ballpoint(R.string.pdf_ballpoint, 0x2455AB, 2.5f),
    Fountain(R.string.pdf_fountain, 0x292824, 4f),
    Fineliner(R.string.pdf_fineliner, 0xBE372B, 1.5f),
    Marker(R.string.pdf_marker, 0xFFB400, 16f),
}

internal data class PdfBrush(
    @SerializedName("nib") val kind: String,
    @SerializedName("rgb") val color: Int,
    @SerializedName("width") val width: Float,
    @SerializedName("opacity") val opacity: Int,
    @SerializedName("pressure") val pressure: Boolean,
    @SerializedName("response") val response: Int,
    @SerializedName("smooth") val smoothing: Int,
    @SerializedName("pinned") val pinned: Boolean,
) {
    val nib get() = Nib.valueOf(kind)
    val tool get() = if (nib == Nib.Marker) "marker" else "pen"

    fun pointWidth(force: Float): Float {
        val strength = (force.coerceIn(0f, 1f) - .5f) * response / 50f
        return (width * (1f + strength)).coerceIn(.1f, 40f)
    }

    companion object {
        fun create(nib: Nib) = PdfBrush(nib.name, nib.rgb, nib.thickness,
            if (nib == Nib.Marker) 42 else 100, nib == Nib.Fountain, 75,
            when (nib) { Nib.Fineliner -> 55; Nib.Fountain -> 30; else -> 0 }, true)
    }
}

internal class PdfPens(private val store: SharedPreferences) {
    private val gson = Gson()
    private fun initial(nib: Nib): PdfBrush {
        val b = PdfBrush.create(nib)
        if (nib != Nib.Ballpoint && nib != Nib.Marker) return b
        return b.copy(color = store.getInt("${b.tool}.rgb", b.color), width = store.getFloat("${b.tool}.width", b.width))
    }

    val brushes = (store.getString("brushes", null)?.let {
        gson.fromJson(it, Array<PdfBrush>::class.java).toList()
    } ?: Nib.entries.map(::initial)).toMutableStateList()
    var selected by mutableIntStateOf(store.getInt("selected", 0))
        private set
    var erasing by mutableStateOf(false)
    var partial by mutableStateOf(store.getBoolean("partial", false))
        private set
    var library by mutableStateOf(false)
    val current get() = brushes[selected]
    val tool get() = if (erasing) "eraser" else current.tool
    val pinned get() = brushes.indices.filter { brushes[it].pinned }

    fun choose(index: Int) {
        erasing = false
        selected = index
        store.edit { putInt("selected", selected) }
    }

    fun saveBox() {
        store.edit {
            putString("brushes", gson.toJson(brushes.toList()))
            putInt("selected", selected)
        }
    }

    fun add(brush: PdfBrush) {
        brushes.add(brush.copy(pinned = pinned.size < 5))
        selected = brushes.lastIndex
        erasing = false
        saveBox()
    }

    fun remove(index: Int) {
        if (brushes.size == 1) return
        brushes.removeAt(index)
        if (index < selected || selected > brushes.lastIndex) selected--
        saveBox()
    }

    fun moveUp(index: Int) {
        brushes.add(index - 1, brushes.removeAt(index))
        if (selected == index) selected-- else if (selected == index - 1) selected++
        saveBox()
    }

    fun eraseParts(value: Boolean) {
        partial = value
        store.edit { putBoolean("partial", value) }
    }

    var cacheMode by mutableStateOf(store.getString("cacheMode", "auto")!!)
        private set
    var cacheMb by mutableIntStateOf(store.getInt("cacheMb", 256))
        private set
    fun cache(mode: String = cacheMode, mb: Int = cacheMb) {
        cacheMode = mode
        cacheMb = mb
        store.edit { putString("cacheMode", mode); putInt("cacheMb", mb) }
    }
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
    var y by mutableFloatStateOf(.14f)

    fun configure(
        brush: PdfBrush = current, trigger: MarkerMode = mode, text: Boolean = snapText,
        delay: Int = delayMs,
    ) {
        if (brush != current) {
            brushes[selected] = brush
            saveBox()
        }
        mode = trigger
        snapText = text
        delayMs = delay
        store.edit {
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
