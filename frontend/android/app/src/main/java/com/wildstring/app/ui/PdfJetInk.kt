package com.wildstring.app.ui

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.widget.FrameLayout
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.withScale
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import com.wildstring.app.data.PdfStroke
import java.util.IdentityHashMap

/** Jetpack draws in 800 units per page width, the same space as the persisted pen widths. */
internal class PdfJetInk(private val host: FrameLayout, private val aspect: Float) {
    private val front = InProgressStrokesView(host.context)
    private val renderer = CanvasStrokeRenderer.create()
    private val transform = Matrix()
    private var rendered = IdentityHashMap<PdfStroke, Stroke>()
    private val pending = mutableMapOf<InProgressStrokeId, PdfStroke>()
    private var id: InProgressStrokeId? = null
    private var sent = 0

    init {
        host.addView(front, FrameLayout.LayoutParams(-1, -1))
        front.addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
            override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
                // The front layer and this view switch ownership in one frame, even for rapid writing.
                for ((key, stroke) in strokes) {
                    val saved = pending.remove(key) ?: continue
                    rendered[saved] = stroke
                }
                front.removeFinishedStrokes(strokes.keys)
                host.invalidate()
            }
        })
    }

    private fun brush(color: Int, opacity: Float, size: Float, varies: Boolean) =
        Brush.createWithColorIntArgb(if (varies) StockBrushes.pressurePen() else StockBrushes.marker(),
            color or ((opacity * 255 + .5f).toInt() shl 24), size, .05f)

    private fun input(point: List<Float>, index: Int, size: Float, width: Float?) = StrokeInput().apply {
        // A deterministic time base keeps replay consistent with the normalized server format.
        update(point[0] * 800f, point[1] * aspect * 800f, index * 8L, InputToolType.STYLUS,
            pressure = if (width == null) .5f else (width / (size * 2f)).coerceIn(0f, 1f))
    }

    fun add(pen: PdfBrush, points: List<List<Float>>, widths: List<Float>, prediction: Offset?, paper: RectF) {
        val key = id ?: run {
            sent = 1
            val matrix = Matrix().apply {
                setScale(paper.width() / 800f, paper.width() / 800f)
                postTranslate(paper.left, paper.top)
            }
            front.startStroke(input(points.first(), 0, pen.width, widths.firstOrNull()),
                brush(pen.color, pen.opacity / 100f, pen.width, pen.variable), matrix).also { id = it }
        }
        if (points.size <= sent) return
        val batch = MutableStrokeInputBatch()
        for (i in sent..points.lastIndex) batch.add(input(points[i], i, pen.width, widths.getOrNull(i)))
        sent = points.size
        if (prediction == null) front.addToStroke(batch, key)
        else front.addToStroke(batch, key, MutableStrokeInputBatch().add(
            input(listOf(prediction.x, prediction.y), sent, pen.width, widths.lastOrNull())))
    }

    fun finish(stroke: PdfStroke) {
        val key = id ?: return
        pending[key] = stroke
        front.finishStroke(input(stroke.points.last(), sent, stroke.width ?: 2.5f, stroke.widths?.last()), key)
        id = null
    }

    fun cancel() {
        id?.let { front.cancelStroke(it) }
        id = null
    }

    fun dispose() {
        cancel()
        host.removeView(front)
    }

    fun retain(strokes: List<PdfStroke>) {
        val next = IdentityHashMap<PdfStroke, Stroke>()
        for (stroke in strokes) rendered[stroke]?.let { next[stroke] = it }
        rendered = next
    }

    fun draw(canvas: Canvas, paper: RectF, stroke: PdfStroke) {
        if (pending.values.any { it === stroke }) return
        val geometry = rendered.getOrPut(stroke) {
            val marker = stroke.tool == "marker"
            val size = stroke.width ?: if (marker) 16f else 2.5f
            val batch = MutableStrokeInputBatch()
            stroke.points.forEachIndexed { i, p -> batch.add(input(p, i, size, stroke.widths?.get(i))) }
            Stroke(brush(stroke.color ?: if (marker) 0xFFB400 else 0x2455AB,
                stroke.opacity ?: if (marker) .42f else 1f, size, stroke.widths != null), batch)
        }
        transform.setScale(paper.width() / 800f, paper.width() / 800f)
        transform.postTranslate(paper.left, paper.top)
        canvas.withScale(1f / 800f, 1f / 800f) { renderer.draw(canvas, geometry, transform) }
    }
}
