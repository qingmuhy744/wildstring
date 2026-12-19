package com.wildstring.app.ui

import android.content.ClipData
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.wildstring.app.data.PdfStroke
import java.io.File
import java.io.IOException
import java.util.Collections
import kotlin.math.roundToInt
import kotlinx.coroutines.*

internal class InkTransferProvider : FileProvider()

/** Tight crop in page-width units, including the round tips of single-point strokes. */
internal fun inkBitmap(strokes: List<PdfStroke>, aspect: Float, maxEdge: Int): Bitmap {
    val bounds = RectF()
    val paths = strokes.map { stroke ->
        val widths = stroke.widths ?: Collections.nCopies(stroke.points.size,
            stroke.width ?: if (stroke.tool == "marker") 16f else 2.5f)
        Path().apply {
            stroke.points.forEachIndexed { i, (x, y) ->
                val r = widths[i] / 1600f
                bounds.union(x - r, y * aspect - r, x + r, y * aspect + r)
                outlineSample(aspect, stroke.points, widths, i)
            }
        }
    }
    val scale = (maxEdge - 4) / maxOf(bounds.width(), bounds.height())
    val bitmap = Bitmap.createBitmap((bounds.width() * scale).roundToInt() + 4,
        (bounds.height() * scale).roundToInt() + 4, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.translate(2f, 2f)
    canvas.scale(scale, scale)
    canvas.translate(-bounds.left, -bounds.top)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    strokes.forEachIndexed { i, stroke ->
        val marker = stroke.tool == "marker"
        val color = stroke.color ?: if (marker) 0xFFB400 else 0x2455AB
        val alpha = stroke.opacity?.let { (it * 255).roundToInt() } ?: if (marker) 107 else 255
        paint.color = color or (alpha shl 24)
        canvas.drawPath(paths[i], paint)
    }
    return bitmap
}

private const val TRANSFER_LIFETIME_MS = 10 * 60 * 1000L

@Composable
internal fun InkDragHandle(strokes: List<PdfStroke>, aspect: Float, label: String, failure: String) {
    TransferHandle(label, failure) { view ->
        val context = view.context
        val (bitmap, clip) = withContext(Dispatchers.IO) {
            val image = inkBitmap(strokes, aspect, 1536)
            val folder = File(context.cacheDir, "ink-transfer")
            folder.mkdirs()
            val expired = System.currentTimeMillis() - TRANSFER_LIFETIME_MS
            folder.listFiles()?.forEach { if (it.lastModified() < expired) it.delete() }
            val file = File.createTempFile("ink-", ".png", folder)
            // The receiving app may open the URI after this selection leaves composition.
            CoroutineScope(Dispatchers.IO).launch {
                delay(TRANSFER_LIFETIME_MS)
                file.delete()
            }
            file.outputStream().use {
                if (!image.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException()
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.ink", file)
            image to ClipData.newUri(context.contentResolver, label, uri)
        }
        val preview = ImageView(context).apply {
            adjustViewBounds = true
            setImageBitmap(bitmap)
        }
        view.drag(clip, preview, View.DRAG_FLAG_GLOBAL_URI_READ)
    }
}

@Composable
internal fun TextDragHandle(text: String, label: String, failure: String) {
    TransferHandle(label, failure) { view ->
        val preview = TextView(view.context)
        preview.text = text
        preview.maxLines = 2
        preview.setTextColor(0xFF292824.toInt())
        view.drag(ClipData.newPlainText(label, text), preview)
    }
}

private fun View.drag(clip: ClipData, preview: View, flags: Int = 0): Boolean {
    val edge = View.MeasureSpec.makeMeasureSpec((144 * resources.displayMetrics.density).roundToInt(),
        View.MeasureSpec.AT_MOST)
    preview.setBackgroundColor(0xFFF6F3ED.toInt())
    preview.measure(edge, edge)
    preview.layout(0, 0, preview.measuredWidth, preview.measuredHeight)
    return startDragAndDrop(clip, View.DragShadowBuilder(preview), null, View.DRAG_FLAG_GLOBAL or flags)
}

@Composable
private fun TransferHandle(label: String, failure: String, start: suspend (View) -> Boolean) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    Icon(Icons.Default.DragIndicator, label, Modifier.size(48.dp).clip(CircleShape)
        .combinedClickable(role = Role.Button,
            onClick = { Toast.makeText(view.context, label, Toast.LENGTH_SHORT).show() },
            onLongClick = {
                scope.launch {
                    val started = try {
                        start(view)
                    } catch (_: IOException) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                    if (!started) Toast.makeText(view.context, failure, Toast.LENGTH_SHORT).show()
                }
            }).padding(12.dp))
}
