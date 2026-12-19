package com.wildstring.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.graphics.withClip
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.withTranslation
import com.wildstring.app.data.PdfStroke
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class PdfRegion(val edge: Int, val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val query get() = "edge=$edge&left=$left&top=$top&right=$right&bottom=$bottom"
}

/** One page transform for the bitmap, saved strokes, and live stylus input. */
internal class PdfPageView(
    context: Context,
    private val bitmap: Bitmap,
    private val pens: PdfPens,
    private val onRegion: (PdfRegion?) -> Unit,
    private val navigate: (Int) -> Unit,
    private val onFit: (Float) -> Unit,
    private val ink: PdfInkState,
) : View(context) {
    private var selection: InkSelection? = null
    private val polygon = mutableListOf<Offset>()
    private var movingFrom: Offset? = null
    private var shift = Offset.Zero
    private var selecting = false
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val unit = resources.displayMetrics.density
        style = Paint.Style.STROKE
        color = 0xffb84628.toInt()
        strokeWidth = 1.5f * unit
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(5 * unit, 3 * unit), 0f)
    }
    private var mode = 1f
    private var pinched = false
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var detail: Pair<PdfRegion, Bitmap>? = null
    private var lines = emptyList<List<Float>>()
    private var writable = false
    private var brush: PdfBrush? = null
    private var straight: List<List<Float>>? = null
    private var finger = false
    private var moved = false
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var holdX = 0f
    private var holdY = 0f
    private val hold = Runnable {
        straighten()
        invalidate()
    }
    private val refine = Runnable {
        val longest = max(paper.width(), paper.height())
        val sampling = min(1.2f, 3200f / max(width, height))
        val edge = ceil(longest * sampling).toInt().coerceAtMost(24576)
        if (edge <= max(bitmap.width, bitmap.height)) onRegion(null)
        else onRegion(PdfRegion(edge, max(0f, -paper.left / paper.width()),
            max(0f, -paper.top / paper.height()), min(1f, (width - paper.left) / paper.width()),
            min(1f, (height - paper.top) / paper.height())))
    }
    private val fit: Float get() = min(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
    private val widthZoom: Float get() = width / (bitmap.width * fit)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val paper = RectF()
    private val detailBounds = RectF()
    private var zoom = 1f
    private var resetId = -1
    private var strokes = emptyList<PdfStroke>()
    private var paths = emptyList<Path>()
    private val trace = PdfTrace(bitmap.height.toFloat() / bitmap.width)
    private val weights get() = trace.widths
    private var fragments: List<PdfStroke>? = null
    private val erased = mutableSetOf<Int>()
    private val live get() = trace.points
    private val path = Path()
    private var lastX = 0f
    private var lastY = 0f
    private var stylusId = MotionEvent.INVALID_POINTER_ID
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinched = true
            val next = (zoom * detector.scaleFactor).coerceIn(1f, max(5f, widthZoom))
            val factor = next / zoom
            zoom = next
            place(detector.focusX + ((paper.left - detector.focusX) * factor),
                detector.focusY + ((paper.top - detector.focusY) * factor))
            return true
        }
    })

    fun show(
        value: List<PdfStroke>, canWrite: Boolean, reset: Int, scale: Float,
        textLines: List<List<Float>>, tile: Pair<PdfRegion, Bitmap>?,
    ) {
        writable = canWrite
        val group = if (pens.selecting) ink.selection else null
        if (selection !== group) {
            selection = group
            invalidate()
        }
        lines = textLines
        if (tile !== detail) {
            detail = tile
            invalidate()
        }
        mode = scale
        if (reset != resetId) {
            resetId = reset
            if (width > 0 && height > 0) resetPage()
        }
        if (strokes !== value) {
            strokes = value
            paths = value.map(::strokePath)
            invalidate()
        }
    }

    private fun place(x: Float, y: Float) {
        val scale = fit * zoom
        val w = bitmap.width * scale
        val h = bitmap.height * scale
        val left = if (w <= width) (width - w) / 2 else x.coerceIn(width - w, 0f)
        val top = if (h <= height) (height - h) / 2 else y.coerceIn(height - h, 0f)
        paper.set(left, top, left + w, top + h)
        removeCallbacks(refine)
        postDelayed(refine, 160)
        invalidate()
    }

    private fun resetPage() {
        zoom = when (mode) {
            0f -> widthZoom
            -1f -> (1f / fit).coerceAtLeast(1f)
            else -> mode
        }
        place(0f, 0f)
    }

    private fun finishPinch() {
        val next = pens.gestures.snap(zoom, widthZoom)
        mode = if (next == widthZoom && widthZoom > 1f) 0f else next ?: zoom
        onFit(mode)
        if (next == null) return
        val center = height / 2f
        val target = center + ((paper.top - center) * (next / zoom))
        zoom = next
        place(0f, target)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w <= 0 || h <= 0) return
        if (oldw != w || oldh == 0 || (zoom == 1f && mode != 0f)) {
            resetPage()
        } else {
            // Hiding the controls must not jump back to the beginning of a zoomed page.
            zoom = paper.width() / (bitmap.width * fit)
            place(paper.left, paper.top)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(refine)
        removeCallbacks(hold)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.withClip(0, 0, width, height) {
            canvas.clipRect(paper)
            canvas.drawBitmap(bitmap, null, paper, imagePaint)
            canvas.translate(paper.left, paper.top)
            detail?.let { (r, tile) ->
                detailBounds.set(r.left * paper.width(), r.top * paper.height(),
                    r.right * paper.width(), r.bottom * paper.height())
                canvas.drawBitmap(tile, null, detailBounds, imagePaint)
            }
            canvas.save()
            canvas.scale(paper.width(), paper.width())
            (fragments ?: strokes).forEachIndexed { i, stroke ->
                if (i in erased) return@forEachIndexed
                val delta = if (movingFrom != null && selection?.indices?.contains(i) == true) shift else Offset.Zero
                canvas.withTranslation(delta.x, delta.y * aspect) {
                    drawStroke(canvas, paths[i], stroke.tool, stroke.color, stroke.width,
                        stroke.points, stroke.widths != null, stroke.opacity)
                }
            }
            brush?.let { active ->
                if (live.isNotEmpty()) drawStroke(canvas, path, active.tool, active.color, active.width,
                    straight ?: live, active.variable, active.opacity / 100f)
            }
            canvas.restore()
            if (polygon.isNotEmpty()) {
                val outline = Path()
                polygon.forEachIndexed { i, point ->
                    val x = point.x * paper.width()
                    val y = point.y * paper.height()
                    if (i == 0) outline.moveTo(x, y) else outline.lineTo(x, y)
                }
                outline.close()
                canvas.drawPath(outline, border)
            } else selection?.let { group ->
                val box = group.bounds.translate(shift)
                canvas.drawRect(box.left * paper.width() - slop, box.top * paper.height() - slop,
                    box.right * paper.width() + slop, box.bottom * paper.height() + slop, border)
            }
        }
    }

    private val aspect = bitmap.height.toFloat() / bitmap.width

    private fun strokePath(stroke: PdfStroke): Path = Path().apply {
        stroke.points.forEachIndexed { i, point ->
            if (stroke.widths != null) outlineSample(aspect, stroke.points, stroke.widths, i)
            else if (i == 0) moveTo(point[0], point[1] * aspect)
            else lineTo(point[0], point[1] * aspect)
        }
    }

    private fun drawStroke(canvas: Canvas, line: Path, tool: String, rgb: Int?, weight: Float?,
        points: List<List<Float>>, variable: Boolean, opacity: Float?) {
        val marker = tool == "marker"
        val color = rgb ?: if (marker) 0xFFB400 else 0x2455AB
        val alpha = opacity?.let { (it * 255 + .5f).toInt() } ?: if (marker) 107 else 255
        paint.color = color or (alpha shl 24)
        paint.strokeWidth = (weight ?: if (marker) 16f else 2.5f) / 800
        paint.style = if (variable) Paint.Style.FILL else Paint.Style.STROKE
        if (!variable && points.size == 1) canvas.drawPoint(points[0][0], points[0][1] * aspect, paint)
        else if (points === straight) canvas.drawLine(points[0][0], points[0][1] * aspect,
            points[1][0], points[1][1] * aspect, paint)
        else canvas.drawPath(line, paint)
    }

    private fun straighten() {
        if (live.size < 2) return
        val (x, y) = live.first()
        val end = live.last()[0]
        val span = abs(end - x) * paper.width()
        if (span < 18 * resources.displayMetrics.density) return
        val tolerance = max(6 * resources.displayMetrics.density, span * .15f)
        if (live.any { abs(it[1] - y) * paper.height() > tolerance }) return
        val line = if (pens.snapText) markerHeight(x, end, y, lines, pens.gestures.linePercent / 100f) else y
        straight = listOf(listOf(x, line), listOf(end, line))
    }

    private fun append(x: Float, y: Float, pressure: Float, final: Boolean = false) {
        val active = checkNotNull(brush)
        val last = live.lastOrNull()
        val first = live.size
        trace.add(active, (x - paper.left) / paper.width(), (y - paper.top) / paper.height(),
            pressure, final, paper.width())
        if (first == live.size) return
        val py = live.last()[1]
        if (active.variable) {
            for (i in first..live.lastIndex) path.outlineSample(aspect, live, weights, i)
        } else if (last == null) path.moveTo(live.last()[0], py * aspect)
        else path.lineTo(live.last()[0], py * aspect)
        if (brush?.tool != "marker" || pens.mode == MarkerMode.Free) return
        val locked = straight
        if (locked != null && abs(py - live.first()[1]) * paper.height() <= 10 * resources.displayMetrics.density) {
            straight = listOf(locked.first(), listOf(live.last()[0], locked.first()[1]))
            return
        }
        straight = null
        if (pens.mode == MarkerMode.Auto) straighten()
        else {
            if (last != null && hypot(x - holdX, y - holdY) < slop / 2f) return
            holdX = x
            holdY = y
            removeCallbacks(hold)
            postDelayed(hold, pens.delayMs.toLong())
        }
    }

    private fun erase(x: Float, y: Float) {
        val radius = 12 * resources.displayMetrics.density
        val pageX = x - paper.left
        val pageY = y - paper.top
        if (pens.partial) {
            val before = fragments ?: strokes
            val next = before.flatMap { it.cut(pageX, pageY, radius, paper.width(), paper.height()) }
            if (before != next) {
                fragments = next
                paths = next.map(::strokePath)
            }
            return
        }
        val hit = strokes.indices.lastOrNull { index ->
            if (index in erased) return@lastOrNull false
            val stroke = strokes[index]
            var last = stroke.points.first()
            stroke.points.any { point ->
                val dx = (point[0] - last[0]) * paper.width()
                val dy = (point[1] - last[1]) * paper.height()
                val ax = pageX - (last[0] * paper.width())
                val ay = pageY - (last[1] * paper.height())
                last = point
                val squaredLength = (dx * dx) + (dy * dy)
                val projection = (ax * dx) + (ay * dy)
                val t = (projection / squaredLength.coerceAtLeast(.01f)).coerceIn(0f, 1f)
                hypot(ax - (t * dx), ay - (t * dy)) <= radius
            }
        }
        if (hit != null) erased.add(hit)
    }

    private fun selectAt(x: Float, y: Float, released: Boolean) {
        val point = Offset(((x - paper.left) / paper.width()).coerceIn(0f, 1f),
            ((y - paper.top) / paper.height()).coerceIn(0f, 1f))
        val start = movingFrom
        if (start != null) {
            shift = checkNotNull(selection).clamp(point - start)
            if (released && shift != Offset.Zero) ink.shift(shift)
        } else if (polygon.isEmpty()) {
            if (selection?.bounds?.inflate(slop / paper.width())?.contains(point) == true) movingFrom = point
            else {
                ink.selection = null
                polygon.add(point)
            }
        } else {
            val first = polygon.first()
            if (pens.lasso) {
                if ((point - polygon.last()).getDistance() * paper.width() > 2f) polygon.add(point)
            } else {
                polygon.clear()
                polygon.addAll(listOf(first, Offset(point.x, first.y), point, Offset(first.x, point.y)))
            }
            if (released) ink.selection = selectInk(strokes, polygon)
        }
        if (released) endSelection()
    }

    private fun endSelection() {
        movingFrom = null
        shift = Offset.Zero
        polygon.clear()
        selecting = false
    }

    override fun performClick(): Boolean {
        super.performClick()
        navigate(0)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val index = event.actionIndex
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val tool = event.getToolType(index)
        if (action == MotionEvent.ACTION_DOWN) {
            finger = tool == MotionEvent.TOOL_TYPE_FINGER
            if (!finger) pens.settings = false
            moved = false
            downX = event.x
            downY = event.y
            stylusId = MotionEvent.INVALID_POINTER_ID
            erased.clear()
            parent.requestDisallowInterceptTouchEvent(true)
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) finger = false
        if (down && writable && paper.contains(event.getX(index), event.getY(index)) &&
            (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER)) {
            selecting = pens.selecting && tool != MotionEvent.TOOL_TYPE_ERASER
            brush = if (selecting || pens.tool == "eraser" || tool == MotionEvent.TOOL_TYPE_ERASER) null else pens.current
            straight = null
            stylusId = event.getPointerId(index)
            trace.clear()
            path.rewind()
        }
        // Pointer indices change when a resting finger lifts. Follow only the original pen ID.
        val pointer = event.findPointerIndex(stylusId)
        if (pointer >= 0) {
            val released = action == MotionEvent.ACTION_UP ||
                (action == MotionEvent.ACTION_POINTER_UP && index == pointer)
            val active = brush
            if (action == MotionEvent.ACTION_CANCEL || !writable) {
                removeCallbacks(hold)
                live.clear()
                erased.clear()
                if (fragments != null) paths = strokes.map(::strokePath)
                fragments = null
                stylusId = MotionEvent.INVALID_POINTER_ID
                endSelection()
            } else if (selecting) {
                selectAt(event.getX(pointer), event.getY(pointer), released)
            } else if (active == null) {
                for (i in 0 until event.historySize) erase(event.getHistoricalX(pointer, i), event.getHistoricalY(pointer, i))
                erase(event.getX(pointer), event.getY(pointer))
                if (released && fragments != null) {
                    val next = checkNotNull(fragments)
                    fragments = null
                    paths = strokes.map(::strokePath)
                    ink.edit(next)
                }
                // A whole eraser gesture is one edit, even across many motion events.
                if (released && erased.isNotEmpty()) {
                    ink.edit(strokes.filterIndexed { i, _ -> i !in erased })
                    erased.clear()
                }
            } else {
                for (i in 0 until event.historySize) {
                    append(event.getHistoricalX(pointer, i), event.getHistoricalY(pointer, i), event.getHistoricalPressure(pointer, i))
                }
                append(event.getX(pointer), event.getY(pointer), event.getPressure(pointer), released)
                if (released) {
                    removeCallbacks(hold)
                    ink.edit(strokes + PdfStroke(active.tool, straight ?: live.toList(), active.color, active.width,
                        if (active.variable) weights.toList() else null, active.opacity / 100f))
                    straight = null
                    live.clear()
                }
            }
            if (released) stylusId = MotionEvent.INVALID_POINTER_ID
            invalidate()
        } else {
            pinch.onTouchEvent(event)
            if (pinched && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                pinched = false
                if (action == MotionEvent.ACTION_UP) finishPinch()
            }
            val dx = event.x - downX
            val dy = event.y - downY
            if (hypot(dx, dy) > slop) moved = true
            if (finger && moved && action == MotionEvent.ACTION_MOVE && zoom > 1f) {
                place(paper.left + event.x - lastX, paper.top + event.y - lastY)
            }
            if (finger && action == MotionEvent.ACTION_UP) {
                val density = resources.displayMetrics.density
                val turn = when {
                    moved -> pens.gestures.swipe(dx / density, dy / density, paper.width() > width + 1f)
                    event.eventTime - event.downTime >= android.view.ViewConfiguration.getLongPressTimeout() -> null
                    else -> pens.gestures.tap(event.x / width)
                }
                if (!moved && selection != null) ink.selection = null
                else if (!moved && pens.settings && (turn == null || turn == 0)) pens.settings = false
                else if (turn == 0) performClick() else if (turn != null) navigate(turn)
            }
        }
        val remaining = if (action == MotionEvent.ACTION_POINTER_UP && index == 0) 1 else 0
        lastX = event.getX(remaining)
        lastY = event.getY(remaining)
        return true
    }
}
