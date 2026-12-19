package com.wildstring.app.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wildstring.app.R
import com.wildstring.app.data.*
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException

@Composable
internal fun PdfReader(vm: MusicViewModel, book: BookSummary, directory: BookDirectory, initialPage: Int?, close: () -> Unit) {
    val repository = vm.repository
    val drafts = vm.pdfDrafts
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val owner = remember { RequestOwner(repository.session.cacheScope()) }
    val sync = remember { BookSync(repository, book.id, "reading",
        initialIntent = if (book.readingProgress?.completed == true) "restart" else "resume") }
    var edition by remember { mutableStateOf<BookManifest?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val pens = remember { PdfPens(context.getSharedPreferences("pdf-tools", 0)) }
    val feedback = remember { SnackbarHostState() }
    val restored = stringResource(R.string.pdf_restored)
    val undo = stringResource(R.string.pdf_undo)
    LaunchedEffect(pens.undoReset) {
        val action = pens.undoReset ?: return@LaunchedEffect
        if (feedback.showSnackbar(restored, undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) action()
        pens.undoReset = null
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var direction by remember { mutableIntStateOf(1) }
    val path = edition?.let { "api/v1/books/${book.id}/ebook/pdf/${it.sha256}/$page" }
    val ink = remember(path) { edition?.let { drafts.page(book.id, it.sha256, page, owner) } }
    val pages = remember(edition) { edition?.let { PdfPages(context, repository, owner, book.id, it.sha256, it.chapters.size) } }
    LaunchedEffect(pages, pens.cacheMode, pens.cacheMb) { pages?.prepare(pens) }
    val pending = edition?.let { drafts.status(book.id, it.sha256) }.orEmpty()
    val problem = pending.firstOrNull { it.second.error != 0 }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, ink) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) ink?.flush()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var atBottom by remember { mutableStateOf(false) }
    fun move(target: Int, bottom: Boolean = false) {
        ink?.flush {
            atBottom = bottom
            direction = if (target < page) -1 else 1
            page = target
        }
    }
    var notes by remember { mutableStateOf(false) }
    var magnify by remember { mutableStateOf(false) }
    var aspect by remember(page) { mutableFloatStateOf(1f) }
    var outline by remember { mutableStateOf(false) }
    var jump by remember { mutableStateOf(false) }
    var resetZoom by remember { mutableIntStateOf(0) }
    val count = edition?.chapters?.size ?: 0
    var immersive by remember { mutableStateOf(false) }
    var gestures by remember { mutableStateOf(false) }
    val window = LocalActivity.current?.window
    DisposableEffect(immersive, window) {
        if (!immersive || window == null) return@DisposableEffect onDispose {}
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val previous = controller.systemBarsBehavior
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = previous
        }
    }
    BackHandler { if (immersive) immersive = false else if (ink == null) close() else ink.flush(close) }
    LaunchedEffect(attempt) {
        error = null
        try {
            val manifest = repository.api().bookManifest(book.id)
            directory.accept(manifest)
            val progress = sync.load()
            page = (initialPage ?: progress.spine).coerceIn(0, manifest.chapters.lastIndex)
            drafts.recover(book.id, manifest.sha256, owner)
            edition = manifest
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { directory.discard(); error = friendlyError(e) }
    }
    Surface(Modifier.fillMaxSize().testTag("pdf-reader")) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(if (immersive) WindowInsets.displayCutout else WindowInsets.safeDrawing)) {
            if (!immersive) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ if (ink == null) close() else ink.flush(close) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                    Text(book.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium)
                    if (count > 0) {
                        IconButton({ outline = true }, Modifier.testTag("pdf-reader-contents")) {
                            Icon(Icons.Default.List, stringResource(R.string.books_contents))
                        }
                        if (pad) {
                            TextButton({ notes = true }, Modifier.testTag("pdf-notes")) {
                                Icon(Icons.Default.EditNote, null)
                                Text(stringResource(R.string.ink_notes))
                            }
                        }
                        val number = stringResource(R.string.pdf_page, page + 1, count)
                        TextButton({ jump = true }, Modifier.testTag("pdf-page-number").semantics {
                            contentDescription = number
                        },
                            contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("${page + 1} / $count", style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (pad && ink != null && !ink.ready && pending.isEmpty()) {
                        Spacer(Modifier.size(48.dp))
                    } else if (pad && ink != null) {
                        val (icon, label) = when {
                            problem != null -> Icons.Default.CloudOff to problem.second.error
                            pending.isNotEmpty() -> Icons.Default.Sync to R.string.pdf_saving
                            else -> Icons.Default.CloudDone to R.string.pdf_synced
                        }
                        IconButton({ problem?.let { move(it.first) } }, enabled = problem != null,
                            modifier = Modifier.testTag("pdf-sync")) {
                            Icon(icon, stringResource(label), tint = when {
                                problem != null -> MaterialTheme.colorScheme.error
                                pending.isNotEmpty() -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            })
                        }
                    }
                    if (pad && ink != null) {
                        IconToggleButton(magnify, { magnify = it }, Modifier.testTag("pdf-magnify"), enabled = ink.ready) {
                            Icon(Icons.Default.ZoomIn, stringResource(R.string.ink_magnify))
                        }
                    }
                    PdfZoom(scale) { scale = it; resetZoom++ }
                    IconButton({ gestures = true }, Modifier.testTag("pdf-gestures")) {
                        Icon(Icons.Default.Settings, stringResource(R.string.pdf_gestures))
                    }
                }
                HorizontalDivider()
            }
            val document = edition
            if (document == null || pages == null || ink == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (error == null) CircularProgressIndicator()
                    else TextButton({ attempt++ }) { Text(error.orEmpty() + " · " + stringResource(R.string.books_retry)) }
                }
                return@Column
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                key(document.sha256, page) {
                    Column(Modifier.fillMaxSize()) {
                        PdfPage(repository, owner, sync, checkNotNull(path), page, page == document.chapters.lastIndex,
                            pad, pens, ink, resetZoom, scale, { scale = it }, immersive, pages, direction,
                            magnify = magnify && pad, dismissLens = { magnify = false }, onAspect = { aspect = it },
                            enterAtBottom = atBottom, previousScreen = { if (page > 0) move(page - 1, true) },
                            discard = { drafts.discard(book.id, document.sha256, page) }) { delta ->
                            if (delta == 0) immersive = !immersive
                            else if (page + delta in 0 until count) move(page + delta)
                        }
                    }
                }
                if (pad) PdfToolbox(pens, ink, aspect)
                SnackbarHost(feedback, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
    if (notes && pages != null && ink != null) {
        PdfNotes(pages, page, ink, pending, aspect, pens.cacheMode != "off", close = { notes = false }) {
            notes = false
            move(it)
        }
    }
    if (outline) PdfContentsSheet(repository, directory, page,
        close = { outline = false }, select = ::move)
    if (gestures) PdfGestureSettings(pens, clear = {
        pages?.clear()
        vm.bookDirectories.clear()
        directory.discard()
    }) { gestures = false }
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
                TextButton({ move(target.toInt() - 1); jump = false }, enabled = (target.toIntOrNull() ?: 0) in 1..count) {
                    Text(stringResource(R.string.pdf_go))
                }
            })
    }
}

