package com.wildstring.app.ui

import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.withScale
import com.wildstring.app.R
import kotlin.math.*

/** Coordinates relative to the paper. Preserve nib texture in the sampled width profile. */
internal class PdfTrace(private val aspect: Float) {
    val points = mutableListOf<List<Float>>()
    val widths = mutableListOf<Float>()
    private var distance = 0f
    private var pressureWidth = 0f
    private var previousTime = 0L

    fun clear() {
        points.clear()
        widths.clear()
        distance = 0f
    }

    fun add(brush: PdfBrush, x: Float, y: Float, pressure: Float, final: Boolean, pageWidth: Float,
        time: Long = previousTime + 8, tilt: Float = 0f) {
        if (points.size >= 4096) return
        var px = x.coerceIn(0f, 1f)
        var py = y.coerceIn(0f, 1f)
        val last = points.lastOrNull()
        val elapsed = (time - previousTime).coerceAtLeast(1)
        if (last != null) {
            if ((abs(last[0] - px) + abs(last[1] - py) * aspect) * pageWidth < .5f) return
            val vx = px - last[0]
            val vy = (py - last[1]) * aspect
            val prev = points.getOrNull(points.size - 2)
            val direction = if (prev == null) 1f else {
                val ax = last[0] - prev[0]
                val ay = (last[1] - prev[1]) * aspect
                ((vx * ax + vy * ay) / (hypot(vx, vy) * hypot(ax, ay)).coerceAtLeast(1e-10f)).coerceIn(0f, 1f)
            }
            // Keep sharp turns and fast flicks close to the tip, damp tiny slow movements.
            val speed = hypot(vx, vy) * 800f / elapsed
            val k = if (final) 0f else brush.smoothing / 100f * direction / (1f + speed * .35f)
            px += (last[0] - px) * k
            py += (last[1] - py) * k
        }
        previousTime = time
        val dx = px - (last?.get(0) ?: px)
        val dy = py - (last?.get(1) ?: py)
        val length = hypot(dx, dy * aspect) * 800f
        val nib = brush.nib
        val count = if (nib == Nib.Dashed || nib == Nib.Pencil)
            ceil(length / 1.5f).toInt().coerceIn(1, 4096 - points.size) else 1
        val force = brush.pointWidth(if (final && pressure == 0f && last != null) .25f else pressure)
        val from = if (last == null) force else pressureWidth
        pressureWidth = from + ((force - from) * (elapsed / (elapsed + 4f)))
        for (i in 1..count) {
            val t = 1f - i.toFloat() / count
            points.add(listOf((px - dx * t).coerceIn(0f, 1f), (py - dy * t).coerceIn(0f, 1f)))
            if (brush.variable) {
                val d = distance + length * (1f - t)
                val weight = pressureWidth + (from - pressureWidth) * t
                widths.add(when {
                    nib == Nib.Dashed && d % 24f >= 14f -> .1f
                    nib == Nib.Pencil -> weight * (1 + sin(tilt)) * (.55f + .45f * abs(sin(d * 13f)))
                    brush.feel == "ink" -> weight * (.65f + .35f * min(1f, d / 5f)) *
                        (if (final && d > 5f) .55f else 1f) / (1f + min(.35f, .06f * length / elapsed))
                    else -> weight
                }.coerceIn(.1f, 40f))
            }
        }
        distance += length
    }
}

// One filled path per stroke prevents translucent joins from accumulating opacity.
internal fun Path.outlineSample(aspect: Float, points: List<List<Float>>, sizes: List<Float>, i: Int) {
    val x = points[i][0]
    val y = points[i][1] * aspect
    val r = sizes[i] / 1600f
    addCircle(x, y, r, Path.Direction.CW)
    if (i == 0) return
    val a = points[i - 1][0]
    val b = points[i - 1][1] * aspect
    val prev = sizes[i - 1] / 1600f
    val length = hypot(x - a, y - b)
    if (length == 0f) return
    val nx = (y - b) / length
    val ny = (a - x) / length
    moveTo(a + nx * prev, b + ny * prev)
    lineTo(x + nx * r, y + ny * r)
    lineTo(x - nx * r, y - ny * r)
    lineTo(a - nx * prev, b - ny * prev)
    close()
}


private data class TrialPoint(val x: Float, val y: Float, val pressure: Float, val time: Long)

@Composable
internal fun PenSample(brush: PdfBrush) {
    val sampleHeight = 76.dp
    val strokes = remember { mutableStateListOf<List<TrialPoint>>() }
    Box(Modifier.fillMaxWidth().height(sampleHeight).clip(MaterialTheme.shapes.medium)
        .background(lightColors.background), contentAlignment = Alignment.CenterStart) {
        if (brush.nib == Nib.Marker) {
            Text(stringResource(R.string.pdf_sample), Modifier.padding(start = 24.dp), color = lightColors.onBackground)
        }
        Canvas(Modifier.fillMaxSize().padding(end = 48.dp).testTag("pen-sample").pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val samples = mutableStateListOf<TrialPoint>()
                strokes.add(samples)
                samples.add(TrialPoint(down.position.x, down.position.y, down.pressure, down.uptimeMillis))
                while (true) {
                    val point = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (samples.size < 4096) samples.add(TrialPoint(point.position.x, point.position.y, point.pressure, point.uptimeMillis))
                    point.consume()
                    if (!point.pressed) break
                }
            }
        }) {
            val w = size.width
            val aspect = size.height / w
            val path = Path()
            val trace = PdfTrace(aspect)
            fun outline() {
                val sizes = if (brush.variable) trace.widths else List(trace.points.size) { brush.width }
                val weights = sizes.map { it * 800f / w * density }
                trace.points.indices.forEach { path.outlineSample(aspect, trace.points, weights, it) }
            }
            if (strokes.isEmpty()) {
                for (i in 0..90) {
                    val t = i / 90f
                    trace.add(brush, .1f + .82f * t, if (brush.tool == "marker") .5f else .5f + .24f * sin(13f * t),
                        .5f + .45f * sin(9f * t), i == 90, w)
                }
                outline()
            } else strokes.forEach { samples ->
                trace.clear()
                samples.forEachIndexed { i, (x, y, force, time) ->
                    trace.add(brush, x / w, y / size.height, force, i == samples.lastIndex, w, time)
                }
                outline()
            }
            val canvas = drawContext.canvas.nativeCanvas
            canvas.withScale(w, w) {
                drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = brush.color or ((brush.opacity * 255 / 100) shl 24)
                })
            }
        }
        if (strokes.isEmpty()) Text(stringResource(R.string.pdf_try),
            Modifier.align(Alignment.BottomEnd).padding(6.dp), style = MaterialTheme.typography.labelSmall,
            color = lightColors.onSurfaceVariant)
        if (strokes.isNotEmpty()) IconButton({ strokes.clear() }, Modifier.align(Alignment.CenterEnd)) {
            Icon(Icons.Default.Refresh, stringResource(R.string.pdf_sample_clear), tint = lightColors.onBackground)
        }
    }
}
