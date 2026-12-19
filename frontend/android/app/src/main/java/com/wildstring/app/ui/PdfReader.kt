package com.wildstring.app.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.HttpException

@Composable
internal fun PdfReader(repository: Repository, book: BookSummary, initialPage: Int?, close: () -> Unit) {
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val owner = remember { RequestOwner(repository.session.cacheScope()) }
    val sync = remember { BookSync(repository, book.id, "reading",
        initialIntent = if (book.readingProgress?.completed == true) "restart" else "resume") }
    var edition by remember { mutableStateOf<BookManifest?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var pen by remember { mutableStateOf("pen") }
    var dirty by remember { mutableStateOf(false) }
    var jump by remember { mutableStateOf(false) }
    var resetZoom by remember { mutableIntStateOf(0) }
    val count = edition?.chapters?.size ?: 0
    BackHandler { if (!dirty) close() }
    LaunchedEffect(attempt) {
        error = null
        try {
            val manifest = repository.api().bookManifest(book.id)
            val progress = sync.load()
            page = (initialPage ?: progress.spine).coerceIn(0, manifest.chapters.lastIndex)
            edition = manifest
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = friendlyError(e) }
    }
    Surface(Modifier.fillMaxSize().testTag("pdf-reader")) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close, enabled = !dirty) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                }
                Text(book.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium)
                IconButton({ resetZoom++ }) { Icon(Icons.Default.ZoomOutMap, stringResource(R.string.pdf_reset)) }
            }
            HorizontalDivider()
            val document = edition
            if (document == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (error == null) CircularProgressIndicator()
                    else TextButton({ attempt++ }) { Text(error.orEmpty() + " · " + stringResource(R.string.books_retry)) }
                }
                return@Column
            }
            key(document.sha256, page) {
                PdfPage(repository, owner, sync, book.id, document, page, pad, pen, resetZoom,
                    choose = { pen = it }, changed = { dirty = it })
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton({ page-- }, enabled = !dirty && page > 0) { Text(stringResource(R.string.pdf_previous)) }
                TextButton({ jump = true }, enabled = !dirty) {
                    Text("${page + 1} / $count", style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                }
                TextButton({ page++ }, enabled = !dirty && page + 1 < count) { Text(stringResource(R.string.pdf_next)) }
            }
        }
    }
    if (jump) {
        var target by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { jump = false },
            title = { Text(stringResource(R.string.pdf_page, page + 1, count)) },
            text = {
                OutlinedTextField(target, { target = it.filter(Char::isDigit).take(5) },
                    label = { Text(stringResource(R.string.pdf_page_number)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            },
            confirmButton = {
                TextButton({ page = target.toInt() - 1; jump = false }, enabled = (target.toIntOrNull() ?: 0) in 1..count) {
                    Text(stringResource(R.string.pdf_go))
                }
            })
    }
}

@Composable
private fun ColumnScope.PdfPage(
    repository: Repository, owner: RequestOwner, sync: BookSync, bookId: String,
    manifest: BookManifest, page: Int, pad: Boolean, pen: String, resetZoom: Int,
    choose: (String) -> Unit, changed: (Boolean) -> Unit,
) {
    val path = "api/v1/books/$bookId/ebook/pdf/${manifest.sha256}/$page"
    var image by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var version by remember { mutableIntStateOf(0) }
    var strokes by remember { mutableStateOf(emptyList<PdfStroke>()) }
    val undo = remember { mutableStateListOf<List<PdfStroke>>() }
    val redo = remember { mutableStateListOf<List<PdfStroke>>() }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var progressError by remember { mutableStateOf<String?>(null) }
    var savingError by remember { mutableIntStateOf(0) }
    var edit by remember { mutableIntStateOf(0) }
    var saved by remember { mutableIntStateOf(0) }
    var send by remember { mutableIntStateOf(0) }
    var full by remember { mutableStateOf(false) }
    fun update(value: List<PdfStroke>) {
        strokes = value
        full = false
        edit++
        changed(true)
    }
    LaunchedEffect(retry) {
        failed = false
        try {
            val api = repository.api()
            val ink = api.pdfInk("$path/ink", owner)
            val bitmap = withContext(Dispatchers.IO) {
                api.pdfPage("$path/page.jpg", owner).use { BitmapFactory.decodeStream(it.byteStream()) }
            }
            version = ink.version
            strokes = ink.strokes
            image = checkNotNull(bitmap)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true; return@LaunchedEffect }
        try {
            sync.save(jsonBody("spine_index" to page, "block_index" to 0, "char_offset" to 0,
                "reading_mode" to "paginated", "completed" to (page == manifest.chapters.lastIndex)))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { progressError = friendlyError(e) }
    }
    // Serialize writes. If another stroke arrives during a save, send the latest page next.
    LaunchedEffect(send) {
        savingError = 0
        snapshotFlow { edit }.collect { revision ->
            if (revision <= saved || savingError != 0) return@collect
            try {
                val response = repository.api().savePdfInk("$path/ink", PdfInk(version, strokes), owner)
                version = response.get("version").asInt
                saved = revision
                changed(saved != edit)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                savingError = if (e is HttpException && e.code() == 409) R.string.pdf_conflict else R.string.pdf_unsaved
            }
        }
    }
    if (pad) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            for ((id, label) in listOf("pen" to R.string.pdf_pen, "marker" to R.string.pdf_marker, "eraser" to R.string.pdf_eraser)) {
                FilterChip(pen == id, { choose(id) }, { Text(stringResource(label)) }, Modifier.testTag("pdf-$id"))
            }
            TextButton({ redo.add(strokes); update(undo.removeAt(undo.lastIndex)) }, enabled = undo.isNotEmpty()) {
                Text(stringResource(R.string.pdf_undo))
            }
            TextButton({ undo.add(strokes); update(redo.removeAt(redo.lastIndex)) }, enabled = redo.isNotEmpty()) {
                Text(stringResource(R.string.pdf_redo))
            }
            if (edit != saved && savingError == 0) Text(stringResource(R.string.pdf_saving), style = MaterialTheme.typography.labelMedium)
        }
    }
    progressError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (full) Text(stringResource(R.string.pdf_full))
    if (savingError != 0) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text(stringResource(savingError), color = MaterialTheme.colorScheme.error)
            Row {
                if (savingError != R.string.pdf_conflict) TextButton({ send++ }) { Text(stringResource(R.string.books_retry)) }
                TextButton({
                    image = null
                    undo.clear()
                    redo.clear()
                    saved = edit
                    changed(false)
                    savingError = 0
                    retry++
                }) { Text(stringResource(R.string.pdf_discard)) }
            }
        }
    }
    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
        val bitmap = image
        if (failed) TextButton({ retry++ }) { Text(stringResource(R.string.pdf_failed)) }
        else if (bitmap == null) CircularProgressIndicator()
        else AndroidView(
            factory = { PdfPageView(it, bitmap) },
            modifier = Modifier.fillMaxSize().testTag("pdf-surface"),
            update = { view ->
                view.show(strokes, if (pad) pen else null, resetZoom) { next ->
                    if (next.size > 512 || next.sumOf { it.points.size } > 64000) full = true
                    else {
                        if (undo.size == 32) undo.removeAt(0)
                        undo.add(strokes)
                        redo.clear()
                        update(next)
                    }
                }
            },
        )
    }
}