@Composable
private fun PdfZoom(scale: Float, choose: (Float) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    val percent = stringResource(R.string.pdf_percent, (scale * 100).toInt())
    val title = when (scale) {
        0f -> stringResource(R.string.pdf_width)
        1f -> stringResource(R.string.pdf_whole_page)
        -1f -> stringResource(R.string.pdf_actual)
        else -> percent
    }
    Box {
        TextButton({ menu = true }, Modifier.testTag("pdf-zoom"), contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text(title, style = MaterialTheme.typography.labelMedium)
            Icon(Icons.Default.ArrowDropDown, stringResource(R.string.pdf_zoom), Modifier.size(18.dp))
        }
        DropdownMenu(menu, { menu = false }) {
            for ((factor, label) in listOf(0f to R.string.pdf_fit_width, 1f to R.string.pdf_whole_page, -1f to R.string.pdf_actual)) {
                DropdownMenuItem(text = { Text(stringResource(label)) },
                    modifier = Modifier.testTag(if (factor == 0f) "pdf-fit-width" else "pdf-scale-$factor"),
                    trailingIcon = { if (scale == factor) Icon(Icons.Default.Check, null) },
                    onClick = { choose(factor); menu = false })
            }
            DropdownMenuItem(text = { Text(stringResource(R.string.pdf_custom)) },
                onClick = { menu = false; custom = true })
        }
    }
    if (custom) {
        var value by remember { mutableIntStateOf((scale * 100).toInt().coerceIn(100, 500)) }
        AlertDialog(onDismissRequest = { custom = false },
            text = { Column {
                PdfRange(R.string.pdf_zoom, value, 100..500, 5, stringResource(R.string.pdf_percent, value)) { value = it }
            } },
            dismissButton = { TextButton({ custom = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = { TextButton({ choose(value / 100f); custom = false }) { Text(stringResource(R.string.pdf_go)) } })
    }
}

@Composable
private fun ColumnScope.PdfPage(
    repository: Repository, owner: RequestOwner, sync: BookSync, path: String, page: Int,
    last: Boolean, pad: Boolean, pens: PdfPens, ink: PdfInkState, resetZoom: Int,
    scale: Float, fit: (Float) -> Unit, immersive: Boolean, pages: PdfPages, direction: Int,
    magnify: Boolean, dismissLens: () -> Unit, onAspect: (Float) -> Unit,
    enterAtBottom: Boolean, previousScreen: () -> Unit,
    discard: suspend () -> Unit, navigate: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var image by remember { mutableStateOf(pages.cached(page)) }
    var inkFailed by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var progressError by remember { mutableStateOf<String?>(null) }
    var region by remember { mutableStateOf<PdfRegion?>(null) }
    var detail by remember { mutableStateOf<Pair<PdfRegion, Bitmap>?>(null) }
    var refineError by remember { mutableStateOf(false) }
    var refineRetry by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf(emptyList<List<Float>>()) }
    LaunchedEffect(retry) {
        if (ink.ready) return@LaunchedEffect
        inkFailed = false
        try { ink.load(repository.api().pdfInk("$path/ink", owner)) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { inkFailed = true }
    }
    LaunchedEffect(page, pages.local, image != null) {
        if (pages.local && image != null) pages.prefetch(page, direction)
    }
    LaunchedEffect(retry) {
        if (image != null && !failed) return@LaunchedEffect
        failed = false
        try { image = pages.page(page) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    LaunchedEffect(image) {
        val loaded = image ?: return@LaunchedEffect
        onAspect(loaded.height.toFloat() / loaded.width)
        try {
            sync.save(jsonBody("spine_index" to page, "block_index" to 0, "char_offset" to 0,
                "reading_mode" to "paginated", "completed" to last))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { progressError = friendlyError(e) }
    }
    val useLines = pad && pens.snapText && pens.mode != MarkerMode.Free && image != null
    LaunchedEffect(useLines) {
        if (useLines) {
            // A missing text layer must not block freehand or horizontal highlighting.
            lines = try { repository.api().pdfLines("$path/lines", owner) }
            catch (_: IOException) { emptyList() }
            catch (_: HttpException) { emptyList() }
        }
    }
    LaunchedEffect(region, refineRetry) {
        refineError = false
        val request = region
        if (request == null) {
            detail = null
            return@LaunchedEffect
        }
        try {
            detail = request to pages.page(page, request)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { refineError = true }
    }

    if (inkFailed) TextButton({ retry++ }) { Text(stringResource(R.string.pdf_ink_failed)) }
    progressError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (ink.full) Text(stringResource(R.string.pdf_full))
    if (ink.error != 0) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text(stringResource(ink.error), color = MaterialTheme.colorScheme.error)
            Row {
                if (ink.error != R.string.pdf_conflict) TextButton(ink::retry) { Text(stringResource(R.string.books_retry)) }
                if (ink.error == R.string.pdf_conflict) TextButton({
                    scope.launch {
                        discard()
                        retry++
                    }
                }) { Text(stringResource(R.string.pdf_discard)) }
            }
        }
    }
    val bitmap = image
    val lens = if (magnify && bitmap != null) remember { WritingWindow(bitmap.height.toFloat() / bitmap.width) } else null
    Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), contentAlignment = Alignment.Center) {
        if (failed) TextButton({ retry++ }) { Text(stringResource(R.string.pdf_failed)) }
        else if (bitmap == null) CircularProgressIndicator()
        else {
            val previous = stringResource(R.string.pdf_previous)
            val next = stringResource(R.string.pdf_next)
            val toggle = stringResource(if (immersive) R.string.books_exit_fullscreen else R.string.books_fullscreen)
            val animate = LocalWaveformMotion.current && playbackMotionAllowed()
            AndroidView(
                factory = { PdfPageView(it, bitmap, pens, { next -> region = next }, navigate, previousScreen, fit, ink, enterAtBottom) },
                modifier = Modifier.fillMaxSize().testTag("pdf-surface").semantics {
                    customActions = buildList {
                        add(CustomAccessibilityAction(toggle) { navigate(0); true })
                        if (page > 0) add(CustomAccessibilityAction(previous) { navigate(-1); true })
                        if (!last) add(CustomAccessibilityAction(next) { navigate(1); true })
                    }
                },
                update = { view ->
                    view.lens(lens)
                    view.animate = animate
                    view.show(ink.strokes, pad && ink.ready, resetZoom, scale, lines, detail)
                },
            )
            if (refineError) FilledTonalButton({ refineRetry++ }, Modifier.align(Alignment.BottomCenter)) {
                Text(stringResource(R.string.pdf_detail_failed))
            }
        }
    }
    if (lens != null && bitmap != null) {
        PdfWritingWindow(lens, bitmap, pens, ink, lines, { pages.page(page, it) }, dismissLens)
    }
}
