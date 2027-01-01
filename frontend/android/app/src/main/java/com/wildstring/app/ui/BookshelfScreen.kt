@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildStringMotion
import com.wildstring.app.ui.designsystem.rememberDelayedLoading
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.ui.designsystem.WildProgressBar
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.Toc
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.disk.DiskCache
import coil.request.ImageRequest
import coil.size.Size
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.diagnostics.DiagnosticLog
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import retrofit2.HttpException
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.WildStringColors
import com.wildstring.app.ui.designsystem.ReaderColors
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.BrowseShell
import com.wildstring.app.ui.designsystem.BookCoverCard
import com.wildstring.app.ui.designsystem.DetailHeroShell
import com.wildstring.app.ui.designsystem.SkeletonBlock
import com.wildstring.app.ui.designsystem.SkeletonLine
import com.wildstring.app.ui.designsystem.WildMenuItem
import com.wildstring.app.data.ReaderCompute
import com.wildstring.app.data.OnDeviceReader
import com.wildstring.app.data.ebookPickerTypes
import com.wildstring.app.data.ebookUploadMimeType

internal fun android.content.Context.buildMultipartFromUri(uri: Uri, fallbackExt: String, allowedMime: (String) -> String): MultipartBody.Part {
    val resolver = contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: "upload.$fallbackExt"
    val mime = allowedMime(name).toMediaType()
    val body = object : RequestBody() {
        override fun contentType() = mime
        override fun writeTo(sink: BufferedSink) {
            val stream = resolver.openInputStream(uri) ?: throw IOException("Cannot open file")
            stream.source().use { source -> sink.writeAll(source) }
        }
    }
    return MultipartBody.Part.createFormData("file", name, body)
}

/** Replacing this snapshot detaches requests from the old session or library permissions. */
internal class ShelfSnapshot(val owner: String?) {
    val books = mutableStateOf<List<BookSummary>?>(null)
    var libraries by mutableStateOf<List<BookLibrary>?>(null)
    val coverRevision = mutableIntStateOf(0)
    val bookDetails = mutableStateMapOf<String, BookSummary>()
    val bookAudioChapters = mutableStateMapOf<String, List<BookAudioChapter>>()
    val chapterHistories = mutableStateMapOf<String, BookChapterHistory>()
}

private enum class BookAction { Delete, Rescan, ClearProgress, Complete }

