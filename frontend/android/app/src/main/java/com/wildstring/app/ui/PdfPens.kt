package com.wildstring.app.ui

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.wildstring.app.R
import androidx.compose.runtime.*
import androidx.core.content.edit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.wildstring.app.ui.designsystem.PdfColors

internal enum class PageTurn { Both, Tap, Swipe }

internal data class PdfGestures(
    val turn: PageTurn = PageTurn.Both,
    val edgePercent: Int = 22,
    val swipeDp: Int = 56,
    val zoomPercent: Int = 5,
    val linePercent: Int = 80,
    val screens: Boolean = true,
    val doubleTap: Boolean = true,
    val hover: Boolean = false,
    val sideErase: Boolean = true,
    val prediction: Boolean = true,
    val scratch: Boolean = false,
    val autoRecognize: Boolean = true,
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

    fun screenTop(direction: Int, top: Float, page: Float, viewport: Float): Float? {
        if (!screens || page <= viewport + 1f) return null
        return (top - direction * viewport * .85f).coerceIn(viewport - page, 0f)
            .takeIf { (top - it) * direction > 1f }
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
    Ballpoint(R.string.pdf_ballpoint, PdfColors.blueInk, 2.5f),
    Fountain(R.string.pdf_fountain, PdfColors.blackInk, 4f),
    Fineliner(R.string.pdf_fineliner, PdfColors.redInk, 1.5f),
    Marker(R.string.pdf_marker, PdfColors.highlighter, 16f),
    Pencil(R.string.pdf_pencil, PdfColors.blackInk, 1.5f),
    Brush(R.string.pdf_brush, PdfColors.blackInk, 6f),
    Paint(R.string.pdf_paint, PdfColors.greenInk, 10f),
    Dashed(R.string.pdf_dashed, PdfColors.redInk, 2.5f),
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
    @SerializedName("name") val name: String? = null,
    @SerializedName("custom") val custom: Boolean = false,
    @SerializedName("shapes") val shapes: Boolean = false,
    @SerializedName("feel") val feel: String? = null,
) {
    val nib get() = Nib.valueOf(kind)
    val variable get() = pressure || nib == Nib.Pencil || nib == Nib.Dashed
    val tool get() = if (nib == Nib.Marker) "marker" else "pen"

    fun pointWidth(force: Float): Float {
        val strength = (force.coerceIn(0f, 1f) - .5f) * response / 50f
        return (width * (if (pressure) 1f + strength else 1f)).coerceIn(.1f, 40f)
    }

    companion object {
        fun create(nib: Nib) = PdfBrush(nib.name, nib.rgb, nib.thickness,
            when (nib) { Nib.Marker -> 42; Nib.Pencil -> 65; Nib.Paint -> 85; else -> 100 },
            nib == Nib.Fountain || nib == Nib.Brush, if (nib == Nib.Brush) 100 else 75,
            when (nib) { Nib.Fineliner -> 55; Nib.Fountain -> 30; Nib.Brush -> 45; else -> 0 },
            nib in setOf(Nib.Ballpoint, Nib.Fountain, Nib.Fineliner, Nib.Marker))
    }
}

internal const val PDF_ZOOM_DEFAULT = 1f
internal const val PDF_ZOOM_FIT_WIDTH = 0f
internal const val PDF_ZOOM_ACTUAL = -1f
private const val PDF_ZOOM_MAX = 10f
private const val PDF_ZOOM_DEFAULT_EPSILON = 0.005f
private const val PDF_ZOOM_MAX_ENTRIES = 200

internal fun normalizePdfZoom(value: Float): Float = when {
    !value.isFinite() -> PDF_ZOOM_DEFAULT
    value == PDF_ZOOM_FIT_WIDTH -> PDF_ZOOM_FIT_WIDTH
    value == PDF_ZOOM_ACTUAL -> PDF_ZOOM_ACTUAL
    value <= 0f || abs(value - PDF_ZOOM_DEFAULT) < PDF_ZOOM_DEFAULT_EPSILON -> PDF_ZOOM_DEFAULT
    else -> value.coerceIn(PDF_ZOOM_DEFAULT, PDF_ZOOM_MAX)
}

internal class PdfZoomMemory(raw: String? = null, private val maxEntries: Int = PDF_ZOOM_MAX_ENTRIES) {
    private val entries = LinkedHashMap<String, Float>()

    init {
        if (!raw.isNullOrBlank()) {
            runCatching {
                val obj = JsonParser.parseString(raw).asJsonObject
                for ((k, v) in obj.entrySet()) {
                    if (!v.isJsonPrimitive || !v.asJsonPrimitive.isNumber) continue
                    val normalized = normalizePdfZoom(v.asFloat)
                    if (normalized != PDF_ZOOM_DEFAULT) entries[k] = normalized
                }
            }
            trim()
        }
    }

    val isEmpty: Boolean get() = entries.isEmpty()

    fun get(scope: String, bookId: String, landscape: Boolean): Float =
        entries[key(scope, bookId, landscape)] ?: PDF_ZOOM_DEFAULT

    fun set(scope: String, bookId: String, landscape: Boolean, scale: Float): Boolean {
        val k = key(scope, bookId, landscape)
        val normalized = normalizePdfZoom(scale)
        if (normalized == PDF_ZOOM_DEFAULT) return entries.remove(k) != null
        if (entries[k] == normalized && entries.keys.lastOrNull() == k) return false
        entries.remove(k)
        entries[k] = normalized
        trim()
        return true
    }

    fun encode(): String {
        val obj = JsonObject()
        for ((k, v) in entries) obj.addProperty(k, v)
        return obj.toString()
    }

    private fun key(scope: String, bookId: String, landscape: Boolean): String =
        "$scope:$bookId:${if (landscape) "land" else "port"}"

    private fun trim() {
        val limit = maxEntries.coerceAtLeast(1)
        val iterator = entries.entries.iterator()
        while (entries.size > limit && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }
}

internal class PdfPens(private val store: SharedPreferences) {
    private val gson = Gson()
    private val bookZooms = PdfZoomMemory(store.getString("bookZooms", null))

    fun bookZoom(scope: String, bookId: String, landscape: Boolean): Float =
        bookZooms.get(scope, bookId, landscape)

    fun saveBookZoom(scope: String, bookId: String, landscape: Boolean, scale: Float) {
        if (!bookZooms.set(scope, bookId, landscape, scale)) return
        store.edit {
            if (bookZooms.isEmpty) remove("bookZooms")
            else putString("bookZooms", bookZooms.encode())
        }
    }
    private fun initial(nib: Nib): PdfBrush {
        val b = PdfBrush.create(nib)
        if (nib != Nib.Ballpoint && nib != Nib.Marker) return b
        return b.copy(color = store.getInt("${b.tool}.rgb", b.color), width = store.getFloat("${b.tool}.width", b.width))
    }

    // The original four pens could be duplicated without marking the copy.
    private fun loadBrushes(): List<PdfBrush> {
        val raw = store.getString("brushes", null) ?: return Nib.entries.map(::initial)
        val saved = gson.fromJson(raw, Array<PdfBrush>::class.java).toList()
        if (store.contains("presets")) return saved
        val seen = mutableSetOf<Nib>()
        return saved.map { it.copy(custom = !seen.add(it.nib)) } +
            Nib.entries.filterNot(seen::contains).map { PdfBrush.create(it).copy(pinned = false) }
    }

    var observed by mutableStateOf(emptySet<Int>())
    fun observe(label: Int) {
        if (label !in observed) observed = observed + label
    }
    val brushes = loadBrushes().toMutableStateList()
    var selected by mutableIntStateOf(store.getInt("selected", 0))
        private set
    var erasing by mutableStateOf(false)
    var selecting by mutableStateOf(false)
    var lasso by mutableStateOf(store.getBoolean("lasso", false))
    var showEraser by mutableStateOf(store.getBoolean("showEraser", true))
    var showSelection by mutableStateOf(store.getBoolean("showSelection", true))
    var partial by mutableStateOf(store.getBoolean("partial", false))
        private set
    var library by mutableStateOf(false)
    var undoReset by mutableStateOf<(() -> Unit)?>(null)
    val current get() = brushes[selected]
    val tool get() = when { selecting -> "select"; erasing -> "eraser"; else -> current.tool }
    val pinned get() = brushes.indices.filter { brushes[it].pinned }

    fun choose(index: Int) {
        erasing = false
        selecting = false
        selected = index
        store.edit { putInt("selected", selected) }
    }

    fun saveBox() {
        undoReset = null
        store.edit {
            putBoolean("presets", true)
            putString("brushes", gson.toJson(brushes.toList()))
            putInt("selected", selected)
            putBoolean("showEraser", showEraser)
            putBoolean("showSelection", showSelection)
            putBoolean("lasso", lasso)
        }
    }

    fun add(brush: PdfBrush) {
        brushes.add(brush.copy(pinned = true, custom = true))
        choose(brushes.lastIndex)
        saveBox()
    }

    fun remove(index: Int) {
        if (!brushes[index].custom) return
        brushes.removeAt(index)
        if (index < selected || selected > brushes.lastIndex) selected--
        if (pinned.isEmpty()) brushes[selected] = current.copy(pinned = true)
        if (!current.pinned) choose(pinned.first())
        saveBox()
    }

    fun move(from: Int, to: Int) {
        val active = current
        brushes.add(to, brushes.removeAt(from))
        selected = brushes.indexOfFirst { it === active }
        saveBox()
    }

    fun resetBrush() {
        val index = selected
        val original = current
        configure(PdfBrush.create(original.nib).copy(name = original.name, pinned = original.pinned, custom = original.custom))
        undoReset = { brushes[index] = original; saveBox() }
    }

    fun resetBox() {
        val old = brushes.toList()
        val index = selected
        val eraser = showEraser
        val selector = showSelection
        val parts = partial
        val free = lasso
        brushes.clear()
        brushes.addAll(Nib.entries.map(PdfBrush::create) + old.filter { it.custom }.map { it.copy(pinned = false) })
        choose(0)
        showEraser = true
        showSelection = true
        lasso = false
        eraseParts(false)
        saveBox()
        undoReset = {
            brushes.clear()
            brushes.addAll(old)
            choose(index)
            showEraser = eraser
            showSelection = selector
            lasso = free
            eraseParts(parts)
            saveBox()
        }
    }

    fun resetReader() {
        val before = gestures
        val oldX = x
        val oldY = y
        val oldTrigger = mode
        val oldSnap = snapText
        val oldDelay = delayMs
        val wasCollapsed = collapsed
        update(PdfGestures())
        configure(trigger = MarkerMode.Hold, text = true, delay = 350)
        x = 0f
        y = .14f
        collapsed = false
        savePosition()
        undoReset = {
            update(before)
            configure(trigger = oldTrigger, text = oldSnap, delay = oldDelay)
            x = oldX
            y = oldY
            collapsed = wasCollapsed
            savePosition()
        }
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
            store.getBoolean("screens", it.screens), store.getBoolean("doubleTap", it.doubleTap),
            store.getBoolean("hoverOptIn", it.hover), store.getBoolean("sideErase", it.sideErase),
            store.getBoolean("prediction", it.prediction),
            store.getBoolean("scratch", it.scratch),
            store.getBoolean("autoRecognize", it.autoRecognize),
        )
    })
        private set

    fun update(value: PdfGestures) {
        undoReset = null
        gestures = value
        store.edit {
            putString("turn", value.turn.name)
            putInt("edge", value.edgePercent)
            putInt("swipe", value.swipeDp)
            putInt("zoom", value.zoomPercent)
            putInt("line", value.linePercent)
            putBoolean("screens", value.screens)
            putBoolean("doubleTap", value.doubleTap)
            putBoolean("hoverOptIn", value.hover)
            putBoolean("sideErase", value.sideErase)
            putBoolean("prediction", value.prediction)
            putBoolean("scratch", value.scratch)
            putBoolean("autoRecognize", value.autoRecognize)
        }
    }
    var collapsed by mutableStateOf(store.getBoolean("collapsed", false))
    var settings by mutableStateOf(false)
    var x by mutableFloatStateOf(store.getFloat("x", 0f))
    var y by mutableFloatStateOf(store.getFloat("y", .14f))

    fun savePosition() {
        store.edit { putFloat("x", x); putFloat("y", y); putBoolean("collapsed", collapsed) }
    }

    fun configure(
        brush: PdfBrush = current, trigger: MarkerMode = mode, text: Boolean = snapText,
        delay: Int = delayMs,
    ) {
        undoReset = null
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
