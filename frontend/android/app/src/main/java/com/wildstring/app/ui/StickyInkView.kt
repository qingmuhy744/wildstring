package com.wildstring.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.core.graphics.withClip
import com.wildstring.app.data.PdfStroke
import kotlin.math.hypot
import com.wildstring.app.ui.designsystem.PdfColors

/** Normalized center and magnification survive a switch between the dialog and the reading pane. */
internal class StickyViewport {
    var zoom by mutableFloatStateOf(1f)
    var x = .5f
    var y = .5f

    fun reset() {
        zoom = 1f
        x = .5f
        y = .5f
    }

    fun fit(width: Int, height: Int, paper: RectF) {
        val w = minOf(width.toFloat(), 2f * height) * zoom
        if (w <= 0f) return
        val h = w / 2
        val dx = minOf(.5f, width / (2 * w))
        val dy = minOf(.5f, height / (2 * h))
        x = x.coerceIn(dx, 1 - dx)
        y = y.coerceIn(dy, 1 - dy)
        val left = width / 2f - x * w
        val top = height / 2f - y * h
        paper.set(left, top, left + w, top + h)
    }
}

/** Keep the note at 2:1 in Ink coordinates, even when its viewport has a different shape. */
internal class StickyInkView(
    context: Context,
    private val viewport: StickyViewport,
    private val commit: (List<PdfStroke>) -> Boolean,
) : View(context) {
    // A note can resize or close while a stroke is still in flight. Draw its
    // preview and saved strokes together, with no separate surface to tear down.
    private val jet = InkStrokeRenderer(.5f)
    private var pen = PdfBrush.create(Nib.Ballpoint)
    private var eraser = false
    private val paper = RectF()
    private val pagePaint = Paint().apply { color = PdfColors.notePaper }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
    }
    private val samples = mutableListOf<InkSample>()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var strokes = emptyList<PdfStroke>()
    private var removing = false
    private val erased = mutableSetOf<Int>()
    private var segments = emptyList<List<InkSample>>()
    private var stylus = false
    private var pinching = false
    private var span = 0f
    private var centerX = 0f
    private var centerY = 0f

    fun show(value: List<PdfStroke>, brush: PdfBrush, erase: Boolean, edge: Int = edgePaint.color) {
        edgePaint.color = edge
        pen = brush
        eraser = erase
        if (strokes !== value) {
            strokes = value
            jet.retain(strokes)
        }
        viewport.fit(width, height, paper)
        invalidate()
    }

    // Another down/up may arrive before Compose supplies the next list to AndroidView.
    private fun applyEdit(next: List<PdfStroke>) {
        if (commit(next)) show(next, pen, eraser)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        viewport.fit(w, h, paper)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(paper, pagePaint)
        if (paper.height() < height || paper.width() < width) canvas.drawRect(paper, edgePaint)
        canvas.withClip(paper) {
            strokes.forEachIndexed { i, stroke -> if (i !in erased) jet.draw(canvas, paper, stroke) }
            if (samples.isNotEmpty() && (stylus || samples.size > 1)) jet.drawPreview(canvas, paper, pen, samples)
        }
    }

    private fun cancel() {
        samples.clear()
        erased.clear()
        segments = emptyList()
        invalidate()
    }

    private fun pinch(e: MotionEvent) {
        if (e.pointerCount != 2) return
        val x = (e.x + e.getX(1)) * .5f
        val y = (e.y + e.getY(1)) * .5f
        val length = hypot(e.x - e.getX(1), e.y - e.getY(1)).coerceAtLeast(1f)
        if (e.actionMasked == MotionEvent.ACTION_MOVE && span > 0) {
            val before = viewport.zoom
            viewport.zoom = (before * length / span).coerceIn(1f, 6f)
            val scale = viewport.zoom / before
            val offsetX = (x - (width / 2f)) / scale
            val offsetY = (y - (height / 2f)) / scale
            viewport.x = ((centerX - paper.left) - offsetX) / paper.width()
            viewport.y = ((centerY - paper.top) - offsetY) / paper.height()
            viewport.fit(width, height, paper)
            invalidate()
        }
        span = length
        centerX = x
        centerY = y
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            parent.requestDisallowInterceptTouchEvent(true)
            val tool = event.getToolType(0)
            stylus = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
            pinching = false
            span = 0f
            removing = eraser || tool == MotionEvent.TOOL_TYPE_ERASER
            if (removing) segments = strokes.map { InkCodec.samples(it, .5f) }
        } else if (action == MotionEvent.ACTION_CANCEL ||
            (Build.VERSION.SDK_INT >= 33 && ((event.flags and MotionEvent.FLAG_CANCELED) != 0) && event.actionIndex == 0)) {
            cancel()
            return true
        }
        if (!stylus && action == MotionEvent.ACTION_POINTER_DOWN) {
            cancel()
            pinching = true
        }
        if (pinching) {
            pinch(event)
            return true
        }
        if (action == MotionEvent.ACTION_POINTER_UP && event.actionIndex != 0) return true
        if (action != MotionEvent.ACTION_DOWN && samples.isEmpty() && !removing) return true
        for (i in 0..event.historySize) {
            val current = i == event.historySize
            val x = (if (current) event.x else event.getHistoricalX(i)) - paper.left
            val y = (if (current) event.y else event.getHistoricalY(i)) - paper.top
            if (removing) {
                val radius = 12 * resources.displayMetrics.density
                for ((index, line) in segments.withIndex()) {
                    if (index in erased) continue
                    if (line.touchesEraser(x, y, radius, paper.width(), paper.height())) erased.add(index)
                }
            } else if (x in 0f..paper.width() && y in 0f..paper.height()) {
                samples.add(InkSample(x / paper.width(), y / paper.height(),
                    if (current) event.eventTime else event.getHistoricalEventTime(i),
                    if (current) event.pressure else event.getHistoricalPressure(i)))
            }
        }
        invalidate()
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
            if (removing) {
                if (erased.isNotEmpty()) applyEdit(strokes.filterIndexed { index, _ -> index !in erased })
                erased.clear()
                segments = emptyList()
                removing = false
            } else if (samples.isNotEmpty()) {
                applyEdit(strokes + InkCodec.strokeFromSamples(
                    pen.tool, pen.inkFamily(), pen.color, pen.width, pen.opacity / 100f, samples, .5f,
                ))
                val first = samples.first()
                if (!stylus && action == MotionEvent.ACTION_UP &&
                    event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout() &&
                    samples.all { hypot((it.x - first.x) * paper.width(), (it.y - first.y) * paper.height()) <= touchSlop }
                ) performClick()
            }
            samples.clear()
        }
        return true
    }
}
