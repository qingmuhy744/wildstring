package com.wildstring.app.ui

import android.graphics.Bitmap
import android.util.AtomicFile
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.wildstring.app.R
import com.wildstring.app.data.InkPageSummary
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.PdfStroke
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*

internal data class NotePage(
    val page: Int, val count: Int, val version: Int?, val draft: List<PdfStroke>? = null,
) {
    suspend fun read(pages: PdfPages, current: PdfInkState?): List<PdfStroke> {
        if (draft != null) return draft
        if (current != null && current.ready && !current.dirty && current.version == version) return current.strokes
        val ink = pages.annotation(page)
        if (ink.version != version) throw IOException("Annotation changed")
        return ink.strokes
    }
}

internal fun notePages(remote: List<InkPageSummary>, drafts: Map<Int, List<PdfStroke>>): List<NotePage> {
    val items = remote.associateTo(sortedMapOf()) { it.page to NotePage(it.page, it.count, it.version) }
    for ((page, strokes) in drafts) {
        if (strokes.isEmpty()) items.remove(page)
        else items[page] = NotePage(page, strokes.size, null, strokes)
    }
    return items.values.toList()
}

// The file name contains only page numbers. A new revision replaces the old text.
internal class NoteIndex(private val directory: File?) {
    suspend fun read(notes: List<NotePage>, language: String): Map<Int, String> = withContext(Dispatchers.IO) {
        if (directory == null) return@withContext emptyMap()
        buildMap {
            for (note in notes) {
                if (note.version == null) continue
                val file = AtomicFile(File(directory, "${note.page}-$language.txt"))
                if (!file.baseFile.exists()) continue
                try {
                    file.openRead().bufferedReader().use {
                        if (it.readLine() == note.version.toString()) put(note.page, it.readText())
                    }
                } catch (_: IOException) { /* A cache miss can be rebuilt from the ink. */ }
            }
        }
    }

    suspend fun put(note: NotePage, language: String, text: String) = withContext(Dispatchers.IO) {
        if (directory == null || note.version == null) return@withContext
        val file = AtomicFile(File(directory, "${note.page}-$language.txt"))
        val output = file.startWrite()
        try {
            output.write("${note.version}\n$text".toByteArray())
            file.finishWrite(output)
        } catch (e: IOException) {
            file.failWrite(output)
            throw e
        }
    }
}

