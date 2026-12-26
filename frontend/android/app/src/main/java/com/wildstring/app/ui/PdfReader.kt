package com.wildstring.app.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.*
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import retrofit2.HttpException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PdfReader(
    vm: MusicViewModel,
    book: BookSummary,
    directory: BookDirectory,
    initialPage: Int?,
    openHandwritingModels: (String) -> Unit = {},
    close: () -> Unit,
) {
    val repository = vm.repository
    val drafts = vm.pdfDrafts
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val configuration = LocalConfiguration.current
    val wide = pad && configuration.screenWidthDp >= 840
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
        (configuration.orientation == Configuration.ORIENTATION_UNDEFINED &&
            configuration.screenWidthDp > configuration.screenHeightDp)
    val latestLandscape by rememberUpdatedState(landscape)
    val zoomScope = remember(repository) { repository.session.storageScope() ?: "default" }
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
    val doneToast = stringResource(R.string.ink_done_toast)
    val viewLabel = stringResource(R.string.ink_view)
    LaunchedEffect(pens.undoReset) {
        val action = pens.undoReset ?: return@LaunchedEffect
        if (feedback.showSnackbar(restored, undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) action()
        pens.undoReset = null
    }
    var scale by remember(zoomScope, book.id, landscape) {
        mutableFloatStateOf(pens.bookZoom(zoomScope, book.id, landscape))
    }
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
    val stickies = remember(edition) {
        edition?.let {
            val root = "api/v1/books/${book.id}/ebook/pdf/${it.sha256}"
            val key = java.util.UUID.nameUUIDFromBytes("$zoomScope/$root".toByteArray())
            PdfStickies(root, repository.api(), owner, context.getSharedPreferences("stickies-$key", 0))
        }
    }
    val canSplit = wide && landscape
    val split = canSplit && stickies?.docked == true
    val placing = stickies?.placing == true
    var notebook by remember { mutableStateOf<PdfTab?>(null) }
    var magnify by remember { mutableStateOf(false) }
    var aspect by remember(page) { mutableFloatStateOf(1f) }
    var jump by remember { mutableStateOf(false) }
    var resetZoom by remember { mutableIntStateOf(0) }
    // Fold orientation into the reset token so rotating the device (with configChanges)
    // synchronously re-applies the restored zoom for the new orientation with zero race against onSizeChanged.
    val zoomResetToken = (resetZoom shl 1) or (if (landscape) 1 else 0)
    fun updateScale(next: Float, reset: Boolean = false) {
        val normalized = normalizePdfZoom(next)
        scale = normalized
        pens.saveBookZoom(zoomScope, book.id, latestLandscape, normalized)
        if (reset) resetZoom++
    }
    val count = edition?.chapters?.size ?: 0
    // Decoupled overlay chrome visibility (center tap) and true fullscreen (explicit button).
    var chromeVisible by remember { mutableStateOf(true) }
    var fullscreen by remember { mutableStateOf(false) }
    var gestures by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    val hasAI = LocalAssistantModels.current.isNotEmpty()
    var asking by remember(path, hasAI) { mutableStateOf<PdfAsk?>(null) }
    val ask = asking
    val area = ask?.area
    if (placing) LaunchedEffect(Unit) {
        magnify = false
        asking = null
        searchOpen = false
    }
    var closing by remember { mutableStateOf(false) }
    fun requestClose() {
        closing = true
        if (ink == null) close() else ink.flush(close)
    }
    var searchQuery by remember { mutableStateOf("") }
    var searchReturnPage by remember { mutableStateOf<Int?>(null) }
    var highlightPage by remember { mutableIntStateOf(-1) }
    var highlightRects by remember { mutableStateOf<List<List<Float>>>(emptyList()) }
    var convertStrokes by remember { mutableStateOf<List<PdfStroke>?>(null) }

    val selectionTask by vm.inkRecognition.selectionTask.collectAsStateWithLifecycle()
    val bookTask by vm.inkRecognition.bookTask.collectAsStateWithLifecycle()
    val recognitionBusy = (selectionTask.phase == RecognitionPhase.Running) ||
        (bookTask.phase == RecognitionPhase.Running && bookTask.bookId == book.id)

    LaunchedEffect(vm.inkRecognition) {
        vm.inkRecognition.events.collect { event ->
            val result = feedback.showSnackbar(doneToast, viewLabel, duration = SnackbarDuration.Short)
            if (result == SnackbarResult.ActionPerformed) {
                when (event) {
                    is RecognitionCompletionEvent.SelectionDone -> convertStrokes = ink?.strokes.orEmpty()
                    is RecognitionCompletionEvent.BookDone -> notebook = PdfTab.Notes
                }
            }
        }
    }

    // Idle incremental recognition only when language pack is already downloaded.
    LaunchedEffect(ink?.lastEditAtMs, ink?.dirty, ink?.version, pens.gestures.autoRecognize, edition?.sha256) {
        val doc = edition ?: return@LaunchedEffect
        val activeInk = ink ?: return@LaunchedEffect
        if (!pad || !pens.gestures.autoRecognize || activeInk.lastEditAtMs == 0L || activeInk.dirty) return@LaunchedEffect
        vm.inkRecognition.scheduleIdlePageRecognition(
            book.id, book.title, doc.sha256, page, activeInk, aspect, "zh-Hans", owner,
        )
    }

    val window = LocalActivity.current?.window
    DisposableEffect(fullscreen, window) {
        if (!fullscreen || window == null) return@DisposableEffect onDispose {}
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val previous = controller.systemBarsBehavior
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = previous
        }
    }
    BackHandler {
        when {
            placing -> stickies.placing = false
            ask != null -> asking = null
            searchOpen -> searchOpen = false
            fullscreen -> {
                fullscreen = false
                chromeVisible = true
            }
            ink == null -> requestClose()
            else -> requestClose()
        }
    }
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

    val animateChrome = LocalWaveformMotion.current && playbackMotionAllowed()
    Surface(Modifier.fillMaxSize().testTag("pdf-reader")) {
        Row(Modifier.fillMaxSize().windowInsetsPadding(if (fullscreen) WindowInsets.displayCutout else WindowInsets.safeDrawing)) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                val document = edition
                if (document == null || pages == null || ink == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (error == null) CircularProgressIndicator()
                        else Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(24.dp),
                        ) {
                            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                            TextButton({ attempt++ }) { Text(stringResource(R.string.books_retry)) }
                        }
                    }
                } else {
                    // Page container never resizes when overlay chrome toggles: 0px layout shift.
                    key(document.sha256, page) {
                        Column(Modifier.fillMaxSize()) {
                            PdfPage(
                                repository, owner, sync, checkNotNull(path), page, page == document.chapters.lastIndex,
                                pad && !split, pens, ink, zoomResetToken, scale, { updateScale(it) }, fullscreen, pages, direction,
                                magnify = magnify && pad && !split, dismissLens = { magnify = false }, onAspect = { aspect = it },
                                enterAtBottom = atBottom,
                                stickies = checkNotNull(stickies), showPins = ask == null && !split,
                                selectExcerpt = if (ask != null && area == null) ({ ask.area = it }) else null,
                                highlights = when {
                                    area != null -> listOf(listOf(area.left, area.top, area.right, area.bottom))
                                    ask == null && highlightPage == page -> highlightRects
                                    else -> emptyList()
                                },
                                previousScreen = { if (page > 0) move(page - 1, true) },
                                discard = { drafts.discard(book.id, document.sha256, page) },
                                chromeTopInset = if (chromeVisible) 52.dp else 0.dp,
                                closing = closing,
                                keysEnabled = !searchOpen && notebook == null && ask == null && !placing && stickies?.editor == null && !jump && !gestures &&
                                    !magnify && !closing && convertStrokes == null && !pens.settings,
                            ) { delta ->
                                if (delta == 0) chromeVisible = !chromeVisible
                                else if (page + delta in 0 until count) move(page + delta)
                            }
                        }
                    }
                    if (pad && ask == null && !placing && !split) PdfToolbox(pens, ink, aspect, topInset = if (chromeVisible) 52.dp else 0.dp) { picked -> convertStrokes = picked }
                }

                // Overlay top bar preserves exact PDF coordinates and ink positions during chrome toggle.
                val barContent: @Composable () -> Unit = {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.94f),
                        modifier = Modifier.fillMaxWidth().testTag("pdf-top-bar"),
                    ) {
                        Column {
                            Row(
                                Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) tools@{
                                if (placing) {
                                    IconButton({ stickies.placing = false }) {
                                        Icon(Icons.Default.Close, stringResource(R.string.cancel))
                                    }
                                    Text(stringResource(R.string.pdf_sticky_place), style = MaterialTheme.typography.titleMedium)
                                    return@tools
                                }
                                if (ask != null && area == null) {
                                    PdfAskTools(ask) { asking = null }
                                    return@tools
                                }
                                IconButton(::requestClose) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                                }
                                Text(
                                    book.title,
                                    Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                if (count > 0) {
                                    if (hasAI) {
                                        val startAsk = {
                                            searchOpen = false
                                            magnify = false
                                            asking = if (ask == null) PdfAsk() else null
                                        }
                                        if (wide) TextButton(startAsk, Modifier.testTag("pdf-ask")) {
                                            Icon(Icons.Default.AutoAwesome, null, Modifier.size(20.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.book_ask_ai))
                                        } else IconButton(startAsk, Modifier.testTag("pdf-ask")) {
                                            Icon(Icons.Default.AutoAwesome, stringResource(R.string.book_ask_ai))
                                        }
                                    }
                                    IconButton({ asking = null; searchOpen = !searchOpen }, Modifier.testTag("pdf-search")) {
                                        Icon(Icons.Default.Search, stringResource(R.string.books_search))
                                    }
                                    IconButton({
                                        asking = null
                                        notebook = PdfTab.Contents
                                        stickies?.let { it.refresh++ }
                                    }, Modifier.testTag("pdf-reader-contents")) {
                                        Box {
                                            Icon(Icons.AutoMirrored.Filled.List, stringResource(R.string.pdf_contents_notes))
                                            if (recognitionBusy) Box(Modifier.align(Alignment.TopEnd).size(8.dp)
                                                .background(MaterialTheme.colorScheme.primary, CircleShape)
                                                .testTag("pdf-notes-busy-badge"))
                                        }
                                    }
                                    if (pad) IconButton({ stickies?.placing = true }, Modifier.testTag("pdf-add-sticky")) {
                                        Icon(Icons.AutoMirrored.Filled.NoteAdd, stringResource(R.string.pdf_sticky_add))
                                    }
                                    val number = stringResource(R.string.pdf_page, page + 1, count)
                                    TextButton(
                                        { jump = true },
                                        Modifier.testTag("pdf-page-number").semantics { contentDescription = number },
                                        contentPadding = PaddingValues(horizontal = 6.dp),
                                    ) {
                                        Text(
                                            "${page + 1} / $count",
                                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (pad && ink != null && (ink.ready || pending.isNotEmpty())) {
                                    key(edition?.sha256) {
                                        PdfSyncIndicator(
                                            hasPending = pending.isNotEmpty(),
                                            problemLabel = problem?.second?.error,
                                            motionAllowed = animateChrome,
                                            onProblemClick = {
                                                problem?.let { (errPage, errState) ->
                                                    if (errPage != page) move(errPage)
                                                    else if (errState.error != R.string.pdf_conflict) errState.retry()
                                                }
                                            },
                                        )
                                    }
                                }
                                if (pad && ink != null) {
                                    IconToggleButton(magnify, { magnify = it }, Modifier.testTag("pdf-magnify"), enabled = ink.ready) {
                                        MagnifyPenIcon(stringResource(R.string.ink_magnify))
                                    }
                                }
                                val toggleFullscreen = {
                                    fullscreen = !fullscreen
                                    if (fullscreen) chromeVisible = false
                                }
                                PdfZoom(scale, compact = !pad || searchOpen, fullscreen, toggleFullscreen,
                                    settings = { gestures = true },
                                    addSticky = if (!pad) ({ stickies?.placing = true }) else null,
                                ) { updateScale(it, reset = true) }
                                if (!pad || searchOpen) return@tools
                                IconButton(
                                    onClick = toggleFullscreen,
                                    modifier = Modifier.testTag("pdf-fullscreen"),
                                ) {
                                    Icon(
                                        if (fullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                                        stringResource(if (fullscreen) R.string.pdf_exit_fullscreen else R.string.pdf_fullscreen),
                                    )
                                }
                                IconButton({ gestures = true }, Modifier.testTag("pdf-gestures")) {
                                    Icon(Icons.Default.Settings, stringResource(R.string.pdf_gestures))
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
                if (split) {
                    Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp), shape = MaterialTheme.shapes.extraLarge,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton({ move(page - 1) }, enabled = page > 0) {
                                Icon(Icons.Default.ChevronLeft, stringResource(R.string.pdf_previous))
                            }
                            Text("${page + 1} / $count", style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                            IconButton({ move(page + 1) }, enabled = page + 1 < count) {
                                Icon(Icons.Default.ChevronRight, stringResource(R.string.pdf_next))
                            }
                        }
                    }
                } else if (animateChrome) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = chromeVisible,
                        enter = fadeIn() + slideInVertically { -it },
                        exit = fadeOut() + slideOutVertically { -it },
                        modifier = Modifier.align(Alignment.TopCenter),
                    ) { barContent() }
                } else if (chromeVisible) {
                    Box(Modifier.align(Alignment.TopCenter)) { barContent() }
                }

                SnackbarHost(feedback, Modifier.align(Alignment.BottomCenter))
                if (ask != null && area != null && document != null && path != null) {
                    val title = stringResource(R.string.book_ask_ai) + " · " + stringResource(R.string.pdf_page_number_label, page + 1)
                    BookReaderPanel(true, wide, animate = false, title, close = { asking = null }, companion = true) {
                        PdfAskPanel(vm, book.id, document, page, path, owner, ask, area)
                    }
                }
            }

            // Docked right-hand search pane on tablet landscape keeps PDF visible & highlighted.
            val doc = edition
            if (searchOpen && wide && !split && doc != null && pages != null && ink != null) {
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                PdfUnifiedSearchPane(
                    stickies = checkNotNull(stickies),
                    vm = vm,
                    bookId = book.id,
                    bookTitle = book.title,
                    sha256 = doc.sha256,
                    directory = directory,
                    pages = pages,
                    currentPage = page,
                    ink = ink,
                    pending = pending,
                    aspect = aspect,
                    returnPage = searchReturnPage,
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    onJump = { target, rects ->
                        if (searchReturnPage == null) searchReturnPage = page
                        highlightPage = target
                        highlightRects = rects
                        move(target)
                    },
                    onReturnOrigin = {
                        val origin = searchReturnPage ?: return@PdfUnifiedSearchPane
                        searchReturnPage = null
                        highlightPage = -1
                        highlightRects = emptyList()
                        move(origin)
                    },
                    openModels = openHandwritingModels,
                    onClose = { searchOpen = false },
                    modifier = Modifier.width(340.dp).fillMaxHeight(),
                )
            }
            stickies?.SyncAndEdit(canSplit, pens, Modifier.weight(1.2f).fillMaxHeight())
        }
    }

    val doc = edition
    if (searchOpen && !wide && doc != null && pages != null && ink != null) {
        ModalBottomSheet(
            onDismissRequest = { searchOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            PdfUnifiedSearchPane(
                stickies = checkNotNull(stickies),
                vm = vm,
                bookId = book.id,
                bookTitle = book.title,
                sha256 = doc.sha256,
                directory = directory,
                pages = pages,
                currentPage = page,
                ink = ink,
                pending = pending,
                aspect = aspect,
                returnPage = searchReturnPage,
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                onJump = { target, rects ->
                    if (searchReturnPage == null) searchReturnPage = page
                    highlightPage = target
                    highlightRects = rects
                    move(target)
                },
                onReturnOrigin = {
                    val origin = searchReturnPage ?: return@PdfUnifiedSearchPane
                    searchReturnPage = null
                    highlightPage = -1
                    highlightRects = emptyList()
                    move(origin)
                },
                openModels = openHandwritingModels,
                onClose = { searchOpen = false },
                modifier = Modifier.fillMaxWidth().fillMaxHeight(0.75f),
            )
        }
    }
    convertStrokes?.let { picked ->
        if (doc != null && ink != null) {
            RecognizeInk(
                vm = vm,
                bookId = book.id,
                bookTitle = book.title,
                sha256 = doc.sha256,
                page = page,
                inkVersion = ink.version,
                strokes = picked,
                aspect = aspect,
                openModels = openHandwritingModels,
                dismiss = { convertStrokes = null },
            )
        }
    }
    val tab = notebook
    if (tab != null && doc != null && pages != null && ink != null && stickies != null) {
        PdfNotebook(
            directory = directory,
            initialTab = tab,
            stickies = stickies,
            vm = vm,
            bookId = book.id,
            bookTitle = book.title,
            sha256 = doc.sha256,
            pages = pages,
            current = page,
            ink = ink,
            pending = pending,
            aspect = aspect,
            openModels = openHandwritingModels,
            close = { notebook = null },
        ) {
            notebook = null
            move(it)
        }
    }
    if (gestures) PdfGestureSettings(
        vm = vm,
        pens = pens,
        openModels = openHandwritingModels,
        clear = {
            pages?.clear()
            vm.bookDirectories.clear()
            directory.discard()
        },
    ) { gestures = false }
    if (jump) {
        var target by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { jump = false },
            title = { Text(stringResource(R.string.pdf_page, page + 1, count)) },
            text = {
                OutlinedTextField(
                    target, { target = it.filter(Char::isDigit).take(5) },
                    label = { Text(stringResource(R.string.pdf_page_number)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton({ move(target.toInt() - 1); jump = false }, enabled = (target.toIntOrNull() ?: 0) in 1..count) {
                    Text(stringResource(R.string.pdf_go))
                }
            },
        )
    }
}

/** Distinct 4-corner focus frame with a pen nib so Search and Writing Window never look alike. */
@Composable
private fun MagnifyPenIcon(contentDescription: String) {
    val tint = LocalContentColor.current
    Canvas(Modifier.size(22.dp).semantics { this.contentDescription = contentDescription }) {
        val stroke = 1.9.dp.toPx()
        val pad = size.minDimension * 0.14f
        val arm = size.minDimension * 0.24f
        val left = pad
        val top = pad
        val right = size.width - pad
        val bottom = size.height - pad
        // Four corner brackets representing the writing focus window.
        drawLine(tint, Offset(left, top + arm), Offset(left, top), stroke, StrokeCap.Round)
        drawLine(tint, Offset(left, top), Offset(left + arm, top), stroke, StrokeCap.Round)
        drawLine(tint, Offset(right - arm, top), Offset(right, top), stroke, StrokeCap.Round)
        drawLine(tint, Offset(right, top), Offset(right, top + arm), stroke, StrokeCap.Round)
        drawLine(tint, Offset(left, bottom - arm), Offset(left, bottom), stroke, StrokeCap.Round)
        drawLine(tint, Offset(left, bottom), Offset(left + arm, bottom), stroke, StrokeCap.Round)
        drawLine(tint, Offset(right - arm, bottom), Offset(right, bottom), stroke, StrokeCap.Round)
        drawLine(tint, Offset(right, bottom), Offset(right, bottom - arm), stroke, StrokeCap.Round)
        // Diagonal pen stroke & nib inside the frame.
        val x0 = size.width * 0.34f
        val y0 = size.height * 0.66f
        val x1 = size.width * 0.68f
        val y1 = size.height * 0.32f
        drawLine(tint, Offset(x0, y0), Offset(x1, y1), stroke, StrokeCap.Round)
        drawLine(tint, Offset(x0 - 1.dp.toPx(), y0 + 1.dp.toPx()), Offset(x0 + arm * 0.35f, y0 - arm * 0.08f), stroke * 0.8f, StrokeCap.Round)
    }
}

internal enum class PdfSyncVisual { Syncing, JustSynced, Idle, Failed }

private enum class PdfSyncGlyph { Syncing, Done, Failed }

@Composable
internal fun PdfSyncIndicator(
    hasPending: Boolean,
    problemLabel: Int?,
    motionAllowed: Boolean,
    onProblemClick: () -> Unit,
    modifier: Modifier = Modifier,
    syncedHoldMs: Long = 1800L,
    onVisualChange: ((PdfSyncVisual) -> Unit)? = null,
) {
    val hasProblem = problemLabel != null
    var sawPending by remember { mutableStateOf(false) }
    var justSynced by remember { mutableStateOf(false) }
    LaunchedEffect(hasPending, hasProblem) {
        when {
            hasProblem -> {
                justSynced = false
                sawPending = true
            }
            hasPending -> {
                sawPending = true
                justSynced = false
            }
            sawPending -> {
                sawPending = false
                justSynced = true
                delay(syncedHoldMs)
                justSynced = false
            }
        }
    }
    val visual = when {
        hasProblem -> PdfSyncVisual.Failed
        hasPending -> PdfSyncVisual.Syncing
        justSynced -> PdfSyncVisual.JustSynced
        else -> PdfSyncVisual.Idle
    }
    if (onVisualChange != null) SideEffect { onVisualChange(visual) }
    val glyph = when (visual) {
        PdfSyncVisual.Failed -> PdfSyncGlyph.Failed
        PdfSyncVisual.Syncing -> PdfSyncGlyph.Syncing
        PdfSyncVisual.JustSynced, PdfSyncVisual.Idle -> PdfSyncGlyph.Done
    }
    val label = stringResource(
        when {
            problemLabel != null -> problemLabel
            hasPending -> R.string.pdf_saving
            else -> R.string.pdf_synced
        },
    )
    val targetTint = when (visual) {
        PdfSyncVisual.Failed -> MaterialTheme.colorScheme.error
        PdfSyncVisual.Syncing -> WarnColor
        PdfSyncVisual.JustSynced -> SuccessColor
        PdfSyncVisual.Idle -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val animatedTint by animateColorAsState(
        targetValue = targetTint,
        animationSpec = when {
            !motionAllowed -> snap()
            visual == PdfSyncVisual.Idle -> tween(450, easing = FastOutSlowInEasing)
            else -> tween(220, easing = FastOutSlowInEasing)
        },
        label = "pdf-sync-tint",
    )
    val tint = if (motionAllowed) animatedTint else targetTint
    // Defer frame phase reads into graphicsLayer so spinning never triggers recompositions.
    val spinning = glyph == PdfSyncGlyph.Syncing && motionAllowed
    var spinPhase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(spinning) {
        if (!spinning) {
            spinPhase = 0f
            return@LaunchedEffect
        }
        var start = 0L
        while (true) withInfiniteAnimationFrameNanos { now ->
            if (start == 0L) start = now
            spinPhase = ((now - start) % 1_200_000_000L) / 1_200_000_000f
        }
    }
    IconButton(
        onClick = onProblemClick,
        enabled = hasProblem,
        modifier = modifier.testTag("pdf-sync").semantics { contentDescription = label },
    ) {
        val drawGlyph: @Composable (PdfSyncGlyph) -> Unit = { state ->
            when (state) {
                PdfSyncGlyph.Failed -> Icon(Icons.Default.CloudOff, null, tint = tint)
                PdfSyncGlyph.Done -> Icon(Icons.Default.CloudDone, null, tint = tint)
                PdfSyncGlyph.Syncing -> Icon(
                    Icons.Default.Sync,
                    null,
                    // Material Sync arrows point counter-clockwise.
                    modifier = Modifier.graphicsLayer { rotationZ = if (spinning) -360f * spinPhase else 0f },
                    tint = tint,
                )
            }
        }
        Box(Modifier.size(24.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
            // Match PodcastPlayerScreen: reduced motion renders directly so 0ms AnimatedContent never keeps a departing frame.
            if (!motionAllowed) drawGlyph(glyph)
            else AnimatedContent(
                targetState = glyph,
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
                transitionSpec = {
                    val spec = tween<Float>(240, easing = FastOutSlowInEasing)
                    (fadeIn(spec) + scaleIn(spec, initialScale = .88f))
                        .togetherWith(fadeOut(spec)).using(null)
                },
                label = "pdf-sync-glyph",
            ) { drawGlyph(it) }
        }
    }
}

@Composable
private fun PdfZoom(
    scale: Float, compact: Boolean, fullscreen: Boolean, toggleFullscreen: () -> Unit,
    settings: () -> Unit, addSticky: (() -> Unit)?, choose: (Float) -> Unit,
) {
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
        if (compact) IconButton({ menu = true }, Modifier.testTag("pdf-more")) {
            Icon(Icons.Default.MoreVert, stringResource(R.string.more_options))
        } else TextButton({ menu = true }, Modifier.testTag("pdf-zoom"), contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text(title, style = MaterialTheme.typography.labelMedium)
            Icon(Icons.Default.ArrowDropDown, stringResource(R.string.pdf_zoom), Modifier.size(18.dp))
        }
        DropdownMenu(menu, { menu = false }) {
            if (compact) {
                if (addSticky != null) DropdownMenuItem(text = { Text(stringResource(R.string.pdf_sticky_add)) },
                    modifier = Modifier.testTag("pdf-add-sticky"), onClick = { menu = false; addSticky() })
                DropdownMenuItem(text = { Text(stringResource(if (fullscreen) R.string.pdf_exit_fullscreen else R.string.pdf_fullscreen)) },
                    modifier = Modifier.testTag("pdf-fullscreen"), onClick = { menu = false; toggleFullscreen() })
                DropdownMenuItem(text = { Text(stringResource(R.string.pdf_gestures)) },
                    modifier = Modifier.testTag("pdf-gestures"), onClick = { menu = false; settings() })
                HorizontalDivider()
            }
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
    scale: Float, fit: (Float) -> Unit, fullscreen: Boolean, pages: PdfPages, direction: Int,
    magnify: Boolean, dismissLens: () -> Unit, onAspect: (Float) -> Unit,
    stickies: PdfStickies, showPins: Boolean,
    selectExcerpt: ((Rect) -> Unit)?,
    enterAtBottom: Boolean, highlights: List<List<Float>>, previousScreen: () -> Unit,
    discard: suspend () -> Unit, chromeTopInset: Dp = 0.dp, closing: Boolean = false,
    keysEnabled: Boolean, navigate: (Int) -> Unit,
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
    Box(
        Modifier.fillMaxWidth().weight(1f)
            .padding(top = if (lens != null) chromeTopInset else 0.dp)
            .clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        if (failed) TextButton({ retry++ }) { Text(stringResource(R.string.pdf_failed)) }
        else if (bitmap == null) CircularProgressIndicator()
        else {
            val previous = stringResource(R.string.pdf_previous)
            val next = stringResource(R.string.pdf_next)
            val toggle = stringResource(if (fullscreen) R.string.pdf_exit_fullscreen else R.string.pdf_fullscreen)
            val animate = LocalWaveformMotion.current && playbackMotionAllowed()
            val currentFit by rememberUpdatedState(fit)
            var paper by remember { mutableStateOf(Rect.Zero) }
            val placing = stickies.placing
            AndroidView(
                factory = { PdfPageView(it, bitmap, pens, { next -> region = next }, navigate, previousScreen, { next -> currentFit(next) }, ink, enterAtBottom) },
                modifier = Modifier.fillMaxSize().testTag("pdf-surface").semantics {
                    customActions = buildList {
                        add(CustomAccessibilityAction(toggle) { navigate(0); true })
                        if (page > 0) add(CustomAccessibilityAction(previous) { navigate(-1); true })
                        if (!last) add(CustomAccessibilityAction(next) { navigate(1); true })
                    }
                },
                update = { view ->
                    view.pageKeysEnabled = keysEnabled
                    if (closing) view.prepareDetach()
                    view.lens(lens)
                    view.onPaper = { paper = it }
                    view.placeSticky = if (placing) ({ x, y, stylus -> stickies.place(page, x, y, stylus) }) else null
                    view.selectExcerpt = selectExcerpt
                    view.highlights(highlights)
                    view.animate = animate
                    view.show(ink.strokes, pad && ink.ready, resetZoom, scale, lines, detail)
                },
            )
            if (showPins && !placing && lens == null) Box(Modifier.matchParentSize()) {
                for (pin in stickies.pins) if (pin.page == page) key(pin.id) {
                    StickyMarker(pin, { paper }) { stickies.editor = pin }
                }
            }
            if (refineError) FilledTonalButton({ refineRetry++ }, Modifier.align(Alignment.BottomCenter)) {
                Text(stringResource(R.string.pdf_detail_failed))
            }
        }
    }
    if (lens != null && bitmap != null) {
        PdfWritingWindow(lens, bitmap, pens, ink, lines, { pages.page(page, it) }, dismissLens)
    }
}
