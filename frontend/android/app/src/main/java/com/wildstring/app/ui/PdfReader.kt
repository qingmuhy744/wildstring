package com.wildstring.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
    val context = LocalContext.current
    val pens = remember { PdfPens(context.getSharedPreferences("pdf-tools", 0)) }
    var fitWidth by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val path = edition?.let { "api/v1/books/${book.id}/ebook/pdf/${it.sha256}/$page" }
    val ink = remember(path) {
        PdfInkState(scope) { value ->
            withContext(Dispatchers.IO) {
                repository.api().savePdfInk("$path/ink", value, owner).get("version").asInt
            }
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, ink) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) ink.flush()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    fun move(target: Int) {
        pens.settings = false
        ink.flush { page = target }
    }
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
    BackHandler { if (immersive) immersive = false else ink.flush(close) }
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
        Column(Modifier.fillMaxSize().windowInsetsPadding(if (immersive) WindowInsets.displayCutout else WindowInsets.safeDrawing)) {
            if (!immersive) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ ink.flush(close) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                    Text(book.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium)
                    if (count > 0) {
                        IconButton({ outline = true }, Modifier.testTag("pdf-reader-contents")) {
                            Icon(Icons.Default.List, stringResource(R.string.books_contents))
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
                    if ((pad || ink.dirty) && ink.ready) {
                        val (icon, label) = when {
                            ink.error != 0 -> Icons.Default.CloudOff to ink.error
                            ink.dirty -> Icons.Default.Sync to R.string.pdf_saving
                            else -> Icons.Default.CloudDone to R.string.pdf_synced
                        }
                        Icon(icon, stringResource(label), Modifier.padding(horizontal = 12.dp).testTag("pdf-sync"),
                            tint = when {
                                ink.error != 0 -> MaterialTheme.colorScheme.error
                                ink.dirty -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            })
                    }
                    IconButton({ fitWidth = true; resetZoom++ }, Modifier.testTag("pdf-fit-width")) {
                        Icon(Icons.Default.SwapHoriz, stringResource(R.string.pdf_fit_width))
                    }
                    IconButton({ fitWidth = false; resetZoom++ }) {
                        Icon(Icons.Default.ZoomOutMap, stringResource(R.string.pdf_reset))
                    }
                    IconButton({ gestures = true }, Modifier.testTag("pdf-gestures")) {
                        Icon(Icons.Default.Settings, stringResource(R.string.pdf_gestures))
                    }
                }
                HorizontalDivider()
            }
            val document = edition
            if (document == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (error == null) CircularProgressIndicator()
                    else TextButton({ attempt++ }) { Text(error.orEmpty() + " · " + stringResource(R.string.books_retry)) }
                }
                return@Column
            }
            key(document.sha256, page) {
                PdfPage(repository, owner, sync, checkNotNull(path), page, page == document.chapters.lastIndex,
                    pad, pens, ink, resetZoom, fitWidth, { fitWidth = it }, immersive) { delta ->
                    if (delta == 0) immersive = !immersive
                    else if (page + delta in 0 until count) move(page + delta)
                }
            }
        }
    }
    if (outline) PdfContentsSheet(repository, book.id, edition?.sha256, page,
        close = { outline = false }, select = ::move)
    if (gestures) PdfGestureSettings(pens) { gestures = false }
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

private suspend fun Api.bitmap(url: String, owner: RequestOwner): Bitmap = withContext(Dispatchers.IO) {
    pdfPage(url, owner).use { BitmapFactory.decodeStream(it.byteStream()) ?: throw IOException() }
}

@Composable
private fun ColumnScope.PdfPage(
    repository: Repository, owner: RequestOwner, sync: BookSync, path: String, page: Int,
    last: Boolean, pad: Boolean, pens: PdfPens, ink: PdfInkState, resetZoom: Int,
    fitWidth: Boolean, fit: (Boolean) -> Unit, immersive: Boolean, navigate: (Int) -> Unit,
) {
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var progressError by remember { mutableStateOf<String?>(null) }
    var region by remember { mutableStateOf<PdfRegion?>(null) }
    var detail by remember { mutableStateOf<Pair<PdfRegion, Bitmap>?>(null) }
    var refineError by remember { mutableStateOf(false) }
    var refineRetry by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf(emptyList<List<Float>>()) }
    LaunchedEffect(retry) {
        failed = false
        try {
            val api = repository.api()
            val current = api.pdfInk("$path/ink", owner)
            val bitmap = api.bitmap("$path/page.jpg", owner)
            ink.load(current)
            image = bitmap
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true; return@LaunchedEffect }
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
            detail = request to repository.api().bitmap("$path/detail.png?${request.query}", owner)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { refineError = true }
    }

    progressError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (ink.full) Text(stringResource(R.string.pdf_full))
    if (ink.error != 0) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text(stringResource(ink.error), color = MaterialTheme.colorScheme.error)
            Row {
                if (ink.error != R.string.pdf_conflict) TextButton(ink::retry) { Text(stringResource(R.string.books_retry)) }
                TextButton({
                    image = null
                    region = null
                    ink.discard()
                    retry++
                }) { Text(stringResource(R.string.pdf_discard)) }
            }
        }
    }
    Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), contentAlignment = Alignment.Center) {
        val bitmap = image
        if (failed) TextButton({ retry++ }) { Text(stringResource(R.string.pdf_failed)) }
        else if (bitmap == null) CircularProgressIndicator()
        else {
            val previous = stringResource(R.string.pdf_previous)
            val next = stringResource(R.string.pdf_next)
            val toggle = stringResource(if (immersive) R.string.books_exit_fullscreen else R.string.books_fullscreen)
            AndroidView(
                factory = { PdfPageView(it, bitmap, pens, { next -> region = next }, navigate, fit, ink::edit) },
                modifier = Modifier.fillMaxSize().testTag("pdf-surface").semantics {
                    customActions = buildList {
                        add(CustomAccessibilityAction(toggle) { navigate(0); true })
                        if (page > 0) add(CustomAccessibilityAction(previous) { navigate(-1); true })
                        if (!last) add(CustomAccessibilityAction(next) { navigate(1); true })
                    }
                },
                update = { view -> view.show(ink.strokes, pad, resetZoom, fitWidth, lines, detail) },
            )
            if (pad) PdfToolbox(pens, ink)
            if (refineError) FilledTonalButton({ refineRetry++ }, Modifier.align(Alignment.BottomCenter)) {
                Text(stringResource(R.string.pdf_detail_failed))
            }
        }
    }
}
