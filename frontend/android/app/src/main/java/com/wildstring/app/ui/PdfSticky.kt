package com.wildstring.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.automirrored.filled.StickyNote2
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.wildstring.app.R
import com.wildstring.app.data.*
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException

internal class PdfStickies(val root: String, val api: Api, val owner: RequestOwner) {
    var pins by mutableStateOf(emptyList<PdfPin>())
    var placing by mutableStateOf(false)
    var editor by mutableStateOf<PdfPin?>(null)
    var refresh by mutableIntStateOf(0)
    var failure by mutableStateOf<String?>(null)

    fun place(page: Int, x: Float, y: Float) {
        placing = false
        editor = PdfPin(UUID.randomUUID().toString(), page, x, y)
    }
}

@Composable
internal fun PdfStickies.SyncAndEdit() {
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(this, refresh) {
        val job = scope.launch {
            failure = null
            try {
                pins = api.pdfPins("$root/stickies", owner)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                pins = emptyList()
                failure = friendlyError(e)
            }
        }
        onPauseOrDispose { job.cancel() }
    }
    editor?.let { pin ->
        key(pin.id) { StickyEditor(pin) }
    }
}

@Composable
internal fun StickyMarker(pin: PdfPin, paper: () -> Rect, open: () -> Unit) {
    IconButton(open, Modifier.offset {
        val frame = paper()
        val radius = 24.dp.roundToPx()
        IntOffset((frame.left + frame.width * pin.x).roundToInt() - radius,
            (frame.top + frame.height * pin.y).roundToInt() - radius)
    }.size(48.dp).testTag("pdf-sticky-marker")) {
        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primary) {
            Icon(Icons.AutoMirrored.Filled.StickyNote2, pin.text.ifEmpty { stringResource(R.string.pdf_sticky_handwritten) },
                Modifier.padding(3.dp).size(18.dp))
        }
    }
}

