package com.wildstring.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.MotionPredictor
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.core.graphics.withClip
import com.wildstring.app.R
import com.wildstring.app.data.PdfStroke
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import com.wildstring.app.ui.designsystem.PdfColors

internal const val PDF_SCROLL_IDLE_MS = 160L

internal data class PdfRegion(val edge: Int, val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val query get() = "edge=$edge&left=$left&top=$top&right=$right&bottom=$bottom"
}

/** One page transform for the bitmap, always-on Jetpack Ink strokes, search highlights, and stylus input. */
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
    private val feedback: (TactileKind) -> Unit = {},
) : View(context) {

    var pageKeysEnabled = false
        set(value) {
            if (field == value) return
            field = value
            isFocusableInTouchMode = value
            if (value) requestFocus()
        }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val step = event.readerPageStep() ?: return super.onKeyDown(keyCode, event)
        if (!pageKeysEnabled) return false
        if (stylusId == MotionEvent.INVALID_POINTER_ID && ink.selection == null && !pens.settings) {
            cancelTap()
            navigate(step)
        }
        return true
    }

    private val aspect = bitmap.height.toFloat() / bitmap.width
    private val jet = PdfJetInk(aspect)

    private var window: WritingWindow? = null
    private var focus: Rect? = null
    private var movingWindow = false
    private var searchHighlights: List<List<Float>> = emptyList()

    fun lens(value: WritingWindow?) {
        window = value
        val next = value?.bounds
        if (next == focus) return
        if (focus == null && value != null && !magnified && !paper.isEmpty) {
            value.moveTo(
                Offset((width / 2f - paper.left) / paper.width(), (height / 2f - paper.top) / paper.height()),
                recordLineStart = true,
            )
        }
        focus = next
        if (magnified && width > 0 && height > 0) resetPage() else invalidate()
    }

    fun highlights(rects: List<List<Float>>) {
        if (searchHighlights != rects) {
            searchHighlights = rects
            invalidate()
        }
    }

    var onPaper: ((Rect) -> Unit)? = null
    var placeSticky: ((Float, Float, Boolean) -> Unit)? = null
    var selectExcerpt: ((Rect) -> Unit)? = null
    private val excerptBox = RectF()
    private var draggingExcerpt = false

    private var selection: InkSelection? = null
    private val polygon = mutableListOf<Offset>()
    private val outline = Path()
    private var movingFrom: Offset? = null
    private var shift = Offset.Zero
    private var selecting = false

    private val density = resources.displayMetrics.density
    private val lensFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = PdfColors.lensFill
    }
    private val lensStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = PdfColors.lensStroke
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(6 * density, 4 * density), 0f)
    }
    private val highlightFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = PdfColors.searchFill
    }
    private val highlightStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = PdfColors.searchStroke
        strokeWidth = 1.2f * density
    }
    private val selectionBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = PdfColors.selectionBorder
        strokeWidth = 1.25f * density
        pathEffect = DashPathEffect(floatArrayOf(5 * density, 3 * density), 0f)
    }

    private var mode = 1f
    private var pinched = false
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var detail: Pair<PdfRegion, Bitmap>? = null
    private var lines = emptyList<List<Float>>()
    private var writable = false
    private var brush: PdfBrush? = null
    private var straight: List<InkSample>? = null
    var browsing = false
        private set
    private var moved = false
    private val config = ViewConfiguration.get(context)
    private val slop = config.scaledTouchSlop
    private var wheelEdge = 0f
    private var wheelTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var holdX = 0f
    private var holdY = 0f
    private var lastTilt = 0f
    private var lastOrientation = 0f

    private val hold = Runnable {
        val active = brush ?: return@Runnable
        if (active.tool == "marker") {
            straighten()
            if (straight != null) feedback(TactileKind.DragEnd)
        } else if (active.shapes) {
            straight = tidyStroke(live.map { listOf(it.x, it.y) }, aspect)?.mapIndexed { i, p ->
                InkSample(p[0], p[1], i * 8L, 0.5f)
            }
        }
        if (straight != null) jet.cancel()
        invalidate()
    }
    private val refine = Runnable {
        val longest = max(paper.width(), paper.height())
        val sampling = min(1.2f, 3200f / max(width, height))
        val edge = kotlin.math.ceil(longest * sampling).toInt().coerceAtMost(24576)
        if (edge <= max(bitmap.width, bitmap.height)) onRegion(null)
        else onRegion(
            PdfRegion(
                edge,
                max(0f, -paper.left / paper.width()),
                max(0f, -paper.top / paper.height()),
                min(1f, (width - paper.left) / paper.width()),
                min(1f, (height - paper.top) / paper.height()),
            )
        )
    }
    private val fit: Float get() = min(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
    private val widthZoom: Float get() = width / (bitmap.width * fit)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val paper = RectF()
    private val detailBounds = RectF()
    private val rectScratch = RectF()
    private var zoom = 1f
    private var resetId = -1
    private var strokes = emptyList<PdfStroke>()
    private val live = mutableListOf<InkSample>()
    private val trace = PdfTrace(aspect)
    private var fragments: List<Pair<PdfStroke, List<InkSample>>>? = null
    private var fragmentsChanged = false
    private val erased = mutableSetOf<Int>()
    private var lastX = 0f
    private var lastY = 0f
    private var stylusId = MotionEvent.INVALID_POINTER_ID
    private val predictor = if (Build.VERSION.SDK_INT >= 34) MotionPredictor(context) else null
    private var predicting = false
    private var predicted: InkSample? = null
    private var hovering: Offset? = null
    private var hoverErase = false
    private var pressureRange = 1f
    var animate = true
    var motion: ValueAnimator? = null
        private set
    private var lastPen = -1000L
    private val tapSlop = config.scaledDoubleTapSlop
    private var tapX = 0f
    private var tapY = 0f
    private var tapTime = 0L
    private var pending = false
    private val confirmTap = Runnable { if (handleSingleTap()) performClick() }

    /** Only a center tap that hasn't dismissed a selection or pen settings is a page click. */
    private fun handleSingleTap(): Boolean {
        pending = false
        val turn = pens.gestures.tap(tapX / width, pens.tapZones, paper.width() > width + 1f)
        when {
            selection != null -> ink.selection = null
            pens.settings && (turn == null || turn == 0) -> pens.settings = false
            turn == 0 -> return true
            turn != null -> {
                val top = pens.gestures.screenTop(turn, paper.top, paper.height(), height.toFloat())
                if (top != null) animatePage(zoom, paper.left, top)
                else if (paper.width() <= width + 1f) {
                    if (turn < 0 && pens.gestures.screens) previousScreen() else navigate(turn)
                }
            }
        }
        return false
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

    private fun tap(event: MotionEvent): Boolean {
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
                animatePage(
                    next,
                    event.x + (paper.left - event.x) * ratio,
                    event.y + (paper.top - event.y) * ratio,
                )
                return false
            }
            confirmTap.run()
        }
        tapX = event.x
        tapY = event.y
        tapTime = event.eventTime
        if (!doubleTap) return handleSingleTap()
        pending = true
        postDelayed(confirmTap, timeout)
        return false
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinched = true
            val next = (zoom * detector.scaleFactor).coerceIn(1f, max(5f, widthZoom))
            val factor = next / zoom
            zoom = next
            place(
                detector.focusX + ((paper.left - detector.focusX) * factor),
                detector.focusY + ((paper.top - detector.focusY) * factor),
            )
            return true
        }
    }).apply { isQuickScaleEnabled = false; isStylusScaleEnabled = false }

    fun show(
        value: List<PdfStroke>,
        canWrite: Boolean,
        reset: Int,
        scale: Float,
        textLines: List<List<Float>>,
        tile: Pair<PdfRegion, Bitmap>?,
        active: Boolean = true,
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
        val resized = !active && mode != scale
        mode = scale
        if (reset != resetId || resized) {
            resetId = reset
            if (width > 0 && height > 0) resetPage()
        }
        if (fragments == null) display(value)
    }

    private fun display(value: List<PdfStroke>) {
        if (strokes === value) return
        strokes = value
        jet.retain(value)
        invalidate()
    }

    val canScrollByWheel get() = !paper.isEmpty && window == null && selectExcerpt == null && placeSticky == null

    fun cancelPageMotion() {
        motion?.cancel()
        cancelTap()
    }

    fun scrollSinglePage(delta: Float, time: Long) {
        val canPan = if (delta < 0f) paper.bottom > height else paper.top < 0f
        if (canPan) {
            wheelEdge = 0f
            place(paper.left, paper.top + delta)
            return
        }
        // A small touchpad delta at a fitted page edge must not turn a whole page.
        if (wheelEdge * delta < 0f || time - wheelTime > PDF_SCROLL_IDLE_MS) wheelEdge = 0f
        wheelTime = time
        wheelEdge += delta
        if (abs(wheelEdge) < config.scaledVerticalScrollFactor) return
        wheelEdge = 0f
        if (delta < 0f) navigate(1) else previousScreen()
    }

    fun scrollToTop(top: Float) {
        place(paper.left, top, scrolling = true)
    }

    private fun place(x: Float, y: Float, scrolling: Boolean = false) {
        val scale = fit * zoom
        val w = bitmap.width * scale
        val h = bitmap.height * scale
        val left = if (w <= width) (width - w) / 2 else x.coerceIn(width - w, 0f)
        val top = if (scrolling) y else if (h <= height) (height - h) / 2 else y.coerceIn(height - h, 0f)
        val wasVisible = paper.bottom > 0 && paper.top < height
        paper.set(left, top, left + w, top + h)
        onPaper?.invoke(Rect(left, top, left + w, top + h))
        removeCallbacks(refine)
        if (paper.bottom > 0 && paper.top < height) postDelayed(refine, PDF_SCROLL_IDLE_MS)
        else if (wasVisible) onRegion(null)
        if (!scrolling) (parent as? PdfPageStrip)?.alignNeighbours(this)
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
            zoom = paper.width() / (bitmap.width * fit)
            place(paper.left, paper.top)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(refine)
        removeCallbacks(hold)
        cancelTap()
        motion?.cancel()
        jet.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (paper.bottom <= 0 || paper.top >= height) return
        canvas.withClip(0, 0, width, height) {
            canvas.clipRect(paper)
            canvas.drawBitmap(bitmap, null, paper, imagePaint)
            detail?.let { (r, tile) ->
                detailBounds.set(
                    paper.left + r.left * paper.width(),
                    paper.top + r.top * paper.height(),
                    paper.left + r.right * paper.width(),
                    paper.top + r.bottom * paper.height(),
                )
                canvas.drawBitmap(tile, null, detailBounds, imagePaint)
            }
            if (draggingExcerpt) {
                canvas.drawRect(excerptBox, highlightFill)
                canvas.drawRect(excerptBox, highlightStroke)
            }
            if (searchHighlights.isNotEmpty()) {
                val radius = 2f * this@PdfPageView.density
                for (box in searchHighlights) {
                    if (box.size < 4) continue
                    rectScratch.set(
                        paper.left + box[0] * paper.width(),
                        paper.top + box[1] * paper.height(),
                        paper.left + box[2] * paper.width(),
                        paper.top + box[3] * paper.height(),
                    )
                    canvas.drawRoundRect(rectScratch, radius, radius, highlightFill)
                    canvas.drawRoundRect(rectScratch, radius, radius, highlightStroke)
                }
            }
            val currentFragments = fragments
            if (currentFragments != null) {
                currentFragments.forEach { (proto, samples) ->
                    if (samples.isNotEmpty()) {
                        jet.drawPreview(
                            canvas,
                            paper,
                            PdfBrush.create(if (proto.tool == "marker") Nib.Marker else Nib.Ballpoint).copy(
                                color = proto.color,
                                width = proto.size,
                                opacity = (proto.opacity * 100f).toInt(),
                                pressure = proto.family == "pressure_pen",
                            ),
                            samples,
                        )
                    }
                }
            } else {
                strokes.forEachIndexed { i, stroke ->
                    if (i in erased) return@forEachIndexed
                    val selected = movingFrom != null && selection?.indices?.contains(i) == true
                    val dx = if (selected) shift.x else 0f
                    val dy = if (selected) shift.y else 0f
                    jet.draw(canvas, paper, stroke, dx, dy)
                }
            }
            brush?.let { active ->
                val shape = straight
                if (shape != null) jet.drawPreview(canvas, paper, active, shape)
                else jet.drawLive(canvas, paper)
            }
            if (!magnified) focus?.let { box ->
                rectScratch.set(
                    paper.left + box.left * paper.width(),
                    paper.top + box.top * paper.height(),
                    paper.left + box.right * paper.width(),
                    paper.top + box.bottom * paper.height(),
                )
                val radius = 6f * this@PdfPageView.density
                canvas.drawRoundRect(rectScratch, radius, radius, lensFill)
                canvas.drawRoundRect(rectScratch, radius, radius, lensStroke)
            }
            hovering?.let {
                val erasing = hoverErase || pens.erasing
                val radius = if (erasing) 12f * this@PdfPageView.density else max(2f, pens.current.width * paper.width() / 1600f)
                paint.style = if (erasing) Paint.Style.STROKE else Paint.Style.FILL
                paint.strokeWidth = this@PdfPageView.density
                paint.color = if (erasing) PdfColors.eraser else pens.current.color or 0xaa000000.toInt()
                canvas.drawCircle(it.x, it.y, radius, paint)
            }
            if (polygon.isNotEmpty()) {
                outline.rewind()
                polygon.forEachIndexed { i, point ->
                    val x = paper.left + point.x * paper.width()
                    val y = paper.top + point.y * paper.height()
                    if (i == 0) outline.moveTo(x, y) else outline.lineTo(x, y)
                }
                outline.close()
                canvas.drawPath(outline, selectionBorder)
            } else selection?.let { group ->
                val box = group.bounds.translate(shift)
                canvas.drawRect(
                    paper.left + box.left * paper.width() - slop,
                    paper.top + box.top * paper.height() - slop,
                    paper.left + box.right * paper.width() + slop,
                    paper.top + box.bottom * paper.height() + slop,
                    selectionBorder,
                )
            }
        }
    }

    private fun straighten() {
        if (live.size < 2) return
        val first = live.first()
        val end = live.last().x
        val span = abs(end - first.x) * paper.width()
        if (span < 18 * density) return
        val tolerance = max(6 * density, span * .15f)
        if (live.any { abs(it.y - first.y) * paper.height() > tolerance }) return
        val lineY = if (pens.snapText) markerHeight(first.x, end, first.y, lines, pens.gestures.linePercent / 100f) else first.y
        straight = listOf(InkSample(first.x, lineY, 0L, 0.5f), InkSample(end, lineY, 16L, 0.5f))
    }

    private fun append(x: Float, y: Float, pressure: Float, time: Long, tilt: Float, final: Boolean = false) {
        val active = checkNotNull(brush)
        val prevSize = live.size
        trace.add(
            active,
            (x - paper.left) / paper.width(),
            (y - paper.top) / paper.height(),
            pressure / pressureRange,
            final,
            paper.width(),
            time,
            tilt,
        )
        if (trace.points.size == prevSize) return
        for (i in prevSize..trace.points.lastIndex) {
            val pt = trace.points[i]
            val p = if (active.variable && trace.widths.isNotEmpty()) {
                (trace.widths.getOrElse(i) { active.width } / (active.width * 2f)).coerceIn(0f, 1f)
            } else {
                (pressure / pressureRange).coerceIn(0f, 1f)
            }
            live.add(InkSample(pt[0], pt[1], time, p))
        }
        val latest = live.last()
        if (active.tool != "marker") {
            if (!active.shapes || hypot(x - holdX, y - holdY) < slop) return
            holdX = x
            holdY = y
            removeCallbacks(hold)
            if (straight != null) {
                straight = tidyStroke(live.map { listOf(it.x, it.y) }, aspect)?.mapIndexed { i, p ->
                    InkSample(p[0], p[1], i * 8L, 0.5f)
                }
            }
            if (straight == null) postDelayed(hold, 350)
            return
        }
        if (pens.mode == MarkerMode.Free) return
        val locked = straight
        if (locked != null && abs(latest.y - live.first().y) * paper.height() <= 10 * density) {
            straight = listOf(locked.first(), InkSample(latest.x, locked.first().y, 16L, 0.5f))
            return
        }
        straight = null
        if (pens.mode == MarkerMode.Auto) straighten()
        else {
            if (prevSize > 0 && hypot(x - holdX, y - holdY) < slop / 2f) return
            holdX = x
            holdY = y
            removeCallbacks(hold)
            postDelayed(hold, pens.delayMs.toLong())
        }
    }

    private fun erase(x: Float, y: Float) {
        val radius = 12 * density
        val pageX = x - paper.left
        val pageY = y - paper.top
        if (pens.partial) {
            val before = fragments ?: strokes.map { it to InkCodec.samples(it, aspect) }
            var changed = false
            val next = mutableListOf<Pair<PdfStroke, List<InkSample>>>()
            for ((proto, samples) in before) {
                val pieces = samples.cut(pageX, pageY, radius, paper.width(), paper.height())
                if (pieces.size != 1 || pieces.first() !== samples) changed = true
                for (piece in pieces) next.add(proto to piece)
            }
            if (changed) {
                fragments = next
                fragmentsChanged = true
                invalidate()
            }
            return
        }
        val hit = strokes.indices.lastOrNull { index ->
            if (index in erased) return@lastOrNull false
            val samples = InkCodec.samples(strokes[index], aspect)
            samples.touchesEraser(pageX, pageY, radius, paper.width(), paper.height())
        }
        if (hit != null) erased.add(hit)
    }

    private fun selectAt(x: Float, y: Float, released: Boolean) {
        val point = Offset(
            ((x - paper.left) / paper.width()).coerceIn(0f, 1f),
            ((y - paper.top) / paper.height()).coerceIn(0f, 1f),
        )
        val start = movingFrom
        if (start != null) {
            shift = checkNotNull(selection).clamp(point - start)
            if (released && shift != Offset.Zero) ink.shift(shift, aspect)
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
            if (released) {
                val groups = strokes.map { InkCodec.samples(it, aspect) }
                ink.selection = selectInk(groups, polygon)
            }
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
        if (!writable || (tool != MotionEvent.TOOL_TYPE_STYLUS && tool != MotionEvent.TOOL_TYPE_ERASER)) {
            return super.onHoverEvent(event)
        }
        pens.observe(R.string.pen_seen_hover)
        hoverErase = tool == MotionEvent.TOOL_TYPE_ERASER ||
            (pens.gestures.sideErase && event.isButtonPressed(MotionEvent.BUTTON_STYLUS_PRIMARY))
        hovering = if (pens.gestures.hover && !pens.selecting && event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) {
            Offset(event.x, event.y)
        } else null
        invalidate()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        placeSticky?.let { place ->
            if (action == MotionEvent.ACTION_DOWN) cancelPageMotion()
            if (action == MotionEvent.ACTION_UP && paper.contains(event.x, event.y)) {
                place((event.x - paper.left) / paper.width(), (event.y - paper.top) / paper.height(),
                    event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS)
            }
            return true
        }
        selectExcerpt?.let { selected ->
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    cancelPageMotion()
                    parent.requestDisallowInterceptTouchEvent(true)
                    downX = event.x.coerceIn(paper.left, paper.right)
                    downY = event.y.coerceIn(paper.top, paper.bottom)
                    excerptBox.setEmpty()
                    draggingExcerpt = !paper.isEmpty
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (draggingExcerpt) {
                    excerptBox.set(downX, downY, event.x.coerceIn(paper.left, paper.right), event.y.coerceIn(paper.top, paper.bottom))
                    excerptBox.sort()
                    if (action == MotionEvent.ACTION_UP) {
                        draggingExcerpt = false
                        if (excerptBox.width() >= slop && excerptBox.height() >= slop) {
                            selected(Rect(
                                (excerptBox.left - paper.left) / paper.width(), (excerptBox.top - paper.top) / paper.height(),
                                (excerptBox.right - paper.left) / paper.width(), (excerptBox.bottom - paper.top) / paper.height(),
                            ))
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> draggingExcerpt = false
            }
            invalidate()
            return true
        }
        val index = event.actionIndex
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val tool = event.getToolType(index)
        if (action == MotionEvent.ACTION_DOWN) {
            motion?.cancel()
            if (pending && hypot(tapX - event.x, tapY - event.y) <= tapSlop) removeCallbacks(confirmTap)
            val palm = event.eventTime - lastPen in 0L..150L && event.touchMajor > 32f * density
            browsing = if (event.pdfMouse) event.buttonState == MotionEvent.BUTTON_PRIMARY
                else tool == MotionEvent.TOOL_TYPE_FINGER && !palm
            if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) pens.settings = false
            moved = false
            downX = event.x
            downY = event.y
            stylusId = MotionEvent.INVALID_POINTER_ID
            erased.clear()
            parent.requestDisallowInterceptTouchEvent(true)
        }
        val cancelled = action == MotionEvent.ACTION_CANCEL || (Build.VERSION.SDK_INT >= 33 &&
            ((event.flags and MotionEvent.FLAG_CANCELED) != 0))
        if (action == MotionEvent.ACTION_POINTER_DOWN) browsing = false
        if (!browsing || cancelled) cancelTap()
        if (down && writable && paper.contains(event.getX(index), event.getY(index)) &&
            (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER)
        ) {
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
            live.clear()
            trace.clear()
            lastTilt = 0f
            lastOrientation = 0f
        }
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
                jet.cancel()
                live.clear()
                erased.clear()
                fragments = null
                fragmentsChanged = false
                display(ink.strokes)
                stylusId = MotionEvent.INVALID_POINTER_ID
                endSelection()
            } else if (selecting) {
                selectAt(event.getX(pointer), event.getY(pointer), released)
            } else if (active == null) {
                for (i in 0 until event.historySize) {
                    erase(event.getHistoricalX(pointer, i), event.getHistoricalY(pointer, i))
                }
                erase(event.getX(pointer), event.getY(pointer))
                if (released && fragments != null) {
                    if (fragmentsChanged) {
                        val rebuilt = checkNotNull(fragments).map { (proto, samples) ->
                            InkCodec.strokeFromSamples(
                                proto.tool, proto.family, proto.color, proto.size, proto.opacity,
                                samples, aspect, proto.epsilon,
                            )
                        }
                        ink.edit(rebuilt)
                        display(ink.strokes)
                    }
                    fragments = null
                    fragmentsChanged = false
                }
                if (released && erased.isNotEmpty()) {
                    ink.edit(strokes.filterIndexed { i, _ -> i !in erased })
                    display(ink.strokes)
                    erased.clear()
                }
            } else {
                for (i in 0 until event.historySize) {
                    append(
                        event.getHistoricalX(pointer, i),
                        event.getHistoricalY(pointer, i),
                        event.getHistoricalPressure(pointer, i),
                        event.getHistoricalEventTime(i),
                        event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointer, i),
                    )
                }
                val tilt = event.getAxisValue(MotionEvent.AXIS_TILT, pointer)
                val orientation = event.getAxisValue(MotionEvent.AXIS_ORIENTATION, pointer)
                if (tilt != 0f) pens.observe(R.string.pen_seen_tilt)
                lastTilt = tilt
                lastOrientation = orientation
                val pressure = event.getPressure(pointer)
                if (pressure > 0f && pressure != 1f) pens.observe(R.string.pdf_pressure)
                append(event.getX(pointer), event.getY(pointer), pressure, event.eventTime, tilt, released)
                if (Build.VERSION.SDK_INT >= 34 && predicting && action == MotionEvent.ACTION_MOVE) {
                    predictor?.predict(System.nanoTime() + 8_000_000L)?.let {
                        if (it.x.isFinite() && it.y.isFinite() && paper.width() > 0f && paper.height() > 0f) {
                            val safePressure = if (pressure.isFinite()) (pressure / pressureRange).coerceIn(0f, 1f) else 0.5f
                            predicted = InkSample(
                                ((it.x - paper.left) / paper.width()).coerceIn(0f, 1f),
                                ((it.y - paper.top) / paper.height()).coerceIn(0f, 1f),
                                event.eventTime + 8L,
                                safePressure,
                            )
                            pens.observe(R.string.pen_seen_predict)
                        }
                        it.recycle()
                    }
                }
                if (straight != null) {
                    jet.cancel()
                } else {
                    jet.startOrAppend(active, live, predicted, lastTilt, lastOrientation, paper)
                }
                if (released) {
                    removeCallbacks(hold)
                    val hitIndices = if (pens.gestures.scratch && active.tool == "pen" && straight == null) {
                        scratchEraseIndices(
                            strokes.map { it.tool },
                            strokes.map { InkCodec.samples(it, aspect) },
                            live,
                            aspect,
                        )
                    } else null
                    if (hitIndices != null) {
                        jet.cancel()
                        ink.edit(strokes.filterIndexed { i, _ -> i !in hitIndices })
                        display(ink.strokes)
                    } else if (straight != null) {
                        val shape = checkNotNull(straight)
                        val stroke = InkCodec.strokeFromSamples(
                            active.tool,
                            active.inkFamily(),
                            active.color,
                            active.width,
                            active.opacity / 100f,
                            shape,
                            aspect,
                        )
                        ink.edit(strokes + stroke)
                        display(ink.strokes)
                    } else if (live.isNotEmpty()) {
                        val stroke = jet.buildLiveStroke() ?: InkCodec.strokeFromSamples(
                            active.tool,
                            active.inkFamily(),
                            active.color,
                            active.width,
                            active.opacity / 100f,
                            live,
                            aspect,
                        )
                        ink.edit(strokes + stroke)
                        display(ink.strokes)
                        jet.cancel()
                    }
                    straight = null
                    live.clear()
                }
            }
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
            if (browsing && target != null && !cancelled) {
                val point = Offset((event.x - paper.left) / paper.width(), (event.y - paper.top) / paper.height())
                if (down) movingWindow = magnified || zoom == 1f || target.bounds.contains(point)
                if (magnified || movingWindow || !moved) {
                    if (moved && action == MotionEvent.ACTION_MOVE) {
                        val delta = if (magnified) {
                            Offset((lastX - event.x) / paper.width(), (lastY - event.y) / paper.height())
                        } else {
                            Offset((event.x - lastX) / paper.width(), (event.y - lastY) / paper.height())
                        }
                        target.dragBy(delta, recordLineStart = !magnified)
                    } else if (!moved && !magnified && action == MotionEvent.ACTION_UP) {
                        target.moveTo(point, recordLineStart = true)
                    }
                    lastX = event.x
                    lastY = event.y
                    return true
                }
            }
            if (browsing && moved && action == MotionEvent.ACTION_MOVE && zoom > 1f) {
                place(paper.left + event.x - lastX, paper.top + event.y - lastY)
            }
            if (target == null && browsing && !cancelled && action == MotionEvent.ACTION_UP) {
                val densityScale = resources.displayMetrics.density
                if (moved) {
                    if (selection == null) {
                        pens.gestures.swipe(dx / densityScale, dy / densityScale, paper.width() > width + 1f)?.let(navigate)
                    }
                } else if (event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
                    if (tap(event)) performClick()
                } else cancelTap()
            }
        }
        val remaining = if (action == MotionEvent.ACTION_POINTER_UP && index == 0) 1 else 0
        lastX = event.getX(remaining)
        lastY = event.getY(remaining)
        return true
    }
}
