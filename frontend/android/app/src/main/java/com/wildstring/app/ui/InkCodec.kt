package com.wildstring.app.ui

import android.util.Base64
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.SelfOverlap
import androidx.ink.brush.StockBrushes
import androidx.ink.storage.StrokeInputBatchSerialization
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import androidx.ink.strokes.StrokeInputBatch
import com.wildstring.app.data.PdfStroke
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.WeakHashMap

/** Normalized page coordinate sample ([x], [y] in 0..1) paired with real elapsed ms and pressure. */
internal data class InkSample(
    val x: Float,
    val y: Float,
    val timeMs: Long = 0L,
    val pressure: Float = 0.5f,
)

internal const val INK_STROKE_SPACE = 800f

internal fun PdfBrush.inkFamily(): String = when {
    nib == Nib.Marker -> "highlighter"
    nib == Nib.Dashed -> "dashed_line"
    pressure || nib == Nib.Fountain || nib == Nib.Brush || nib == Nib.Pencil -> "pressure_pen"
    else -> "marker"
}

internal fun inkBrushFamily(family: String) = when (family) {
    "highlighter" -> StockBrushes.highlighter(SelfOverlap.DISCARD)
    "dashed_line" -> StockBrushes.dashedLine()
    "pressure_pen" -> StockBrushes.pressurePen()
    else -> StockBrushes.marker()
}

internal fun inkBrush(family: String, color: Int, opacity: Float, size: Float, epsilon: Float = 0.05f): Brush {
    val alpha = (opacity * 255f + 0.5f).toInt().coerceIn(0, 255)
    return Brush.createWithColorIntArgb(inkBrushFamily(family), (color and 0xFFFFFF) or (alpha shl 24), size, epsilon)
}

internal fun PdfBrush.toJetBrush(): Brush =
    inkBrush(inkFamily(), color, opacity / 100f, width.coerceIn(0.5f, 40f), 0.05f)

internal fun PdfStroke.toJetBrush(): Brush =
    inkBrush(family, color, opacity.coerceIn(0f, 1f), size.coerceIn(0.5f, 40f), epsilon.coerceIn(0.001f, 2f))

internal object InkCodec {
    private val sampleCache = WeakHashMap<String, List<InkSample>>()

    fun encodeBatch(batch: StrokeInputBatch): String {
        val out = ByteArrayOutputStream()
        StrokeInputBatchSerialization.encode(batch, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun decodeBatch(encoded: String): StrokeInputBatch {
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        return StrokeInputBatchSerialization.decode(ByteArrayInputStream(bytes))
    }

    fun buildBatch(samples: List<InkSample>, aspect: Float): MutableStrokeInputBatch {
        val batch = MutableStrokeInputBatch()
        if (samples.isEmpty() || !aspect.isFinite() || aspect <= 0f) return batch
        val scratch = StrokeInput()
        val baseTime = samples.first().timeMs
        var lastTime = 0L
        var lastX = Float.NaN
        var lastY = Float.NaN
        samples.forEachIndexed { index, sample ->
            val sx = (if (sample.x.isFinite()) sample.x.coerceIn(0f, 1f) else 0f) * INK_STROKE_SPACE
            val sy = (if (sample.y.isFinite()) sample.y.coerceIn(0f, 1f) else 0f) * aspect * INK_STROKE_SPACE
            val time = if (index == 0) 0L else maxOf(lastTime, sample.timeMs - baseTime)
            if (index > 0 && sx == lastX && sy == lastY && time == lastTime) return@forEachIndexed
            val pressure = if (sample.pressure.isFinite()) sample.pressure.coerceIn(0f, 1f) else 0.5f
            scratch.update(
                x = sx,
                y = sy,
                elapsedTimeMillis = time,
                toolType = InputToolType.STYLUS,
                pressure = pressure,
            )
            batch.add(scratch)
            lastX = sx
            lastY = sy
            lastTime = time
        }
        return batch
    }

    fun encodeSamples(samples: List<InkSample>, aspect: Float): String =
        encodeBatch(buildBatch(samples, aspect))

    fun strokeFromSamples(
        tool: String,
        family: String,
        color: Int,
        size: Float,
        opacity: Float,
        samples: List<InkSample>,
        aspect: Float,
        epsilon: Float = 0.05f,
    ): PdfStroke = PdfStroke(
        tool = tool,
        family = family,
        color = color and 0xFFFFFF,
        size = size.coerceIn(0.5f, 40f),
        epsilon = epsilon.coerceIn(0.001f, 2f),
        opacity = opacity.coerceIn(0f, 1f),
        inputs = encodeSamples(samples, aspect),
    )

    fun toJetStroke(stroke: PdfStroke): Stroke = Stroke(stroke.toJetBrush(), decodeBatch(stroke.inputs))

    fun samples(stroke: PdfStroke, aspect: Float): List<InkSample> {
        synchronized(sampleCache) {
            sampleCache[stroke.inputs]?.let { return it }
        }
        val batch = decodeBatch(stroke.inputs)
        val decoded = ArrayList<InkSample>(batch.size)
        val scratch = StrokeInput()
        val safeAspect = aspect.coerceAtLeast(0.01f)
        for (i in 0 until batch.size) {
            batch.populate(i, scratch)
            decoded.add(
                InkSample(
                    x = (scratch.x / INK_STROKE_SPACE).coerceIn(0f, 1f),
                    y = (scratch.y / (INK_STROKE_SPACE * safeAspect)).coerceIn(0f, 1f),
                    timeMs = scratch.elapsedTimeMillis,
                    pressure = if (scratch.hasPressure) scratch.pressure.coerceIn(0f, 1f) else 0.5f,
                )
            )
        }
        synchronized(sampleCache) {
            if (sampleCache.size > 2048) sampleCache.clear()
            sampleCache[stroke.inputs] = decoded
        }
        return decoded
    }

    fun pointCount(stroke: PdfStroke): Int {
        synchronized(sampleCache) {
            sampleCache[stroke.inputs]?.let { return it.size }
        }
        return decodeBatch(stroke.inputs).size
    }
}
