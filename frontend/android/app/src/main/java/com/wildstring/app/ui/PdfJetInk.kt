package com.wildstring.app.ui

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.widget.FrameLayout
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.InputToolType
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import com.wildstring.app.data.PdfStroke
import java.util.IdentityHashMap

/** Always-on Jetpack Ink renderer and low-latency front layer in 800-unit page-width space. */
internal class PdfJetInk(private val host: FrameLayout, private val aspect: Float) {
    private val front = InProgressStrokesView(host.context)
    private val renderer = CanvasStrokeRenderer.create()
    private val transform = Matrix()
    private val frontPaper = RectF()
    private var rendered = IdentityHashMap<PdfStroke, Stroke>()
    private val pending = mutableMapOf<InProgressStrokeId, PdfStroke>()
    private var id: InProgressStrokeId? = null
    private var sent = 0
    private var liveBatch: MutableStrokeInputBatch? = null
    private var activePen: PdfBrush? = null
    private var startTimeMs = 0L
    private var lastElapsedMs = 0L

    init {
        host.addView(front, FrameLayout.LayoutParams(-1, -1))
        front.addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
            override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
                // Transfer ownership from front layer to committed canvas in a single frame.
                for ((key, stroke) in strokes) {
                    val saved = pending.remove(key) ?: continue
                    rendered[saved] = stroke
                }
                front.removeFinishedStrokes(strokes.keys)
                host.invalidate()
            }
        })
    }

    private fun input(sample: InkSample, elapsedMs: Long, tilt: Float = 0f, orientation: Float = 0f) =
        StrokeInput().apply {
            update(
                x = sample.x.coerceIn(0f, 1f) * INK_STROKE_SPACE,
                y = sample.y.coerceIn(0f, 1f) * aspect * INK_STROKE_SPACE,
                elapsedTimeMillis = elapsedMs.coerceAtLeast(0L),
                toolType = InputToolType.STYLUS,
                pressure = sample.pressure.coerceIn(0f, 1f),
                tiltRadians = if (tilt > 0f) tilt else StrokeInput.NO_TILT,
                orientationRadians = if (tilt > 0f) orientation else StrokeInput.NO_ORIENTATION,
            )
        }

    fun startOrAppend(
        pen: PdfBrush,
        samples: List<InkSample>,
        prediction: InkSample?,
        tilt: Float,
        orientation: Float,
        paper: RectF,
    ) {
        if (samples.isEmpty()) return
        val key = id ?: run {
            startTimeMs = samples.first().timeMs
            lastElapsedMs = 0L
            activePen = pen
            sent = 1
            val firstInput = input(samples.first(), 0L, tilt, orientation)
            val batch = MutableStrokeInputBatch().apply { add(firstInput) }
            liveBatch = batch
            val matrix = Matrix().apply {
                setScale(paper.width() / INK_STROKE_SPACE, paper.width() / INK_STROKE_SPACE)
                postTranslate(paper.left, paper.top)
            }
            frontPaper.set(paper)
            front.startStroke(firstInput, pen.toJetBrush(), matrix).also { id = it }
        }
        val batch = liveBatch ?: return
        if (samples.size <= sent) {
            if (prediction != null) {
                val predElapsed = (prediction.timeMs - startTimeMs).coerceAtLeast(lastElapsedMs + 1L)
                front.addToStroke(
                    MutableStrokeInputBatch(),
                    key,
                    MutableStrokeInputBatch().apply { add(input(prediction, predElapsed, tilt, orientation)) },
                )
            }
            return
        }
        val delta = MutableStrokeInputBatch()
        for (i in sent..samples.lastIndex) {
            val s = samples[i]
            val elapsed = maxOf(lastElapsedMs, s.timeMs - startTimeMs)
            lastElapsedMs = elapsed
            val si = input(s, elapsed, tilt, orientation)
            delta.add(si)
            batch.add(si)
        }
        sent = samples.size
        if (prediction == null) {
            front.addToStroke(delta, key)
        } else {
            val predElapsed = maxOf(lastElapsedMs + 1L, prediction.timeMs - startTimeMs)
            front.addToStroke(
                delta,
                key,
                MutableStrokeInputBatch().apply { add(input(prediction, predElapsed, tilt, orientation)) },
            )
        }
    }

    fun buildLiveStroke(): PdfStroke? {
        val pen = activePen ?: return null
        val batch = liveBatch ?: return null
        if (batch.isEmpty()) return null
        return PdfStroke(
            tool = pen.tool,
            family = pen.inkFamily(),
            color = pen.color and 0xFFFFFF,
            size = pen.width.coerceIn(0.5f, 40f),
            epsilon = 0.05f,
            opacity = (pen.opacity / 100f).coerceIn(0f, 1f),
            inputs = InkCodec.encodeBatch(batch),
        )
    }

    fun finish(stroke: PdfStroke, lastSample: InkSample, tilt: Float = 0f, orientation: Float = 0f) {
        val key = id ?: return
        val elapsed = maxOf(lastElapsedMs, lastSample.timeMs - startTimeMs)
        pending[key] = stroke
        front.finishStroke(input(lastSample, elapsed, tilt, orientation), key)
        id = null
        liveBatch = null
        activePen = null
        lastElapsedMs = 0L
    }

    fun cancel() {
        id?.let { front.cancelStroke(it) }
        id = null
        liveBatch = null
        activePen = null
        sent = 0
        lastElapsedMs = 0L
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

    fun draw(canvas: Canvas, paper: RectF, stroke: PdfStroke, dx: Float = 0f, dy: Float = 0f) {
        if (canvas.isHardwareAccelerated && frontPaper == paper && pending.values.any { it === stroke }) return
        val geometry = rendered.getOrPut(stroke) { InkCodec.toJetStroke(stroke) }
        transform.setScale(paper.width() / INK_STROKE_SPACE, paper.width() / INK_STROKE_SPACE)
        transform.postTranslate(paper.left + dx * paper.width(), paper.top + dy * paper.height())
        // CanvasStrokeRenderer requires the caller to apply strokeToScreenTransform to the canvas.
        val save = canvas.save()
        canvas.concat(transform)
        renderer.draw(canvas, geometry, transform)
        canvas.restoreToCount(save)
    }

    fun drawPreview(canvas: Canvas, paper: RectF, pen: PdfBrush, samples: List<InkSample>) {
        if (samples.isEmpty()) return
        val batch = InkCodec.buildBatch(samples, aspect)
        val preview = Stroke(pen.toJetBrush(), batch)
        transform.setScale(paper.width() / INK_STROKE_SPACE, paper.width() / INK_STROKE_SPACE)
        transform.postTranslate(paper.left, paper.top)
        val save = canvas.save()
        canvas.concat(transform)
        renderer.draw(canvas, preview, transform)
        canvas.restoreToCount(save)
    }
}
