package com.wildstring.app.ui

import android.content.ClipData
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.wildstring.app.data.PdfStroke
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.*

internal class InkTransferProvider : FileProvider()

/** Tight transparent PNG crop rendered from Jetpack Ink outlines. */
internal fun inkBitmap(strokes: List<PdfStroke>, aspect: Float, maxEdge: Int): Bitmap {
    val jetStrokes = strokes.map { it to InkCodec.toJetStroke(it) }
    val bounds = RectF()
    var hasBounds = false
    for ((stroke, _) in jetStrokes) {
        val r = stroke.size * 0.55f
        for (sample in InkCodec.samples(stroke, aspect)) {
            val sx = sample.x * INK_STROKE_SPACE
            val sy = sample.y * aspect * INK_STROKE_SPACE
            if (!hasBounds) {
                bounds.set(sx - r, sy - r, sx + r, sy + r)
                hasBounds = true
            } else {
                bounds.union(sx - r, sy - r, sx + r, sy + r)
            }
        }
    }
    if (!hasBounds || bounds.width() <= 0f || bounds.height() <= 0f) {
        return Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
    }
    val pad = 4f
    val scale = (maxEdge - pad * 2) / maxOf(bounds.width(), bounds.height())
    val width = (bounds.width() * scale + pad * 2).roundToInt().coerceAtLeast(4)
    val height = (bounds.height() * scale + pad * 2).roundToInt().coerceAtLeast(4)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val matrix = Matrix().apply {
        setTranslate(-bounds.left, -bounds.top)
        postScale(scale, scale)
        postTranslate(pad, pad)
    }
    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val scratchPath = Path()
    for ((_, jet) in jetStrokes) {
        drawJetStrokePaths(canvas, extractJetStrokePaths(jet), matrix, fillPaint, scratchPath)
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
        preview.setTextColor(lightColors.onBackground.toArgb())
        view.drag(ClipData.newPlainText(label, text), preview)
    }
}

private fun View.drag(clip: ClipData, preview: View, flags: Int = 0): Boolean {
    val edge = View.MeasureSpec.makeMeasureSpec((144 * resources.displayMetrics.density).roundToInt(),
        View.MeasureSpec.AT_MOST)
    preview.setBackgroundColor(lightColors.background.toArgb())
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
