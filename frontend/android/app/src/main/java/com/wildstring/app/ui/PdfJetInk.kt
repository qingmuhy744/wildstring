package com.wildstring.app.ui

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import androidx.ink.brush.InputToolType
import androidx.ink.geometry.outlinesToPath
import androidx.ink.strokes.InProgressStroke
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import com.wildstring.app.data.PdfStroke
import java.util.IdentityHashMap

/** Cached Jetpack Ink outline paths extracted on CPU (FP32) to bypass Canvas.drawMesh half3 unpacking bugs on mobile GPUs. */
internal data class CachedJetInk(val colorIntArgb: Int, val paths: List<Path>)

internal fun extractJetStrokePaths(stroke: Stroke): CachedJetInk {
    val shape = stroke.shape
    val groups = shape.getRenderGroupCount()
    if (groups <= 0) return CachedJetInk(stroke.brush.colorIntArgb, emptyList())
    val paths = ArrayList<Path>(groups)
    for (group in 0 until groups) {
        if (shape.getOutlineCount(group) > 0) {
            paths.add(shape.outlinesToPath(group))
        }
    }
    return CachedJetInk(stroke.brush.colorIntArgb, paths)
}

internal fun drawJetStrokePaths(
    canvas: Canvas,
    ink: CachedJetInk,
    transform: Matrix,
    paint: Paint,
    scratchPath: Path,
) {
    if (ink.paths.isEmpty()) return
    paint.color = ink.colorIntArgb
    if (Build.VERSION.SDK_INT >= 28) {
        val save = canvas.save()
        canvas.concat(transform)
        for (path in ink.paths) {
            canvas.drawPath(path, paint)
        }
        canvas.restoreToCount(save)
    } else {
        // Matches Jetpack Ink CanvasPathRenderer: avoid pre-API-28 scaled canvas.drawPath AA artifacts.
        for (path in ink.paths) {
            path.transform(transform, scratchPath)
            canvas.drawPath(scratchPath, paint)
        }
    }
}

/** Jetpack Ink paths shared by the page and the resizable note canvas. */
internal class InkStrokeRenderer(private val aspect: Float) {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val scratchPath = Path()
    private val transform = Matrix()
    private var rendered = IdentityHashMap<PdfStroke, CachedJetInk>()

    fun retain(strokes: List<PdfStroke>) {
        val next = IdentityHashMap<PdfStroke, CachedJetInk>()
        for (stroke in strokes) rendered[stroke]?.let { next[stroke] = it }
        rendered = next
    }

    fun draw(canvas: Canvas, paper: RectF, stroke: PdfStroke, dx: Float = 0f, dy: Float = 0f) {
        val cached = rendered.getOrPut(stroke) { extractJetStrokePaths(InkCodec.toJetStroke(stroke)) }
        drawPaths(canvas, paper, cached, dx, dy)
    }

    internal fun drawPaths(canvas: Canvas, paper: RectF, cached: CachedJetInk, dx: Float = 0f, dy: Float = 0f) {
        transform.setScale(paper.width() / INK_STROKE_SPACE, paper.width() / INK_STROKE_SPACE)
        transform.postTranslate(paper.left + dx * paper.width(), paper.top + dy * paper.height())
        // Draw PartitionedMesh outlines via Skia Path instead of Canvas.drawMesh to avoid FP16 UByte3 unpacking artifacts.
        drawJetStrokePaths(canvas, cached, transform, fillPaint, scratchPath)
    }

    fun drawPreview(canvas: Canvas, paper: RectF, pen: PdfBrush, samples: List<InkSample>) {
        if (samples.isEmpty()) return
        val batch = InkCodec.buildBatch(samples, aspect)
        val preview = Stroke(pen.toJetBrush(), batch)
        drawPaths(canvas, paper, extractJetStrokePaths(preview))
    }
}

/** Draw on the page frame itself. A separate Ink surface can outlive a rapidly detached page. */
internal class PdfJetInk(private val aspect: Float) {
    // Compose emits $stable on both superclass and subclass, so compose instead of inheriting (CodeQL alert 468).
    private val renderer = InkStrokeRenderer(aspect)
    private val stroke by lazy(LazyThreadSafetyMode.NONE) { InProgressStroke() }
    private var sent = 0
    private var liveBatch: MutableStrokeInputBatch? = null
    private var activePen: PdfBrush? = null
    private var startTimeMs = 0L
    private var lastElapsedMs = 0L
    private var lastX = Float.NaN
    private var lastY = Float.NaN
    private var strokeHasTilt = false

