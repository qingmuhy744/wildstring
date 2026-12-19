package com.wildstring.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.view.MotionPredictor
import android.view.ViewConfiguration
import com.wildstring.app.R
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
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
    private val previousScreen: () -> Unit,
    private val onFit: (Float) -> Unit,
    private val ink: PdfInkState,
    private var enterAtBottom: Boolean,
    private val magnified: Boolean = false,
) : FrameLayout(context) {
    init { setWillNotDraw(false) }
    override fun onInterceptTouchEvent(ev: MotionEvent) = true
    private var window: WritingWindow? = null
    private var focus: androidx.compose.ui.geometry.Rect? = null
    private var movingWindow = false

    fun lens(value: WritingWindow?) {
        window = value
        val next = value?.bounds
        if (next == focus) return
        if (focus == null && value != null && !magnified && !paper.isEmpty) {
            value.center = Offset((width / 2f - paper.left) / paper.width(), (height / 2f - paper.top) / paper.height())
        }
        focus = next
        if (magnified && width > 0 && height > 0) resetPage() else invalidate()
    }

    private var jet: PdfJetInk? = null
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
        if (brush?.tool == "marker") straighten()
        else if (brush?.shapes == true) straight = tidyStroke(live, aspect)
        if (straight != null) jet?.cancel()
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
    private val predictor = if (Build.VERSION.SDK_INT >= 34) MotionPredictor(context) else null
    private var predicting = false
    private var predicted: Offset? = null
    private var hovering: Offset? = null
    private var hoverErase = false
    private var pressureRange = 1f
    var animate = true
    var motion: ValueAnimator? = null
        private set
    private var lastPen = -1000L
    private val tapSlop = ViewConfiguration.get(context).scaledDoubleTapSlop
    private var tapX = 0f
    private var tapY = 0f
    private var tapTime = 0L
    private var pending = false
    private val confirmTap = Runnable {
        pending = false
        val turn = pens.gestures.tap(tapX / width)
        when {
            selection != null -> ink.selection = null
            pens.settings && (turn == null || turn == 0) -> pens.settings = false
            turn == 0 -> performClick()
            turn != null -> {
                val top = pens.gestures.screenTop(turn, paper.top, paper.height(), height.toFloat())
                if (top != null) animatePage(zoom, paper.left, top)
                else if (paper.width() <= width + 1f) {
                    if (turn < 0 && pens.gestures.screens) previousScreen() else navigate(turn)
                }
            }
        }
    }

    private fun cancelTap() {
        pending = false
        removeCallbacks(confirmTap)
    }

    private fun animatePage(target: Float, left: Float, top: Float) {
        motion?.cancel()
        val initialZoom = zoom
        val x = paper.left
        val y = paper.top
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            zoom = target
            place(left, top)
            return
        }
        motion = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedFraction
                zoom = initialZoom + (target - initialZoom) * f
                place(x + (left - x) * f, y + (top - y) * f)
            }
            start()
        }
    }

    private fun tap(event: MotionEvent) {
        val doubleTap = pens.gestures.doubleTap
        val timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
        if (pending) {
            cancelTap()
            if (event.downTime - tapTime <= timeout && hypot(tapX - event.x, tapY - event.y) <= tapSlop) {
                val target = if (widthZoom < 1.05f) 2f else widthZoom
                val next = if (abs(zoom / target - 1f) < .05f) 1f else target
                mode = if (next == widthZoom && next > 1f) 0f else next
                onFit(mode)
                val ratio = next / zoom
                animatePage(next, event.x + (paper.left - event.x) * ratio,
                    event.y + (paper.top - event.y) * ratio)
                return
            }
            confirmTap.run()
        }
        tapX = event.x
        tapY = event.y
        tapTime = event.eventTime
        if (doubleTap) {
            pending = true
            postDelayed(confirmTap, timeout)
        } else confirmTap.run()
    }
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
    }).apply { isQuickScaleEnabled = false; isStylusScaleEnabled = false }

    fun show(
        value: List<PdfStroke>, canWrite: Boolean, reset: Int, scale: Float,
        textLines: List<List<Float>>, tile: Pair<PdfRegion, Bitmap>?,
    ) {
        writable = canWrite
        if (pens.gestures.jetInk != (jet != null)) {
            jet?.dispose()
            jet = if (pens.gestures.jetInk) PdfJetInk(this, aspect) else null
            invalidate()
        }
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
        if (fragments == null) display(value)
    }

    private fun display(value: List<PdfStroke>) {
        if (strokes === value) return
        paths = value.mapIndexed { i, stroke ->
            if (strokes.getOrNull(i) === stroke) paths[i] else strokePath(stroke)
        }
        strokes = value
        jet?.retain(value)
        invalidate()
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
        motion?.cancel()
        if (magnified) {
            val box = focus ?: return
            zoom = widthZoom / box.width
            place(-box.left * bitmap.width * fit * zoom, -box.top * bitmap.height * fit * zoom)
            return
        }
        zoom = when (mode) {
            0f -> widthZoom
            -1f -> (1f / fit).coerceAtLeast(1f)
            else -> mode
        }
        place(0f, if (enterAtBottom) height - bitmap.height * fit * zoom else 0f)
        enterAtBottom = false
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
        if (magnified || oldw != w || oldh == 0 || (zoom == 1f && mode != 0f)) {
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
        cancelTap()
        motion?.cancel()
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
                    val engine = jet
                    if (engine != null) engine.draw(canvas, paper, stroke)
                    else drawStroke(canvas, paths[i], stroke.tool, stroke.color, stroke.width,
                        stroke.points, stroke.widths != null, stroke.opacity)
                }
            }
            brush?.let { active ->
                if (live.isNotEmpty() && (jet == null || straight != null)) {
                    val shape = straight
                    val geometry = if (shape != null) strokePath(PdfStroke(active.tool, shape))
                    else predicted?.let { tip ->
                        Path(path).apply {
                            if (active.variable) outlineSample(aspect, listOf(live.last(), listOf(tip.x, tip.y)),
                                listOf(weights.last(), weights.last()), 1)
                            else lineTo(tip.x, tip.y * aspect)
                        }
                    } ?: path
                    drawStroke(canvas, geometry, active.tool, active.color, active.width,
                        shape ?: live, shape == null && active.variable, active.opacity / 100f)
                }
            }
            canvas.restore()
            if (!magnified) focus?.let { box ->
                canvas.drawRect(box.left * paper.width(), box.top * paper.height(),
                    box.right * paper.width(), box.bottom * paper.height(), border)
            }
            hovering?.let {
                val erasing = hoverErase || pens.erasing
                val radius = if (erasing) 12 * resources.displayMetrics.density
                    else max(2f, pens.current.width * paper.width() / 1600)
                paint.style = if (erasing) Paint.Style.STROKE else Paint.Style.FILL
                paint.strokeWidth = resources.displayMetrics.density
                paint.color = if (erasing) 0xff665f59.toInt() else pens.current.color or 0xaa000000.toInt()
                canvas.drawCircle(it.x - paper.left, it.y - paper.top, radius, paint)
            }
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

    private fun append(x: Float, y: Float, pressure: Float, time: Long, tilt: Float, final: Boolean = false) {
        val active = checkNotNull(brush)
        val last = live.lastOrNull()
        val first = live.size
        trace.add(active, (x - paper.left) / paper.width(), (y - paper.top) / paper.height(),
            pressure / pressureRange, final, paper.width(), time, tilt)
        if (first == live.size) return
        val py = live.last()[1]
        if (active.variable) {
            for (i in first..live.lastIndex) path.outlineSample(aspect, live, weights, i)
        } else if (last == null) path.moveTo(live.last()[0], py * aspect)
        else path.lineTo(live.last()[0], py * aspect)
        if (active.tool != "marker") {
            if (!active.shapes || hypot(x - holdX, y - holdY) < slop) return
            holdX = x
            holdY = y
            removeCallbacks(hold)
            if (straight != null) straight = tidyStroke(live, aspect)
            if (straight == null) postDelayed(hold, 350)
            return
        }
        if (pens.mode == MarkerMode.Free) return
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
                display(next)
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

    override fun onHoverEvent(event: MotionEvent): Boolean {
        val tool = event.getToolType(0)
        if (!writable || (tool != MotionEvent.TOOL_TYPE_STYLUS && tool != MotionEvent.TOOL_TYPE_ERASER))
            return super.onHoverEvent(event)
        pens.observe(R.string.pen_seen_hover)
        hoverErase = tool == MotionEvent.TOOL_TYPE_ERASER ||
            (pens.gestures.sideErase && event.isButtonPressed(MotionEvent.BUTTON_STYLUS_PRIMARY))
        hovering = if (pens.gestures.hover && !pens.selecting && event.actionMasked != MotionEvent.ACTION_HOVER_EXIT)
            Offset(event.x, event.y) else null
        invalidate()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val index = event.actionIndex
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val tool = event.getToolType(index)
        if (action == MotionEvent.ACTION_DOWN) {
            motion?.cancel()
            if (pending && hypot(tapX - event.x, tapY - event.y) <= tapSlop) removeCallbacks(confirmTap)
            val palm = event.eventTime - lastPen in 0L..150L &&
                event.touchMajor > 32f * resources.displayMetrics.density
            finger = tool == MotionEvent.TOOL_TYPE_FINGER && !palm
            if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) pens.settings = false
            moved = false
            downX = event.x
            downY = event.y
            stylusId = MotionEvent.INVALID_POINTER_ID
            erased.clear()
            parent.requestDisallowInterceptTouchEvent(true)
        }
        val cancelled = action == MotionEvent.ACTION_CANCEL || (Build.VERSION.SDK_INT >= 33 &&
            event.flags and MotionEvent.FLAG_CANCELED != 0)
        if (action == MotionEvent.ACTION_POINTER_DOWN) finger = false
        if (!finger || cancelled) cancelTap()
        if (down && writable && paper.contains(event.getX(index), event.getY(index)) &&
            (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER)) {
            hovering = null
            requestUnbufferedDispatch(event)
            val side = event.isButtonPressed(MotionEvent.BUTTON_STYLUS_PRIMARY)
            if (side) pens.observe(R.string.pen_seen_side)
            if (tool == MotionEvent.TOOL_TYPE_ERASER) pens.observe(R.string.pen_seen_eraser)
            val erase = tool == MotionEvent.TOOL_TYPE_ERASER || (pens.gestures.sideErase && side)
            selecting = pens.selecting && !erase
            brush = if (selecting || pens.erasing || erase) null else pens.current
            pressureRange = event.device?.getMotionRange(MotionEvent.AXIS_PRESSURE, event.source)?.max?.coerceAtLeast(1f) ?: 1f
            predicting = Build.VERSION.SDK_INT >= 34 && pens.gestures.prediction && brush?.tool == "pen" &&
                action == MotionEvent.ACTION_DOWN && predictor?.isPredictionAvailable(event.deviceId, event.source) == true
            holdX = event.getX(index)
            holdY = event.getY(index)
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
            lastPen = event.eventTime
            predicted = null
            if (event.pointerCount > 1) predicting = false
            if (Build.VERSION.SDK_INT >= 34 && predicting) predictor?.record(event)
            if (action == MotionEvent.ACTION_CANCEL || (released && cancelled) || !writable) {
                removeCallbacks(hold)
                jet?.cancel()
                live.clear()
                erased.clear()
                display(ink.strokes)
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
                    ink.edit(next)
                }
                // A whole eraser gesture is one edit, even across many motion events.
                if (released && erased.isNotEmpty()) {
                    ink.edit(strokes.filterIndexed { i, _ -> i !in erased })
                    erased.clear()
                }
            } else {
                for (i in 0 until event.historySize) {
                    append(event.getHistoricalX(pointer, i), event.getHistoricalY(pointer, i),
                        event.getHistoricalPressure(pointer, i), event.getHistoricalEventTime(i),
                        event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointer, i))
                }
                val tilt = event.getAxisValue(MotionEvent.AXIS_TILT, pointer)
                if (tilt != 0f) pens.observe(R.string.pen_seen_tilt)
                val pressure = event.getPressure(pointer)
                if (pressure > 0f && pressure != 1f) pens.observe(R.string.pdf_pressure)
                append(event.getX(pointer), event.getY(pointer), pressure, event.eventTime, tilt, released)
                if (Build.VERSION.SDK_INT >= 34 && predicting && action == MotionEvent.ACTION_MOVE) {
                    predictor?.predict(System.nanoTime() + 8_000_000L)?.let {
                        predicted = Offset(((it.x - paper.left) / paper.width()).coerceIn(0f, 1f),
                            ((it.y - paper.top) / paper.height()).coerceIn(0f, 1f))
                        it.recycle()
                        pens.observe(R.string.pen_seen_predict)
                    }
                }
                if (straight != null) jet?.cancel()
                else jet?.add(active, live, weights, predicted, paper)
                if (released) {
                    removeCallbacks(hold)
                    val scratched = if (pens.gestures.scratch && active.tool == "pen" && straight == null)
                        scratchErase(strokes, live, aspect) else null
                    if (scratched != null) {
                        jet?.cancel()
                        ink.edit(scratched)
                    } else {
                        val stroke = PdfStroke(active.tool, straight ?: live.toList(), active.color, active.width,
                            if (active.variable && straight == null) weights.toList() else null, active.opacity / 100f)
                        ink.edit(strokes + stroke)
                        if (ink.full) jet?.cancel() else jet?.finish(stroke)
                    }
                    straight = null
                    live.clear()
                }
            }
            // Publish the accepted revision in this input frame, before Compose runs again.
            if (released) {
                display(ink.strokes)
                selection = ink.selection
                stylusId = MotionEvent.INVALID_POINTER_ID
            }
            invalidate()
        } else {
            if (!magnified) pinch.onTouchEvent(event)
            if (pinched && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                pinched = false
                if (action == MotionEvent.ACTION_UP) finishPinch()
            }
            val dx = event.x - downX
            val dy = event.y - downY
            if (hypot(dx, dy) > slop) {
                moved = true
                cancelTap()
            }
            val target = window
            if (finger && target != null && !cancelled) {
                val point = Offset((event.x - paper.left) / paper.width(), (event.y - paper.top) / paper.height())
                if (down) movingWindow = magnified || zoom == 1f || target.bounds.contains(point)
                if (magnified || movingWindow || !moved) {
                    if (moved && action == MotionEvent.ACTION_MOVE) {
                        target.center = if (magnified) target.bounds.center +
                            Offset((lastX - event.x) / paper.width(), (lastY - event.y) / paper.height()) else point
                    } else if (!moved && !magnified && action == MotionEvent.ACTION_UP) target.center = point
                    lastX = event.x
                    lastY = event.y
                    return true
                }
            }
            if (finger && moved && action == MotionEvent.ACTION_MOVE && zoom > 1f) {
                place(paper.left + event.x - lastX, paper.top + event.y - lastY)
            }
            if (target == null && finger && !cancelled && action == MotionEvent.ACTION_UP) {
                val density = resources.displayMetrics.density
                if (moved) {
                    pens.gestures.swipe(dx / density, dy / density, paper.width() > width + 1f)?.let(navigate)
                } else if (event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
                    tap(event)
                } else cancelTap()
            }
        }
        val remaining = if (action == MotionEvent.ACTION_POINTER_UP && index == 0) 1 else 0
        lastX = event.getX(remaining)
        lastY = event.getY(remaining)
        return true
    }
}
