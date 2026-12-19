package com.wildstring.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.wildstring.app.data.PdfStroke
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** One page transform for the bitmap, saved strokes, and live stylus input. */
internal class PdfPageView(context: Context, private val bitmap: Bitmap) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val paper = RectF()
    private var zoom = 1f
    private var resetId = -1
    private var pen: String? = null
    private var strokes = emptyList<PdfStroke>()
    private var paths = emptyList<Path>()
    private var onChange: (List<PdfStroke>) -> Unit = {}
    private val erased = mutableSetOf<Int>()
    private val live = mutableListOf<List<Float>>()
    private val path = Path()
    private var lastX = 0f
    private var lastY = 0f
    private var stylusId = MotionEvent.INVALID_POINTER_ID
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (zoom * detector.scaleFactor).coerceIn(1f, 5f)
            val factor = next / zoom
            zoom = next
            place(detector.focusX + (paper.left - detector.focusX) * factor,
                detector.focusY + (paper.top - detector.focusY) * factor)
            return true
        }
    })

    fun show(value: List<PdfStroke>, tool: String?, reset: Int, change: (List<PdfStroke>) -> Unit) {
        pen = tool
        onChange = change
        if (reset != resetId) {
            zoom = 1f
            resetId = reset
            place(0f, 0f)
        }
        if (strokes !== value) {
            strokes = value
            paths = value.map { stroke ->
                Path().apply {
                    stroke.points.forEachIndexed { index, point ->
                        if (index == 0) moveTo(point[0], point[1] * aspect) else lineTo(point[0], point[1] * aspect)
                    }
                }
            }
            invalidate()
        }
    }

    private fun place(x: Float, y: Float) {
        val scale = min(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height) * zoom
        val w = bitmap.width * scale
        val h = bitmap.height * scale
        val left = if (w <= width) (width - w) / 2 else x.coerceIn(width - w, 0f)
        val top = if (h <= height) (height - h) / 2 else y.coerceIn(height - h, 0f)
        paper.set(left, top, left + w, top + h)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        zoom = 1f
        place(0f, 0f)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawBitmap(bitmap, null, paper, null)
        canvas.save()
        canvas.clipRect(paper)
        canvas.translate(paper.left, paper.top)
        canvas.scale(paper.width(), paper.width())
        paths.forEachIndexed { i, saved ->
            if (i !in erased) stroke(canvas, saved, strokes[i].tool, strokes[i].points)
        }
        if (live.isNotEmpty()) stroke(canvas, path, pen, live)
        canvas.restore()
    }

    private val aspect = bitmap.height.toFloat() / bitmap.width

    private fun stroke(canvas: Canvas, line: Path, tool: String?, points: List<List<Float>>) {
        val marker = tool == "marker"
        paint.color = if (marker) Color.argb(107, 255, 180, 0) else Color.rgb(36, 85, 171)
        paint.strokeWidth = (if (marker) 16f else 2.5f) / 800
        paint.style = Paint.Style.STROKE
        if (points.size == 1) canvas.drawPoint(points[0][0], points[0][1] * aspect, paint)
        else canvas.drawPath(line, paint)
    }

    private fun append(x: Float, y: Float) {
        if (live.size >= 4096) return
        val px = ((x - paper.left) / paper.width()).coerceIn(0f, 1f)
        val py = ((y - paper.top) / paper.height()).coerceIn(0f, 1f)
        val last = live.lastOrNull()
        if (last != null && abs(last[0] - px) + abs(last[1] - py) < .0004f) return
        if (live.isEmpty()) path.moveTo(px, py * aspect) else path.lineTo(px, py * aspect)
        live.add(listOf(px, py))
    }

    private fun erase(x: Float, y: Float) {
        val radius = 12 * resources.displayMetrics.density
        val pageX = x - paper.left
        val pageY = y - paper.top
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val index = event.actionIndex
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val tool = event.getToolType(index)
        if (action == MotionEvent.ACTION_DOWN) {
            stylusId = MotionEvent.INVALID_POINTER_ID
            erased.clear()
            parent.requestDisallowInterceptTouchEvent(true)
        }
        if (down && pen != null && paper.contains(event.getX(index), event.getY(index)) &&
            (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER)) {
            stylusId = event.getPointerId(index)
            live.clear()
            path.rewind()
        }
        // Pointer indices change when a resting finger lifts. Follow only the original pen ID.
        val pointer = event.findPointerIndex(stylusId)
        if (pointer >= 0) {
            val released = action == MotionEvent.ACTION_UP ||
                (action == MotionEvent.ACTION_POINTER_UP && index == pointer)
            if (action == MotionEvent.ACTION_CANCEL || pen == null) {
                live.clear()
                erased.clear()
                stylusId = MotionEvent.INVALID_POINTER_ID
            } else if (pen == "eraser" || event.getToolType(pointer) == MotionEvent.TOOL_TYPE_ERASER) {
                erase(event.getX(pointer), event.getY(pointer))
                // A whole eraser gesture is one edit, even across many motion events.
                if (released && erased.isNotEmpty()) {
                    onChange(strokes.filterIndexed { i, _ -> i !in erased })
                    erased.clear()
                }
            } else {
                for (i in 0 until event.historySize) {
                    append(event.getHistoricalX(pointer, i), event.getHistoricalY(pointer, i))
                }
                append(event.getX(pointer), event.getY(pointer))
                if (released) {
                    onChange(strokes + PdfStroke(checkNotNull(pen), live.toList()))
                    live.clear()
                }
            }
            if (released) stylusId = MotionEvent.INVALID_POINTER_ID
            invalidate()
        } else {
            pinch.onTouchEvent(event)
            if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1 && zoom > 1f) {
                place(paper.left + event.x - lastX, paper.top + event.y - lastY)
            }
        }
        lastX = event.x
        lastY = event.y
        return true
    }
}
