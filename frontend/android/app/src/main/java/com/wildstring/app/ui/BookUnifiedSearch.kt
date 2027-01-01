package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.ui.designsystem.WildProgressBar
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.FilterPill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class UnifiedSearchScope(val label: Int) {
    All(R.string.search_scope_all),
    Body(R.string.search_scope_body),
    Notes(R.string.search_scope_notes),
    Highlights(R.string.search_scope_highlights),
    Outline(R.string.search_scope_outline),
    Bookmarks(R.string.search_scope_bookmarks),
}

internal fun bookSearchStatusLabel(semanticAvailable: Boolean, scope: UnifiedSearchScope? = null): Int = when {
    !semanticAvailable -> R.string.book_search_keyword
    scope == UnifiedSearchScope.All -> R.string.book_search_body_hybrid
    scope == null || scope == UnifiedSearchScope.Body -> R.string.book_search_hybrid
    else -> R.string.book_search_keyword
}

@Composable
internal fun bookSearchExcerpt(text: String, matchKind: String?): String =
    if (matchKind == "semantic") stringResource(R.string.book_search_semantic_match, text) else text

@Composable
internal fun BookSearchStatus(semanticAvailable: Boolean, scope: UnifiedSearchScope? = null) {
    Text(
        stringResource(bookSearchStatusLabel(semanticAvailable, scope)),
        Modifier.testTag("book-search-status").semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private val PdfSearchScopes = listOf(
    UnifiedSearchScope.All,
    UnifiedSearchScope.Body,
    UnifiedSearchScope.Notes,
    UnifiedSearchScope.Outline,
    UnifiedSearchScope.Bookmarks,
)

private data class PdfSearchResult(
    val id: String,
    val scope: UnifiedSearchScope,
    val page: Int,
    val title: String,
    val excerpt: String,
    val rects: List<List<Float>> = emptyList(),
    val edited: Boolean = false,
    val noteVersion: Int? = null,
    val noteLanguage: String = "zh-Hans",
    val pin: PdfPin? = null,
    val matchKind: String? = null,
)

@Composable
internal fun PdfUnifiedSearchPane(
    find: MutableState<Boolean>,
    stickies: PdfStickies,
    vm: MusicViewModel,
    bookId: String,
    bookTitle: String,
    sha256: String,
    directory: BookDirectory,
    pages: PdfPages,
    currentPage: Int,
    ink: PdfInkState,
    pending: List<Pair<Int, PdfInkState>>,
    aspect: Float,
    returnPage: Int?,
    query: String,
    onQueryChange: (String) -> Unit,
    onJump: (Int, List<List<Float>>) -> Unit,
    onReturnOrigin: () -> Unit,
    openModels: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val coroutineScope = key(owner, bookId, sha256, query) { rememberCoroutineScope() }
    val index = remember(pages.textIndex) { NoteIndex(pages.textIndex) }
    var scopeFilter by remember { mutableStateOf(UnifiedSearchScope.All) }
    var searching by remember { mutableStateOf(false) }
    var searchedQuery by remember(owner, bookId, sha256, query) { mutableStateOf("") }
    var searchError by remember(owner, bookId) { mutableStateOf<Int?>(null) }
    var semanticAvailable by remember(owner, bookId, sha256, query) { mutableStateOf<Boolean?>(null) }
    val currentQuery by rememberUpdatedState(query)
    var allResults by remember(owner, bookId, sha256, query) { mutableStateOf<List<PdfSearchResult>>(emptyList()) }
    var notePagesList by remember { mutableStateOf<List<NotePage>>(emptyList()) }
    var unrecognizedCount by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<PdfSearchResult?>(null) }
    val modelStates by vm.handwritingModels.states.collectAsStateWithLifecycle()
    val bookTask by vm.inkRecognition.bookTask.collectAsStateWithLifecycle()
    val recognizing = bookTask.phase == RecognitionPhase.Running && bookTask.bookId == bookId
    val cnState = modelStates["zh-Hans"] ?: ModelPackState.Unknown

    LaunchedEffect(Unit) { vm.handwritingModels.refresh("zh-Hans") }

    suspend fun runSearch(term: String, userInitiated: Boolean = false) {
        if (term.isEmpty() || term != currentQuery.trim() || searchError == R.string.books_read_denied) return
        searching = true
        searchError = null
        semanticAvailable = null
        searchedQuery = term
        try {
            val api = vm.repository.api()
            coroutineScope {
                suspend fun <T> searchPart(fetch: suspend () -> T): T? = try {
                    fetch()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = e.readerMessage(R.string.books_search_failed)
                    if (message == R.string.books_read_denied) throw e
                    searchError = message
                    null
                }
                val bodyJob = async {
                    searchPart { api.pdfSearch(bookId, sha256, term, owner) }
                }
                val outlineJob = async {
                    searchPart { directory.bookmarks { api.pdfOutline(bookId, it, owner) } }
                }
                val marksJob = async {
                    searchPart {
                        api.bookBookmarks(bookId).items.filter { it.get("kind")?.asString == "ebook" }
                    }
                }
                val remoteNotesJob = async {
                    searchPart { api.pdfInkNotes(bookId, sha256, owner).items }
                }
                val remoteInkPagesJob = async {
                    searchPart { pages.annotations() }
                }
                val localNotesJob = async { index.readAll() }

                val body = bodyJob.await()
                val outlineHits = outlineJob.await().orEmpty()
                val marks = marksJob.await().orEmpty()
                val mergedNotes = localNotesJob.await().toMutableMap()
                mergedNotes.mergeRemoteNotes(remoteNotesJob.await().orEmpty())
                val drafts = pending.filter { it.second.dirty }.associateTo(mutableMapOf()) { it.first to it.second.strokes }
                if (ink.dirty) drafts[currentPage] = ink.strokes
                val pagesSummary = notePages(remoteInkPagesJob.await().orEmpty(), drafts)
                notePagesList = pagesSummary

                val items = mutableListOf<PdfSearchResult>()
                for (pin in stickies.pins) {
                    if (pin.text.contains(term, ignoreCase = true)) {
                        items.add(PdfSearchResult("sticky-${pin.id}", UnifiedSearchScope.Notes, pin.page,
                            "P${pin.page + 1}", pin.text, pin = pin))
                    }
                }
                unrecognizedCount = pagesSummary.count { np ->
                    val stored = mergedNotes[np.page]
                    stored == null || (np.version != null && stored.inkVersion != np.version)
                }

                mergedNotes.values.sortedBy { it.page }.forEach { note ->
                    if (note.effectiveText.contains(term, ignoreCase = true)) {
                        items.add(
                            PdfSearchResult(
                                id = "note-${note.page}",
                                scope = UnifiedSearchScope.Notes,
                                page = note.page,
                                title = "P${note.page + 1}",
                                excerpt = note.effectiveText,
                                rects = note.bboxes.orEmpty(),
                                edited = note.edited,
                                noteVersion = note.inkVersion,
                                noteLanguage = note.language,
                            )
                        )
                    }
                }
                outlineHits.filter { it.title.contains(term, ignoreCase = true) }.forEachIndexed { idx, ch ->
                    items.add(
                        PdfSearchResult(
                            id = "outline-$idx-${ch.index}",
                            scope = UnifiedSearchScope.Outline,
                            page = ch.index,
                            title = ch.title,
                            excerpt = "P${ch.index + 1}",
                        )
                    )
                }
                marks.forEachIndexed { idx, mark ->
                    val note = mark.get("note")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                    val excerpt = mark.get("excerpt")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                    if (note.contains(term, ignoreCase = true) || excerpt.contains(term, ignoreCase = true)) {
                        val sp = mark.get("spine_index")?.asInt ?: 0
                        items.add(
                            PdfSearchResult(
                                id = "mark-$idx-$sp",
                                scope = UnifiedSearchScope.Bookmarks,
                                page = sp,
                                title = "P${sp + 1}",
                                excerpt = note.ifBlank { excerpt },
                            )
                        )
                    }
                }
                body?.items.orEmpty().forEachIndexed { idx, hit ->
                    items.add(
                        PdfSearchResult(
                            id = "body-$idx-${hit.page}",
                            scope = UnifiedSearchScope.Body,
                            page = hit.page,
                            title = "P${hit.page + 1}",
                            excerpt = hit.excerpt,
                            rects = hit.rects,
                            matchKind = hit.matchKind,
                        )
                    )
                }
                if (term == currentQuery.trim()) {
                    allResults = items
                    if (searchError == null) semanticAvailable = body?.semanticAvailable
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            searchError = e.readerMessage(R.string.books_search_failed)
            if (searchError == R.string.books_read_denied) allResults = emptyList()
        } finally {
            searching = false
            if (userInitiated && searchError != null && term == currentQuery.trim()) find.value = true
        }
    }

    LaunchedEffect(bookTask.processed) {
        if (searchedQuery.isNotEmpty() && !searching) {
            runSearch(searchedQuery)
        }
    }

    Surface(modifier = modifier.testTag("pdf-search-pane"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.weight(1f).testTag("pdf-search-input").focusOnFind(find),
                    placeholder = { Text(stringResource(R.string.books_search)) },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton({ onQueryChange("") }) { Icon(Icons.Default.Close, stringResource(R.string.clear_search)) }
                        }
                    },
                    singleLine = true,
                )
                TextButton(onClick = onClose, modifier = Modifier.testTag("pdf-search-close")) {
                    Text(stringResource(R.string.close))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { coroutineScope.launch { runSearch(query.trim(), userInitiated = true) } },
                    enabled = !searching && query.isNotBlank() && searchError != R.string.books_read_denied,
                    modifier = Modifier.testTag("pdf-search-submit"),
                ) { Text(stringResource(R.string.books_search)) }
                if (returnPage != null && returnPage != currentPage) {
                    TextButton(onClick = onReturnOrigin, modifier = Modifier.testTag("pdf-search-return")) {
                        Text(stringResource(R.string.search_return_origin, returnPage + 1))
                    }
                }
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PdfSearchScopes.forEach { item ->
                    FilterPill(
                        stringResource(item.label), scopeFilter == item, { scopeFilter = item },
                        Modifier.testTag("pdf-search-scope-${item.name.lowercase()}"),
                    )
                }
            }

            // Honest handwriting recognition status strip so users never see silent "0 matches".
            if (recognizing) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WildSpinner(SpinnerSize.Sm16)
                    Text(
                        stringResource(R.string.search_notes_recognizing, bookTask.processed, bookTask.total),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (searchedQuery.isNotEmpty() && unrecognizedCount > 0) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.search_notes_unrecognized, unrecognizedCount),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (cnState == ModelPackState.Downloaded) {
                        TextButton({
                            vm.inkRecognition.startBook(
                                bookId, bookTitle, sha256, notePagesList, pages, ink, currentPage, aspect, "zh-Hans", owner,
                            )
                        }) { Text(stringResource(R.string.search_notes_recognize_now)) }
                    } else {
                        TextButton({ openModels("zh-Hans") }) {
                            Text(stringResource(R.string.ink_model_go_settings))
                        }
                    }
                }
            }
            if (bookTask.phase == RecognitionPhase.Completed && bookTask.failedPages > 0 && bookTask.bookId == bookId) {
                Text(
                    stringResource(R.string.search_notes_partial_failed, bookTask.failedPages),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (searching) WildProgressBar()
            semanticAvailable?.let { BookSearchStatus(it, scopeFilter) }
            if (searchedQuery.isNotEmpty() || searchError == R.string.books_read_denied) {
                searchError?.let { Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error) }
            }

            val visible = remember(allResults, scopeFilter) {
                if (scopeFilter == UnifiedSearchScope.All) allResults
                else allResults.filter { it.scope == scopeFilter }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (searchedQuery.isNotEmpty() && !searching && searchError == null && visible.isEmpty()) {
                    item {
                        Text(
                            stringResource(R.string.books_search_no_matches),
                            Modifier.padding(vertical = 16.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(visible, key = { it.id }) { hit ->
                    Surface(
                        Modifier.fillMaxWidth().testTag("pdf-search-hit-${hit.id}")
                            .clickable {
                                onJump(hit.page, hit.rects)
                                hit.pin?.let { onClose(); stickies.editor = it }
                            },
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface,
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    stringResource(if (hit.pin != null) R.string.pdf_sticky else hit.scope.label),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                )
                                Text(
                                    stringResource(R.string.pdf_page_number_label, hit.page + 1),
                                    style = WildStringType.numeric(MaterialTheme.typography.labelSmall),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (hit.edited) {
                                    Text(
                                        stringResource(R.string.ink_edited),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                if (hit.scope == UnifiedSearchScope.Notes && hit.noteVersion != null) {
                                    TextButton({ editing = hit }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                        Text(stringResource(R.string.ink_edit_note))
                                    }
                                }
                            }
                            if (hit.scope == UnifiedSearchScope.Notes && hit.pin == null) {
                                val thumb by produceState<Bitmap?>(null, hit.page, hit.noteVersion) {
                                    val match = notePagesList.firstOrNull { it.page == hit.page } ?: return@produceState
                                    runCatching {
                                        val strokes = match.read(pages, ink.takeIf { hit.page == currentPage })
                                        val ratio = pages.aspect(hit.page, aspect)
                                        withContext(Dispatchers.Default) { inkBitmap(strokes, ratio, 240) }
                                    }.onSuccess { value = it }
                                }
                                if (thumb != null) {
                                    Box(Modifier.size(84.dp, 46.dp).background(lightColors.surface, MaterialTheme.shapes.small).padding(4.dp)) {
                                        Image(checkNotNull(thumb).asImageBitmap(), null, Modifier.fillMaxSize())
                                    }
                                } else Icon(Icons.Default.EditNote, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(bookSearchExcerpt(hit.excerpt, hit.matchKind), maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }

    editing?.let { target ->
        var text by remember(target) { mutableStateOf(target.excerpt) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(R.string.pdf_page_number_label, target.page + 1)) },
            text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), maxLines = 5) },
            dismissButton = { TextButton({ editing = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                Button({
                    val cleaned = text.trim()
                    val ver = target.noteVersion ?: return@Button
                    editing = null
                    vm.inkRecognition.saveCorrection(
                        bookId, bookTitle, sha256, target.page, ver, target.noteLanguage, cleaned, target.rects.ifEmpty { null },
                    ) {
                        if (searchedQuery.isNotEmpty()) coroutineScope.launch { runSearch(searchedQuery) }
                    }
                }) { Text(stringResource(R.string.ink_save_correction)) }
            },
        )
    }
}

@Composable
internal fun EbookUnifiedSearchContent(
    find: MutableState<Boolean>,
    repository: Repository,
    bookId: String,
    chapters: List<BookChapter>,
    annotations: List<BookAnnotation>,
    bookmarks: List<JsonObject>,
    query: String,
    onQueryChange: (String) -> Unit,
    result: BookSearchResult<EbookSearchHit>?,
    onResultChange: (BookSearchResult<EbookSearchHit>?) -> Unit,
    onJump: (spine: Int, block: Int, offset: Int) -> Unit,
) {
    var filter by remember { mutableStateOf(UnifiedSearchScope.All) }
    val owner = RequestOwner(repository.session.cacheScope())
    val matches = result?.items.orEmpty()
    var searching by remember(bookId) { mutableStateOf(false) }
    var searchError by remember(bookId) { mutableStateOf<Int?>(null) }
    val denied = searchError == R.string.books_read_denied
    LaunchedEffect(owner, bookId, query, searching) {
        if (!searching) return@LaunchedEffect
        try {
            onResultChange(repository.api().searchBookEbook(bookId, query.trim(), owner))
        } catch (cause: Exception) {
            searchError = cause.readerMessage(R.string.books_search_failed)
            find.value = true
        }
        searching = false
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = {
                    searching = false
                    if (!denied) searchError = null
                    onResultChange(null)
                    onQueryChange(it)
                },
                singleLine = true,
                label = { Text(stringResource(R.string.books_search_hint)) },
                modifier = Modifier.weight(1f).testTag("ebook-search-input").focusOnFind(find),
            )
            TextButton(
                modifier = Modifier.testTag("ebook-search-submit"),
                enabled = !searching && !denied && query.isNotBlank(),
                onClick = {
                    searchError = null
                    onResultChange(null)
                    searching = true
                },
            ) { Text(stringResource(R.string.books_search)) }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            UnifiedSearchScope.entries.forEach { item ->
                FilterPill(stringResource(item.label), filter == item, { filter = item })
            }
        }
        if (searching) WildProgressBar()
        searchError?.let { Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error) }
        if (denied) return@Column
        val term = query.trim()
        val noteHits = if (term.isEmpty()) emptyList() else annotations.filter {
            !it.note.isNullOrBlank() && it.note.contains(term, ignoreCase = true)
        }
        val highlightHits = if (term.isEmpty()) emptyList() else annotations.filter {
            it.selectedText.contains(term, ignoreCase = true)
        }
        val outlineHits = if (term.isEmpty()) emptyList() else chapters.filter {
            it.title.contains(term, ignoreCase = true)
        }
        val markHits = if (term.isEmpty()) emptyList() else bookmarks.filter { mark ->
            val note = mark.get("note")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            val excerpt = mark.get("excerpt")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            note.contains(term, ignoreCase = true) || excerpt.contains(term, ignoreCase = true)
        }
        val showBody = filter == UnifiedSearchScope.All || filter == UnifiedSearchScope.Body
        val showNotes = filter == UnifiedSearchScope.All || filter == UnifiedSearchScope.Notes
        val showHighlights = filter == UnifiedSearchScope.All || filter == UnifiedSearchScope.Highlights
        val showOutline = filter == UnifiedSearchScope.All || filter == UnifiedSearchScope.Outline
        val showMarks = filter == UnifiedSearchScope.All || filter == UnifiedSearchScope.Bookmarks
        val totalShown =
            (if (showBody) matches.size else 0) +
                (if (showNotes) noteHits.size else 0) +
                (if (showHighlights) highlightHits.size else 0) +
                (if (showOutline) outlineHits.size else 0) +
                (if (showMarks) markHits.size else 0)

        result?.let { BookSearchStatus(it.semanticAvailable, filter) }
        if (result != null && totalShown == 0) {
            Text(stringResource(R.string.books_search_no_matches), style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showNotes) items(noteHits, key = { "n-${it.id}" }) { ann ->
                TextButton({ onJump(ann.spine, ann.startBlock, ann.startOffset) }) {
                    Text(ann.note.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (showHighlights) items(highlightHits, key = { "h-${it.id}" }) { ann ->
                TextButton({ onJump(ann.spine, ann.startBlock, ann.startOffset) }) {
                    Text(ann.selectedText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (showOutline) items(outlineHits, key = { "o-${it.index}" }) { ch ->
                TextButton({ onJump(ch.contentsTarget, 0, 0) }) {
                    Text(ch.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (showMarks) items(markHits.indices.toList(), key = { "m-$it" }) { idx ->
                val m = markHits[idx]
                val s = m.get("spine_index")?.asInt ?: 0
                val b = m.get("block_index")?.asInt ?: 0
                val c = m.get("char_offset")?.asInt ?: 0
                val label = m.get("note")?.takeUnless { it.isJsonNull }?.asString
                    ?: m.get("excerpt")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                TextButton({ onJump(s, b, c) }) { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            if (showBody) items(matches) { match ->
                TextButton({ onJump(match.spine, match.block, match.offset) }) {
                    Text(bookSearchExcerpt(match.excerpt, match.matchKind), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
