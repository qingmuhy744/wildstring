package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.wildstring.app.R
import kotlinx.coroutines.CancellationException
import com.wildstring.app.ui.designsystem.WildStringShapes

internal class WritingWindow(private val aspect: Float) {
    var center by mutableStateOf(Offset(.5f, .5f))
    var lineStartX by mutableFloatStateOf(.5f)
    var zoom by mutableIntStateOf(3)
    var viewport by mutableFloatStateOf(.25f)

    private fun size(): Pair<Float, Float> {
        val w = minOf(1f / zoom, aspect / viewport)
        val h = (w * viewport / aspect).coerceAtMost(1f)
        return w to h
    }

    val bounds: Rect get() {
        val (w, h) = size()
        val x = (center.x - w / 2).coerceIn(0f, 1f - w)
        val y = (center.y - h / 2).coerceIn(0f, 1f - h)
        return Rect(x, y, x + w, y + h)
    }

    fun clamp(point: Offset): Offset {
        val (w, h) = size()
        return Offset(
            point.x.coerceIn(w / 2f, 1f - w / 2f),
            point.y.coerceIn(h / 2f, 1f - h / 2f),
        )
    }

    fun moveTo(point: Offset, recordLineStart: Boolean = true) {
        val clamped = clamp(point)
        center = clamped
        if (recordLineStart) lineStartX = clamped.x
    }

    /** Always step from the current clamped center so reversing away from an edge responds immediately. */
    fun dragBy(delta: Offset, recordLineStart: Boolean) {
        moveTo(bounds.center + delta, recordLineStart = recordLineStart)
    }

    fun nextLine() {
        val box = bounds
        center = clamp(Offset(lineStartX, box.center.y + box.height * .85f))
    }
}

@Composable
internal fun ColumnScope.PdfWritingWindow(
    lens: WritingWindow, bitmap: Bitmap, pens: PdfPens, ink: PdfInkState, lines: List<List<Float>>,
    render: suspend (PdfRegion) -> Bitmap, close: () -> Unit,
) {
    var region by remember { mutableStateOf<PdfRegion?>(null) }
    var tile by remember { mutableStateOf<Pair<PdfRegion, Bitmap>?>(null) }
    LaunchedEffect(region) {
        val request = region
        // Keep the base page usable when the high-resolution tile is unavailable.
        tile = try { request?.let { it to render(it) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    val feedback = LocalTactileFeedback.current
    Box(Modifier.weight(.68f).fillMaxWidth().clipToBounds()) {
        AndroidView(
            factory = { PdfPageView(it, bitmap, pens, { region = it }, {}, {}, {}, ink, false,
                magnified = true, feedback = feedback) },
            modifier = Modifier.fillMaxSize().testTag("pdf-writing").onSizeChanged {
                if (it.width > 0 && it.height > 0) lens.viewport = it.height.toFloat() / it.width
            },
            update = { view ->
                view.lens(lens)
                view.show(ink.strokes, ink.ready, 0, 1f, lines, tile)
            },
        )
        // Float controls opposite the movable pen rail so neither obscures the other.
        val controlsAlign = if (pens.x < 0.5f) Alignment.TopEnd else Alignment.TopStart
        Surface(
            modifier = Modifier.align(controlsAlign).padding(10.dp).testTag("pdf-lens-controls"),
            shape = WildStringShapes.floatingPanel,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TextButton(
                    onClick = { lens.zoom = if (lens.zoom == 4) 2 else lens.zoom + 1 },
                    modifier = Modifier.testTag("pdf-lens-scale"),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Text(
                        "${lens.zoom}×",
                        style = WildStringType.numeric(MaterialTheme.typography.labelLarge),
                    )
                }
                TextButton(
                    onClick = lens::nextLine,
                    modifier = Modifier.testTag("pdf-lens-newline"),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardReturn,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.ink_newline))
                }
                IconButton(close, Modifier.testTag("pdf-lens-close")) {
                    Icon(Icons.Default.Close, stringResource(R.string.close))
                }
            }
        }
    }
}
