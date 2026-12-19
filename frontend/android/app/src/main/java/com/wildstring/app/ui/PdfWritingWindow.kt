package com.wildstring.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.wildstring.app.R
import kotlinx.coroutines.CancellationException

internal class WritingWindow(private val aspect: Float) {
    var center by mutableStateOf(Offset(.5f, .5f))
    var zoom by mutableIntStateOf(3)
    var viewport by mutableFloatStateOf(.25f)
    val bounds: Rect get() {
        val w = minOf(1f / zoom, aspect / viewport)
        val h = (w * viewport / aspect).coerceAtMost(1f)
        val x = (center.x - w / 2).coerceIn(0f, 1f - w)
        val y = (center.y - h / 2).coerceIn(0f, 1f - h)
        return Rect(x, y, x + w, y + h)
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
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.ink_position), Modifier.weight(1f), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall)
        TextButton({ lens.zoom = if (lens.zoom == 4) 2 else lens.zoom + 1 }, Modifier.testTag("pdf-lens-scale")) {
            Text("${lens.zoom}×")
        }
        TextButton({ lens.center = lens.bounds.run { Offset(center.x, center.y + height * .85f) } }) {
            Text(stringResource(R.string.ink_next_line))
        }
        IconButton(close, Modifier.testTag("pdf-lens-close")) { Icon(Icons.Default.Close, stringResource(R.string.close)) }
    }
    AndroidView(
        factory = { PdfPageView(it, bitmap, pens, { region = it }, {}, {}, {}, ink, false, magnified = true) },
        modifier = Modifier.weight(.68f).fillMaxWidth().clipToBounds().testTag("pdf-writing").onSizeChanged {
            if (it.width > 0 && it.height > 0) lens.viewport = it.height.toFloat() / it.width
        },
        update = { view ->
            view.lens(lens)
            view.show(ink.strokes, ink.ready, 0, 1f, lines, tile)
        },
    )
}