@Composable
internal fun PdfNotes(
    pages: PdfPages, current: Int, ink: PdfInkState, pending: List<Pair<Int, PdfInkState>>,
    aspect: Float, cache: Boolean, close: () -> Unit, select: (Int) -> Unit,
) {
    var retry by remember { mutableIntStateOf(0) }
    var notes by remember { mutableStateOf<List<NotePage>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val index = remember { NoteIndex(if (cache) pages.textIndex else null) }
    var query by remember { mutableStateOf("") }
    var language by remember { mutableStateOf("zh-Hans") }
    val text = remember { mutableStateMapOf<Int, String>() }
    LaunchedEffect(retry) {
        failure = null
        val drafts = pending.filter { it.second.dirty }.associateTo(mutableMapOf()) { it.first to it.second.strokes }
        if (ink.dirty) drafts[current] = ink.strokes
        val remote = try { pages.annotations() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure = friendlyError(e); emptyList() }
        notes = notePages(remote, drafts)
    }
    val all = notes
    LaunchedEffect(all, language) {
        text.clear()
        if (all != null) text.putAll(index.read(all, language))
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 600.dp).fillMaxWidth().fillMaxHeight(.85f)
            .testTag("pdf-notebook"), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.ink_book), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton(close, Modifier.testTag("pdf-notes-close")) { Icon(Icons.Default.Close, stringResource(R.string.close)) }
                }
                failure?.let {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                        TextButton({ notes = null; retry++ }) { Text(stringResource(R.string.books_retry)) }
                    }
                }
                when {
                    all == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    all.isEmpty() -> if (failure == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.ink_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    else -> {
                        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().testTag("pdf-note-search"),
                            placeholder = { Text(stringResource(R.string.ink_search)) },
                            leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true)
                        val term = query.trim()
                        val results = all.filter { note -> term.isEmpty() || (note.page + 1).toString().contains(term)
                            || text[note.page].orEmpty().contains(term, ignoreCase = true) }
                        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                            if (results.isEmpty()) item {
                                Text(stringResource(R.string.ink_no_matches), Modifier.padding(vertical = 24.dp))
                            }
                            items(results, key = { it.page }) { note ->
                                NoteRow(note, pages, ink.takeIf { note.page == current }, aspect, text[note.page], select)
                            }
                        }
                        HorizontalDivider()
                        RecognitionControls(language, { language = it }, text.size, all.size) { engine, report ->
                            var failed = false
                            for ((i, note) in all.withIndex()) {
                                report(i + 1)
                                try {
                                    val result = engine.recognize(note.read(pages, ink.takeIf { note.page == current }),
                                        pages.aspect(note.page, aspect))
                                    text[note.page] = result
                                    index.put(note, language, result)
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { failed = true }
                            }
                            !failed
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoteRow(
    note: NotePage, pages: PdfPages, current: PdfInkState?, aspect: Float, text: String?, select: (Int) -> Unit,
) {
    val preview by produceState<Bitmap?>(null, note) {
        try {
            val strokes = note.read(pages, current)
            val ratio = pages.aspect(note.page, aspect)
            value = withContext(Dispatchers.Default) { inkBitmap(strokes, ratio, 320) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* The page link and count remain usable without a thumbnail. */ }
    }
    Row(Modifier.fillMaxWidth().testTag("pdf-note-${note.page}").clickable { select(note.page) }
        .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(96.dp, 60.dp).background(Color.White, MaterialTheme.shapes.small).padding(6.dp),
            contentAlignment = Alignment.Center) {
            val image = preview
            if (image != null) Image(image.asImageBitmap(), null, Modifier.fillMaxSize().testTag("pdf-note-image-${note.page}"))
            else Icon(Icons.Default.EditNote, null, tint = Color.DarkGray)
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.pdf_page_number_label, note.page + 1), style = MaterialTheme.typography.titleMedium)
            Text(text?.takeIf { it.isNotEmpty() } ?: stringResource(R.string.ink_strokes, note.count),
                maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (note.draft != null) Text(stringResource(R.string.ink_local), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun RecognizeInk(strokes: List<PdfStroke>, aspect: Float, close: () -> Unit) {
    var result by remember { mutableStateOf<String?>(null) }
    var language by remember { mutableStateOf("zh-Hans") }
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.ink_convert)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val value = result
                if (value == "") Text(stringResource(R.string.ink_no_text))
                if (value != null) {
                    OutlinedTextField(value, { result = it }, Modifier.fillMaxWidth().testTag("pdf-recognized-text"), maxLines = 6)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(copyMusicText(value, R.string.ink_copy_text), enabled = value.isNotBlank()) {
                            Text(stringResource(R.string.ink_copy_text))
                        }
                        if (value.isNotBlank()) TextDragHandle(value, stringResource(R.string.ink_drag_text),
                            stringResource(R.string.ink_drag_failed))
                    }
                }
                RecognitionControls(language, { language = it; result = null }, 0, 1) { engine, _ ->
                    result = engine.recognize(strokes, aspect)
                    true
                }
            }
        },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun RecognitionControls(
    language: String, choose: (String) -> Unit, processed: Int, count: Int,
    run: suspend (InkRecognition, (Int) -> Unit) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var step by remember { mutableIntStateOf(0) }
    val busy = job != null
    FlowRow(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.Center,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((id, label) in listOf("zh-Hans" to R.string.ink_language_cn, "en-US" to R.string.ink_language_en)) {
            FilterChip(language == id, { error = 0; choose(id) }, { Text(stringResource(label)) },
                Modifier.align(Alignment.CenterVertically), enabled = !busy)
        }
        Spacer(Modifier.weight(1f))
        if (busy) TextButton({ job?.cancel() }) { Text(stringResource(R.string.ink_stop)) }
        else Button({
            job = scope.launch {
                error = 0
                step = 0
                try {
                    InkRecognition(language).use { engine ->
                        engine.download()
                        step = 1
                        if (!run(engine) { step = it }) error = R.string.ink_recognition_error
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    error = if (step == 0) R.string.ink_model_error else R.string.ink_recognition_error
                } finally { job = null }
            }
        }, Modifier.testTag("pdf-recognize")) {
            Text(stringResource(when {
                error != 0 -> R.string.books_retry
                processed > 0 -> R.string.ink_update
                else -> R.string.ink_recognize
            }))
        }
    }
    Text(when {
        error != 0 -> stringResource(error)
        busy && step == 0 -> stringResource(R.string.ink_preparing)
        busy -> stringResource(R.string.ink_progress, step, count)
        processed > 0 -> stringResource(R.string.ink_indexed, processed, count)
        else -> stringResource(R.string.ink_model_hint)
    }, style = MaterialTheme.typography.bodySmall,
        color = if (error != 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}