@Composable
private fun PdfStickies.StickyEditor(pin: PdfPin) {
    val scope = rememberCoroutineScope()
    val path = "$root/${pin.page}/stickies/${pin.id}"
    var original by remember { mutableStateOf<PdfSticky?>(null) }
    var text by remember { mutableStateOf("") }
    var strokes by remember { mutableStateOf(emptyList<PdfStroke>()) }
    var handwriting by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    val conflict = stringResource(R.string.pdf_sticky_conflict)
    val full = stringResource(R.string.pdf_sticky_full)
    LaunchedEffect(retry) {
        error = null
        try {
            val value = if (pin.version == 0) PdfSticky(pin.x, pin.y, "", emptyList(), 0)
                else api.pdfSticky(path, owner)
            original = value
            text = value.text
            strokes = value.strokes
            handwriting = strokes.isNotEmpty()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = friendlyError(e) }
    }
    val initial = original
    val dirty = initial != null && (initial.text != text || initial.strokes != strokes)
    fun close() {
        if (saving) return
        if (dirty) discard = true else editor = null
    }
    fun commit(delete: Boolean) {
        if (initial == null || saving) return
        saving = true
        error = null
        scope.launch {
            try {
                if (delete) api.deletePdfSticky(path, initial.version, owner)
                else api.savePdfSticky(path, initial.copy(text = text.trim(), strokes = strokes), owner)
                refresh++
                editor = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = if (e is HttpException && e.code() == 409) conflict else friendlyError(e)
                refresh++
            } finally { saving = false }
        }
    }

    AlertDialog(
        onDismissRequest = ::close,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.pdf_sticky), Modifier.weight(1f))
                if (handwriting) {
                    IconButton({ strokes = strokes.dropLast(1); error = null }, Modifier.testTag("sticky-undo"), enabled = !saving && strokes.isNotEmpty()) {
                        Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.pdf_undo))
                    }
                }
                if (pin.version > 0) IconButton({ confirmDelete = true }, enabled = !saving) {
                    Icon(Icons.Default.DeleteOutline, stringResource(R.string.delete))
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (initial == null) {
                    if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else TextButton({ retry++ }) { Text(stringResource(R.string.books_retry)) }
                } else {
                    if (pin.version == 0) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!handwriting, { handwriting = false }, { Text(stringResource(R.string.pdf_sticky_text)) },
                            enabled = strokes.isEmpty() && !saving)
                        FilterChip(handwriting, { handwriting = true }, { Text(stringResource(R.string.pdf_sticky_ink)) },
                            enabled = text.isEmpty() && !saving, modifier = Modifier.testTag("sticky-ink"))
                    }
                    if (handwriting) {
                        AndroidView(
                            factory = { context -> StickyInkView(context) { stroke ->
                                if (strokes.size >= 512 || strokes.sumOf { InkCodec.pointCount(it) } + InkCodec.pointCount(stroke) > 64000) {
                                    error = full
                                } else strokes = strokes + stroke
                            } },
                            modifier = Modifier.fillMaxWidth().aspectRatio(2f).background(Color(0xFFF6F3ED)).testTag("sticky-pad"),
                            update = { it.show(strokes); it.isEnabled = !saving },
                        )
                    } else OutlinedTextField(text, { if (it.length <= 8000) text = it },
                        Modifier.fillMaxWidth().testTag("sticky-text"), minLines = 3, maxLines = 6,
                        enabled = !saving, placeholder = { Text(stringResource(R.string.pdf_sticky_hint)) })
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        dismissButton = { TextButton(::close, enabled = !saving) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton({ commit(false) }, enabled = dirty && !saving && (text.isNotBlank() || strokes.isNotEmpty()),
                modifier = Modifier.testTag("sticky-save")) { Text(stringResource(R.string.save)) }
        },
    )
    if (confirmDelete || discard) {
        val cancel = { confirmDelete = false; discard = false }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(if (discard) R.string.books_discard_edits else R.string.pdf_sticky_delete)) },
            dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton({ if (discard) editor = null else { confirmDelete = false; commit(true) } }) {
                    Text(stringResource(if (discard) R.string.books_discard else R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}

/** Keep a 2:1 writing surface on every device, independent of PDF zoom and page aspect. */
private class StickyInkView(context: Context, val append: (PdfStroke) -> Unit) : FrameLayout(context) {
    private val jet = PdfJetInk(this, .5f)
    private val pen = PdfBrush.create(Nib.Ballpoint).copy(color = 0x292824, width = 4f)
    private val paper = RectF()
    private val samples = mutableListOf<InkSample>()
    private var strokes = emptyList<PdfStroke>()

    init { setWillNotDraw(false) }

    fun show(value: List<PdfStroke>) {
        if (strokes === value) return
        strokes = value
        jet.retain(strokes)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = paper.set(0f, 0f, w.toFloat(), h.toFloat())

    override fun onDraw(canvas: Canvas) {
        strokes.forEach { jet.draw(canvas, paper, it) }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            parent.requestDisallowInterceptTouchEvent(true)
            samples.clear()
        } else if (event.actionMasked == MotionEvent.ACTION_CANCEL ||
            (Build.VERSION.SDK_INT >= 33 && ((event.flags and MotionEvent.FLAG_CANCELED) != 0))) {
            jet.cancel()
            samples.clear()
            return true
        } else if (samples.isEmpty()) return true
        for (i in 0 until event.historySize) {
            samples.add(InkSample(event.getHistoricalX(i) / width, event.getHistoricalY(i) / height,
                event.getHistoricalEventTime(i), event.getHistoricalPressure(i)))
        }
        samples.add(InkSample(event.x / width, event.y / height, event.eventTime, event.pressure))
        jet.startOrAppend(pen, samples, null, 0f, 0f, paper)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.actionIndex == 0) {
            jet.buildLiveStroke()?.let {
                append(it)
                jet.finish(it, samples.last())
            }
            samples.clear()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        jet.dispose()
        super.onDetachedFromWindow()
    }
}