    companion object {
        private const val TWO_PI = (2.0 * Math.PI).toFloat()
        private const val HALF_PI = (Math.PI / 2.0).toFloat()

        private fun safeUnit(v: Float, fallback: Float = 0f): Float =
            if (v.isFinite()) v.coerceIn(0f, 1f) else fallback

        internal fun normalizeTilt(raw: Float): Float =
            if (raw.isFinite()) raw.coerceIn(0f, HALF_PI) else 0f

        internal fun normalizeOrientation(raw: Float): Float {
            if (!raw.isFinite()) return 0f
            var r = raw % TWO_PI
            if (r < 0f) r += TWO_PI
            return if (r >= TWO_PI) 0f else r
        }
    }

    private fun input(sample: InkSample, elapsedMs: Long, tilt: Float = 0f, orientation: Float = 0f) =
        StrokeInput().apply {
            // libink requires consistent tilt/orientation presence across a batch, tilt in [0, pi/2], orientation in [0, 2*pi).
            update(
                x = safeUnit(sample.x) * INK_STROKE_SPACE,
                y = safeUnit(sample.y) * aspect * INK_STROKE_SPACE,
                elapsedTimeMillis = elapsedMs.coerceAtLeast(0L),
                toolType = InputToolType.STYLUS,
                pressure = safeUnit(sample.pressure, 0.5f),
                tiltRadians = if (strokeHasTilt) normalizeTilt(tilt) else StrokeInput.NO_TILT,
                orientationRadians = if (strokeHasTilt) normalizeOrientation(orientation) else StrokeInput.NO_ORIENTATION,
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
        if (samples.isEmpty() || !paper.width().isFinite() || paper.width() <= 0f || !aspect.isFinite() || aspect <= 0f) return
        val batch = liveBatch ?: run {
            startTimeMs = samples.first().timeMs
            lastElapsedMs = 0L
            lastX = Float.NaN
            lastY = Float.NaN
            strokeHasTilt = tilt.isFinite() && tilt > 0f
            activePen = pen
            sent = 0
            stroke.start(pen.toJetBrush())
            MutableStrokeInputBatch().also { liveBatch = it }
        }
        val delta = MutableStrokeInputBatch()
        if (samples.size > sent) {
            for (i in sent..samples.lastIndex) {
                val s = samples[i]
                val elapsed = maxOf(lastElapsedMs, s.timeMs - startTimeMs)
                val si = input(s, elapsed, tilt, orientation)
                // libink rejects duplicate (position, elapsed_time) pairs in a batch.
                if (si.x == lastX && si.y == lastY && elapsed == lastElapsedMs) continue
                delta.add(si)
                batch.add(si)
                lastX = si.x
                lastY = si.y
                lastElapsedMs = elapsed
            }
            sent = samples.size
        }
        val predictions = MutableStrokeInputBatch()
        if (prediction != null && prediction.x.isFinite() && prediction.y.isFinite()) {
            val elapsed = maxOf(lastElapsedMs + 1L, prediction.timeMs - startTimeMs)
            predictions.add(input(prediction, elapsed, tilt, orientation))
        }
        // Predictions affect the live shape only. Persist just the measured samples in batch.
        stroke.enqueueInputs(delta, predictions)
    }

    fun retain(strokes: List<PdfStroke>) = renderer.retain(strokes)

    fun draw(canvas: Canvas, paper: RectF, stroke: PdfStroke, dx: Float = 0f, dy: Float = 0f) =
        renderer.draw(canvas, paper, stroke, dx, dy)

    fun drawPreview(canvas: Canvas, paper: RectF, pen: PdfBrush, samples: List<InkSample>) =
        renderer.drawPreview(canvas, paper, pen, samples)

    fun drawLive(canvas: Canvas, paper: RectF) {
        if (liveBatch == null) return
        stroke.updateShape()
        renderer.drawPaths(canvas, paper, extractJetStrokePaths(stroke.toImmutable()))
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

    fun cancel() {
        liveBatch = null
        activePen = null
    }
}