@Composable
internal fun BookshelfScreen(
    libraryMenu: @Composable (LibraryScan?) -> Unit,
    foreground: Boolean,
    onAsk: ((AssistantEntry) -> Unit)? = null,
    vm: MusicViewModel,
    suppressSystemBars: Boolean = false,
    openHandwritingModels: (String) -> Unit = {},
    onExpandBookPlayer: () -> Unit = {},
    onCloseDetail: () -> Unit = {},
) {
    val repository = vm.repository
    val vmState by vm.state.collectAsStateWithLifecycle()
    val bookPlaybackState by vm.bookPlayback.state.collectAsStateWithLifecycle()
    val shelf = vm.shelf
    val (profile, owner) = repository.session.storageState() ?: return
    if (shelf.owner != profile) return
    val gson = remember { Gson() }
    val context = LocalContext.current
    val coverLoader = vm.bookImageLoader

    val gridState = key(owner) { rememberLazyListState() }
    var books by shelf.books
    val bookLibraries = shelf.libraries.orEmpty()
    val librariesLoaded = shelf.libraries != null
    var librariesFailed by remember(owner) { mutableStateOf(false) }
    var selectedId by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var readerId by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var initialAnchor by rememberSaveable(owner, stateSaver = Saver<ArchiveAnchor?, IntArray>(
        save = { it?.let { target -> intArrayOf(target.spine, target.block, target.offset) } },
        restore = { ArchiveAnchor(it[0], it[1], it[2]) },
    )) { mutableStateOf<ArchiveAnchor?>(null) }
    var shelfError by remember(owner) { mutableStateOf<Int?>(null) }
    val error = shelfError != null
    val accessDenied = shelfError == R.string.books_read_denied
    var actionError by remember(owner) { mutableStateOf<String?>(null) }
    LaunchedEffect(actionError) {
        actionError?.let(vm::notify)
        actionError = null
    }
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val search = key(owner) { rememberTextFieldState() }
    val filter = search.committedQuery()
    var searchOpen by remember(owner, phone) { mutableStateOf(search.text.isNotEmpty()) }
    // A shorter result set must not clamp the browsing position.
    val resultsState = key(owner, filter) { rememberLazyListState() }
    var searchNotesMode by rememberSaveable(owner) { mutableStateOf(false) }
    val uploadTargets = vmState.sharing.data?.spaces.orEmpty().filter { space ->
        space.kind == "book" && space.acceptsUpload(vmState.account?.isOwner == true) &&
            bookLibraries.any { it.id == space.id && (it.storageBackend != "gdrive" || it.ebookUploadEnabled == true) }
    }
    var chooseUpload by rememberSaveable(owner) { mutableStateOf(false) }
    // Returning to the shelf restores the displayed libraries, keeping independent filters.
    var filters by rememberSaveable(owner, stateSaver = Saver<ShelfFilters, ShelfFilters>(
        save = { if (vm.state.value.tab == "profile" || vm.navigation.screen != LibraryLayer.Browser) it else it.withLibrary(null) },
        restore = { it },
    )) {
        mutableStateOf(ShelfFilters())
    }
    val noteListState = key(owner, filter, filters.library) { rememberLazyListState() }
    val titleListState = key(owner, filter, filters) { rememberLazyListState() }
    val seriesOptions = remember(books, filters.library) {
        books?.let { extractSeriesOptions(it, filters.library) }.orEmpty()
    }
    val tagOptions = remember(books, filters.library) {
        extractTagOptions(books.orEmpty(), filters.library)
    }
    LaunchedEffect(books, tagOptions, filters.tag) {
        if (books != null && filters.tag != null) {
            val tag = tagOptions.firstOrNull { it.equals(filters.tag, ignoreCase = true) }
            if (tag != filters.tag) filters = filters.copy(tag = tag)
        }
    }
    LaunchedEffect(books, seriesOptions, filters.series) {
        if (books != null && filters.series != null && seriesOptions.none { it.key == filters.series }) {
            filters = filters.copy(series = null)
        }
    }
    var reload by remember(owner) { mutableIntStateOf(0) }
    val titles = if (filters.byTitle && !searchNotesMode && books != null) {
        remember(shelf, bookLibraries, filters, filter, reload, vmState.shelfRevision) {
            ShelfTitleCatalog(repository.api(), RequestOwner(profile), filters, filter)
        }
    } else null
    LaunchedEffect(titles) { titles?.load(0) }
    LaunchedEffect(titles?.error) {
        if (titles?.error == R.string.books_read_denied) {
            shelfError = R.string.books_read_denied
            shelf.libraries = null
            books = null
        }
    }
    var coverRev by shelf.coverRevision
    var uploading by remember(owner) { mutableStateOf(false) }
    var uploadLibraryId by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var attachTargetBookId by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var coverTargetBookId by remember(owner) { mutableStateOf<String?>(null) }

    var managingBook by remember(owner) { mutableStateOf(false) }

    val scope = rememberCoroutineScope()

    fun actOnBook(book: BookSummary, action: BookAction) {
        scope.launch {
            managingBook = true
            actionError = null
            try {
                val requestOwner = RequestOwner(repository.session.cacheScope())
                if (vm.bookPlayback.state.value.book?.id == book.id) vm.bookPlayback.stopAndClose()
                when (action) {
                    BookAction.Delete -> {
                        if (book.role == LibraryRole.Manager) repository.api().trashBook(book.id, requestOwner)
                        else repository.api().withdrawBook(book.id, requestOwner)
                        repository.database.books().deleteBook(owner, book.id)
                        books = books?.filterNot { it.id == book.id }
                        selectedId = null
                    }
                    BookAction.Rescan -> {
                        repository.api().rescanBook(book.id, requestOwner)
                        repository.database.books().clearBookChapters(owner, book.id)
                        repository.database.books().clearBookAudioChapters(owner, book.id)
                        repository.database.books().clearBookProgress(owner, book.id)
                        coverRev++
                    }
                    BookAction.ClearProgress, BookAction.Complete -> {
                        if (action == BookAction.ClearProgress) repository.api().clearBookProgress(book.id, requestOwner)
                        else repository.api().completeBook(book.id, requestOwner)
                        repository.database.books().clearBookProgress(owner, book.id)
                    }
                }
                reload++
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                actionError = friendlyError(cause)
            } finally {
                managingBook = false
            }
        }
    }

    // A shortcut opens the reader without selecting a detail page underneath it.
    val activeId = readerId ?: selectedId
    // An authorized archive result can be outside the libraries displayed on the shelf.
    val directBook = if (initialAnchor != null && selectedId == null && !accessDenied) {
        readerId?.let(shelf.bookDetails::get)
    } else null
    val catalogSelection = remember(books, activeId) { activeId?.let { id -> books?.find { it.id == id } } } ?: directBook
    var detail by remember(owner, selectedId) { mutableStateOf(selectedId?.let(shelf.bookDetails::get)) }
    val selected = catalogSelection?.let { summary ->
        detail?.takeIf { it.id == summary.id }?.let {
            summary.copy(
                publisher = it.publisher, publishedYear = it.publishedYear, language = it.language,
                isbn10 = it.isbn10, isbn13 = it.isbn13, tags = it.tags,
            )
        } ?: summary
    }

    LaunchedEffect(owner, selectedId, reload) {
        val bookId = selectedId ?: return@LaunchedEffect
        try {
            val fetched = repository.api().book(bookId)
            shelf.bookDetails[bookId] = fetched
            detail = fetched
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            if (!shelf.bookDetails.containsKey(bookId)) detail = null
        }
    }

    fun openReader(bookId: String, target: ArchiveAnchor?) {
        actionError = null
        readerId = bookId
        initialAnchor = target
        vm.setReadingBook(true)
        DiagnosticLog.record("reader", "enter")
    }

    fun exitReader() {
        readerId = null
        initialAnchor = null
        vm.setReadingBook(false)
        DiagnosticLog.record("reader", "exit")
        if (selectedId == null) onCloseDetail()
        reload++
    }

    LaunchedEffect(vmState.focusedBookId, vmState.focusedAnchor) {
        val target = vmState.focusedBookId ?: return@LaunchedEffect
        if (vmState.readingBook) {
            selectedId = null
            openReader(target, vmState.focusedAnchor)
        } else {
            selectedId = target
            readerId = null
            initialAnchor = null
        }
        vm.consumeFocusedBook()
    }

    val isActivelyReading = selected != null && readerId != null
    LaunchedEffect(isActivelyReading, vmState.focusedBookId) {
        if (vmState.focusedBookId == null) vm.setReadingBook(isActivelyReading)
    }
    DisposableEffect(Unit) { onDispose { vm.setReadingBook(false) } }

    val selectEbook = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val library = uploadLibraryId
        val attachId = attachTargetBookId
        if (uri != null) scope.launch {
            uploading = true
            actionError = null
            try {
                val part = withContext(Dispatchers.IO) {
                    context.buildMultipartFromUri(uri, "epub", ::ebookUploadMimeType)
                }
                val reqOwner = RequestOwner(repository.session.cacheScope())
                if (attachId != null) {
                    repository.api().attachBookEbook(attachId, part, reqOwner)
                } else {
                    val result = repository.api().uploadEbook(
                        checkNotNull(library).toRequestBody("text/plain".toMediaType()),
                        part,
                        reqOwner,
                    )
                    vm.notify(AppLanguage.string(if (result.text("status") == "pending") R.string.sharing_submitted else R.string.sharing_published))
                    vm.refreshSharing()
                }
                reload++
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: HttpException) {
                actionError = ebookUploadErrorMessage(cause, if (context.contentResolver.getType(uri) == "application/pdf") "PDF" else null)
            } catch (cause: Exception) {
                actionError = friendlyError(cause)
            } finally {
                uploading = false
                uploadLibraryId = null
                attachTargetBookId = null
            }
        } else {
            uploadLibraryId = null
            attachTargetBookId = null
        }
    }

    if (chooseUpload) UploadTargetDialog(uploadTargets, close = { chooseUpload = false }) { target ->
        chooseUpload = false
        uploadLibraryId = target.id
        selectEbook.launch(ebookPickerTypes)
    }
    val selectCover = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val bookId = coverTargetBookId
        coverTargetBookId = null
        if (uri != null && bookId != null) scope.launch {
            uploading = true
            actionError = null
            try {
                val part = withContext(Dispatchers.IO) {
                    context.buildMultipartFromUri(uri, "jpg") { fileName ->
                        when (fileName.substringAfterLast('.').lowercase()) {
                            "png" -> "image/png"
                            "webp" -> "image/webp"
                            else -> "image/jpeg"
                        }
                    }
                }
                repository.api().uploadBookCover(
                    bookId,
                    part,
                    RequestOwner(repository.session.cacheScope()),
                )
                coverRev++
                reload++
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                actionError = friendlyError(cause)
            } finally {
                uploading = false
            }
        }
    }

    LaunchedEffect(shelf, reload, vmState.shelfRevision, vmState.sharing.data?.spaces) {
        shelfError = null
        librariesFailed = false
        try {
            val libraries = repository.api().bookLibraries().items
            if (shelf.libraries != null && shelf.libraries != libraries) books = null
            shelf.libraries = libraries
            val visibleLibraries = libraries.filter { it.displayed }
            if (visibleLibraries.none { it.id == filters.library } || !visibleLibraries.showLibraryFilter) {
                filters = filters.withLibrary(null)
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            if (cause.readerMessage(R.string.books_error) == R.string.books_read_denied) {
                shelf.libraries = null
                books = null
                shelfError = R.string.books_read_denied
                return@LaunchedEffect
            }
            librariesFailed = true
        }
        try {
            val all = mutableListOf<BookSummary>()
            var offset = 0
            while (true) {
                val page = repository.api().books(limit = 100, offset = offset).items
                all += page
                if (page.size < 100) break
                offset += page.size
            }
            books = all
            all.firstOrNull { it.id == bookPlaybackState.book?.id }?.let { updated ->
                vm.bookPlayback.refreshBookSummary(updated)
            }
            repository.database.books().replaceBooks(
                owner,
                withContext(Dispatchers.Default) { all.map { BookEntity(owner, it.id, gson.toJson(it)) } },
            )
        } catch (_: IOException) {
            if (books == null) {
                val rows = repository.database.books().books(owner)
                val cached = withContext(Dispatchers.Default) { rows.map { gson.fromJson(it.payload, BookSummary::class.java) } }
                books = cached.filter { book ->
                    shelf.libraries?.any { it.id == book.libraryId && it.displayed }
                        ?: vmState.sharing.data?.spaces?.any { it.kind == "book" && it.id == book.libraryId && it.displayed }
                        ?: true
                }.ifEmpty { null }
            }
            shelfError = R.string.books_error
        } catch (cause: HttpException) {
            shelfError = cause.readerMessage(R.string.books_error)
            if (shelfError == R.string.books_read_denied) {
                books = null
                shelf.libraries = null
            }
        }
    }

    LaunchedEffect(shelf) {
        repository.bookProgressSaved.collect { saved ->
            if (saved.profile != repository.session.cacheScope()) return@collect
            val current = books?.firstOrNull { it.id == saved.bookId } ?: return@collect
            val playback = vm.bookPlayback.state.value
            val chapterTitle = playback.takeIf { it.book?.id == saved.bookId }
                ?.chapters?.getOrNull(saved.checkpoint.chapter)?.title
            val updated = current.withSavedProgress(saved, chapterTitle)
            books = books?.map { if (it.id == updated.id) updated else it }
            vm.bookPlayback.refreshBookSummary(updated)
            repository.database.books().updateBook(owner, updated.id, gson.toJson(updated))
        }
    }

    fun closeDetail() {
        selectedId = null
        initialAnchor = null
        actionError = null
        vm.setReadingBook(false)
        onCloseDetail()
    }
    BackHandler(foreground && selectedId != null && !isActivelyReading) { closeDetail() }
    val browsing = foreground && selectedId == null && !isActivelyReading
    BackHandler(browsing && filters.library != null) { filters = filters.withLibrary(null) }
    BackHandler(browsing && !searchNotesMode && filters.series != null) { filters = filters.copy(series = null) }

    val book = selected
    val uploadEnabled = !uploading && librariesLoaded
    val onUpload: (() -> Unit)? = if (uploadTargets.isEmpty()) null else ({
        actionError = null
        chooseUpload = true
    })
    val find = rememberBookFind(foreground && book == null) { searchOpen = true }
    val searchVisible = phone && searchOpen
    fun closeSearch() {
        search.clearText()
        searchOpen = false
    }
    BackHandler(foreground && book == null && searchVisible) { closeSearch() }

    val filterBar: @Composable () -> Unit = {
        key(owner) {
            ShelfFilterBar(
                notes = searchNotesMode,
                onMode = { searchNotesMode = it },
                books = books.orEmpty(),
                libraries = bookLibraries.filter { it.displayed },
                series = seriesOptions,
                tags = tagOptions,
                filters = filters,
                onChange = { filters = it },
            )
        }
    }
    val directoryOwner = RequestOwner(repository.session.cacheScope())
    val directory = remember(directoryOwner, book?.id, book?.ebookSummary, coverRev) {
        book?.let { vm.bookDirectories.select(directoryOwner, it.id) }
    }
    Box(Modifier.fillMaxSize()) {
    BrowseShell(header = {
        if (book == null) {
            if (searchVisible) PhoneShelfSearch(search, searchNotesMode, ::closeSearch, find)
            else ShelfHeader(vm, search, searchNotesMode, find, { searchOpen = true }, onUpload, uploadEnabled) {
                val selected = bookLibraries.find { it.id == filters.library && it.canScan }
                libraryMenu(selected?.let { LibraryScan(ScanKind.Books, it.id, it.name) })
            }
        }
    }, controls = {
        if (book == null) {
            if (phone) filterBar()
            else Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { filterBar() }
        }
    }) {
    Box(
        Modifier.fillMaxSize().padding(horizontal = 16.dp)
            .then(if (isActivelyReading) Modifier.clearAndSetSemantics {} else Modifier)
            .drawWithContent { if (!isActivelyReading) drawContent() },
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier.widthIn(max = 1180.dp).fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (book != null && selectedId != null) {
                key(book.id) {
                    BookDetailScreen(
                        directory = checkNotNull(directory),
                        onAsk = onAsk,
                        vm = vm,
                        book = book,
                        allBooks = books.orEmpty(),
                        bookPlaybackState = bookPlaybackState,
                        canEdit = book.role.mayEdit,
                        canManage = book.role == LibraryRole.Manager,
                        canRescan = bookLibraries.find { it.id == book.libraryId }?.storageBackend != "gdrive",
                        managing = managingBook,
                        onAction = { actOnBook(book, it) },
                        canUpload = book.role.mayEdit,
                        canAttachEbook = bookLibraries.find { it.id == book.libraryId }?.canAttachEbook(vmState.account?.isOwner == true) == true,
                        uploading = uploading,
                        coverRevision = coverRev,
                        onBack = ::closeDetail,
                        onRead = { spineIndex ->
                            openReader(book.id, spineIndex?.let { ArchiveAnchor(it) })
                        },
                        onListen = { target ->
                            vm.bookPlayback.open(book, targetChapterIndex = target?.chapter, targetPositionMs = target?.positionMs ?: 0L)
                        },
                        onPickCover = {
                            coverTargetBookId = book.id
                            selectCover.launch("image/*")
                        },
                        onAttachEbook = {
                            attachTargetBookId = book.id
                            selectEbook.launch(ebookPickerTypes)
                        },
                        onOpenSeriesBook = { selectedId = it },
                        onRefreshBook = {
                            coverRev++
                            reload++
                        },
                        onReportError = { actionError = it },
                    )
                }
            } else if (book == null) {
                if (!accessDenied && (librariesFailed || vmState.sharing.error != null)) {
                    Text(
                        stringResource(R.string.books_upload_libraries_load_failed),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    TextButton(onClick = { vm.refreshSharing(); reload++ }) { Text(stringResource(R.string.books_retry)) }
                } else if (librariesLoaded && vmState.sharing.data != null && uploadTargets.isEmpty()) {
                    Text(
                        stringResource(R.string.books_upload_library_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }

                val activeSeries = filters.series?.let { key ->
                    seriesOptions.firstOrNull { it.key == key }
                }

                (shelfError ?: titles?.error)?.let { message ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(message), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        if (!accessDenied) TextButton(onClick = {
                            if (filter.isNotEmpty()) find.value = true
                            reload++
                        }) { Text(stringResource(R.string.books_retry)) }
                    }
                }

                val q = filter.trim()
                val visible = remember(books, filters.library, filters.format, filters.status, filters.tag, q) {
                    books?.filter { item ->
                        val matchesLib = filters.library == null || item.libraryId == filters.library
                        val matchesFmt = filters.format == "all" ||
                            (filters.format == "ebook" && item.hasEbook) ||
                            (filters.format == "audiobook" && item.hasAudiobook)
                        val matchesStatus = filters.status == "all" || item.progressStatus == filters.status
                        val matchesTag = filters.tag == null ||
                            item.tags.orEmpty().any { it.trim().equals(filters.tag, ignoreCase = true) }
                        val matchesQuery = q.isEmpty() ||
                            item.title.contains(q, ignoreCase = true) ||
                            item.subtitle?.contains(q, ignoreCase = true) == true ||
                            item.authors.any { a -> a.contains(q, ignoreCase = true) } ||
                            item.narrators.orEmpty().any { it.contains(q, ignoreCase = true) } ||
                            item.seriesName?.contains(q, ignoreCase = true) == true ||
                            item.tags.orEmpty().any { it.contains(q, ignoreCase = true) }
                        matchesLib && matchesFmt && matchesStatus && matchesTag && matchesQuery
                    }
                }

                val order by remember(titles, visible) {
                    derivedStateOf { titles?.order(visible.orEmpty()) }
                }
                val entries = if (titles != null) order?.entries else remember(visible, filters.grouped, activeSeries) {
                    visible?.let { buildBookshelfEntries(it, filters.grouped, activeSeries?.key) }
                }

                if (!searchNotesMode && activeSeries != null) {
                    val seriesCount = entries?.size ?: activeSeries.books.size
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextButton(
                            onClick = { filters = filters.copy(series = null) },
                            contentPadding = PaddingValues(start = 0.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                            modifier = Modifier.heightIn(min = 48.dp).testTag("books-series-back"),
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.books_back))
                        }
                        Text(
                            activeSeries.seriesName,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            stringResource(R.string.books_series_book_count, seriesCount),
                            style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Android scales large fonts nonlinearly. Convert each font size before reserving lines.
                val typography = MaterialTheme.typography
                val density = LocalDensity.current
                val titleSize = with(density) { typography.titleMedium.fontSize.toDp() }
                val cardMinWidth = (if (phone) 136.dp else 156.dp) + (titleSize - 16.dp).coerceAtLeast(0.dp) * 5
                val measurer = rememberTextMeasurer()
                val summaryHeight = with(density) {
                    val titleHeight = measurer.measure("书\n书", style = typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)).size.height.toDp()
                    val bodyHeight = measurer.measure("书", style = typography.bodySmall).size.height.toDp()
                    titleHeight + bodyHeight * 3 + 24.dp
                }
                if (searchNotesMode && !accessDenied) {
                    val library = filters.library
                    val pdfBooks = remember(books, library) {
                        books.orEmpty().filter { it.ebookSummary?.format == "pdf" && (library == null || it.libraryId == library) }
                            .associateBy { it.id }
                    }
                    val reqOwner = RequestOwner(profile)
                    var attempt by remember(shelf) { mutableIntStateOf(0) }
                    var failure by remember(shelf, bookLibraries, library) { mutableStateOf<Int?>(null) }
                    val active = !isActivelyReading && failure != R.string.books_read_denied
                    var remote by remember(shelf, bookLibraries, q, library, attempt, active) { mutableStateOf<BookNoteSearchResponse?>(null) }
                    var local by remember(shelf, q, active) { mutableStateOf<List<LocalNoteHit>?>(null) }
                    if (active) {
                        BookNotePreferences(repository, reqOwner, showSync = false) { attempt++ }
                    }
                    LaunchedEffect(shelf, bookLibraries, q, library, attempt, active) {
                        if (!active && q.isNotEmpty()) return@LaunchedEffect
                        failure = null
                        if (q.isEmpty()) return@LaunchedEffect
                        try {
                            remote = repository.api().searchBookNotes(q, libraryId = library, owner = reqOwner)
                        } catch (cause: CancellationException) {
                            throw cause
                        } catch (cause: Exception) {
                            failure = cause.readerMessage(R.string.books_search_failed)
                            if (foreground) find.value = true
                        }
                    }
                    LaunchedEffect(shelf, q, active) {
                        if (!active || q.isEmpty()) return@LaunchedEffect
                        NoteIndex.changes.collectLatest {
                            local = NoteIndex.searchLocalAllBooks(context, owner, q)
                        }
                    }
                    val noteHits = remote?.items.orEmpty()
                    val localNoteHits = remember(local, noteHits, pdfBooks) {
                        val synced = noteHits.filter { it.kind == "pdf_ink" }
                            .map { Triple(it.bookId, it.sha256, it.page) }.toSet()
                        local.orEmpty().filter {
                            it.bookId in pdfBooks && Triple(it.bookId, it.sha256, it.page) !in synced
                        }
                    }
                    val searching = active && q.isNotEmpty() && (local == null || (remote == null && failure == null) || (books == null && !error))
                    if (searching) WildProgressBar()
                    if (search.composition == null) remote?.let { BookSearchStatus(it.semanticAvailable) }
                    failure?.let { message ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(message), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.error, style = typography.bodySmall)
                            if (message != R.string.books_read_denied) TextButton(onClick = { find.value = true; attempt++ }) {
                                Text(stringResource(R.string.books_retry))
                            }
                        }
                    }
                    if (q.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.TopCenter) {
                            Text(stringResource(R.string.search_notes_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else if (!searching && failure == null && !error && noteHits.isEmpty() && localNoteHits.isEmpty()) {
                        Column(
                            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 24.dp).padding(bottom = LocalCatalogBottomPadding.current),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(stringResource(R.string.search_notes_no_matches), style = typography.titleMedium)
                            if (pdfBooks.isNotEmpty()) HandwritingSearchHint(q, vm.handwritingModels, openHandwritingModels)
                        }
                    } else {
                        LazyColumn(
                            Modifier.weight(1f).fillMaxWidth().testTag("books-notes-results"),
                            state = noteListState,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = LocalCatalogBottomPadding.current + 16.dp),
                        ) {
                            items(localNoteHits, key = { "local-${it.bookId}-${it.sha256}-${it.page}" }) { hit ->
                                Surface(
                                    Modifier.fillMaxWidth().testTag("books-local-note-hit-${hit.bookId}-${hit.page}").clickable {
                                        openReader(hit.bookId, ArchiveAnchor(hit.page))
                                    },
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                ) {
                                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Text(pdfBooks[hit.bookId]?.title ?: hit.bookTitle, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(stringResource(R.string.pdf_page_number_label, hit.page + 1), style = WildStringType.numeric(MaterialTheme.typography.labelSmall), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                Text(stringResource(R.string.search_local_only), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                                            }
                                            Text(hit.excerpt, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                }
                            }
                            items(noteHits, key = { it.id }) { hit ->
                                val thumb by produceState<android.graphics.Bitmap?>(null, hit.id) {
                                    if (hit.kind != "pdf_ink" || hit.sha256 == null || hit.page == null) return@produceState
                                    runCatching {
                                        val ink = repository.api().pdfInk("api/v1/books/${hit.bookId}/ebook/pdf/${hit.sha256}/${hit.page}/ink", reqOwner)
                                        withContext(Dispatchers.Default) { inkBitmap(ink.strokes, 1.4f, 240) }
                                    }.onSuccess { value = it }
                                }
                                Surface(
                                    Modifier.fillMaxWidth().testTag("books-note-hit-${hit.id}").clickable {
                                        openReader(hit.bookId, ArchiveAnchor(
                                            hit.page ?: hit.spineIndex ?: 0, hit.blockIndex ?: 0, hit.charOffset ?: 0,
                                        ))
                                    },
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                ) {
                                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        if (thumb != null) {
                                            Box(Modifier.size(72.dp, 46.dp).background(lightColors.surface, WildStringShapes.smallCover).padding(4.dp)) {
                                                Image(checkNotNull(thumb).asImageBitmap(), null, Modifier.fillMaxSize())
                                            }
                                        }
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Text(hit.bookTitle, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(
                                                    when {
                                                        hit.page != null -> stringResource(R.string.pdf_page_number_label, hit.page + 1)
                                                        else -> hit.chapterTitle.orEmpty()
                                                    },
                                                    style = WildStringType.numeric(MaterialTheme.typography.labelSmall),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                Text(
                                                    stringResource(when (hit.kind) {
                                                        "pdf_ink" -> R.string.search_kind_ink
                                                        "annotation_note" -> R.string.search_kind_note
                                                        "highlight" -> R.string.search_kind_highlight
                                                        else -> R.string.search_kind_bookmark
                                                    }),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.tertiary,
                                                )
                                                if (hit.edited) {
                                                    Text(stringResource(R.string.ink_edited), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                                }
                                            }
                                            Text(bookSearchExcerpt(hit.excerpt, hit.matchKind), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (delayedSkeleton(entries == null && !error && titles?.error == null)) {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(cardMinWidth),
                        modifier = Modifier.weight(1f).fillMaxWidth().testTag("books-skeleton"),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(6) {
                            Column {
                                SkeletonBlock(Modifier.fillMaxWidth().aspectRatio(2f / 3f))
                                Spacer(Modifier.height(WildStringSpacing.related))
                                SkeletonLine(widthFraction = .75f)
                            }
                        }
                    }
                } else if (entries?.isEmpty() == true && !error) {
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 32.dp).padding(bottom = LocalCatalogBottomPadding.current),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val total = books.orEmpty().size
                        if (total == 0) {
                            Text(stringResource(R.string.books_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Text(stringResource(R.string.books_no_matches), style = MaterialTheme.typography.titleMedium)
                            TextButton(
                                onClick = { closeSearch(); filters = ShelfFilters(grouped = filters.grouped, byTitle = filters.byTitle) },
                                modifier = Modifier.testTag("books-clear-filters"),
                            ) {
                                Text(stringResource(R.string.books_show_all, total))
                            }
                        }
                    }
                } else if (entries != null) {
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        val showRail = titles != null && WindowInsets.ime.getBottom(density) == 0
                        val gutter = alphabetGutter(showRail)
                        val available = maxWidth - gutter
                        val sparse = entries.size <= 2
                        val columns = when {
                            sparse -> if (available >= 840.dp) 2 else 1
                            else -> ((available + 12.dp) / (cardMinWidth + 12.dp)).toInt().coerceAtLeast(1)
                        }
                        val coverWidth = if (sparse) (available / columns * .36f).coerceIn(96.dp, 172.dp)
                            else (available - 12.dp * (columns - 1)) / columns
                        val rows = remember(entries, columns) { entries.chunked(columns) }
                        LazyColumn(
                            state = if (titles != null) titleListState else if (q.isEmpty()) gridState else resultsState,
                            modifier = Modifier.fillMaxSize().padding(end = gutter).testTag("books-grid"),
                            contentPadding = PaddingValues(bottom = LocalCatalogBottomPadding.current + 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            itemsIndexed(rows, key = { index, row ->
                                when (val first = row.first()) {
                                    is ShelfGridEntry.Series -> "series:${first.group.key}"
                                    is ShelfGridEntry.Book -> first.book.id
                                    null -> "loading:$index"
                                }
                            }) { _, row ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().then(
                                        if (sparse) Modifier else Modifier.height(coverWidth * 1.5f + summaryHeight)
                                    ),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    row.forEach { entry ->
                                        when (entry) {
                                            null -> SkeletonBlock(Modifier.weight(1f).aspectRatio(2f / 3f))
                                            is ShelfGridEntry.Series -> {
                                                val group = entry.group
                                                val activeBook = bookPlaybackState.book
                                                val isActiveAudio = bookPlaybackState.playing && group.books.any { it.id == activeBook?.id }
                                                val targetResume = (activeBook?.takeIf { isActiveAudio } ?: group.resumeBook)
                                                val showListeningResume = targetResume != null &&
                                                    (targetResume.resumeKind == "listening" || targetResume.id == activeBook?.id) &&
                                                    targetResume.hasAudiobook
                                                val meta = listOfNotNull(
                                                    stringResource(R.string.books_series_book_count, group.books.size),
                                                    stringResource(R.string.books_ebook).takeIf { group.hasEbook },
                                                    stringResource(R.string.books_audiobook).takeIf { group.hasAudiobook },
                                                ).joinToString(" · ")
                                                BookshelfGridCard(
                                                    sparse = sparse, coverWidth = coverWidth,
                                                    vm = vm,
                                                    coverBook = group.coverBook,
                                                    coverRevision = coverRev,
                                                    title = group.seriesName,
                                                    subtitle = group.authors.joinToString(" · "),
                                                    meta = meta,
                                                    status = progressStatusLabel(group.progressStatus),
                                                    highlighted = isActiveAudio || group.progressStatus == "in_progress",
                                                    isActiveAudio = isActiveAudio,
                                                    cardTag = "series-card-${group.key}",
                                                    onClick = { filters = filters.copy(series = group.key) },
                                                    resumeBook = targetResume,
                                                    showListeningResume = showListeningResume,
                                                    resumeTag = "series-card-resume-${group.key}",
                                                    showDrillChevron = true,
                                                    onResumeListen = { target ->
                                                        actionError = null
                                                        if (bookPlaybackState.book?.id == target.id && bookPlaybackState.playing) {
                                                            vm.bookPlayback.togglePlay()
                                                        } else {
                                                            vm.bookPlayback.open(target, autoplay = true)
                                                        }
                                                    },
                                                    onResumeRead = { target ->
                                                        openReader(target.id, if (target.readingProgress?.completed == true) ArchiveAnchor(0) else null)
                                                    },
                                                )
                                            }
                                            is ShelfGridEntry.Book -> {
                                                val item = entry.book
                                                val isActiveAudio = bookPlaybackState.book?.id == item.id && bookPlaybackState.playing
                                                val statusText = progressStatusLabel(item.progressStatus)
                                                val volumeLabel = if (!searchNotesMode && activeSeries != null) {
                                                    item.seriesIndex?.let {
                                                        stringResource(R.string.books_series_volume, it.toString().removeSuffix(".0"))
                                                    }
                                                } else null
                                                val meta = listOfNotNull(
                                                    volumeLabel,
                                                    stringResource(R.string.books_ebook).takeIf { item.hasEbook },
                                                    stringResource(R.string.books_audiobook).takeIf { item.hasAudiobook },
                                                ).joinToString(" · ")
                                                val showListeningResume = (item.resumeKind == "listening" || isActiveAudio) && item.hasAudiobook
                                                BookshelfGridCard(
                                                    sparse = sparse, coverWidth = coverWidth,
                                                    vm = vm,
                                                    coverBook = item,
                                                    coverRevision = coverRev,
                                                    title = item.title,
                                                    subtitle = item.authors.joinToString(" · "),
                                                    meta = meta,
                                                    status = statusText,
                                                    highlighted = isActiveAudio || item.progressStatus == "in_progress",
                                                    isActiveAudio = isActiveAudio,
                                                    cardTag = "book-card-${item.id}",
                                                    onClick = {
                                                        selectedId = item.id
                                                        initialAnchor = null
                                                        actionError = null
                                                    },
                                                    resumeBook = item,
                                                    showListeningResume = showListeningResume,
                                                    resumeTag = "book-card-resume-${item.id}",
                                                    showDrillChevron = false,
                                                    onResumeListen = { target ->
                                                        actionError = null
                                                        if (isActiveAudio) vm.bookPlayback.togglePlay()
                                                        else vm.bookPlayback.open(target, autoplay = true)
                                                    },
                                                    onResumeRead = { target ->
                                                        openReader(target.id, if (target.readingProgress?.completed == true) ArchiveAnchor(0) else null)
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                        if (titles != null) key(titles) {
                            ShelfTitleRail(
                                titles,
                                checkNotNull(order),
                                titleListState,
                                columns,
                                showRail,
                                bottomPadding = LocalCatalogBottomPadding.current + 12.dp,
                            )
                        }
                    }
                }
            }
        }
    }
    }
    if (book != null && readerId != null) key(book.id, initialAnchor) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) {}) {
            if (book.ebookSummary?.format == "pdf") {
                androidx.compose.runtime.key(repository.session.cacheScope(), book.id) {
                    PdfReader(vm, book, checkNotNull(directory), initialAnchor?.spine, foreground, openHandwritingModels = openHandwritingModels) {
                        exitReader()
                    }
                }
            } else {
                BookReading(
                    foreground = foreground,
                    vm = vm,
                    directory = checkNotNull(directory),
                    book = book,
                    images = coverLoader,
                    initialAnchor = initialAnchor,
                    suppressSystemBars = suppressSystemBars,
                    onExpandAudioPlayer = onExpandBookPlayer,
                    onBack = { exitReader() },
                )
            }
        }
    }
    }
}

@Composable
private fun RowScope.BookshelfGridCard(
    sparse: Boolean,
    coverWidth: androidx.compose.ui.unit.Dp,
    vm: MusicViewModel,
    coverBook: BookSummary,
    coverRevision: Int,
    title: String,
    subtitle: String,
    meta: String,
    status: String?,
    highlighted: Boolean,
    isActiveAudio: Boolean,
    cardTag: String,
    onClick: () -> Unit,
    resumeBook: BookSummary?,
    showListeningResume: Boolean,
    resumeTag: String,
    showDrillChevron: Boolean,
    onResumeListen: (BookSummary) -> Unit,
    onResumeRead: (BookSummary) -> Unit,
) {
    val reading = resumeBook?.readingProgress
    val listening = resumeBook?.listeningProgress
    val progress = if (showListeningResume) listening else reading ?: listening
    val artwork: @Composable () -> Unit = {
        BookCoverCard(progress?.overallRatio?.toFloat(), Modifier.width(coverWidth).testTag("$cardTag-cover"),
            badges = {
                val target = resumeBook
                if (target != null) {
                    for (listen in listOf(false, true)) {
                        if (!(if (listen) target.hasAudiobook else target.hasEbook)) continue
                        val playing = listen && isActiveAudio
                        val description = when {
                            playing -> stringResource(R.string.pause)
                            listen && listening?.completed == true -> stringResource(R.string.books_listen_again)
                            !listen && reading?.completed == true -> stringResource(R.string.books_read_again)
                            listen && listening == null -> stringResource(R.string.books_listen)
                            !listen && reading == null -> stringResource(R.string.books_read)
                            listen -> stringResource(R.string.books_continue_listening, target.title)
                            else -> stringResource(R.string.books_continue_reading, target.title)
                        }
                        val primaryListen = showListeningResume || !target.hasEbook
                        val tag = if (listen == primaryListen) resumeTag else "$resumeTag-secondary"
                        val colors = MaterialTheme.colorScheme
                        IconButton(
                            onClick = tactile { if (listen) onResumeListen(target) else onResumeRead(target) },
                            modifier = Modifier.size(WildStringSizes.touchTarget).testTag(tag),
                        ) {
                            Icon(
                                when {
                                    playing -> Icons.Default.Pause
                                    listen -> Icons.Default.Headphones
                                    else -> Icons.AutoMirrored.Filled.MenuBook
                                },
                                description,
                                Modifier.size(32.dp).background(if (playing) colors.primaryContainer else WildStringColors.audioBadge, CircleShape).padding(7.dp),
                                tint = if (playing) colors.onPrimaryContainer else Color.White,
                            )
                        }
                    }
                } else if (showDrillChevron) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                        Modifier.padding(8.dp).size(32.dp).background(WildStringColors.audioBadge, CircleShape).padding(6.dp),
                        tint = Color.White)
                }
            }) {
            BookCoverThumb(vm, coverBook, Modifier.fillMaxSize(), shape = null, cacheRevision = coverRevision,
                showAudioBadge = resumeBook?.hasAudiobook != true || isActiveAudio)
        }
    }
    val summary: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = if (sparse) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (progress == null && meta.isNotEmpty()) Text(meta,
                style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (resumeBook != null) BookProgressLines(resumeBook, showPercent = sparse)
            if (sparse && progress != null && resumeBook != null) {
                val label = when {
                    isActiveAudio -> R.string.pause
                    showListeningResume && progress.completed -> R.string.books_listen_again
                    progress.completed -> R.string.books_read_again
                    showListeningResume -> R.string.books_continue_listening_action
                    else -> R.string.books_continue_reading_action
                }
                Button(
                    onClick = tactile { if (showListeningResume) onResumeListen(resumeBook) else onResumeRead(resumeBook) },
                    modifier = Modifier.testTag("$resumeTag-action"), shape = WildStringShapes.control,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                ) { Text(stringResource(label)) }
            }
            if (status != null && progress == null) Text(status,
                style = MaterialTheme.typography.labelMedium,
                color = if (highlighted) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    Surface(
        onClick = onClick, modifier = Modifier.weight(1f).testTag(cardTag),
        shape = WildStringShapes.card,
        color = if (isActiveAudio) MaterialTheme.colorScheme.surfaceVariant
            else if (sparse) MaterialTheme.colorScheme.surface else Color.Transparent,
    ) {
        if (sparse) {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                artwork()
                summary(Modifier.weight(1f))
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                artwork()
                summary(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun BookProgressLines(book: BookSummary, showPercent: Boolean = false) {
    listOf(book.readingProgress, book.listeningProgress).forEachIndexed { index, progress ->
        if (progress != null) {
            val listening = index == 1
            Text(
                stringResource(
                    if (listening) R.string.books_listened_to else R.string.books_read_to,
                    if (!listening && book.ebookSummary?.format == "pdf" && progress.spineIndex != null)
                        stringResource(R.string.pdf_page_number_label, progress.spineIndex + 1)
                    else progress.location(listening),
                ) + if (showPercent && !progress.chapterTitle.isNullOrBlank()) " · ${progress.percent}%" else "",
                style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                color = if (book.resumeKind == (if (listening) "listening" else "reading"))
                    MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BookAlignment.label(reading: Boolean, source: BookCarrierProgress): String = when (match) {
    ChapterMatch.Title -> stringResource(if (reading) R.string.books_align_read else R.string.books_align_listen)
    ChapterMatch.Index -> stringResource(R.string.books_align_nearby)
    ChapterMatch.Ratio -> stringResource(R.string.books_align_ratio, source.percent)
}

@Composable
private fun BookDetailScreen(
    directory: BookDirectory,
    onAsk: ((AssistantEntry) -> Unit)?,
    vm: MusicViewModel,
    book: BookSummary,
    allBooks: List<BookSummary>,
    bookPlaybackState: BookPlaybackState,
    canEdit: Boolean,
    canManage: Boolean,
    canRescan: Boolean,
    managing: Boolean,
    onAction: (BookAction) -> Unit,
    canUpload: Boolean,
    canAttachEbook: Boolean,
    uploading: Boolean,
    coverRevision: Int,
    onBack: () -> Unit,
    onRead: (Int?) -> Unit,
    onListen: (BookAudioPosition?) -> Unit,
    onPickCover: () -> Unit,
    onAttachEbook: () -> Unit,
    onOpenSeriesBook: (String) -> Unit,
    onRefreshBook: () -> Unit,
    onReportError: (String) -> Unit,
) {
    val repository = vm.repository
    val shelf = vm.shelf.takeIf { it.owner == directory.owner.profile }
    val scope = rememberCoroutineScope()
    var audioChapters by remember(book.id) { mutableStateOf(shelf?.bookAudioChapters?.get(book.id)) }
    var audioListError by remember(book.id) { mutableStateOf(false) }
    var ebookError by remember(book.id) { mutableStateOf<Int?>(null) }
    var ebookChapters by remember(directory) {
        mutableStateOf(directory.manifest?.chapters?.ebookContents())
    }
    var chapterTab by rememberSaveable(book.id) {
        mutableStateOf(if (book.hasAudiobook) "audio" else "ebook")
    }
    var chapterReload by remember(book.id) { mutableIntStateOf(0) }
    var actionsOpen by remember(book.id) { mutableStateOf(false) }
    var showInfo by rememberSaveable(book.id) { mutableStateOf(false) }
    var editing by rememberSaveable(book.id) { mutableStateOf(false) }
    var confirmDelete by remember(book.id) { mutableStateOf(false) }
    var editingChapter by remember { mutableStateOf<BookAudioChapter?>(null) }

    LaunchedEffect(directory, book.hasAudiobook, book.hasEbook, chapterReload, coverRevision) {
        if (book.hasAudiobook) {
            audioListError = false
            try {
                val loaded = repository.api().bookAudio(book.id).chapters
                audioChapters = loaded
                shelf?.bookAudioChapters?.put(book.id, loaded)
            } catch (cause: CancellationException) {
                throw cause
            } catch (_: Exception) {
                if (audioChapters == null) audioListError = true
            }
        } else {
            audioChapters = emptyList()
            shelf?.bookAudioChapters?.put(book.id, emptyList())
        }
        if (book.hasEbook && book.ebookSummary?.format != "pdf") {
            ebookError = null
            try {
                ebookChapters = directory.load { repository.api().bookManifest(book.id) }.chapters.ebookContents()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                directory.discard()
                ebookChapters = null
                ebookError = cause.readerMessage(R.string.books_contents_failed)
            }
        } else {
            ebookChapters = emptyList()
        }
    }

    val displayedAudioChapters = if (bookPlaybackState.book?.id == book.id && bookPlaybackState.chapters.isNotEmpty()) {
        bookPlaybackState.chapters
    } else {
        audioChapters
    }
    var offerAlignment by remember(book.id) { mutableStateOf(false) }
    val source = book.readingProgress
    val alignment = remember(book, displayedAudioChapters) {
        if (book.hasEbook && book.ebookSummary?.format != "pdf" && source != null && source.canAlignTo(book.listeningProgress)) {
            displayedAudioChapters?.alignListening(source)
        } else null
    }
    val statusLabel = progressStatusLabel(book.progressStatus)
    val authorsLine = book.authors.joinToString(" · ")
    val carrierLine = listOfNotNull(
        if (book.ebookSummary?.format == "pdf") stringResource(R.string.pdf_page_count, book.ebookSummary.chapterCount)
        else stringResource(R.string.books_ebook).takeIf { book.hasEbook },
        stringResource(R.string.books_audiobook).takeIf { book.hasAudiobook },
        book.audiobookSummary?.totalDurationMs?.takeIf { it > 0 }?.let { formatTime(it) },
        statusLabel,
    ).joinToString(" · ")

    val config = LocalConfiguration.current
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val pdf = book.ebookSummary?.format == "pdf"
    val sideBySide = pad && config.screenWidthDp > config.screenHeightDp &&
        (book.hasAudiobook || book.hasEbook) && !managing
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            if (pad) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 0.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.books_back))
                }
                Spacer(Modifier.weight(1f))
            } else {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.books_back))
                }
                Text(stringResource(R.string.books_detail_title), Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onAsk != null && !managing) {
                AssistantQuickActions(vm, book.title, bookActions(book), onAsk)
            }
            Box {
                IconButton(
                    onClick = { actionsOpen = true },
                    enabled = !managing,
                    modifier = Modifier.testTag("book-progress-actions"),
                ) { Icon(Icons.Default.MoreVert, stringResource(R.string.books_progress_actions)) }
                DropdownMenu(expanded = actionsOpen, onDismissRequest = { actionsOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.books_info)) },
                        onClick = { actionsOpen = false; showInfo = true },
                    )
                    if (canEdit || canUpload) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.books_edit_book)) },
                            onClick = { actionsOpen = false; editing = true },
                            modifier = Modifier.testTag("books-edit-open"),
                        )
                    }
                    if (onAsk != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ask_assistant)) },
                            onClick = {
                                actionsOpen = false
                                onAsk(AssistantTopic(Topic.Book, book.title, authorsLine))
                            },
                        )
                        HorizontalDivider()
                    }
                    if (book.progressStatus != "finished") DropdownMenuItem(
                        text = { Text(stringResource(R.string.books_mark_complete)) },
                        onClick = { actionsOpen = false; onAction(BookAction.Complete) },
                    )
                    if (book.progressStatus != "unread" && book.progressStatus != null) DropdownMenuItem(
                        text = { Text(stringResource(R.string.books_clear_progress)) },
                        onClick = { actionsOpen = false; onAction(BookAction.ClearProgress) },
                    )
                    if (canManage || book.canWithdraw) {
                        HorizontalDivider()
                        if (canManage && canRescan) DropdownMenuItem(
                            text = { Text(stringResource(R.string.books_rescan_book)) },
                            onClick = { actionsOpen = false; onAction(BookAction.Rescan) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(if (canManage) R.string.sharing_book_trash else R.string.sharing_book_withdraw), color = MaterialTheme.colorScheme.error) },
                            onClick = { actionsOpen = false; confirmDelete = true },
                        )
                    }
                }
            }
        }

        val overview: @Composable () -> Unit = {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = WildStringShapes.panel,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(WildStringSizes.hairline, MaterialTheme.colorScheme.outlineVariant),
            ) {
                DetailHeroShell(
                    Modifier.padding(16.dp), artworkId = book.id,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) { onArtwork ->
                    val inlineActions = !pad && (book.hasAudiobook != book.hasEbook) &&
                        config.screenWidthDp >= 360 && config.fontScale <= 1.15f
                    val actions: @Composable () -> Unit = {
                        BookProgressLines(book)
                        val readLabel = when {
                            book.readingProgress?.completed == true -> R.string.books_read
                            book.readingProgress != null || book.resumeKind == "reading" -> R.string.books_continue_reading_action
                            else -> R.string.books_read
                        }
                        val listenLabel = when {
                            book.listeningProgress?.completed == true -> R.string.books_listen
                            book.listeningProgress != null || book.resumeKind == "listening" -> R.string.books_continue_listening_action
                            else -> R.string.books_listen
                        }
                        if (book.hasEbook || book.hasAudiobook) {
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val actionModifier = Modifier.heightIn(min = 48.dp)
                                val listeningPrimary = book.hasAudiobook && (!book.hasEbook || book.resumeKind == "listening")
                                val carrierOrder = if (listeningPrimary) listOf(false, true) else listOf(true, false)
                                carrierOrder.forEach { reading ->
                                    if (if (reading) book.hasEbook else book.hasAudiobook) {
                                        Button(
                                            onClick = tactile {
                                                when {
                                                    reading -> onRead(if (book.readingProgress?.completed == true) 0 else null)
                                                    alignment != null -> offerAlignment = true
                                                    else -> onListen(null)
                                                }
                                            },
                                            shape = WildStringShapes.pill,
                                            contentPadding = PaddingValues(horizontal = 16.dp),
                                            modifier = actionModifier,
                                            colors = if (reading != listeningPrimary) ButtonDefaults.buttonColors()
                                                else ButtonDefaults.filledTonalButtonColors(),
                                        ) {
                                            Icon(
                                                if (reading) Icons.AutoMirrored.Filled.MenuBook else Icons.Default.Headphones,
                                                null, Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(if (reading) readLabel else listenLabel))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        val progress = if (book.resumeKind == "listening") book.listeningProgress else book.readingProgress
                        BookCoverCard(progress?.overallRatio?.toFloat(),
                            Modifier.width(if (sideBySide) 100.dp else 80.dp)) {
                            BookCoverThumb(vm, book, Modifier.fillMaxSize(), shape = null, cacheRevision = coverRevision, onArtwork = onArtwork)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                book.title,
                                fontWeight = FontWeight.Medium,
                                fontSize = 22.sp,
                                lineHeight = 28.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (authorsLine.isNotBlank()) {
                                Text(
                                    stringResource(R.string.books_credit, stringResource(R.string.books_field_authors), authorsLine),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (book.narrators.orEmpty().isNotEmpty()) {
                                Text(
                                    stringResource(R.string.books_credit, stringResource(R.string.books_field_narrators), book.narrators.orEmpty().joinToString(" · ")),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (carrierLine.isNotEmpty()) {
                                Text(
                                    carrierLine,
                                    style = WildStringType.numeric(MaterialTheme.typography.labelMedium),
                                    color = if (book.progressStatus == "in_progress") MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (inlineActions) actions()
                        }
                    }

                    if (!inlineActions) actions()
                }
            }

            if (offerAlignment && alignment != null && source != null) {
                AlertDialog(
                    onDismissRequest = { offerAlignment = false },
                    title = { Text(stringResource(R.string.books_read_to, source.location(false))) },
                    confirmButton = {
                        TextButton(onClick = tactile {
                            offerAlignment = false
                            vm.bookPlayback.open(book, alignment = alignment)
                        }) { Text(alignment.label(reading = false, source), style = WildStringType.numeric(MaterialTheme.typography.labelLarge)) }
                    },
                    dismissButton = {
                        TextButton(onClick = tactile {
                            offerAlignment = false
                            onListen(null)
                        }) { Text(stringResource(if (book.listeningProgress == null) R.string.books_listen else R.string.books_continue_listening_action)) }
                    },
                )
            }
            if (bookPlaybackState.book?.id == book.id && bookPlaybackState.beforeAlignment != null) {
                TextButton(onClick = vm.bookPlayback::returnFromAlignment) { Text(stringResource(R.string.books_align_return)) }
            }

            if (confirmDelete && (canManage || book.canWithdraw)) AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text(stringResource(if (canManage) R.string.sharing_book_trash else R.string.sharing_book_withdraw)) },
                text = { Text(stringResource(if (canManage) R.string.sharing_book_trash_prompt else R.string.sharing_book_withdraw_prompt, book.title)) },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
                confirmButton = {
                    TextButton(onClick = { confirmDelete = false; onAction(BookAction.Delete) }) {
                        Text(stringResource(if (canManage) R.string.sharing_book_trash else R.string.sharing_book_withdraw), color = MaterialTheme.colorScheme.error)
                    }
                },
            )

            if (editing && (canEdit || canUpload)) {
                BookEditDialog(
                    vm, book, allBooks, canEdit, canManage, canUpload, canAttachEbook,
                    uploading, coverRevision, onPickCover, onAttachEbook, onRefreshBook, close = { editing = false },
                )
            }
        }
        val chapters: @Composable () -> Unit = {
            val liveAudioPosition by vm.bookPlayback.positionMs.collectAsStateWithLifecycle()
            val textContents = book.hasEbook
            if (book.hasAudiobook || textContents) {
                val showAudio = book.hasAudiobook && (!textContents || chapterTab == "audio")
                val audioList = displayedAudioChapters
                val chapterSearch = remember(book.id, showAudio) { mutableStateOf<TextFieldState?>(null) }
                val visits = if (managing) null else rememberChapterVisits(vm, book.id, showAudio)
                val savedAudio = book.listeningProgress
                val activeAudio = bookPlaybackState.book?.id == book.id
                val currentAudioIndex = if (activeAudio) bookPlaybackState.index else savedAudio?.takeUnless { it.completed }?.chapterIndex ?: -1
                val audioPosition = if (activeAudio) liveAudioPosition else savedAudio?.chapterPositionMs ?: 0L
                val remainingAudioMs = if (showAudio && !audioList.isNullOrEmpty()) {
                    if (!activeAudio && savedAudio?.completed == true) 0L
                    else remember(audioList, currentAudioIndex) {
                        audioList.audioTimeRemaining(currentAudioIndex)
                    }.at(audioPosition)
                } else null

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = WildStringShapes.panel,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(WildStringSizes.hairline, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (textContents && book.hasAudiobook) {
                            val audioCount = displayedAudioChapters?.size ?: 0
                            val ebookCount = if (pdf) null else ebookChapters?.size
                            Surface(
                                shape = WildStringShapes.compact,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(WildStringShapes.segmentInset),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    listOf(
                                        Triple("audio", R.string.books_audio_chapters_count, audioCount),
                                        Triple("ebook", R.string.books_ebook_contents_count, ebookCount),
                                    ).forEach { (tabKey, labelRes, count) ->
                                        val selectedTab = chapterTab == tabKey
                                        Box(
                                            Modifier
                                                .weight(1f)
                                                .heightIn(min = WildStringSizes.touchTarget)
                                                .clip(WildStringShapes.segment)
                                                .background(if (selectedTab) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                                .semantics { selected = selectedTab }
                                                .clickable(role = Role.Tab, onClick = tactile(TactileKind.Select) { chapterTab = tabKey })
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                if (count == null) stringResource(R.string.books_contents) else stringResource(labelRes, count),
                                                style = WildStringType.numeric(MaterialTheme.typography.labelLarge),
                                                fontWeight = if (selectedTab) FontWeight.SemiBold else FontWeight.Medium,
                                                color = if (selectedTab) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                            if (showAudio) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically) {
                                    if (remainingAudioMs != null) BookAudioRemaining(remainingAudioMs)
                                    ChapterSearchButton(audioList.orEmpty().size, chapterSearch)
                                }
                            }
                        } else {
                            val total = if (showAudio) displayedAudioChapters?.size else if (pdf) null else ebookChapters?.size
                            val headerMeta = listOfNotNull(
                                total?.let { stringResource(R.string.books_chapter_count, it) },
                                remainingAudioMs?.let { stringResource(R.string.books_listening_time_remaining, formatTime(it)) },
                            ).joinToString(" · ")
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    stringResource(if (showAudio) R.string.books_chapters else R.string.books_contents),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    headerMeta,
                                    modifier = Modifier.weight(1f), textAlign = TextAlign.End,
                                    style = WildStringType.numeric(MaterialTheme.typography.labelMedium),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (showAudio) ChapterSearchButton(audioList.orEmpty().size, chapterSearch)
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        }

                        if (showAudio) {
                            val list = displayedAudioChapters
                            if (list == null && audioListError) {
                                Text(stringResource(R.string.books_audio_list_load_failed), color = MaterialTheme.colorScheme.error)
                                TextButton(onClick = { chapterReload++ }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text(stringResource(R.string.books_retry))
                                }
                            } else if (list == null) {
                                WildProgressBar()
                            } else if (list.isEmpty()) {
                                Text(stringResource(R.string.books_empty), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            } else {
                                BookPlayerChapterList(
                                    chapters = list,
                                    search = chapterSearch,
                                    activeIndex = currentAudioIndex,
                                    visits = visits,
                                    positionMs = { audioPosition },
                                    playing = activeAudio && bookPlaybackState.playing,
                                    modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                                    onEdit = if (canEdit) ({ editingChapter = it }) else null,
                                    onSelect = { index ->
                                        val resume = visits?.entries?.get(index)?.takeUnless { it.completed }?.positionMs ?: 0L
                                        onListen(if (index == currentAudioIndex) null else BookAudioPosition(index, resume))
                                    },
                                )
                            }
                        } else if (pdf) {
                            PdfContents(repository, directory, book.readingProgress?.spineIndex,
                                Modifier.fillMaxWidth().heightIn(max = (config.screenHeightDp * .62f).dp)
                                    .testTag("pdf-inline-contents"), previewEmpty = !pad, select = { onRead(it) })
                        } else {
                            val list = ebookChapters
                            ebookError?.let { message ->
                                Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                                if (message != R.string.books_read_denied) {
                                    TextButton(onClick = { chapterReload++ }) { Text(stringResource(R.string.books_retry)) }
                                }
                            }
                            if (list == null && ebookError == null) {
                                WildProgressBar()
                            } else if (list != null && list.isEmpty()) {
                                Text(stringResource(R.string.books_contents_empty), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            } else if (list != null) {
                                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                                    items(list, key = { it.index }, contentType = { "chapter" }) { chapter ->
                                        val active = book.readingProgress?.takeUnless { it.completed }?.spineIndex == chapter.index
                                        EbookContentsRow(chapter, visits, active) { onRead(if (active) null else it) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // Keep both panes in the same composition slots so rotation retains the loaded directory.
        androidx.compose.ui.layout.Layout(
            modifier = Modifier.fillMaxWidth().then(
                if (sideBySide) Modifier.weight(1f) else Modifier.verticalScroll(rememberScrollState())
            ).padding(bottom = 16.dp + LocalCatalogBottomPadding.current),
            content = {
                Column(if (sideBySide) Modifier.verticalScroll(rememberScrollState()) else Modifier,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) { overview() }
                Column(if (sideBySide) Modifier.verticalScroll(rememberScrollState()) else Modifier) { chapters() }
            },
        ) { panes, constraints ->
            val width = constraints.maxWidth
            val gap = if (sideBySide) 20.dp.roundToPx() else 12.dp.roundToPx()
            val firstWidth = if (sideBySide) ((width - gap) * .38f).toInt() else width
            val secondWidth = if (sideBySide) width - gap - firstWidth else width
            val first = panes[0].measure(constraints.copy(minWidth = firstWidth, maxWidth = firstWidth))
            val second = panes[1].measure(constraints.copy(minWidth = secondWidth, maxWidth = secondWidth))
            layout(width, if (sideBySide) constraints.maxHeight else first.height + gap + second.height) {
                first.placeRelative(0, 0)
                if (sideBySide) second.placeRelative(firstWidth + gap, 0)
                else second.placeRelative(0, first.height + gap)
            }
        }
    }

    if (showInfo) BookInformationDialog(book, allBooks, onOpenSeriesBook, onDismiss = { showInfo = false })

    editingChapter?.let { target ->
        var chapterTitle by remember(target.index) { mutableStateOf(target.title) }
        var savingChapter by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!savingChapter) editingChapter = null },
            title = { Text(stringResource(R.string.books_edit_chapter)) },
            text = {
                OutlinedTextField(
                    value = chapterTitle,
                    onValueChange = { chapterTitle = it.take(4096) },
                    label = { Text(stringResource(R.string.books_chapter_title_label)) },
                    singleLine = true,
                    enabled = !savingChapter,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !savingChapter && chapterTitle.trim().isNotBlank(),
                    onClick = {
                        val trimmed = chapterTitle.trim()
                        scope.launch {
                            savingChapter = true
                            try {
                                repository.api().updateBookAudioChapter(
                                    book.id,
                                    target.index,
                                    obj("title" to trimmed),
                                    RequestOwner(repository.session.cacheScope()),
                                )
                                vm.bookPlayback.renameChapter(target.index, trimmed)
                                editingChapter = null
                                chapterReload++
                            } catch (cause: CancellationException) {
                                throw cause
                            } catch (cause: Exception) {
                                onReportError(friendlyError(cause))
                            } finally {
                                savingChapter = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.books_save)) }
            },
            dismissButton = {
                TextButton(enabled = !savingChapter, onClick = { editingChapter = null }) {
                    Text(stringResource(R.string.books_close))
                }
            },
        )
    }
}

@Composable
private fun BookEditDialog(
    vm: MusicViewModel,
    book: BookSummary,
    allBooks: List<BookSummary>,
    canEdit: Boolean,
    canManage: Boolean,
    canUpload: Boolean,
    canAttachEbook: Boolean,
    uploading: Boolean,
    coverRevision: Int,
    onPickCover: () -> Unit,
    onAttachEbook: () -> Unit,
    onSaved: () -> Unit,
    close: () -> Unit,
) {
    val repository = vm.repository
    val scope = rememberCoroutineScope()
    var base by remember(book.id) { mutableStateOf<BookMetadataSnapshot?>(null) }
    var draft by remember(book.id) { mutableStateOf(emptyMap<String, String>()) }
    var review by remember(book.id) { mutableStateOf<BookMetadataReview?>(null) }
    var metadataError by remember(book.id) { mutableStateOf<String?>(null) }
    var retryMetadata by remember(book.id) { mutableStateOf<(suspend () -> Unit)?>(null) }
    var pendingCandidate by remember(book.id) { mutableStateOf<BookMetadataCandidate?>(null) }
    val titleInput = draft["title"] ?: base?.fields?.get("title") ?: book.title
    var availableSources by remember {
        mutableStateOf(
            listOf(
                BookMetadataSource("itunes", "Apple iTunes", "builtin", true),
                BookMetadataSource("openlibrary", "Open Library", "builtin", true),
            ),
        )
    }
    var selectedSources by remember(book.id) { mutableStateOf(setOf("itunes", "openlibrary")) }
    var candidates by remember(book.id) { mutableStateOf<List<BookMetadataCandidate>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var mergePickerOpen by remember { mutableStateOf(false) }
    var selectedMergeBook by remember(book.id) { mutableStateOf<BookSummary?>(null) }

    suspend fun readMetadata() = BookMetadataSnapshot(repository.api().bookMetadata(book.id), book.metadataVersion)

    suspend fun patchMetadata(payload: JsonObject) = BookMetadataSnapshot(
        repository.api().updateBookMetadata(book.id, payload, RequestOwner(repository.session.cacheScope())),
        payload["metadata_version"]?.asInt,
    )

    fun runMetadata(action: suspend () -> Unit) {
        busy = true
        metadataError = null
        scope.launch {
            try {
                action()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                metadataError = friendlyError(cause)
            } finally {
                busy = false
            }
        }
    }

    suspend fun loadMetadata() {
        base = readMetadata()
        retryMetadata = null
    }

    fun finishSave(result: BookMetadataSave) {
        retryMetadata = null
        when (result) {
            is BookMetadataSave.Saved -> {
                base = result.snapshot
                draft = emptyMap()
                review = null
                onSaved()
                close()
            }
            is BookMetadataSave.Review -> review = result.review
            is BookMetadataSave.RefreshFailed -> {
                metadataError = AppLanguage.string(R.string.books_metadata_refresh_failed, friendlyError(result.error))
                retryMetadata = { finishSave(result.retry()) }
            }
        }
    }

    fun advanceCandidateBase(
        previous: BookMetadataSnapshot,
        latest: BookMetadataSnapshot,
        applied: Set<String> = emptySet(),
    ) {
        val rebased = previous.rebaseDraft(draft, latest, applied)
        base = latest
        draft = rebased.draft
        review = rebased.review
        retryMetadata = null
    }

    fun applyCandidate(candidate: BookMetadataCandidate, snapshot: BookMetadataSnapshot) {
        runMetadata {
            val payload = snapshot.candidateChanges(candidate.fields)
            val result = try {
                patchMetadata(payload)
            } catch (cause: HttpException) {
                if (!cause.isBookMetadataConflict()) throw cause
                val refresh: suspend () -> Unit = {
                    advanceCandidateBase(snapshot, readMetadata())
                    metadataError = friendlyError(cause)
                    onSaved()
                }
                retryMetadata = refresh
                refresh()
                return@runMetadata
            }
            advanceCandidateBase(snapshot, result, payload.keySet())
            candidates = null
            onSaved()
        }
    }

    LaunchedEffect(book.id, canEdit) {
        if (canEdit && base == null) {
            try {
                loadMetadata()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                metadataError = friendlyError(cause)
                retryMetadata = { loadMetadata() }
            }
        }
    }

    LaunchedEffect(book.id, canEdit) {
        if (!canEdit) return@LaunchedEffect
        runCatching { repository.api().bookMetadataSources().items }.onSuccess { items ->
            availableSources = items
            selectedSources = items.map { it.id }.toSet()
        }
    }

    val isPad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val pairable = remember(book, allBooks) {
        allBooks.filter { other ->
            other.id != book.id &&
                other.libraryId == book.libraryId &&
                other.hasEbook != book.hasEbook &&
                other.hasAudiobook != book.hasAudiobook
        }
    }

    val snapshot = base
    val comparison = review
    val changes = snapshot?.takeIf { it.isValidDraft(draft) }?.manualChanges(draft)
    val dirty = comparison != null || draft.any { (key, value) -> value != snapshot?.fields?.get(key) }

    @Composable
    fun CoverPicker() {
        val label = stringResource(R.string.books_cover)
        Box(
            Modifier.size(84.dp, 120.dp).clip(WildStringShapes.cover)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .testTag("books-cover-picker").semantics { contentDescription = label }
                .clickable(enabled = !uploading && !busy, role = Role.Button, onClick = onPickCover),
            contentAlignment = Alignment.Center,
        ) {
            BookCoverThumb(vm, book, Modifier.fillMaxSize(), cacheRevision = coverRevision, showAudioBadge = false)
            when {
                uploading -> WildSpinner(SpinnerSize.Lg28)
                else -> Icon(if (book.hasCover) Icons.Default.Edit else Icons.Default.AddPhotoAlternate, null,
                    Modifier.align(Alignment.BottomEnd).padding(4.dp).background(MaterialTheme.colorScheme.surface, CircleShape)
                        .padding(6.dp).size(16.dp))
            }
        }
    }

    @Composable
    fun EditorFields() {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (canUpload && !canEdit) {
                BookEditHeading(R.string.book_edit_basic)
                CoverPicker()
            }
            if (canEdit) {
                if (snapshot == null) {
                    if (metadataError == null) WildProgressBar()
                } else if (comparison != null) {
                    BookMetadataConflictPanel(
                        review = comparison,
                        enabled = !busy && retryMetadata == null,
                        onDiscard = {
                            base = comparison.latest
                            draft = emptyMap()
                            review = null
                            metadataError = null
                            onSaved()
                        },
                        onSave = { changes ->
                            runMetadata {
                                finishSave(
                                    saveBookMetadata(comparison.latest, changes, ::readMetadata, ::patchMetadata),
                                )
                            }
                        },
                    )
                } else {
                    BookMetadataEditor(
                        snapshot = snapshot,
                        audio = book.hasAudiobook,
                        cover = if (canUpload) ({ CoverPicker() }) else null,
                        draft = draft,
                        onChange = { field, value -> draft = draft + (field to value) },
                        enabled = !busy && retryMetadata == null,
                    )
                }
                pendingCandidate?.let { candidate ->
                    AlertDialog(
                        onDismissRequest = { pendingCandidate = null },
                        text = { Text(stringResource(R.string.books_candidate_replace_draft)) },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingCandidate = null
                                if (snapshot != null) applyCandidate(candidate, snapshot)
                            }) { Text(stringResource(R.string.books_candidate_apply)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingCandidate = null }) { Text(stringResource(R.string.cancel)) }
                        },
                    )
                }

                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BookEditHeading(R.string.books_metadata_search)
                    val sourceSelector: @Composable (Modifier) -> Unit = { selectorModifier ->
                        if (availableSources.isEmpty()) {
                            Text(
                                stringResource(R.string.books_metadata_no_sources),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = selectorModifier,
                            )
                        } else {
                            FlowRow(
                                modifier = selectorModifier,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                availableSources.forEach { source ->
                                    val chosen = source.id in selectedSources
                                    FilterPill(
                                        label = source.name,
                                        active = chosen,
                                        click = {
                                            selectedSources = if (chosen) selectedSources - source.id else selectedSources + source.id
                                        },
                                        modifier = Modifier.focusProperties { canFocus = false }.testTag("books-source-chip-${source.id}"),
                                        enabled = !busy,
                                        leadingIcon = Icons.Default.Check.takeIf { chosen },
                                    )
                                }
                            }
                        }
                    }
                    val runMetadataSearch: () -> Unit = {
                        val activeSources = availableSources
                            .map { it.id }
                            .filter { it in selectedSources }
                            .joinToString(",")
                        if (activeSources.isNotEmpty()) scope.launch {
                            busy = true
                            try {
                                candidates = repository.api().searchBookMetadata(
                                    id = book.id,
                                    sources = activeSources,
                                    q = titleInput.trim().takeIf { it.isNotEmpty() },
                                ).items
                            } catch (cause: CancellationException) {
                                throw cause
                            } catch (cause: Exception) {
                                metadataError = friendlyError(cause)
                            } finally {
                                busy = false
                            }
                        }
                    }
                    if (isPad) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            sourceSelector(Modifier.weight(1f))
                            FilledTonalButton(
                                enabled = !busy && selectedSources.isNotEmpty(),
                                shape = WildStringShapes.control,
                                modifier = Modifier.widthIn(min = 132.dp).heightIn(min = WildStringSizes.touchTarget).testTag("books-metadata-search-btn"),
                                onClick = runMetadataSearch,
                            ) {
                                Icon(Icons.Default.Search, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.books_search))
                            }
                        }
                    } else {
                        sourceSelector(Modifier.fillMaxWidth())
                        FilledTonalButton(
                            enabled = !busy && selectedSources.isNotEmpty(),
                            shape = WildStringShapes.control,
                            modifier = Modifier.fillMaxWidth().heightIn(min = WildStringSizes.touchTarget).testTag("books-metadata-search-btn"),
                            onClick = runMetadataSearch,
                        ) {
                            Icon(Icons.Default.Search, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.books_search))
                        }
                    }
                    candidates?.let { list ->
                        if (list.isEmpty()) {
                            Text(
                                stringResource(R.string.books_metadata_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("books-metadata-empty"),
                            )
                        } else {
                            list.take(8).forEach { candidate ->
                                val candTitle = candidate.fields.get("title")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                                val candAuthors = candidate.fields.getAsJsonArray("authors")
                                    ?.mapNotNull { it.takeIf { elem -> elem.isJsonPrimitive }?.asString }
                                    .orEmpty()
                                val metaLine = listOfNotNull(
                                    candAuthors.joinToString(" · ").takeIf { it.isNotBlank() },
                                    candidate.providerName?.takeIf { it.isNotBlank() } ?: candidate.provider.takeIf { it.isNotBlank() },
                                ).joinToString(" · ")
                                Surface(
                                    onClick = {
                                        if (snapshot != null) {
                                            val payload = snapshot.candidateChanges(candidate.fields)
                                            if (snapshot.manualChanges(draft).keySet().any(payload::has)) {
                                                pendingCandidate = candidate
                                            } else {
                                                applyCandidate(candidate, snapshot)
                                            }
                                        }
                                    },
                                    enabled = snapshot?.isValidDraft(draft) == true &&
                                        !busy && comparison == null && retryMetadata == null,
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(candTitle, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                        if (metaLine.isNotEmpty()) {
                                            Text(
                                                metaLine,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val offerAttachment = canUpload && !book.hasEbook
            val offerSplit = canManage && book.hasEbook && book.hasAudiobook
            if (offerAttachment || offerSplit || (canManage && pairable.isNotEmpty())) {
                HorizontalDivider()
                BookEditHeading(R.string.book_edit_formats)
            }
            if (offerAttachment) {
                if (canAttachEbook) {
                    OutlinedButton(
                        enabled = !uploading && !busy,
                        shape = WildStringShapes.control,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = onAttachEbook,
                    ) { Text(stringResource(R.string.books_attach_ebook)) }
                } else {
                    Text(
                        stringResource(R.string.books_attach_drive_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (canManage) {
                if (offerSplit) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.books_carrier_split_label), style = MaterialTheme.typography.labelLarge)
                            Text(
                                stringResource(R.string.books_carrier_merged_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    try {
                                        repository.api().splitBook(
                                            book.id,
                                            obj("carrier" to "audiobook"),
                                            RequestOwner(repository.session.cacheScope()),
                                        )
                                        onSaved()
                                    } catch (cause: CancellationException) {
                                        throw cause
                                    } catch (cause: Exception) {
                                        metadataError = friendlyError(cause)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { Text(stringResource(R.string.books_split_formats)) }
                    }
                } else if (pairable.isNotEmpty()) {
                    Text(stringResource(R.string.books_carrier_pair_label), style = MaterialTheme.typography.labelLarge)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.weight(1f)) {
                            OutlinedButton(
                                onClick = { mergePickerOpen = true },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Text(
                                    selectedMergeBook?.title ?: stringResource(
                                        if (book.hasAudiobook) R.string.books_select_ebook_merge
                                        else R.string.books_select_audiobook_merge,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(Icons.Default.ArrowDropDown, null)
                            }
                            DropdownMenu(mergePickerOpen, { mergePickerOpen = false }) {
                                pairable.forEach { candidate ->
                                    DropdownMenuItem(
                                        text = { Text(candidate.title) },
                                        onClick = {
                                            selectedMergeBook = candidate
                                            mergePickerOpen = false
                                        },
                                    )
                                }
                            }
                        }
                        Button(
                            enabled = !busy && selectedMergeBook != null,
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                val target = selectedMergeBook ?: return@Button
                                scope.launch {
                                    busy = true
                                    try {
                                        repository.api().pairBook(
                                            book.id,
                                            obj("other_book_id" to target.id),
                                            RequestOwner(repository.session.cacheScope()),
                                        )
                                        selectedMergeBook = null
                                        onSaved()
                                    } catch (cause: CancellationException) {
                                        throw cause
                                    } catch (cause: Exception) {
                                        metadataError = friendlyError(cause)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { Text(stringResource(R.string.books_pair_action)) }
                    }
                }
            }
        }
    }

    var confirmClose by remember { mutableStateOf(false) }
    val dismiss: () -> Unit = {
        if (!busy && !uploading) {
            if (dirty) confirmClose = true else close()
        }
    }
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val view = LocalView.current
        val darkBars = LocalDarkAppearance.current
        LaunchedEffect(view, darkBars, isPad) {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { window ->
                WindowCompat.enableEdgeToEdge(window)
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !darkBars
                    isAppearanceLightNavigationBars = !darkBars
                }
            }
        }
        val shape = if (isPad) WildStringShapes.floatingPanel else androidx.compose.ui.graphics.RectangleShape
        Surface(
            modifier = Modifier.then(
                if (isPad) Modifier.safeDrawingPadding().padding(24.dp).widthIn(max = 640.dp).heightIn(max = 800.dp)
                else Modifier
            ).fillMaxSize().testTag("books-edit-panel"),
            shape = shape,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.then(if (isPad) Modifier else Modifier.safeDrawingPadding()).imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(dismiss, Modifier.testTag("books-edit-close"), enabled = !busy && !uploading) {
                        Icon(Icons.Default.Close, stringResource(R.string.books_close))
                    }
                    Text(stringResource(R.string.books_edit_book), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium)
                    if (canEdit && comparison == null) {
                        FilledTonalButton(
                            enabled = !busy && !uploading && retryMetadata == null && changes != null && changes.size() > 0,
                            modifier = Modifier.heightIn(min = WildStringSizes.touchTarget).testTag("books-edit-save"),
                            onClick = {
                                if (snapshot != null && changes != null) runMetadata {
                                    finishSave(saveBookMetadata(snapshot, changes, ::readMetadata, ::patchMetadata))
                                }
                            },
                        ) { Text(stringResource(R.string.books_save)) }
                    }
                }
                HorizontalDivider()
                if (busy) WildProgressBar()
                metadataError?.let { error ->
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    retryMetadata?.let { retry ->
                        TextButton(enabled = !busy, onClick = { runMetadata(retry) }) {
                            Text(stringResource(R.string.books_retry))
                        }
                    }
                }
                Box(Modifier.weight(1f)) { EditorFields() }
            }
        }
        if (confirmClose) {
            AlertDialog(
                onDismissRequest = { confirmClose = false },
                title = { Text(stringResource(R.string.books_discard_edits)) },
                confirmButton = {
                    TextButton(close, Modifier.testTag("books-edit-discard")) {
                        Text(stringResource(R.string.books_discard), color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton({ confirmClose = false }) { Text(stringResource(R.string.books_keep_editing)) }
                },
            )
        }
    }
}

@Composable
private fun bookSecondaryMetadataFields(book: BookSummary): List<Pair<Int, String>> = listOfNotNull(
    book.subtitle?.takeIf { it.isNotBlank() }?.let { R.string.books_field_subtitle to it },
    book.publisher?.takeIf { it.isNotBlank() }?.let { R.string.books_field_publisher to it },
    book.publishedYear?.let { R.string.books_field_published_year to it.toString() },
    book.language?.takeIf { it.isNotBlank() }?.let { R.string.books_field_language to it },
    book.isbn10?.takeIf { it.isNotBlank() }?.let { R.string.books_field_isbn10 to it },
    book.isbn13?.takeIf { it.isNotBlank() }?.let { R.string.books_field_isbn13 to it },
    book.tags?.takeIf { it.isNotEmpty() }?.let { R.string.books_field_tags to it.joinToString(" · ") },
    book.ebookSummary?.let {
        if (it.format == "pdf") R.string.books_ebook to "PDF · ${stringResource(R.string.pdf_page_count, it.chapterCount)}"
        else R.string.books_ebook to "${it.format.uppercase()} · ${stringResource(R.string.books_character_count, it.totalChars)}"
    },
    book.audiobookSummary?.let {
        R.string.books_audiobook to listOfNotNull(it.codecSummary?.uppercase(), formatTime(it.totalDurationMs)).joinToString(" · ")
    },
)

@Composable
private fun BookInformationDialog(
    book: BookSummary,
    allBooks: List<BookSummary>,
    onOpenSeriesBook: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.books_info)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(book.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                val fields = listOfNotNull(
                    book.authors.takeIf { it.isNotEmpty() }?.let { R.string.books_field_authors to it.joinToString(" · ") },
                    book.narrators?.takeIf { it.isNotEmpty() }?.let { R.string.books_field_narrators to it.joinToString(" · ") },
                ) + bookSecondaryMetadataFields(book)
                for ((label, value) in fields) {
                    Text(stringResource(R.string.books_credit, stringResource(label), value),
                        style = WildStringType.numeric(MaterialTheme.typography.bodyMedium))
                }
                book.description?.takeIf { it.isNotBlank() }?.let {
                    Text(stringResource(R.string.books_field_description), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface)
                    Text(it)
                }
                book.seriesName?.takeIf { it.isNotBlank() }?.let { series ->
                    HorizontalDivider()
                    val seriesLabel = book.seriesIndex?.let {
                        "$series · ${stringResource(R.string.books_series_volume, it.toString().removeSuffix(".0"))}"
                    } ?: series
                    Text(seriesLabel, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    val volumes = remember(series, allBooks) {
                        allBooks.filter { it.seriesName.equals(series, ignoreCase = true) }
                            .sortedWith(compareBy<BookSummary> { it.seriesIndex }.thenBy { it.title })
                    }
                    for (item in volumes) {
                        val current = item.id == book.id
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(enabled = !current) { onDismiss(); onOpenSeriesBook(item.id) }
                                .semantics { selected = current },
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val number = item.seriesIndex?.let { stringResource(R.string.books_series_volume, it.toString().removeSuffix(".0")) }
                            Text(listOfNotNull(number, item.title).joinToString(" · "), Modifier.weight(1f),
                                color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                            if (current) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.books_close)) } },
    )
}

private val bookMetadataFields = mapOf(
    "title" to R.string.books_book_title_label,
    "authors" to R.string.books_field_authors,
    "narrators" to R.string.books_field_narrators,
    "series_name" to R.string.books_field_series_name,
    "series_index" to R.string.books_field_series_index,
    "description" to R.string.books_field_description,
    "subtitle" to R.string.books_field_subtitle,
    "publisher" to R.string.books_field_publisher,
    "published_year" to R.string.books_field_published_year,
    "language" to R.string.books_field_language,
    "isbn10" to R.string.books_field_isbn10,
    "isbn13" to R.string.books_field_isbn13,
    "tags" to R.string.books_field_tags,
)

@Composable
private fun BookEditHeading(label: Int, modifier: Modifier = Modifier) {
    Text(stringResource(label), modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun BookMetadataEditor(
    cover: (@Composable () -> Unit)?,
    snapshot: BookMetadataSnapshot,
    draft: Map<String, String>,
    enabled: Boolean,
    onChange: (String, String) -> Unit,
    audio: Boolean,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val original = snapshot.fields

    @Composable
    fun field(key: String, modifier: Modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = draft.getOrDefault(key, original.getValue(key)),
            onValueChange = { onChange(key, it.take(4096)) },
            label = { Text(stringResource(bookMetadataFields.getValue(key))) },
            placeholder = if (key == "tags") { { Text(stringResource(R.string.shelf_tags_example)) } } else null,
            singleLine = key != "description",
            minLines = if (key == "description") 2 else 1,
            maxLines = if (key == "description") 4 else 1,
            keyboardOptions = when (key) {
                "series_index" -> KeyboardOptions(keyboardType = KeyboardType.Decimal)
                "published_year" -> KeyboardOptions(keyboardType = KeyboardType.Number)
                else -> KeyboardOptions.Default
            },
            enabled = enabled,
            modifier = modifier.testTag("books-field-$key"),
        )
    }

    val showNarrator = audio || !original["narrators"].isNullOrBlank()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        BookEditHeading(R.string.book_edit_basic)
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            cover?.invoke()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                field("title")
                field("authors")
            }
        }
        if (showNarrator) field("narrators")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            field("series_name", Modifier.weight(2f))
            field("series_index", Modifier.weight(1f))
        }
        field("description")
        HorizontalDivider(Modifier.padding(top = WildStringSpacing.related))
        Row(
            Modifier.fillMaxWidth().heightIn(min = WildStringSizes.touchTarget)
                .semantics { selected = expanded }
                .clickable(role = Role.Button) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BookEditHeading(R.string.books_more_fields, Modifier.weight(1f))
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
        }
        if (expanded) {
            if (!showNarrator) field("narrators")
            bookMetadataFields.keys.dropWhile { it != "subtitle" }.forEach { field(it) }
        }
    }
}

@Composable
private fun BookMetadataConflictPanel(
    review: BookMetadataReview,
    enabled: Boolean,
    onDiscard: () -> Unit,
    onSave: (JsonObject) -> Unit,
) {
    var choices by remember(review) { mutableStateOf(emptyMap<List<String>, Boolean>()) }
    Text(
        stringResource(R.string.books_metadata_version_conflict),
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    val labels = bookMetadataFields
    for (group in review.groups) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (useRemote in listOf(false, true)) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                        selected = choices[group] == useRemote,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { choices = choices + (group to useRemote) },
                    ),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = choices[group] == useRemote, onClick = null, enabled = enabled)
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(if (useRemote) R.string.books_conflict_use_remote else R.string.books_conflict_keep_mine),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        for (field in group) {
                            val value = if (useRemote || !review.changes.has(field)) {
                                review.latest.fields.getValue(field)
                            } else {
                                review.changes[field].bookMetadataText()
                            }
                            Text(
                                stringResource(R.string.books_conflict_field_value, stringResource(labels.getValue(field)),
                                    value.ifEmpty { stringResource(R.string.books_conflict_empty_value) }),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
    Button(
        enabled = enabled && review.groups.all(choices::containsKey),
        onClick = { onSave(review.resolve(choices.filterValues { it }.keys)) },
    ) { Text(stringResource(R.string.books_save)) }
    TextButton(enabled = enabled, onClick = onDiscard) {
        Text(stringResource(R.string.books_conflict_discard))
    }
}

private val customAnnotationColor = Regex("#[0-9a-fA-F]{6}")

internal fun annotationHighlightColorOrNull(color: String): Color? =
    ReaderColors.annotations[color]?.highlight
        ?: if (customAnnotationColor.matches(color)) ReaderColors.opaqueRgb(color.drop(1).toInt(16)) else null

@Composable
internal fun BookChoicePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    swatchColor: Color? = null,
    trailingIcon: ImageVector? = null,
) {
    val bg = if (selected) MaterialTheme.colorScheme.secondaryContainer
    else MaterialTheme.colorScheme.surfaceContainerLow
    val borderColor = if (selected) MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
    else MaterialTheme.colorScheme.outlineVariant
    val textColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
    else MaterialTheme.colorScheme.onSurface
    val shape = WildStringShapes.pill
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .focusProperties { canFocus = false }
            .semantics { this.selected = selected }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(start = 14.dp, end = if (trailingIcon != null) 8.dp else 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (swatchColor != null) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(swatchColor)
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
            )
        }
        Text(
            label,
            Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = textColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailingIcon != null) {
            Icon(
                trailingIcon,
                null,
                Modifier.size(18.dp),
                tint = textColor.copy(alpha = 0.78f),
            )
        }
    }
}

private data class ReaderViewport(val index: Int, val pixels: Int, val width: Int)
private data class ReaderAnchor(
    val spine: Int, val block: Int, val offset: Int, val title: String, val viewport: ReaderViewport? = null,
)
private data class ReaderJump(val previous: ReaderAnchor, val destination: String, val aligned: Boolean, val recall: Boolean = false)
private data class RecallRequest(val query: String, val before: ArchiveAnchor, val origin: ReaderAnchor)

private enum class PanelMode { CONTENTS, NOTES, MARKS, ANNOTATIONS, SEARCH, RECAP, RECALL }

@Composable
private fun BookReading(
    foreground: Boolean,
    directory: BookDirectory,
    vm: MusicViewModel,
    book: BookSummary,
    images: ImageLoader,
    initialAnchor: ArchiveAnchor?,
    suppressSystemBars: Boolean = false,
    onExpandAudioPlayer: () -> Unit = {},
    onBack: () -> Unit,
) {
    val touch = LocalTactileFeedback.current
    val repository = vm.repository
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val musicState by vm.state.collectAsStateWithLifecycle()
    val bookPlaybackState by vm.bookPlayback.state.collectAsStateWithLifecycle()
    val isThisBookAudio = book.hasAudiobook && bookPlaybackState.book?.id == book.id
    var showAudioBar by rememberSaveable(book.id) {
        mutableStateOf(isThisBookAudio && (bookPlaybackState.playing || bookPlaybackState.loading))
    }
    LaunchedEffect(book.id, isThisBookAudio, bookPlaybackState.playing) {
        if (isThisBookAudio && bookPlaybackState.playing) showAudioBar = true
    }
    val animateReaderUi = preferences.interfaceAnimations && playbackMotionAllowed()
    val appDark = LocalDarkAppearance.current
    val context = LocalContext.current
    val owner = repository.session.storageScope()
    val gson = remember { Gson() }
    val sync = remember(book.id, owner) {
        BookSync(repository, book.id, "reading", initialIntent = if (book.readingProgress?.completed == true) "restart" else "resume")
    }
    val scope = rememberCoroutineScope()
    var manifest by remember(book.id) { mutableStateOf<BookManifest?>(null) }
    var spine by rememberSaveable(book.id) { mutableIntStateOf(initialAnchor?.spine ?: 0) }
    var recordOpening by remember(book.id) { mutableStateOf(false) }
    var pendingInitialAnchor by remember(book.id) { mutableStateOf(initialAnchor) }
    var reloadReader by remember(book.id) { mutableIntStateOf(0) }
    val recentChapters = remember(owner, book.id, manifest?.cacheKey, reloadReader) {
        android.util.LruCache<Int, BookChapterContent>(3)
    }
    var blocks by remember(recentChapters, spine) { mutableStateOf(recentChapters[spine]?.blocks) }
    var imageSizes by remember(book.id) { mutableStateOf<Map<String, BookImageSize>>(emptyMap()) }
    var preferPages by rememberSaveable(book.id) { mutableStateOf(false) }
    var natural by remember(book.id, owner) { mutableStateOf(false) }
    var compare by rememberSaveable(book.id) { mutableStateOf(false) }
    var voiceOptions by rememberSaveable(book.id, owner) { mutableStateOf(false) }
    var manageModels by rememberSaveable(book.id, owner) { mutableStateOf(false) }
    var bottomBarHeight by remember(book.id) { mutableStateOf(0.dp) }
    // Inline content can grow beyond a page. Restore the previous layout when leaving comparison or narration.
    val paged = preferPages && !compare && !natural
    val readerPrefs = remember(owner) {
        AccountPreferences.forAccount(context, "reader", repository.session.activeServerId, repository.session.account?.id, emptySet())
    }
    var typography by remember(readerPrefs) { mutableStateOf(ReaderTypography.load(readerPrefs)) }
    val fontUi by vm.readerFonts.state.collectAsStateWithLifecycle()
    val customFont = typography.fontId?.let { fontUi.loadedFamilies[it] }
    LaunchedEffect(owner) { vm.readerFonts.refresh() }
    LaunchedEffect(typography.fontId, fontUi.items) {
        val selectedId = typography.fontId ?: return@LaunchedEffect
        val matched = fontUi.items.firstOrNull { it.id == selectedId } ?: return@LaunchedEffect
        val dl = fontUi.downloads[selectedId]
        if (dl == FontDownloadState.NotDownloaded || (dl == FontDownloadState.Downloaded && fontUi.loadedFamilies[selectedId] == null)) {
            vm.readerFonts.ensureDownloaded(matched)
        }
    }
    var paper by remember(readerPrefs) {
        mutableStateOf(ReaderPaper.load(readerPrefs, readerPrefs.getBoolean("dark", appDark)))
    }
    val dark = paper.dark
    fun changePaper(next: ReaderPaper) {
        paper = next
        next.save(readerPrefs)
    }
    val tapSettings = rememberReaderTapSettings()
    var editingZones by rememberSaveable(book.id) { mutableStateOf(false) }
    var showTypography by remember(book.id) { mutableStateOf(false) }
    var anchor by rememberSaveable(book.id) { mutableIntStateOf(0) }
    var charOffset by rememberSaveable(book.id) { mutableIntStateOf(0) }
    var error by remember(book.id) { mutableStateOf(false) }
    var syncConflict by remember(book.id) { mutableStateOf(false) }
    val topInset = 56.dp
    var showTools by remember(book.id) { mutableStateOf(false) }
    var immersive by rememberSaveable(book.id) { mutableStateOf(false) }
    val topProgress = readerRevealProgress(!immersive, animateReaderUi, "book-reader-chrome")
    var showPanel by rememberSaveable(book.id) { mutableStateOf(false) }
    var pinPanel by rememberSaveable(book.id) { mutableStateOf(false) }
    var previousJump by remember(book.id) { mutableStateOf<ReaderJump?>(null) }
    var recall by remember(book.id, owner, manifest?.cacheKey) { mutableStateOf<RecallRequest?>(null) }
    val scrollList = rememberLazyListState()
    var restoreViewport by remember(book.id) { mutableStateOf<ReaderViewport?>(null) }
    var offerAlignment by remember(book.id) { mutableStateOf(initialAnchor == null) }
    var pendingAlignment by remember(book.id) { mutableStateOf<BookAlignment?>(null) }
    var panelMode by rememberSaveable(book.id) { mutableStateOf(PanelMode.CONTENTS) }
    var notesLoading by remember(book.id, owner) { mutableStateOf(true) }
    var notesError by remember(book.id, owner) { mutableStateOf<Int?>(null) }
    var notesRetry by remember(book.id) { mutableIntStateOf(0) }
    var marks by remember(book.id, owner) { mutableStateOf<List<JsonObject>>(emptyList()) }
    var annotations by remember(book.id, owner) { mutableStateOf<List<BookAnnotation>>(emptyList()) }
    val panelStates = rememberSaveableStateHolder()
    var contentsQuery by rememberSaveable(book.id, owner) { mutableStateOf("") }
    var searchQuery by rememberSaveable(book.id, owner) { mutableStateOf("") }
    var searchResult by remember(book.id, owner) { mutableStateOf<BookSearchResult<EbookSearchHit>?>(null) }
    val selectionState = rememberSelectionState()
    val hasSelection by remember { derivedStateOf { selectionState.selectedTexts.any { it.isNotBlank() } } }
    var annotation by remember(book.id, spine) { mutableStateOf<BookSelection?>(null) }
    var readingQuestion by remember(book.id, owner, manifest?.cacheKey) { mutableStateOf<ReadingQuestion?>(null) }
    var selectionMenu by remember(book.id) { mutableStateOf<TextContextMenuDataProvider?>(null) }
    var readerCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val selectionMenuProvider = remember(book.id) {
        object : TextContextMenuProvider {
            override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
                selectionMenu = dataProvider
                try {
                    awaitCancellation()
                } finally {
                    if (selectionMenu === dataProvider) selectionMenu = null
                }
            }
        }
    }
    var editingAnnotation by remember(book.id) { mutableStateOf<BookAnnotation?>(null) }
    var jump by remember(book.id) { mutableIntStateOf(0) }
    val readerColors = if (dark) darkColors else lightColors
    val palette = paper.color
    val ink = paper.ink

    fun savePosition(index: Int, offset: Int = 0, completed: Boolean = false) {
        anchor = index
        charOffset = offset
        val payload = JsonObject().apply {
            addProperty("spine_index", spine)
            addProperty("block_index", index)
            addProperty("char_offset", offset)
            addProperty("reading_mode", if (preferPages) "paginated" else "scroll")
            addProperty("completed", completed)
        }
        scope.launch {
            try { sync.save(payload) } catch (cause: CancellationException) { throw cause }
            catch (cause: HttpException) {
                if (cause.code() == 409) syncConflict = true else error = true
            } catch (cause: Exception) { if (cause !is IOException) error = true }
        }
    }

    fun clearSelection() {
        selectionState.clear()
    }

    fun readerBack(source: String) {
        when {
            hasSelection -> {
                DiagnosticLog.record("reader.back", "${source}_selection")
                clearSelection()
            }
            showTools && !immersive -> {
                DiagnosticLog.record("reader.back", "${source}_tools")
                showTools = false
            }
            showPanel -> {
                DiagnosticLog.record("reader.back", "${source}_panel")
                showPanel = false
            }
            else -> {
                DiagnosticLog.record("reader.back", "${source}_exit")
                onBack()
            }
        }
    }

    val hasAI = LocalAssistantModels.current.isNotEmpty()
    LaunchedEffect(hasAI) {
        if (!hasAI && panelMode == PanelMode.RECAP) {
            showPanel = false
            readingQuestion = null
        }
    }
    fun askReader(range: BookSelection?) {
        val edition = manifest ?: return
        readingQuestion = ReadingQuestion(book.id, edition, spine, anchor, charOffset, range)
        clearSelection()
        showTools = false
        panelMode = PanelMode.RECAP
        showPanel = true
    }

    fun chapterTitle(index: Int) = manifest?.chapters?.getOrNull(index)?.title ?: book.title

    fun moveTo(target: Int, block: Int = 0, offset: Int = 0, viewport: ReaderViewport? = null) {
        clearSelection()
        restoreViewport = if (paged) null else viewport
        pendingAlignment = null
        offerAlignment = false
        spine = target
        savePosition(block, offset)
        jump++
    }

    // Advancing past the last page or the chapter footer confirms a short chapter.
    fun advanceFromEnd(target: Int) {
        blocks?.lastOrNull()?.let { last ->
            val end = last.text.codePointCount(0, last.text.length)
            if (anchor != last.index || charOffset != end) savePosition(last.index, end)
        }
        moveTo(target)
    }

    fun rememberJump(target: Int, aligned: Boolean) {
        previousJump = ReaderJump(ReaderAnchor(spine, anchor, charOffset, chapterTitle(spine)), chapterTitle(target), aligned)
    }

    fun saveAnnotation(range: BookSelection, color: String, note: String = "") {
        val selectedSpine = spine
        clearSelection()
        scope.launch {
            try {
                val saved = repository.api().addBookAnnotation(
                    book.id,
                    JsonObject().apply {
                        addProperty("spine_index", selectedSpine)
                        addProperty("start_block_index", range.block)
                        addProperty("start_char_offset", range.start)
                        addProperty("end_block_index", range.endBlock)
                        addProperty("end_char_offset", range.end)
                        addProperty("selected_text", range.text)
                        addProperty("color", color)
                        if (note.isNotEmpty()) addProperty("note", note)
                    },
                    RequestOwner(repository.session.cacheScope()),
                )
                annotations = annotations + gson.fromJson(saved, BookAnnotation::class.java)
                if (owner != null) {
                    repository.database.books().saveAnnotation(
                        BookAnnotationSyncEntity(owner, book.id, saved.get("id").asString, saved.toString()),
                    )
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (_: Exception) {
                error = true
            }
        }
    }

    LaunchedEffect(book.id, owner, reloadReader) {
        error = false
        syncConflict = false
        try {
            val data = try {
                repository.api().bookManifest(book.id).also { next ->
                    directory.accept(next)
                    if (owner != null) {
                        repository.database.books().replaceChapters(owner, book.id, next.cacheRows(owner, book.id, gson))
                    }
                }
            } catch (cause: IOException) {
                val cache = owner?.let { repository.database.books().chapters(it, book.id) }.orEmpty()
                if (cache.isEmpty()) throw cause
                cache.cachedManifest(gson)
            }
            val progress = sync.load()
            if (progress.version > 0) {
                preferPages = progress.mode == "paginated"
            }
            val explicitTarget = pendingInitialAnchor
            if (explicitTarget != null) {
                pendingInitialAnchor = null
                spine = explicitTarget.spine
                anchor = explicitTarget.block
                charOffset = explicitTarget.offset
                recordOpening = true
            } else if (progress.version > 0) {
                spine = progress.spine
                anchor = progress.block
                charOffset = progress.offset
            } else {
                spine = data.readingOrder().firstOrNull() ?: 0
                anchor = 0
                charOffset = 0
                recordOpening = true
            }
            manifest = data
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            error = true
        }
    }

    LaunchedEffect(book.id, owner, reloadReader, notesRetry) {
        notesLoading = true
        notesError = null
        annotations = try {
            val items = repository.api().bookAnnotations(book.id).items
            if (owner != null) {
                repository.database.books().replaceAnnotations(
                    owner,
                    book.id,
                    items.map { BookAnnotationSyncEntity(owner, book.id, it.id, gson.toJson(it)) },
                )
            }
            items
        } catch (_: IOException) {
            notesError = R.string.books_notes_failed
            owner?.let { repository.database.books().annotations(it, book.id) }.orEmpty().map {
                gson.fromJson(it.payload, BookAnnotation::class.java)
            }
        } catch (cause: HttpException) {
            notesError = cause.readerMessage(R.string.books_notes_failed)
            annotations
        }
        try {
            marks = repository.api().bookBookmarks(book.id).items.filter { it.get("kind")?.asString == "ebook" }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            if (notesError != R.string.books_read_denied) notesError = cause.readerMessage(R.string.books_notes_failed)
        }
        notesLoading = false
    }

    suspend fun loadChapter(index: Int): BookChapterContent {
        recentChapters[index]?.let { return it }
        val data = checkNotNull(manifest)
        val cacheKey = MessageDigest.getInstance("SHA-256")
            .digest("${owner.orEmpty()}/${book.id}/${data.cacheKey}/$index".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = File(File(context.filesDir, "book_cache"), cacheKey)
        val content = try {
            repository.api().bookChapter(book.id, index)
        } catch (_: IOException) {
            return withContext(Dispatchers.IO) {
                gson.fromJson(file.readText(), BookChapterContent::class.java)
            }.also { recentChapters.put(index, it) }
        }
        recentChapters.put(index, content)
        scope.launch(Dispatchers.IO) {
            try {
                file.parentFile?.mkdirs()
                file.writeText(gson.toJson(content))
                file.parentFile?.listFiles()?.filter(File::isFile)?.sortedByDescending(File::lastModified)
                    ?.drop(96)?.forEach { it.delete() }
            } catch (_: IOException) {
                // The downloaded chapter remains readable even if storage is full.
            }
        }
        return content
    }

    LaunchedEffect(recentChapters, spine) {
        val data = manifest ?: return@LaunchedEffect
        val index = spine
        imageSizes = emptyMap()
        try {
            val content = loadChapter(index)
            if (!paged) blocks = content.blocks
            val assetKeys = content.blocks.mapNotNull { it.imageKey }.distinct()
            if (assetKeys.isNotEmpty()) {
                val base = repository.url("api", "v1", "books", book.id, "ebook", "assets")
                val cacheScope = "$owner:${book.id}:${data.cacheKey}"
                suspend fun resolveAssetSize(key: String): BookImageSize? = try {
                    val req = ImageRequest.Builder(context)
                        .data("$base/$key")
                        .diskCacheKey("$cacheScope:$key")
                        .memoryCacheKey("$cacheScope:$key")
                        .size(Size.ORIGINAL)
                        .build()
                    val drawable = images.execute(req).drawable
                    val bmp = (drawable as? BitmapDrawable)?.bitmap
                    val w = bmp?.width ?: drawable?.intrinsicWidth ?: 0
                    val h = bmp?.height ?: drawable?.intrinsicHeight ?: 0
                    if (w > 0 && h > 0) BookImageSize(w, h) else null
                } catch (cause: CancellationException) {
                    throw cause
                } catch (_: Exception) {
                    null
                }
                loadBookImageSizes(assetKeys, ::resolveAssetSize) { imageSizes = it }
            }
            pendingAlignment?.let {
                recordOpening = false
                val (block, offset) = content.blocks.readingOffset(it.offset)
                moveTo(it.index, block, offset)
            }
            blocks = content.blocks
            if (recordOpening && content.blocks.isNotEmpty()) {
                recordOpening = false
                savePosition(anchor, charOffset)
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            error = true
        }
    }

    val order = remember(manifest) { manifest?.readingOrder().orEmpty() }
    val compute = remember(owner, book.id) {
        val device = OnDeviceReader(context.applicationContext, vm.readerModels, owner)
        ReaderCompute(repository::api, book.id, RequestOwner(repository.session.cacheScope()), device::speech, device::translate)
    }
    val voiceSettings = remember(compute) {
        BookVoiceSettings(compute, readerPrefs, book.id, vm.readerModels.defaultEngine.value, scope)
    }
    LaunchedEffect(voiceSettings) { voiceSettings.load() }
    val narration = remember(compute, recentChapters) {
        ReaderNarration(context.applicationContext, scope, compute, voiceSettings, order) { loadChapter(it).blocks }
    }
    DisposableEffect(narration) { onDispose { narration.close() } }
    val translations = remember(compute, spine, voiceSettings.value.target, voiceSettings.value.mode) {
        ChapterTranslations(compute, spine, voiceSettings, scope)
    }
    DisposableEffect(translations) { onDispose { translations.clear() } }
    fun toggleCompare() {
        showTools = false
        clearSelection()
        compare = !compare
        if (!compare) translations.clear()
    }
    fun stopNatural() {
        natural = false
        narration.close()
    }
    // D5A: starting or resuming narration must release the other players' audio focus.
    fun pauseOtherAudio() {
        vm.pausePlayback()
        if (bookPlaybackState.loading) vm.bookPlayback.stopAndClose() else vm.bookPlayback.pause()
    }
    fun startNatural(index: Int) {
        clearSelection()
        showTools = false
        showAudioBar = false
        natural = true
        pauseOtherAudio()
        narration.following = true
        narration.start(spine, index)
    }
    fun openAudio() {
        val wasNatural = natural
        val chapterRatio = if (wasNatural && order.size > 1) {
            order.indexOf(spine).coerceAtLeast(0).toFloat() / (order.size - 1)
        } else null
        stopNatural()
        showTools = false
        showAudioBar = true
        val visibleAudio = bookPlaybackState.chapters.filterNot { it.hidden }
        val alignedChapter = if (chapterRatio != null && visibleAudio.isNotEmpty() && bookPlaybackState.book?.id == book.id) {
            visibleAudio.getOrNull((chapterRatio * (visibleAudio.size - 1)).roundToInt())?.index
        } else null
        vm.bookPlayback.open(book, autoplay = true, targetChapterIndex = alignedChapter)
    }
    // D5A: if music or audiobook begins playing externally, pause AI narration immediately.
    LaunchedEffect(musicState.playing, bookPlaybackState.playing) {
        if ((musicState.playing || bookPlaybackState.playing) && (narration.playing || narration.loading)) {
            narration.pause()
        }
    }
    val spoken = narration.current
    LaunchedEffect(spoken, narration.following) {
        if (spoken != null && narration.following) {
            if (spine != spoken.spine || anchor != spoken.block.index || charOffset != 0) {
                moveTo(spoken.spine, spoken.block.index)
            }
        }
    }
    LaunchedEffect(scrollList, narration) {
        scrollList.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) narration.following = false
        }
    }
    LaunchedEffect(spine, hasSelection) {
        if (hasSelection || (spoken != null && spoken.spine != spine)) narration.following = false
    }
    val position = order.indexOf(spine)
    val previousSpine = remember(order, spine) { order.lastOrNull { it < spine } }
    val nextSpine = remember(order, spine) { order.firstOrNull { it > spine } }
    val lastReadable = spine == manifest?.completionSpine
    fun openSearch() {
        clearSelection()
        showTools = false
        panelMode = PanelMode.SEARCH
        showPanel = true
    }
    val find = rememberBookFind(foreground && !showPanel && !showTypography && !voiceOptions && !manageModels && !editingZones && !hasSelection &&
        annotation == null && editingAnnotation == null && !syncConflict && !error, ::openSearch)
    val activeChapterTitle = chapterTitle(spine)
    val listening = book.listeningProgress
    val alignment = remember(offerAlignment, manifest, book) {
        if (offerAlignment && listening != null && listening.canAlignTo(book.readingProgress)) {
            manifest?.alignReading(listening)
        } else null
    }
    val window = LocalActivity.current?.window
    val view = LocalView.current

    val keepAwake = foreground && narration.playing && narration.sleep == null
    DisposableEffect(view, keepAwake) {
        if (keepAwake) view.keepScreenOn = true
        onDispose { if (keepAwake) view.keepScreenOn = false }
    }

    DisposableEffect(window, view, dark, appDark, suppressSystemBars) {
        val lightBars = if (suppressSystemBars) !appDark else !dark
        window?.let {
            WindowCompat.getInsetsController(it, view).apply {
                isAppearanceLightStatusBars = lightBars
                isAppearanceLightNavigationBars = lightBars
            }
        }
        onDispose {
            window?.let {
                WindowCompat.getInsetsController(it, view).apply {
                    isAppearanceLightStatusBars = !appDark
                    isAppearanceLightNavigationBars = !appDark
                }
            }
        }
    }

    CompositionLocalProvider(LocalDarkAppearance provides dark) {
        MaterialTheme(colorScheme = readerColors) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(palette)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .onGloballyPositioned { readerCoordinates = it },
            ) {
                val readerFocus = androidx.compose.ui.platform.LocalFocusManager.current
                fun stageTap(turnPage: (Int) -> Unit): (Boolean, Float) -> Unit = { hadSelectionAtDown, xFraction ->
                    val direction = tapSettings.zones.turn(xFraction)
                    when {
                        hadSelectionAtDown || hasSelection -> clearSelection()
                        showPanel && panelMode == PanelMode.RECAP -> readerFocus.clearFocus()
                        showTools -> showTools = false
                        direction != 0 -> {
                            immersive = true
                            turnPage(direction)
                        }
                        else -> immersive = !immersive
                    }
                }
                val toggleImmersiveLabel = stringResource(
                    if (immersive) R.string.books_exit_fullscreen else R.string.books_fullscreen,
                )
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val recalling = panelMode == PanelMode.RECALL
                    val canPin = wideWorkspace()
                    val pinned = canPin && (pinPanel || recalling)
                    val readingWidth = if (canPin) minOf(760.dp, maxWidth - pinnedPanelWidth) else 760.dp
                    val margin = typography.margin.dp
                    val audioBarOpen = natural || (book.hasAudiobook && showAudioBar)
                    val bottomReserve = if (audioBarOpen) maxOf(bottomBarHeight + 16.dp, 88.dp) else 28.dp
                    LaunchedEffect(audioBarOpen) { if (!audioBarOpen) bottomBarHeight = 0.dp }

                    Box(Modifier.fillMaxSize().padding(end = if (pinned && showPanel) pinnedPanelWidth else 0.dp)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .semantics {
                                customActions = listOf(
                                    CustomAccessibilityAction(toggleImmersiveLabel) {
                                        showTools = false
                                        immersive = !immersive
                                        true
                                    },
                                )
                            }
                            .testTag("book-reader-stage")
                            // The toolbar animates in the margin without changing the reading viewport.
                            .padding(top = 16.dp + topInset),
                    ) {
                        if (syncConflict) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(stringResource(R.string.books_sync_conflict), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                                TextButton(onClick = { reloadReader++ }) { Text(stringResource(R.string.books_retry)) }
                            }
                        } else if (error) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(stringResource(R.string.books_error), Modifier.weight(1f), color = ink)
                                TextButton(onClick = { reloadReader++ }) { Text(stringResource(R.string.books_retry)) }
                            }
                        }

                        if (!natural && audioBarOpen && isThisBookAudio && bookPlaybackState.syncConflict) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .background(readerColors.surface)
                                    .testTag("book-companion-sync-conflict"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    stringResource(R.string.books_audio_sync_conflict),
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(
                                    onClick = { vm.bookPlayback.reloadFromServer() },
                                    modifier = Modifier.testTag("book-companion-sync-reload"),
                                ) {
                                    Text(stringResource(R.string.books_resume_from_server))
                                }
                            }
                        }

                        val chapter = blocks
                        val back = previousJump
                        if (back != null && !back.recall) {
                            ReaderJumpNotice(
                                message = stringResource(R.string.books_jump_destination, back.destination),
                                action = stringResource(if (back.aligned) R.string.books_align_return else R.string.books_jump_return),
                                previousTitle = back.previous.title,
                                onAction = {
                                    previousJump = null
                                    moveTo(back.previous.spine, back.previous.block, back.previous.offset)
                                },
                                onDismiss = { previousJump = null },
                            )
                        } else if (chapter != null && alignment != null && listening != null) {
                            ReaderJumpNotice(
                                message = stringResource(R.string.books_listened_to, listening.location(true)),
                                action = alignment.label(reading = true, listening),
                                onAction = {
                                    rememberJump(alignment.index, aligned = true)
                                    if (alignment.offset > 0 && alignment.index != spine) {
                                        // Wait for the chapter already being loaded before resolving its character offset.
                                        clearSelection()
                                        offerAlignment = false
                                        pendingAlignment = alignment
                                        spine = alignment.index
                                    } else {
                                        val (block, offset) = chapter.readingOffset(alignment.offset)
                                        moveTo(alignment.index, block, offset)
                                    }
                                },
                                onDismiss = { offerAlignment = false },
                            )
                        }
                        if (chapter == null && !error) {
                            WildProgressBar()
                        }
                        if (!chapter.isNullOrEmpty()) {
                            val highlights = annotations.filter { it.spine == spine }
                            val imageBase = repository.url("api", "v1", "books", book.id, "ebook", "assets")
                            val imageScope = "$owner:${book.id}:${manifest?.sha256}"
                            val keysEnabled = !showTools && !showPanel && !showTypography && !editingZones && !hasSelection &&
                                annotation == null && editingAnnotation == null && !syncConflict && !error
                            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                                val density = LocalDensity.current
                                val measurer = rememberTextMeasurer()
                                val width = with(density) {
                                    minOf(maxWidth, readingWidth).roundToPx() - 2 * margin.roundToPx()
                                }.coerceAtLeast(1)
                                val textColumn = Modifier.widthIn(max = readingWidth).fillMaxSize().padding(horizontal = margin).testTag("book-reader-content")
                                val height = with(density) { maxHeight.roundToPx() }.coerceAtLeast(1)
                                val spacing = with(density) { (typography.size * typography.gap / 10f).sp.toDp() }
                                if (paged) {
                                    val gap = with(density) { spacing.roundToPx() }
                                    val chromeType = MaterialTheme.typography
                                    val footerSpacePx = if (!audioBarOpen) with(density) {
                                        chromeType.labelSmall.lineHeight.roundToPx() + 16.dp.roundToPx()
                                    } else with(density) {
                                        // Compose measures the two text lines and their padding separately.
                                        val textHeight = kotlin.math.ceil(chromeType.labelLarge.lineHeight.toPx()).toInt() +
                                            kotlin.math.ceil(chromeType.bodySmall.lineHeight.toPx()).toInt() +
                                            2 * 4.dp.roundToPx() + 1.dp.roundToPx()
                                        10.dp.roundToPx() + 2 * 6.dp.roundToPx() + maxOf(48.dp.roundToPx(), textHeight)
                                    }
                                    val pageHeight = (height - footerSpacePx).coerceAtLeast(1)
                                    val pages = remember(chapter, typography, customFont, width, pageHeight, gap, measurer, imageSizes, density.density) {
                                        measurePages(chapter, measurer, typography, width, pageHeight, gap, imageSizes, density.density, customFont)
                                    }
                                    val startPage = pages.indexOfLast { page ->
                                        page.isNotEmpty() && (page.first().block.index < anchor ||
                                            (page.first().block.index == anchor && page.first().offset <= charOffset))
                                    }.coerceAtLeast(0)
                                    val pager = rememberPagerState(initialPage = startPage) { pages.size }
                                    val latestLastPage by rememberUpdatedState(pages.lastIndex)
                                    val edgeThresholdPx = with(density) { 72.dp.toPx() }
                                    val chapterBoundaryConnection = remember(pager, edgeThresholdPx, previousSpine, nextSpine) {
                                        object : NestedScrollConnection {
                                            private var edgePullPx = 0f

                                            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                                                if (available.x * edgePullPx < 0f) edgePullPx = 0f
                                                return Offset.Zero
                                            }

                                            override fun onPostScroll(
                                                consumed: Offset,
                                                available: Offset,
                                                source: NestedScrollSource,
                                            ): Offset {
                                                if (source == NestedScrollSource.UserInput && !hasSelection) {
                                                    val atStart = pager.settledPage == 0 && previousSpine != null && available.x > 0f
                                                    val atEnd = pager.settledPage == latestLastPage &&
                                                        nextSpine != null && available.x < 0f
                                                    if (atStart || atEnd) {
                                                        edgePullPx += available.x
                                                    }
                                                }
                                                return Offset.Zero
                                            }

                                            override suspend fun onPreFling(available: Velocity): Velocity {
                                                val pulled = edgePullPx
                                                edgePullPx = 0f
                                                if (!hasSelection) {
                                                    if (pulled < -edgeThresholdPx && pager.settledPage == latestLastPage) {
                                                        nextSpine?.let { touch(TactileKind.Select); advanceFromEnd(it) }
                                                    } else if (pulled > edgeThresholdPx && pager.settledPage == 0) {
                                                        previousSpine?.let { touch(TactileKind.Select); moveTo(it) }
                                                    }
                                                }
                                                return Velocity.Zero
                                            }

                                            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                                                edgePullPx = 0f
                                                return Velocity.Zero
                                            }
                                        }
                                    }
                                    LaunchedEffect(pager, pages, jump) {
                                        pager.scrollToPage(startPage.coerceIn(pages.indices))
                                        snapshotFlow { pager.settledPage }.drop(1).collect { page ->
                                            clearSelection()
                                            val atEnd = page == pages.lastIndex
                                            val piece = if (atEnd) pages[page].lastOrNull() else pages[page].firstOrNull()
                                            piece?.let {
                                                savePosition(it.block.index, if (atEnd) it.endOffset else it.offset, lastReadable && atEnd)
                                            }
                                        }
                                    }
                                    var tapTarget by remember(pager, pages, jump) { mutableStateOf<Int?>(null) }
                                    LaunchedEffect(tapTarget) {
                                        val target = tapTarget ?: return@LaunchedEffect
                                        pager.animateScrollToPage(target, animationSpec = WildStringMotion.readerPageTurn)
                                        tapTarget = null
                                    }
                                    // A local function reference compares equal across chapters despite different neighbors.
                                    val turnPage: (Int) -> Unit = { step ->
                                        val target = pager.targetPage + step
                                        when {
                                            target in pages.indices && animateReaderUi -> tapTarget = target
                                            target in pages.indices -> scope.launch { pager.scrollToPage(target) }
                                            step > 0 -> nextSpine?.let { advanceFromEnd(it) }
                                            else -> previousSpine?.let { moveTo(it) }
                                        }
                                    }
                                    ReaderTextArea(selectionState, selectionMenuProvider, keysEnabled, turn = turnPage,
                                        onTap = stageTap(turnPage)) {
                                        Column(textColumn) {
                                            HorizontalPager(
                                                pager,
                                                Modifier
                                                    .fillMaxWidth()
                                                    .weight(1f)
                                                    .nestedScroll(chapterBoundaryConnection)
                                                    .testTag("book-reader-pager"),
                                                // During a programmatic turn Pager would consume the next down to stop the scroll.
                                                userScrollEnabled = !hasSelection && tapTarget == null,
                                            ) { page ->
                                                val pageBody = @Composable {
                                                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(spacing)) {
                                                        pages[page].forEach { piece ->
                                                            val image = piece.block.imageKey
                                                            if (image != null) {
                                                                BookImage(
                                                                    images,
                                                                    "$imageBase/$image",
                                                                    "$imageScope:$image",
                                                                    Modifier
                                                                        .fillMaxWidth()
                                                                        .height(with(density) { piece.imageHeight.toDp() }),
                                                                )
                                                            } else {
                                                                BookParagraph(piece, typography, ink, highlights, customFont)
                                                            }
                                                        }
                                                    }
                                                }
                                                if (page == pager.settledPage) pageBody() else DisableSelection(pageBody)
                                            }
                                            DisableSelection {
                                                Box(
                                                    Modifier.fillMaxWidth().height(with(density) { footerSpacePx.toDp() }),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    val hideForAudio = audioBarOpen && !immersive
                                                    Text(
                                                        "${pager.currentPage + 1} / ${pages.size}",
                                                        modifier = Modifier
                                                            .graphicsLayer { alpha = if (hideForAudio) 0f else 1f }
                                                            .testTag("book-reader-page-indicator"),
                                                        style = WildStringType.numeric(MaterialTheme.typography.labelSmall),
                                                        color = if (paper.custom) ink else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    val list = scrollList
                                    fun textLayout(block: BookBlock) = measurer.measure(
                                        block.readerText(),
                                        typography.style(block, customFont = customFont),
                                        constraints = Constraints(maxWidth = width),
                                    )
                                    // A height-only change must keep the exact scroll offset, including a partial line.
                                    LaunchedEffect(list, chapter, typography, customFont, width, jump) {
                                        val index = anchor.coerceIn(chapter.indices)
                                        val block = chapter[index]
                                        val top = if (charOffset > 0 && block.text.isNotEmpty()) {
                                            val position = block.text.offsetByCodePoints(
                                                0,
                                                charOffset.coerceAtMost(block.text.codePointCount(0, block.text.length)),
                                            )
                                            val layout = textLayout(block)
                                            layout.getLineTop(layout.getLineForOffset(position)).toInt()
                                        } else 0
                                        // Preserve a partial line when returning at the same width. Reflow uses the text anchor.
                                        val viewport = restoreViewport?.takeIf { it.width == width }
                                        list.scrollToItem(viewport?.index ?: index, viewport?.pixels ?: top)
                                        restoreViewport = null
                                        snapshotFlow {
                                            if (list.isScrollInProgress) null
                                            else {
                                                val lastBlock = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == chapter.lastIndex }
                                                val atBottom = lastBlock != null &&
                                                    (lastBlock.offset + lastBlock.size) <= list.layoutInfo.viewportEndOffset + 4
                                                Triple(list.firstVisibleItemIndex.coerceIn(chapter.indices), list.firstVisibleItemScrollOffset, atBottom)
                                            }
                                        }.drop(1).filterNotNull().distinctUntilChanged().collect { (item, offset, atBottom) ->
                                            val first = chapter[item]
                                            val chars = if (list.firstVisibleItemIndex < chapter.size && offset > 0 && first.text.isNotEmpty()) {
                                                val layout = textLayout(first)
                                                first.text.codePointCount(0, layout.getLineStart(layout.getLineForVerticalPosition(offset.toFloat())))
                                            } else 0
                                            if (atBottom) {
                                                val last = chapter.last()
                                                savePosition(last.index, last.text.codePointCount(0, last.text.length), completed = lastReadable)
                                            } else savePosition(first.index, chars)
                                        }
                                    }
                                    val scrollPage: (Int) -> Unit = { step ->
                                        when {
                                            step < 0 && !list.canScrollBackward -> previousSpine?.let { moveTo(it) }
                                            step > 0 && !list.canScrollForward -> nextSpine?.let { advanceFromEnd(it) }
                                            else -> scope.launch {
                                                val viewport = list.layoutInfo
                                                list.scrollBy(step * (viewport.viewportEndOffset - viewport.afterContentPadding) * 0.85f)
                                            }
                                        }
                                    }
                                    ReaderTextArea(selectionState, selectionMenuProvider, keysEnabled, turn = scrollPage,
                                        onTap = stageTap(scrollPage)) {
                                        LazyColumn(
                                            textColumn,
                                            state = list,
                                            contentPadding = PaddingValues(bottom = bottomReserve),
                                            verticalArrangement = Arrangement.spacedBy(spacing),
                                        ) {
                                            items(chapter, key = { it.index }) { block ->
                                                val image = block.imageKey
                                                if (image != null) {
                                                    val scrollImgHeightPx = computeBookImageHeight(width, height, imageSizes[image], density.density)
                                                    BookImage(
                                                        images,
                                                        "$imageBase/$image",
                                                        "$imageScope:$image",
                                                        Modifier
                                                            .fillMaxWidth()
                                                            .let { mod ->
                                                                if (imageSizes.containsKey(image)) mod.height(with(density) { scrollImgHeightPx.toDp() })
                                                                else mod.heightIn(max = with(density) { (height * 0.55f).roundToInt().coerceAtLeast(1).toDp() })
                                                            },
                                                    )
                                                } else {
                                                    // D10A: keep body tap zones intact; jump to a paragraph via leading play or accessibility action.
                                                    val active = spoken?.spine == spine && spoken.block.index == block.index
                                                    val canNarrateBlock = natural && block.text.isNotBlank()
                                                    val highlightMod = if (!canNarrateBlock) Modifier else {
                                                        val label = stringResource(R.string.narration_tap)
                                                        Modifier
                                                            .background(
                                                                if (active) readerColors.primary.copy(alpha = 0.14f) else Color.Transparent,
                                                                WildStringShapes.row,
                                                            )
                                                            .semantics {
                                                                selected = active
                                                                customActions = listOf(CustomAccessibilityAction(label) { startNatural(block.index); true })
                                                            }
                                                    }
                                                    if (canNarrateBlock) {
                                                        Row(
                                                            highlightMod.fillMaxWidth(),
                                                            verticalAlignment = Alignment.Top,
                                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                        ) {
                                                            DisableSelection {
                                                                IconButton(
                                                                    onClick = { startNatural(block.index) },
                                                                    modifier = Modifier.size(32.dp).testTag("narrate-block-${block.index}"),
                                                                ) {
                                                                    Icon(
                                                                        if (active && narration.playing) Icons.Default.GraphicEq else Icons.Default.PlayArrow,
                                                                        stringResource(R.string.narration_tap),
                                                                        Modifier.size(18.dp),
                                                                        tint = if (active) readerColors.primary else ink.copy(alpha = 0.6f),
                                                                    )
                                                                }
                                                            }
                                                            Box(Modifier.weight(1f)) {
                                                                BookParagraph(PagePiece(block, 0), typography, ink, highlights, customFont)
                                                            }
                                                        }
                                                    } else {
                                                        BookParagraph(PagePiece(block, 0), typography, ink, highlights, customFont)
                                                    }
                                                    if (compare && block.text.isNotBlank() && voiceSettings.loaded) {
                                                        InlineTranslation(block, translations, { voiceOptions = true }, { manageModels = true })
                                                    }
                                                }
                                            }
                                            if (order.size > 1) {
                                                item(key = "chapter-nav-footer") {
                                                    DisableSelection {
                                                        Column(
                                                            Modifier
                                                                .fillMaxWidth()
                                                                .padding(top = 20.dp, bottom = 12.dp)
                                                                .testTag("book-reader-chapter-footer"),
                                                            verticalArrangement = Arrangement.spacedBy(12.dp),
                                                        ) {
                                                            HorizontalDivider(
                                                                thickness = 0.5.dp,
                                                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                                            )
                                                            Row(
                                                                Modifier.fillMaxWidth(),
                                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                                verticalAlignment = Alignment.CenterVertically,
                                                            ) {
                                                                if (previousSpine != null) {
                                                                    OutlinedButton(
                                                                        onClick = tactile(TactileKind.Select) { moveTo(previousSpine) },
                                                                        shape = WildStringShapes.control,
                                                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                                                                    ) {
                                                                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, Modifier.size(18.dp))
                                                                        Text(
                                                                            stringResource(R.string.books_prev_chapter),
                                                                            modifier = Modifier.weight(1f, fill = false),
                                                                            maxLines = 1,
                                                                            softWrap = false,
                                                                            overflow = TextOverflow.Ellipsis,
                                                                        )
                                                                    }
                                                                } else {
                                                                    Spacer(Modifier.weight(1f))
                                                                }
                                                                Text(
                                                                    if (position >= 0) "${position + 1} / ${order.size}" else "",
                                                                    modifier = Modifier.weight(1f).testTag("book-reader-chapter-indicator"),
                                                                    maxLines = 1,
                                                                    textAlign = TextAlign.Center,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                    style = WildStringType.numeric(MaterialTheme.typography.labelMedium),
                                                                    color = if (paper.custom) ink else ink.copy(alpha = 0.65f),
                                                                )
                                                                if (nextSpine != null) {
                                                                    FilledTonalButton(
                                                                        onClick = tactile(TactileKind.Select) { advanceFromEnd(nextSpine) },
                                                                        shape = WildStringShapes.control,
                                                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                                                                    ) {
                                                                        Text(
                                                                            stringResource(R.string.books_next_chapter),
                                                                            modifier = Modifier.weight(1f, fill = false),
                                                                            maxLines = 1,
                                                                            softWrap = false,
                                                                            overflow = TextOverflow.Ellipsis,
                                                                        )
                                                                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp))
                                                                    }
                                                                } else {
                                                                    Spacer(Modifier.weight(1f))
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        back?.takeIf { it.recall }?.previous?.let { origin ->
                            if (chapter.isNullOrEmpty()) Spacer(Modifier.weight(1f))
                            FilledTonalButton(
                                onClick = {
                                    previousJump = null
                                    showPanel = false
                                    moveTo(origin.spine, origin.block, origin.offset, origin.viewport)
                                },
                                modifier = Modifier.align(Alignment.CenterHorizontally)
                                    .padding(bottom = if (audioBarOpen) bottomReserve else WildStringSpacing.section)
                                    .heightIn(min = WildStringSizes.touchTarget)
                                    .testTag("book-recall-return"),
                                shape = WildStringShapes.pill,
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(WildStringSpacing.related))
                                Text(stringResource(R.string.book_recall_return))
                            }
                        }
                    }

                    BookReaderToolbar(
                        visible = showTools && !immersive,
                        animate = animateReaderUi,
                        close = { showTools = false },
                        contentMaxWidth = readingWidth,
                        contentPadding = PaddingValues(
                            start = WildStringSpacing.group,
                            end = WildStringSpacing.group,
                            top = topInset,
                            bottom = if (audioBarOpen) bottomReserve else WildStringSpacing.group,
                        ),
                    ) {
                        Column(
                            Modifier.widthIn(max = 360.dp).fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(vertical = WildStringSpacing.group),
                        ) {
                            ReaderQuickSettings(
                                paged = paged,
                                dark = dark,
                                onPagedChange = { want ->
                                    clearSelection()
                                    if (want && (natural || compare)) {
                                        stopNatural()
                                        compare = false
                                        translations.clear()
                                    }
                                    preferPages = want
                                    if (blocks != null) savePosition(anchor, charOffset)
                                },
                                onDarkChange = { changePaper(ReaderPaper.load(readerPrefs, it)) },
                            )
                            ReaderToolHeading(R.string.books_layout_notes)
                            WildMenuItem(stringResource(R.string.books_typography), icon = Icons.Default.FormatSize) {
                                clearSelection()
                                showTools = false
                                showTypography = true
                            }
                            WildMenuItem(stringResource(R.string.books_add_mark), icon = Icons.Default.BookmarkAdd) {
                                scope.launch {
                                    try {
                                        val raw = blocks?.getOrNull(anchor)?.text.orEmpty()
                                        val excerpt = if (raw.isNotBlank()) {
                                            val cpCount = raw.codePointCount(0, raw.length)
                                            val startUtf = raw.offsetByCodePoints(0, charOffset.coerceIn(0, cpCount))
                                            raw.substring(startUtf).ifEmpty { raw }.take(100)
                                        } else {
                                            (blocks?.drop(anchor)?.firstOrNull { it.text.isNotBlank() }?.text ?: activeChapterTitle).take(100)
                                        }
                                        val saved = repository.api().addBookBookmark(
                                            book.id,
                                            JsonObject().apply {
                                                addProperty("kind", "ebook")
                                                addProperty("spine_index", spine)
                                                addProperty("block_index", anchor)
                                                addProperty("char_offset", charOffset)
                                                addProperty("excerpt", excerpt)
                                            },
                                            RequestOwner(repository.session.cacheScope()),
                                        )
                                        marks = marks + saved
                                        touch(TactileKind.Confirm)
                                    } catch (cause: CancellationException) { throw cause }
                                    catch (_: Exception) { error = true }
                                }
                            }
                            WildMenuItem(stringResource(R.string.books_marks), icon = Icons.Default.Bookmarks) {
                                notesRetry++
                                showTools = false
                                panelMode = PanelMode.MARKS
                                showPanel = true
                            }
                            WildMenuItem(stringResource(R.string.books_annotations), icon = Icons.Default.BorderColor) {
                                showTools = false
                                panelMode = PanelMode.ANNOTATIONS
                                showPanel = true
                            }
                            WildMenuItem(stringResource(R.string.books_notes), icon = Icons.Default.EditNote) {
                                showTools = false
                                panelMode = PanelMode.NOTES
                                showPanel = true
                            }
                            HorizontalDivider(Modifier.padding(horizontal = WildStringSpacing.section))
                            ReaderToolHeading(R.string.narration_settings)
                            WildMenuItem(
                                stringResource(R.string.narration_title),
                                icon = Icons.Default.RecordVoiceOver,
                                selected = natural,
                                onClick = {
                                    if (natural) stopNatural() else startNatural(anchor)
                                },
                            )
                            WildMenuItem(
                                stringResource(R.string.narration_compare),
                                icon = Icons.Default.Translate,
                                selected = compare,
                                onClick = ::toggleCompare,
                            )
                            WildMenuItem(
                                stringResource(R.string.narration_settings),
                                icon = Icons.Default.Tune,
                                onClick = {
                                    showTools = false
                                    voiceOptions = true
                                },
                            )
                            if (hasAI) {
                                HorizontalDivider(Modifier.padding(horizontal = WildStringSpacing.section))
                                ReaderToolHeading(R.string.books_reading_extensions)
                                WildMenuItem(stringResource(R.string.ask_assistant), icon = Icons.Default.AutoAwesome, enabled = blocks != null) {
                                    askReader(null)
                                }
                            }
                        }
                    }

                    if (!editingZones) BookReaderChrome(
                        visible = !immersive,
                        topProgress = topProgress,
                        animate = animateReaderUi,
                        showBottomBar = audioBarOpen,
                        onTopBarTap = { if (hasSelection) clearSelection() else showTools = false },
                        topBar = {
                            Column(Modifier.fillMaxWidth().height(topInset).background(if (paper.custom) readerColors.surface else palette)) {
                                Row(
                                    Modifier
                                        .widthIn(max = readingWidth)
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .align(Alignment.CenterHorizontally)
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IconButton(
                                        onClick = { readerBack("toolbar") },
                                        modifier = Modifier.size(48.dp).focusProperties { canFocus = false },
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.books_back), tint = ink)
                                    }
                                    Text(
                                        activeChapterTitle,
                                        color = ink,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).padding(end = 4.dp),
                                    )
                                    IconButton(
                                        onClick = ::openSearch,
                                        modifier = Modifier.size(48.dp).focusProperties { canFocus = false }.testTag("ebook-search"),
                                    ) {
                                        Icon(Icons.Default.Search, stringResource(R.string.books_search), tint = ink)
                                    }
                                    IconButton(
                                        onClick = {
                                            clearSelection()
                                            showTools = false
                                            panelMode = PanelMode.CONTENTS
                                            showPanel = true
                                        },
                                        modifier = Modifier.size(WildStringSizes.touchTarget).focusProperties { canFocus = false },
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.Toc, stringResource(R.string.books_contents), tint = ink)
                                    }
                                    if (book.hasEbook) {
                                        val audioHighlighted = audioBarOpen || (isThisBookAudio && bookPlaybackState.playing)
                                        IconButton(
                                            onClick = {
                                                showTools = false
                                                clearSelection()
                                                if (natural) stopNatural()
                                                else if (!book.hasAudiobook) startNatural(anchor)
                                                else if (!showAudioBar) {
                                                    showAudioBar = true
                                                    if (!isThisBookAudio) {
                                                        vm.bookPlayback.open(book, autoplay = true)
                                                    }
                                                } else {
                                                    showAudioBar = false
                                                }
                                            },
                                            modifier = Modifier
                                                .size(48.dp)
                                                .focusProperties { canFocus = false }
                                                .testTag("book-reader-audio-toggle"),
                                        ) {
                                            Icon(
                                                Icons.Default.Headphones,
                                                stringResource(if (book.hasAudiobook) R.string.books_companion_audio else R.string.narration_title),
                                                tint = if (audioHighlighted) MaterialTheme.colorScheme.primary else ink,
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = { clearSelection(); showTools = !showTools },
                                        enabled = !blocks.isNullOrEmpty(),
                                        modifier = Modifier
                                            .size(48.dp)
                                            .focusProperties { canFocus = false }
                                            .semantics { selected = showTools },
                                    ) {
                                        Icon(
                                            Icons.Default.MoreVert,
                                            stringResource(R.string.books_tools),
                                            tint = if (showTools) MaterialTheme.colorScheme.primary else ink,
                                        )
                                    }
                                }
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                )
                            }
                        },
                        bottomBar = if (book.hasEbook) {
                            {
                                // Mask scrolled lines on both sides of the capsule without moving the reading anchor.
                                val barSurface = if (paper.custom) readerColors.surface else palette
                                val barDensity = LocalDensity.current
                                Box(
                                    Modifier.fillMaxWidth().background(palette).onSizeChanged {
                                        bottomBarHeight = with(barDensity) { it.height.toDp() }
                                    },
                                    contentAlignment = Alignment.BottomCenter,
                                ) {
                                    if (natural) NaturalVoiceBar(
                                        narration = narration,
                                        prefs = voiceSettings.value,
                                        compare = compare,
                                        palette = barSurface,
                                        ink = readerColors.onSurface,
                                        onCompare = ::toggleCompare,
                                        toggle = {
                                            if (!narration.playing && !narration.loading) pauseOtherAudio()
                                            narration.toggle(spine, anchor)
                                        },
                                        options = { voiceOptions = true },
                                        openModels = { manageModels = true },
                                        audiobook = if (book.hasAudiobook) ::openAudio else null,
                                        close = ::stopNatural,
                                    ) else if (book.hasAudiobook) BookCompanionAudioBar(
                                        vm = vm,
                                        book = book,
                                        bookPlaybackState = bookPlaybackState,
                                        isThisBookAudio = isThisBookAudio,
                                        palette = barSurface,
                                        ink = readerColors.onSurface,
                                        onExpandPlayer = onExpandAudioPlayer,
                                        onNarrate = { startNatural(anchor) },
                                        onHide = { showAudioBar = false },
                                    )
                                }
                            }
                        } else null,
                    )

                    BackHandler(enabled = foreground) { readerBack("system") }

                    }

                val tablet = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
                val tabletCompanion = canPin && panelMode == PanelMode.RECAP
                fun jumpFromPanel(target: Int, block: Int = 0, offset: Int = 0) {
                    rememberJump(target, aligned = false)
                    moveTo(target, block, offset)
                    if (!pinned && !tabletCompanion) showPanel = false
                }

                val panelTitle = when (panelMode) {
                    PanelMode.RECALL -> stringResource(R.string.book_recall)
                    PanelMode.RECAP -> stringResource(R.string.book_ask_ai)
                    PanelMode.CONTENTS -> stringResource(R.string.books_contents)
                    PanelMode.NOTES -> stringResource(R.string.books_notes)
                    PanelMode.MARKS -> stringResource(R.string.books_marks)
                    PanelMode.ANNOTATIONS -> stringResource(R.string.books_annotations)
                    PanelMode.SEARCH -> stringResource(R.string.books_search)
                }

                // A phone sheet owns a separate window above the in-reader editor. Keep its list position while editing.
                val notePanelList = key(book.id, panelMode, showPanel) { rememberLazyListState() }
                val companionContent = if (showPanel && panelMode == PanelMode.RECAP) {
                    readingQuestion?.let { question ->
                        rememberReadingCompanion(vm, question, question.allows(spine, anchor, charOffset),
                            restart = { askReader(null) }, jump = ::jumpFromPanel)
                    }
                } else null
                BookReaderPanel(
                    visible = showPanel && (canPin || editingAnnotation == null),
                    wide = canPin,
                    animate = animateReaderUi,
                    title = panelTitle,
                    close = { showPanel = false },
                    pinned = pinned,
                    bottomSheet = tablet || panelMode != PanelMode.RECAP,
                    halfSheet = recalling || tablet,
                    companion = panelMode == PanelMode.RECAP,
                    onPin = if (canPin && !recalling) ({ pinPanel = !pinPanel }) else null,
                ) {
                    panelStates.SaveableStateProvider(panelMode) {
                        Column {
                            if (panelMode in listOf(PanelMode.NOTES, PanelMode.MARKS, PanelMode.ANNOTATIONS)) {
                                if (notesLoading) WildProgressBar()
                                notesError?.let { message ->
                                    Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                                    if (message == R.string.books_notes_failed) {
                                        TextButton(onClick = { notesRetry++ }) { Text(stringResource(R.string.books_retry)) }
                                    }
                                }
                            }
                            when (panelMode) {
                                PanelMode.RECALL -> recall?.let { request ->
                                    BookRecallContent(repository, book.id, request.query, request.before) { mention ->
                                        previousJump = ReaderJump(request.origin, mention.chapterTitle, aligned = false, recall = true)
                                        showPanel = false
                                        moveTo(mention.spine, mention.block, mention.offset)
                                    }
                                }
                                PanelMode.RECAP -> companionContent?.invoke()
                                PanelMode.CONTENTS -> {
                                    val visits = rememberChapterVisits(vm, book.id, audio = false)
                                    val entries = remember(manifest) { manifest?.chapters.orEmpty().ebookContents() }
                                    val filtered = remember(entries, contentsQuery) {
                                        entries.filter { it.title.contains(contentsQuery.trim(), ignoreCase = true) }
                                    }
                                    OutlinedTextField(contentsQuery, { contentsQuery = it },
                                        Modifier.fillMaxWidth().testTag("book-contents-search"), singleLine = true,
                                        leadingIcon = { Icon(Icons.Default.Search, null) },
                                        placeholder = { Text(stringResource(R.string.books_search_chapters)) })
                                    val list = key(contentsQuery) {
                                        rememberLazyListState((filtered.indexOfFirst { it.index == spine } - 2).coerceAtLeast(0))
                                    }
                                    LazyColumn(state = list, modifier = Modifier.testTag("book-reader-contents")) {
                                        if (filtered.isEmpty()) item { Text(stringResource(R.string.books_no_matching_chapters)) }
                                        items(filtered, key = { it.index }) { item ->
                                            EbookContentsRow(item, visits, active = item.index == spine, inReader = true) { target ->
                                                previousJump = null
                                                moveTo(target)
                                                if (!pinned) showPanel = false
                                            }
                                        }
                                    }
                                }
                                PanelMode.NOTES -> LazyColumn(state = notePanelList, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (!notesLoading && notesError == null && marks.isEmpty() && annotations.isEmpty()) {
                                        item { Text(stringResource(R.string.books_no_notes), style = MaterialTheme.typography.bodySmall) }
                                    }
                                    if (marks.isNotEmpty()) {
                                        item { Text(stringResource(R.string.books_marks), style = MaterialTheme.typography.labelMedium) }
                                        items(marks) { item ->
                                            val markId = item.get("id")?.takeUnless { it.isJsonNull }?.asString
                                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                                TextButton(
                                                    modifier = Modifier.weight(1f),
                                                    onClick = {
                                                        val next = item.get("spine_index")?.takeUnless { it.isJsonNull }?.asInt
                                                        if (next != null) jumpFromPanel(next, item.get("block_index").asInt, item.get("char_offset")?.asInt ?: 0)
                                                    },
                                                ) { Text(item.get("excerpt")?.takeUnless { it.isJsonNull }?.asString.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                                if (markId != null) {
                                                    IconButton(onClick = {
                                                        scope.launch {
                                                            runCatching { repository.api().deleteBookBookmark(book.id, markId, RequestOwner(repository.session.cacheScope())) }
                                                                .onFailure { notesError = it.readerMessage(R.string.books_mark_delete_failed) }
                                                                .onSuccess { marks = marks.filterNot { it.get("id")?.asString == markId } }
                                                        }
                                                    }) { Icon(Icons.Default.Delete, stringResource(R.string.books_delete)) }
                                                }
                                            }
                                        }
                                    }
                                    if (annotations.isNotEmpty()) {
                                        item { Text(stringResource(R.string.books_annotations), style = MaterialTheme.typography.labelMedium) }
                                        items(annotations, key = { it.id }) { ann ->
                                            AnnotationNoteCard(
                                                annotation = ann,
                                                onJump = {
                                                    jumpFromPanel(ann.spine, ann.startBlock, ann.startOffset)
                                                },
                                                onEdit = { editingAnnotation = ann },
                                                onDelete = {
                                                    scope.launch {
                                                        runCatching { repository.api().deleteBookAnnotation(book.id, ann.id, RequestOwner(repository.session.cacheScope())) }
                                                            .onFailure { notesError = it.readerMessage(R.string.books_annotation_delete_failed) }
                                                            .onSuccess {
                                                                annotations = annotations.filterNot { it.id == ann.id }
                                                                if (owner != null) repository.database.books().deleteAnnotation(owner, book.id, ann.id)
                                                            }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                                PanelMode.MARKS -> LazyColumn {
                                    if (!notesLoading && notesError == null && marks.isEmpty()) item { Text(stringResource(R.string.books_no_marks)) }
                                    items(marks) { item ->
                                        val markId = item.get("id")?.takeUnless { it.isJsonNull }?.asString
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            TextButton(
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    val next = item.get("spine_index")?.takeUnless { it.isJsonNull }?.asInt
                                                    if (next != null) jumpFromPanel(next, item.get("block_index").asInt, item.get("char_offset")?.asInt ?: 0)
                                                },
                                            ) { Text(item.get("excerpt")?.takeUnless { it.isJsonNull }?.asString.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                            if (markId != null) {
                                                IconButton(onClick = {
                                                    scope.launch {
                                                        runCatching { repository.api().deleteBookBookmark(book.id, markId, RequestOwner(repository.session.cacheScope())) }
                                                            .onFailure { notesError = it.readerMessage(R.string.books_mark_delete_failed) }
                                                            .onSuccess { marks = marks.filterNot { it.get("id")?.asString == markId } }
                                                    }
                                                }) { Icon(Icons.Default.Delete, stringResource(R.string.books_delete)) }
                                            }
                                        }
                                    }
                                }
                                PanelMode.ANNOTATIONS -> LazyColumn(state = notePanelList, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (!notesLoading && notesError == null && annotations.isEmpty()) item { Text(stringResource(R.string.books_no_annotations)) }
                                    items(annotations, key = { it.id }) { ann ->
                                        AnnotationNoteCard(
                                            annotation = ann,
                                            onJump = {
                                                jumpFromPanel(ann.spine, ann.startBlock, ann.startOffset)
                                            },
                                            onEdit = { editingAnnotation = ann },
                                            onDelete = {
                                                scope.launch {
                                                    runCatching { repository.api().deleteBookAnnotation(book.id, ann.id, RequestOwner(repository.session.cacheScope())) }
                                                        .onFailure { notesError = it.readerMessage(R.string.books_annotation_delete_failed) }
                                                        .onSuccess {
                                                            annotations = annotations.filterNot { it.id == ann.id }
                                                            if (owner != null) repository.database.books().deleteAnnotation(owner, book.id, ann.id)
                                                        }
                                                }
                                            },
                                        )
                                    }
                                }
                                PanelMode.SEARCH -> {
                                    EbookUnifiedSearchContent(
                                        find = find,
                                        repository = repository,
                                        bookId = book.id,
                                        chapters = manifest?.chapters.orEmpty(),
                                        annotations = annotations,
                                        bookmarks = marks,
                                        query = searchQuery,
                                        onQueryChange = { searchQuery = it },
                                        result = searchResult,
                                        onResultChange = { searchResult = it },
                                        onJump = ::jumpFromPanel,
                                    )
                                }
                            }
                        }
                    }
                }

                if (editingZones) ReaderTapEditor(tapSettings) { editingZones = false }
                if (manageModels) {
                    ReaderModelsPage(vm.readerModels, voiceSettings.value.mode, {
                        narration.update(voiceSettings.value.copy(mode = it))
                    }) { manageModels = false }
                } else if (voiceOptions) {
                    BookReaderDialog(stringResource(R.string.narration_settings), close = { voiceOptions = false }) {
                        ReaderVoiceOptions(voiceSettings, narration) { manageModels = true }
                    }
                }
                if (showTypography) {
                    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) {
                            vm.readerFonts.upload(uri) { uploaded ->
                                if (uploaded != null) {
                                    val next = typography.copy(fontId = uploaded.id)
                                    typography = next
                                    next.save(readerPrefs)
                                }
                            }
                        }
                    }
                    BookReaderDialog(stringResource(R.string.books_typography), close = { showTypography = false }) {
                        ReaderSettings(
                            type = typography,
                            editTapZones = {
                                showTypography = false
                                showPanel = false
                                editingZones = true
                            },
                            paperPicker = { ReaderPaperPicker(paper, readerPrefs, ::changePaper) },
                            fontsState = fontUi,
                            onSelectCustomFont = { font ->
                                vm.readerFonts.ensureDownloaded(font)
                                val next = typography.copy(fontId = font.id)
                                typography = next
                                next.save(readerPrefs)
                            },
                            onUploadFont = {
                                fontPicker.launch(
                                    arrayOf(
                                        "font/ttf",
                                        "font/otf",
                                        "application/x-font-ttf",
                                        "application/vnd.ms-opentype",
                                        "application/octet-stream",
                                    )
                                )
                            },
                            onRetryFont = vm.readerFonts::ensureDownloaded,
                        ) { next ->
                            typography = next
                            next.save(readerPrefs)
                        }
                    }
                }

                val selectionBarWidth = maxWidth - WildStringSpacing.group * 2
                val menu = selectionMenu
                val selectedRange = if (menu == null) null else bookSelection(selectionState.selectedTexts)
                val coordinates = readerCoordinates
                if (selectedRange != null && menu != null && coordinates?.isAttached == true) {
                    val gap = with(LocalDensity.current) { 6.dp.roundToPx() }
                    val inset = with(LocalDensity.current) { 12.dp.roundToPx() }
                    val chrome = with(LocalDensity.current) { topInset.roundToPx() }
                    val position = remember(menu, coordinates, gap, chrome, inset) {
                        object : PopupPositionProvider {
                            override fun calculatePosition(
                                anchorBounds: IntRect, windowSize: IntSize,
                                layoutDirection: LayoutDirection, popupContentSize: IntSize,
                            ): IntOffset {
                                val rect = menu.contentBounds(coordinates)
                                val x = anchorBounds.left + rect.center.x.roundToInt() - popupContentSize.width / 2
                                val top = anchorBounds.top + rect.top.roundToInt() - popupContentSize.height - gap
                                val bottom = anchorBounds.top + rect.bottom.roundToInt() + gap
                                val maxX = (windowSize.width - popupContentSize.width - inset).coerceAtLeast(0)
                                return IntOffset(
                                    x.coerceIn(minOf(inset, maxX), maxX),
                                    (if (top >= anchorBounds.top + chrome) top else bottom)
                                        .coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)),
                                )
                            }
                        }
                    }
                    Popup(
                        popupPositionProvider = position,
                        properties = PopupProperties(focusable = false, dismissOnClickOutside = false),
                    ) {
                        Surface(
                            Modifier.widthIn(max = selectionBarWidth).testTag("book-selection-toolbar"),
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = {
                                    context.getSystemService(ClipboardManager::class.java)
                                        .setPrimaryClip(ClipData.newPlainText(book.title, selectedRange.text))
                                    clearSelection()
                                }) { Icon(Icons.Default.ContentCopy, stringResource(R.string.books_copy_selection)) }
                                selectedRange.recallQuery()?.let { query ->
                                    IconButton(
                                        onClick = {
                                            val viewport = if (paged) null else ReaderViewport(
                                                scrollList.firstVisibleItemIndex, scrollList.firstVisibleItemScrollOffset,
                                                scrollList.layoutInfo.viewportSize.width,
                                            )
                                            recall = RecallRequest(
                                                query, ArchiveAnchor(spine, selectedRange.block, selectedRange.start),
                                                ReaderAnchor(spine, anchor, charOffset, chapterTitle(spine), viewport),
                                            )
                                            clearSelection()
                                            showTools = false
                                            panelMode = PanelMode.RECALL
                                            showPanel = true
                                        },
                                        modifier = Modifier.testTag("book-recall-selection"),
                                    ) { Icon(Icons.Default.History, stringResource(R.string.book_recall)) }
                                }
                                AnnotationColors(chosen = null) { saveAnnotation(selectedRange, it) }
                                if (hasAI) IconButton({ askReader(selectedRange) }, Modifier.testTag("book-ask-selection")) {
                                    Icon(Icons.Default.AutoAwesome, stringResource(R.string.ask_assistant))
                                }
                                IconButton(onClick = {
                                    annotation = selectedRange
                                    clearSelection()
                                }) { Icon(Icons.Default.Edit, stringResource(R.string.books_write_annotation)) }
                            }
                        }
                    }
                }

                annotation?.let { range ->
                    var chosenColor by remember(range) { mutableStateOf("amber") }
                    var noteDraft by remember(range) { mutableStateOf("") }
                    BookReaderDialog(
                        title = stringResource(R.string.books_annotate),
                        close = { annotation = null },
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                range.text,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            AnnotationColors(chosenColor) { chosenColor = it }
                            OutlinedTextField(
                                value = noteDraft,
                                onValueChange = { noteDraft = it },
                                label = { Text(stringResource(R.string.books_note_hint)) },
                                modifier = Modifier.fillMaxWidth().testTag("book-annotation-note-input"),
                                minLines = 2,
                                maxLines = 4,
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            ) {
                                Button(
                                    modifier = Modifier.testTag("book-annotation-save"),
                                    onClick = {
                                        saveAnnotation(range, chosenColor, noteDraft.trim())
                                        annotation = null
                                    },
                                ) { Text(stringResource(R.string.books_save)) }
                            }
                        }
                    }
                }

                editingAnnotation?.let { editing ->
                    var chosenColor by remember(editing.id) { mutableStateOf(editing.color) }
                    var noteDraft by remember(editing.id) { mutableStateOf(editing.note.orEmpty()) }
                    BookReaderDialog(
                        title = stringResource(R.string.books_edit_note),
                        close = { editingAnnotation = null },
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                editing.selectedText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (customAnnotationColor.matches(editing.color)) {
                                BookChoicePill(
                                    label = editing.color,
                                    selected = chosenColor == editing.color,
                                    onClick = { chosenColor = editing.color },
                                    swatchColor = annotationHighlightColorOrNull(editing.color),
                                )
                            }
                            AnnotationColors(chosenColor) { chosenColor = it }
                            OutlinedTextField(
                                value = noteDraft,
                                onValueChange = { noteDraft = it },
                                label = { Text(stringResource(R.string.books_note_hint)) },
                                modifier = Modifier.fillMaxWidth().testTag("book-annotation-edit-input"),
                                minLines = 2,
                                maxLines = 4,
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            ) {
                                Button(
                                    modifier = Modifier.testTag("book-annotation-edit-save"),
                                    onClick = {
                                        val cleanNote = noteDraft.trim()
                                        val selectedColor = chosenColor
                                        editingAnnotation = null
                                        scope.launch {
                                            try {
                                                val saved = repository.api().updateBookAnnotation(
                                                    book.id,
                                                    editing.id,
                                                    JsonObject().apply {
                                                        addProperty("spine_index", editing.spine)
                                                        addProperty("start_block_index", editing.startBlock)
                                                        addProperty("start_char_offset", editing.startOffset)
                                                        addProperty("end_block_index", editing.endBlock)
                                                        addProperty("end_char_offset", editing.endOffset)
                                                        addProperty("selected_text", editing.selectedText)
                                                        addProperty("color", selectedColor)
                                                        if (cleanNote.isNotEmpty()) addProperty("note", cleanNote) else add("note", com.google.gson.JsonNull.INSTANCE)
                                                    },
                                                    RequestOwner(repository.session.cacheScope()),
                                                )
                                                val updated = gson.fromJson(saved, BookAnnotation::class.java)
                                                annotations = annotations.map { if (it.id == editing.id) updated else it }
                                                if (owner != null) {
                                                    repository.database.books().saveAnnotation(
                                                        BookAnnotationSyncEntity(owner, book.id, editing.id, saved.toString()),
                                                    )
                                                }
                                            } catch (cause: CancellationException) { throw cause }
                                            catch (_: Exception) { error = true }
                                        }
                                    },
                                ) { Text(stringResource(R.string.books_save)) }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

private fun ebookIndent(level: Int?) = when (level) {
    2 -> 12.dp
    3 -> 24.dp
    else -> 0.dp
}

@Composable
internal fun EbookContentsRow(
    chapter: BookChapter, visits: ChapterVisits?, active: Boolean, inReader: Boolean = false, onOpen: (Int) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(WildStringShapes.row)
            .background(if (active && inReader) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent)
            .semantics { selected = active }
            .clickable(role = Role.Button, onClick = tactile(TactileKind.Select) { onOpen(chapter.contentsTarget) })
            .padding(start = 8.dp + ebookIndent(chapter.level), end = 8.dp, top = 10.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            chapter.title,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (chapter.isGroup && chapter.targetSpineIndex != null) {
            Text("↳", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (!chapter.isGroup && chapter.blockCount != 0 && visits != null) {
            val visit = visits.entries[chapter.index]
            if (inReader && visit == null && !active) return@Row
            val status = when {
                visit?.completed == true -> stringResource(R.string.chapter_finished_reading)
                visit != null && visit.fraction > 0f -> stringResource(R.string.chapter_read_percent, (visit.fraction * 100).toInt().coerceIn(1, 99))
                visit != null || active -> stringResource(R.string.chapter_opened)
                visits.incompleteHistory -> stringResource(R.string.chapter_unknown)
                else -> stringResource(R.string.chapter_unread)
            }
            Text(
                status, style = WildStringType.numeric(MaterialTheme.typography.labelMedium),
                color = if (active) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun progressStatusLabel(status: String?): String? = when (status) {
    "finished" -> stringResource(R.string.books_status_finished)
    "in_progress" -> stringResource(R.string.books_status_in_progress)
    "unread" -> stringResource(R.string.books_status_unread)
    else -> null
}

@Composable
private fun AnnotationNoteCard(
    annotation: BookAnnotation,
    onJump: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val accent = ReaderColors.annotations[annotation.color]?.accent ?: ReaderColors.stone.accent
    Surface(
        shape = WildStringShapes.card,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp).height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(accent, WildStringShapes.pill))
            Column(
                Modifier.weight(1f).clickable(onClick = onJump),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    annotation.selectedText.ifBlank { annotation.color },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                annotation.note?.takeIf { it.isNotBlank() }?.let { noteText ->
                    Text(
                        noteText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Default.Edit, stringResource(R.string.books_edit_note), Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, stringResource(R.string.books_delete), Modifier.size(18.dp))
            }
        }
    }
}

internal data class BookImageSize(val widthPx: Int, val heightPx: Int)
/** Keep the original jobs alive when the first-page wait expires. The chapter scope owns them. */
internal suspend fun CoroutineScope.loadBookImageSizes(
    keys: List<String>,
    resolve: suspend (String) -> BookImageSize?,
    publish: (Map<String, BookImageSize>) -> Unit,
) {
    val jobs = keys.map { key -> async { resolve(key)?.let { key to it } } }
    val ready = withTimeoutOrNull(300L) { jobs.awaitAll() }
    if (ready != null) {
        publish(ready.filterNotNull().toMap())
    } else {
        publish(jobs.filter { it.isCompleted }.awaitAll().filterNotNull().toMap())
        launch { publish(jobs.awaitAll().filterNotNull().toMap()) }
    }
}

internal data class PagePiece(
    val block: BookBlock,
    val offset: Int,
    val imageHeight: Int = 0,
    val startUtf: Int = 0,
) {
    val endOffset: Int get() = offset + block.text.codePointCount(0, block.text.length)
}

internal fun computeBookImageHeight(
    columnWidthPx: Int,
    viewportHeightPx: Int,
    intrinsic: BookImageSize?,
    density: Float = 1f,
): Int {
    val maxImageHeight = (viewportHeightPx * 0.55f).roundToInt().coerceIn(1, viewportHeightPx)
    if (intrinsic == null || intrinsic.widthPx <= 0 || intrinsic.heightPx <= 0) {
        return minOf((columnWidthPx * 9) / 16, maxImageHeight).coerceAtLeast(1)
    }
    val naturalW = intrinsic.widthPx * density.coerceAtLeast(0.5f)
    val naturalH = intrinsic.heightPx * density.coerceAtLeast(0.5f)
    val scale = minOf(1f, columnWidthPx.toFloat() / naturalW, maxImageHeight.toFloat() / naturalH)
    return (naturalH * scale).roundToInt().coerceIn(1, maxImageHeight)
}

internal fun measurePages(
    blocks: List<BookBlock>,
    measurer: TextMeasurer,
    typography: ReaderTypography,
    width: Int,
    height: Int,
    gap: Int,
    imageSizes: Map<String, BookImageSize> = emptyMap(),
    density: Float = 1f,
    customFont: FontFamily? = null,
): List<List<PagePiece>> = measurePagesWith(
    blocks = blocks,
    width = width,
    height = height,
    gap = gap,
    measureImage = { block ->
        computeBookImageHeight(width, height, block.imageKey?.let(imageSizes::get), density)
    },
) { block, _ ->
    val layout = measurer.measure(block.readerText(), typography.style(block, customFont = customFont), constraints = Constraints(maxWidth = width))
    List(layout.lineCount) { line -> layout.getLineEnd(line) to layout.getLineBottom(line).toInt() }
}

internal fun measurePagesWith(
    blocks: List<BookBlock>,
    width: Int,
    height: Int,
    gap: Int,
    measureImage: (BookBlock) -> Int = { computeBookImageHeight(width, height, null) },
    measureLines: (BookBlock, String) -> List<Pair<Int, Int>>,
): List<List<PagePiece>> {
    val pages = mutableListOf<MutableList<PagePiece>>(mutableListOf())
    var remaining = height
    for (block in blocks) {
        if (block.imageKey != null) {
            val imgHeight = measureImage(block).coerceIn(1, height)
            if (imgHeight > remaining && pages.last().isNotEmpty()) {
                pages.add(mutableListOf())
                remaining = height
            }
            pages.last().add(PagePiece(block, 0, imageHeight = imgHeight))
            remaining -= imgHeight + gap
            continue
        }
        if (block.text.isBlank()) continue
        val lines = measureLines(block, block.text)
        var firstLine = 0
        var from = 0
        var codePoints = 0
        while (from < block.text.length) {
            val top = if (firstLine == 0) 0 else lines[firstLine - 1].second
            var endLine = firstLine
            while (endLine < lines.size && lines[endLine].second - top <= remaining) endLine++
            if (endLine == firstLine) {
                if (pages.last().isNotEmpty()) {
                    pages.add(mutableListOf())
                    remaining = height
                    continue
                }
                endLine++ // One oversized line still has to make progress.
            }
            val (end, bottom) = lines[endLine - 1]
            val text = block.text.substring(from, end)
            pages.last().add(PagePiece(block.copy(text = text), codePoints, startUtf = from))
            codePoints += text.codePointCount(0, text.length)
            remaining -= bottom - top + gap
            firstLine = endLine
            from = end
            if (from < block.text.length) {
                pages.add(mutableListOf())
                remaining = height
            }
        }
    }
    return if (pages.size > 1 && pages.last().isEmpty()) pages.dropLast(1) else pages
}

@Composable
private fun BookImage(loader: ImageLoader, url: String, cacheKey: String, modifier: Modifier) {
    AsyncImage(
        model = ImageRequest.Builder(LocalContext.current).data(url).diskCacheKey(cacheKey)
            .memoryCacheKey(cacheKey).build(),
        imageLoader = loader,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        alignment = Alignment.Center,
        modifier = modifier,
    )
}

@Composable
private fun BookCompanionAudioBar(
    vm: MusicViewModel,
    book: BookSummary,
    bookPlaybackState: BookPlaybackState,
    isThisBookAudio: Boolean,
    palette: Color,
    ink: Color,
    onExpandPlayer: () -> Unit,
    onNarrate: () -> Unit,
    onHide: () -> Unit,
) {
    val tablet = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val active = if (isThisBookAudio) bookPlaybackState else null
    val posMs by vm.bookPlayback.positionMs.collectAsStateWithLifecycle()
    val durMs = active?.let { it.durationMs.takeIf { d -> d > 0L } ?: it.activeChapter?.resolvedDurationMs } ?: 0L
    val currentPos = if (isThisBookAudio) posMs else 0L
    val fraction = if (durMs > 0L) (currentPos.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
    val loading = active?.loading == true
    val buffering = active?.buffering == true
    val playing = active?.playing == true
    val subtitleColor = ink.copy(alpha = 0.72f)
    val subtitle = when {
        active?.error != null -> active.error
        loading -> stringResource(R.string.preparing)
        tablet && active?.activeChapter != null -> "${formatTime(currentPos)} / ${formatTime(durMs)}"
        active?.activeChapter != null -> "${formatTime(currentPos)} / ${formatTime(durMs)} · ${active.speed}×"
        else -> stringResource(R.string.books_audiobook)
    }

    val bar = if (tablet) {
        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
            .widthIn(max = 420.dp).fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
    } else Modifier.fillMaxWidth().background(palette)
    Column(bar.testTag("book-reader-audio-bar")) {
        if (!tablet) Box(Modifier.fillMaxWidth().height(WildStringSizes.miniProgress)) {
            if (fraction > 0f) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)))
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(MaterialTheme.colorScheme.primary))
            } else {
                HorizontalDivider(
                    modifier = Modifier.align(Alignment.TopCenter),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                )
            }
        }
        Row(
            Modifier
                .widthIn(max = 760.dp)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .padding(start = if (tablet) 6.dp else 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                Modifier.weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(if (tablet) CircleShape else WildStringShapes.row)
                    .testTag("book-reader-audio-open")
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.reader_open_player)) {
                        if (!isThisBookAudio) vm.bookPlayback.open(book, autoplay = false)
                        onExpandPlayer()
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (tablet) {
                    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                        WildSpinner(
                            SpinnerSize.Lg28, progress = { fraction },
                            modifier = Modifier.clearAndSetSemantics {},
                            trackColor = MaterialTheme.colorScheme.outlineVariant,
                        )
                        Icon(Icons.Default.Headphones, null, Modifier.size(20.dp), tint = ink)
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        active?.activeChapter?.title ?: book.title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        subtitle,
                        style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                        color = if (active?.error != null) MaterialTheme.colorScheme.error else subtitleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (tablet) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp), tint = subtitleColor)
            }
            if (!tablet) PlaybackSkipButton(
                rewind = true,
                onClick = tactile { vm.bookPlayback.seekBy(-15_000L) },
                enabled = active?.activeChapter != null && !loading,
                modifier = Modifier.focusProperties { canFocus = false },
                arrowSize = 16.dp,
                colors = IconButtonDefaults.iconButtonColors(contentColor = ink),
            )
            FilledIconButton(
                onClick = tactile {
                    if (isThisBookAudio) vm.bookPlayback.togglePlay()
                    else vm.bookPlayback.open(book, autoplay = true)
                },
                enabled = !loading,
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.size(48.dp).semantics { selected = playing }.testTag("book-reader-audio-play"),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (loading || rememberDelayedLoading(buffering, 300)) {
                        WildSpinner(
                            SpinnerSize.Lg28,
                            color = LocalContentColor.current.copy(alpha = 0.88f),
                            trackColor = LocalContentColor.current.copy(alpha = 0.2f),
                        )
                    }
                    Icon(
                        if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        if (playing) stringResource(R.string.pause) else stringResource(R.string.play),
                        Modifier.size(22.dp).offset(x = if (playing) 0.dp else 1.dp),
                    )
                }
            }
            if (!tablet) PlaybackSkipButton(
                rewind = false,
                onClick = tactile { vm.bookPlayback.seekBy(30_000L) },
                enabled = active?.activeChapter != null && !loading,
                modifier = Modifier.focusProperties { canFocus = false },
                arrowSize = 16.dp,
                colors = IconButtonDefaults.iconButtonColors(contentColor = ink),
            )
            IconButton(
                onClick = onNarrate,
                modifier = Modifier.size(48.dp).testTag("book-companion-narrate"),
            ) {
                Icon(Icons.Default.RecordVoiceOver, stringResource(R.string.narration_switch), tint = ink)
            }
            IconButton(
                onClick = onHide,
                modifier = Modifier.size(48.dp).testTag("book-reader-audio-hide"),
            ) {
                Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.books_hide_companion_audio), tint = subtitleColor)
            }
        }
    }
}

// Observe taps inside SelectionContainer, after buttons and scrolling have
// handled their gestures. Keep the toolbar visible when dismissing a selection.
@Composable
private fun Modifier.readerTap(
    hasActiveSelection: Boolean,
    onTap: (hadSelectionAtDown: Boolean, xFraction: Float) -> Unit,
): Modifier {
    val active by rememberUpdatedState(hasActiveSelection)
    val tap by rememberUpdatedState(onTap)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val downWallMs = android.os.SystemClock.uptimeMillis()
            val hadSelection = active
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed ||
                    (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                ) break
                val heldMs = maxOf(
                    change.uptimeMillis - down.uptimeMillis,
                    android.os.SystemClock.uptimeMillis() - downWallMs,
                )
                if (heldMs >= viewConfiguration.longPressTimeoutMillis) break
                if (!change.pressed) {
                    change.consume()
                    tap(hadSelection, down.position.x / size.width.coerceAtLeast(1))
                    break
                }
            }
        }
    }
}

@Composable
private fun ReaderTextArea(
    selection: SelectionState,
    menu: TextContextMenuProvider,
    keysEnabled: Boolean,
    turn: (Int) -> Unit,
    onTap: (Boolean, Float) -> Unit,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalTextContextMenuToolbarProvider provides menu,
        LocalTextContextMenuDropdownProvider provides menu,
    ) {
        // SelectionContainer owns the focus target for both page keys and long-press selection.
        SelectionContainer(selection, Modifier.fillMaxSize().readerPageKeys(keysEnabled, turn)) {
            // Observe the whole viewport before constraining the text to its reading measure.
            Box(Modifier.fillMaxSize().readerTap(selection.selectedTexts.any { it.isNotBlank() }, onTap),
                contentAlignment = Alignment.TopCenter) { content() }
        }
    }
}

@Composable
private fun BookParagraph(
    piece: PagePiece,
    typography: ReaderTypography,
    ink: Color,
    highlights: List<BookAnnotation>,
    customFont: FontFamily? = null,
) {
    val block = piece.block
    val text = block.text
    if (text.isBlank()) return
    val styled = remember(piece, highlights, ink) {
        buildAnnotatedString {
            append(block.readerText(piece.startUtf))
            val length = markBookPositions(piece)
            for (mark in highlights) {
                if (block.index !in mark.startBlock..mark.endBlock) continue
                val start = if (block.index == mark.startBlock) (mark.startOffset - piece.offset).coerceIn(0, length) else 0
                val end = if (block.index == mark.endBlock) (mark.endOffset - piece.offset).coerceIn(0, length) else length
                val color = annotationHighlightColorOrNull(mark.color) ?: continue
                if (start < end) {
                    val custom = mark.color.startsWith('#')
                    val background = if (ink.luminance() > 0.5f) darkColors.background else lightColors.background
                    addStyle(
                        SpanStyle(
                            color = if (custom) ink else lightColors.onBackground,
                            background = if (custom) lerp(background, color, 0.25f) else color,
                        ),
                        text.offsetByCodePoints(0, start),
                        text.offsetByCodePoints(0, end),
                    )
                }
            }
        }
    }
    BasicText(
        text = styled,
        modifier = Modifier.fillMaxWidth(),
        style = typography.style(block, piece.offset, customFont = customFont).copy(color = ink),
    )
}

internal fun Throwable.readerMessage(fallback: Int): Int = when {
    this is CancellationException -> throw this
    // Book APIs also return 404 for a book outside the current account's libraries.
    this is HttpException && (code() == 401 || code() == 403 ||
        (code() == 404 && fallback in listOf(R.string.books_error, R.string.books_search_failed))) -> R.string.books_read_denied
    else -> fallback
}
