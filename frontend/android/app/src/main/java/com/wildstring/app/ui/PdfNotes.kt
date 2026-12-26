package com.wildstring.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.automirrored.filled.StickyNote2
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.InkPageSummary
import com.wildstring.app.data.PdfStroke
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.jsonBody
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class NotePage(
    val page: Int,
    val count: Int,
    val version: Int?,
    val draft: List<PdfStroke>? = null,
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

internal enum class PdfTab(val label: Int) { Contents(R.string.books_contents), Notes(R.string.ink_notes) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PdfNotebook(
    vm: MusicViewModel,
    directory: BookDirectory,
    initialTab: PdfTab,
    stickies: PdfStickies,
    bookId: String,
    bookTitle: String,
    sha256: String,
    pages: PdfPages,
    current: Int,
    ink: PdfInkState,
    pending: List<Pair<Int, PdfInkState>>,
    aspect: Float,
    openModels: (String) -> Unit,
    close: () -> Unit,
    select: (Int) -> Unit,
) {
    val pager = rememberPagerState(initialPage = initialTab.ordinal) { PdfTab.entries.size }
    val scope = rememberCoroutineScope()
    val task by vm.inkRecognition.bookTask.collectAsStateWithLifecycle()
    fun dismiss() {
        if (task.phase == RecognitionPhase.Running && task.bookId == bookId) vm.inkRecognition.collapseBook()
        close()
    }
    Dialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(
            Modifier.safeDrawingPadding().imePadding().padding(16.dp)
                .widthIn(max = 600.dp).heightIn(max = 640.dp).fillMaxWidth().fillMaxHeight()
                .testTag("pdf-notebook"),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PrimaryTabRow(pager.currentPage, Modifier.weight(1f)) {
                        PdfTab.entries.forEachIndexed { index, tab ->
                            Tab(
                                selected = pager.currentPage == index,
                                onClick = { scope.launch { pager.scrollToPage(index) } },
                                modifier = Modifier.testTag(if (tab == PdfTab.Contents) "pdf-contents-tab" else "pdf-notes"),
                                text = { Text(stringResource(tab.label)) },
                            )
                        }
                    }
                    IconButton({
                        dismiss()
                        stickies.placing = true
                    }) {
                        Icon(Icons.AutoMirrored.Filled.NoteAdd, stringResource(R.string.pdf_sticky_add))
                    }
                    IconButton(::dismiss, Modifier.testTag("pdf-contents-close")) {
                        Icon(Icons.Default.Close, stringResource(R.string.close))
                    }
                }
                HorizontalPager(pager, Modifier.fillMaxSize().padding(top = 12.dp).testTag("pdf-notebook-pages"),
                    verticalAlignment = Alignment.Top) { tab ->
                    if (tab == PdfTab.Contents.ordinal) PdfContents(
                        vm.repository, directory, current, Modifier.fillMaxSize().testTag("pdf-contents"),
                        previewEmpty = true, select = select,
                    )
                    else PdfNotes(vm, bookId, bookTitle, sha256, pages, current, ink, pending, aspect, stickies, openModels, ::dismiss, select)
                }
            }
        }
    }
}

@Composable
private fun PdfNotes(
    vm: MusicViewModel, bookId: String, bookTitle: String, sha256: String, pages: PdfPages,
    current: Int, ink: PdfInkState, pending: List<Pair<Int, PdfInkState>>, aspect: Float,
    stickies: PdfStickies, openModels: (String) -> Unit, close: () -> Unit, select: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val owner = remember { RequestOwner(vm.repository.session.cacheScope()) }
    var retry by remember { mutableIntStateOf(0) }
    var notes by remember { mutableStateOf<List<NotePage>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val index = remember(pages.textIndex) { NoteIndex(pages.textIndex) }
    var query by remember { mutableStateOf("") }
    var language by remember { mutableStateOf("zh-Hans") }
    val storedNotes = remember { mutableStateMapOf<Int, StoredPageNote>() }
    var editingNote by remember { mutableStateOf<Pair<NotePage, String>?>(null) }
    val modelStates by vm.handwritingModels.states.collectAsStateWithLifecycle()
    val bookTask by vm.inkRecognition.bookTask.collectAsStateWithLifecycle()
    val thisBookRunning = bookTask.phase == RecognitionPhase.Running && bookTask.bookId == bookId

    LaunchedEffect(Unit) { vm.handwritingModels.refresh() }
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
    LaunchedEffect(all, language, bookTask.processed) {
        if (all == null) return@LaunchedEffect
        val local = index.readMatching(all, language)
        storedNotes.clear()
        storedNotes.putAll(local)
        runCatching { vm.repository.api().pdfInkNotes(bookId, sha256, owner).items }
            .onSuccess { remoteList ->
                remoteList.forEach { rn ->
                    val existing = storedNotes[rn.page]
                    if (existing == null || rn.inkVersion >= existing.inkVersion) {
                        storedNotes[rn.page] = StoredPageNote(
                            page = rn.page,
                            language = rn.language,
                            inkVersion = rn.inkVersion,
                            recognizedText = rn.recognizedText,
                            manualText = rn.manualText,
                            bboxes = rn.bboxes,
                        )
                    }
                }
            }
    }

    val modelState = modelStates[language] ?: ModelPackState.Unknown
    val langLabel = stringResource(if (language == "zh-Hans") R.string.ink_language_cn else R.string.ink_language_en)

    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    Column(Modifier.fillMaxSize()) {
        stickies.failure?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton({ stickies.refresh++ }) { Text(stringResource(R.string.books_retry)) }
            }
        }
        failure?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton({ notes = null; retry++ }) { Text(stringResource(R.string.books_retry)) }
            }
        }
        when {
            all == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            all.isEmpty() && stickies.pins.isEmpty() -> if (failure == null && stickies.failure == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.ink_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> {
                OutlinedTextField(
                    query, { query = it },
                    Modifier.fillMaxWidth().testTag("pdf-note-search"),
                    placeholder = { Text(stringResource(R.string.ink_search)) },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    singleLine = true,
                )
                val term = query.trim()
                val results = all.filter { note ->
                    term.isEmpty() || (note.page + 1).toString().contains(term) ||
                        storedNotes[note.page]?.effectiveText.orEmpty().contains(term, ignoreCase = true)
                }
                val pins = stickies.pins.filter { pin ->
                    pin.text.contains(term, ignoreCase = true) || (pin.page + 1).toString().contains(term)
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    items(pins, key = { it.id }) { pin ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("sticky-row")
                            .clickable { select(pin.page); stickies.editor = pin }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.AutoMirrored.Filled.StickyNote2, stringResource(R.string.pdf_sticky), tint = MaterialTheme.colorScheme.primary)
                            Text(pin.text.ifEmpty { stringResource(R.string.pdf_sticky_handwritten) },
                                Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(stringResource(R.string.pdf_page_number_label, pin.page + 1), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (results.isEmpty() && pins.isEmpty()) item {
                        Text(stringResource(R.string.ink_no_matches), Modifier.padding(vertical = 24.dp))
                    }
                    items(results, key = { it.page }) { note ->
                        NoteRow(
                            note = note,
                            pages = pages,
                            current = ink.takeIf { note.page == current },
                            aspect = aspect,
                            stored = storedNotes[note.page],
                            onSelect = { select(note.page) },
                            onEdit = {
                                editingNote = note to storedNotes[note.page]?.effectiveText.orEmpty()
                            },
                        )
                    }
                }
                if (all.isEmpty() || !pad || WindowInsets.ime.getBottom(LocalDensity.current) > 0) return@Column
                HorizontalDivider()
                if (thisBookRunning) {
                    Spacer(Modifier.height(8.dp))
                    val progress = if (bookTask.total > 0) bookTask.processed.toFloat() / bookTask.total else 0f
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.ink_progress, bookTask.processed, bookTask.total),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton({ vm.inkRecognition.cancelBook() }, Modifier.testTag("pdf-book-rec-cancel")) {
                            Text(stringResource(R.string.ink_cancel_task))
                        }
                        TextButton({ vm.inkRecognition.collapseBook(); close() }, Modifier.testTag("pdf-book-rec-hide")) {
                            Text(stringResource(R.string.ink_collapse_continue))
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf("zh-Hans" to R.string.ink_language_cn, "en-US" to R.string.ink_language_en).forEach { (id, label) ->
                            FilterChip(language == id, { language = id }, { Text(stringResource(label)) })
                        }
                        Spacer(Modifier.weight(1f))
                        if (modelState != ModelPackState.Downloaded) {
                            Button(onClick = { close(); openModels(language) }, Modifier.testTag("pdf-notes-go-settings")) {
                                Text(stringResource(R.string.ink_model_go_settings))
                            }
                        } else {
                            Button(
                                onClick = {
                                    vm.inkRecognition.startBook(
                                        bookId, bookTitle, sha256, all, pages, ink, current, aspect, language, owner,
                                    ) { pageNum, saved -> storedNotes[pageNum] = saved }
                                },
                                modifier = Modifier.testTag("pdf-recognize"),
                            ) {
                                Text(stringResource(if (storedNotes.isNotEmpty()) R.string.ink_update else R.string.ink_recognize))
                            }
                        }
                    }
                    Text(
                        when {
                            modelState != ModelPackState.Downloaded -> stringResource(R.string.ink_model_missing, langLabel)
                            bookTask.phase == RecognitionPhase.Completed && bookTask.failedPages > 0 ->
                                stringResource(R.string.ink_recognition_error)
                            storedNotes.isNotEmpty() -> stringResource(R.string.ink_indexed, storedNotes.size, all.size)
                            else -> ""
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (bookTask.phase == RecognitionPhase.Completed && bookTask.failedPages > 0) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }

    editingNote?.let { (note, initial) ->
        var text by remember(note) { mutableStateOf(initial) }
        AlertDialog(
            onDismissRequest = { editingNote = null },
            title = { Text(stringResource(R.string.pdf_page_number_label, note.page + 1)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().testTag("pdf-note-edit-field"),
                    maxLines = 6,
                )
            },
            dismissButton = {
                TextButton({ editingNote = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                Button(onClick = {
                    val trimmed = text.trim()
                    val ver = note.version
                    editingNote = null
                    scope.launch {
                        if (ver != null) {
                            val dir = pages.textIndex
                            if (dir != null) NoteIndex.writeBookMeta(dir, bookId, bookTitle, sha256)
                            val saved = index.putManual(note.page, ver, language, trimmed)
                            if (saved != null) storedNotes[note.page] = saved
                            runCatching {
                                vm.repository.api().savePdfInkNote(
                                    bookId, sha256, note.page,
                                    jsonBody("ink_version" to ver, "language" to language, "mode" to "manual", "text" to trimmed),
                                    owner,
                                )
                            }
                        }
                    }
                }) { Text(stringResource(R.string.ink_save_correction)) }
            },
        )
    }
}

@Composable
private fun NoteRow(
    note: NotePage,
    pages: PdfPages,
    current: PdfInkState?,
    aspect: Float,
    stored: StoredPageNote?,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
) {
    val preview by produceState<Bitmap?>(null, note) {
        try {
            val strokes = note.read(pages, current)
            val ratio = pages.aspect(note.page, aspect)
            value = withContext(Dispatchers.Default) { inkBitmap(strokes, ratio, 320) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Link remains usable without thumbnail. */ }
    }
    Row(
        Modifier.fillMaxWidth().testTag("pdf-note-${note.page}").clickable(onClick = onSelect)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(96.dp, 60.dp).background(lightColors.surface, MaterialTheme.shapes.small).padding(6.dp),
            contentAlignment = Alignment.Center,
        ) {
            val image = preview
            if (image != null) Image(image.asImageBitmap(), null, Modifier.fillMaxSize().testTag("pdf-note-image-${note.page}"))
            else Icon(Icons.Default.EditNote, null, tint = Color.DarkGray)
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.pdf_page_number_label, note.page + 1), style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
                if (stored?.edited == true) {
                    Text(
                        stringResource(R.string.ink_edited),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
            Text(
                stored?.effectiveText?.takeIf { it.isNotEmpty() } ?: stringResource(R.string.ink_strokes, note.count),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (note.draft != null) {
            Text(stringResource(R.string.ink_local), style = MaterialTheme.typography.labelMedium)
        } else if (stored != null) {
            TextButton(onClick = onEdit, modifier = Modifier.testTag("pdf-note-edit-${note.page}")) {
                Text(stringResource(R.string.ink_edit_note))
            }
        }
    }
}

/**
 * 4-state compact handwriting-to-text dialog:
 * SelectLanguage -> Recognizing -> Completed / Failed.
 * Outside tap and Back collapse without cancelling the running task.
 */
@Composable
internal fun RecognizeInk(
    vm: MusicViewModel,
    bookId: String,
    bookTitle: String,
    sha256: String,
    page: Int,
    inkVersion: Int,
    strokes: List<PdfStroke>,
    aspect: Float,
    openModels: (String) -> Unit,
    dismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val modelStates by vm.handwritingModels.states.collectAsStateWithLifecycle()
    val task by vm.inkRecognition.selectionTask.collectAsStateWithLifecycle()
    var chosenLanguage by remember { mutableStateOf(task.language) }
    var editedText by remember(task.phase, task.text) { mutableStateOf(task.text) }
    val taskKey = remember(bookId, sha256, page, strokes) { "$bookId:$sha256:$page:${strokes.hashCode()}" }
    val activeForSelection = task.key == taskKey || task.phase == RecognitionPhase.Running

    LaunchedEffect(Unit) { vm.handwritingModels.refresh() }

    val modelState = modelStates[chosenLanguage] ?: ModelPackState.Unknown
    val langLabel = stringResource(if (chosenLanguage == "zh-Hans") R.string.ink_language_cn else R.string.ink_language_en)
    val phase = if (activeForSelection) task.phase else RecognitionPhase.Idle

    fun collapseAndDismiss() {
        if (phase == RecognitionPhase.Running) vm.inkRecognition.collapseSelection()
        dismiss()
    }

    AlertDialog(
        onDismissRequest = ::collapseAndDismiss,
        title = { Text(stringResource(R.string.ink_convert)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (phase) {
                    RecognitionPhase.Idle -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("zh-Hans" to R.string.ink_language_cn, "en-US" to R.string.ink_language_en).forEach { (id, label) ->
                                FilterChip(chosenLanguage == id, { chosenLanguage = id }, { Text(stringResource(label)) })
                            }
                        }
                        if (modelState != ModelPackState.Downloaded) {
                            Text(
                                stringResource(R.string.ink_model_missing, langLabel),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    RecognitionPhase.Running -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth().testTag("pdf-recognize-progress"))
                        Text(
                            stringResource(R.string.ink_progress_selection),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    RecognitionPhase.Completed -> {
                        if (editedText.isEmpty() && task.text.isEmpty()) {
                            Text(stringResource(R.string.ink_no_text))
                        } else {
                            OutlinedTextField(
                                value = editedText,
                                onValueChange = { editedText = it },
                                modifier = Modifier.fillMaxWidth().testTag("pdf-recognized-text"),
                                maxLines = 6,
                            )
                            if (editedText.isNotBlank()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(copyMusicText(editedText, R.string.ink_copy_text)) {
                                        Text(stringResource(R.string.ink_copy_text))
                                    }
                                    TextDragHandle(
                                        editedText,
                                        stringResource(R.string.ink_drag_text),
                                        stringResource(R.string.ink_drag_failed),
                                    )
                                }
                            }
                        }
                    }
                    RecognitionPhase.Failed -> {
                        Text(
                            if (task.error == "model_missing") stringResource(R.string.ink_model_missing, langLabel)
                            else stringResource(R.string.ink_recognition_error),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        dismissButton = {
            when (phase) {
                RecognitionPhase.Running -> TextButton(
                    onClick = { vm.inkRecognition.cancelSelection() },
                    modifier = Modifier.testTag("pdf-recognize-cancel"),
                ) { Text(stringResource(R.string.ink_cancel_task)) }
                RecognitionPhase.Completed -> TextButton(
                    onClick = {
                        vm.inkRecognition.startSelection(taskKey, bookId, sha256, page, strokes, aspect, chosenLanguage)
                    },
                    modifier = Modifier.testTag("pdf-recognize-retry"),
                ) { Text(stringResource(R.string.ink_re_recognize)) }
                else -> TextButton(::collapseAndDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
        confirmButton = {
            when (phase) {
                RecognitionPhase.Idle -> {
                    if (modelState != ModelPackState.Downloaded) {
                        Button(
                            onClick = { dismiss(); openModels(chosenLanguage) },
                            modifier = Modifier.testTag("pdf-recognize-go-settings"),
                        ) { Text(stringResource(R.string.ink_model_go_settings)) }
                    } else {
                        Button(
                            onClick = {
                                vm.inkRecognition.startSelection(taskKey, bookId, sha256, page, strokes, aspect, chosenLanguage)
                            },
                            modifier = Modifier.testTag("pdf-recognize"),
                        ) { Text(stringResource(R.string.ink_recognize)) }
                    }
                }
                RecognitionPhase.Running -> Button(
                    onClick = ::collapseAndDismiss,
                    modifier = Modifier.testTag("pdf-recognize-hide"),
                ) { Text(stringResource(R.string.ink_collapse_continue)) }
                RecognitionPhase.Completed -> Button(
                    onClick = {
                        val textToSave = editedText.trim()
                        if (textToSave.isNotEmpty() && textToSave != task.text && inkVersion > 0) {
                            scope.launch {
                                val dir = NoteIndex.directoryFor(context, vm.repository.session.storageScope(), bookId, sha256)
                                if (dir != null) {
                                    NoteIndex.writeBookMeta(dir, bookId, bookTitle, sha256)
                                    NoteIndex(dir).putManual(page, inkVersion, chosenLanguage, textToSave, task.bboxes)
                                }
                                runCatching {
                                    val owner = RequestOwner(vm.repository.session.cacheScope())
                                    vm.repository.api().savePdfInkNote(
                                        bookId, sha256, page,
                                        jsonBody("ink_version" to inkVersion, "language" to chosenLanguage, "mode" to "manual", "text" to textToSave),
                                        owner,
                                    )
                                }
                            }
                        }
                        vm.inkRecognition.resetSelection()
                        dismiss()
                    },
                    modifier = Modifier.testTag("pdf-recognize-done"),
                ) { Text(stringResource(R.string.done)) }
                RecognitionPhase.Failed -> {
                    if (task.error == "model_missing") {
                        Button(
                            onClick = { dismiss(); openModels(chosenLanguage) },
                            modifier = Modifier.testTag("pdf-recognize-go-settings"),
                        ) { Text(stringResource(R.string.ink_model_go_settings)) }
                    } else {
                        Button(
                            onClick = {
                                vm.inkRecognition.startSelection(taskKey, bookId, sha256, page, strokes, aspect, chosenLanguage)
                            },
                            modifier = Modifier.testTag("pdf-recognize"),
                        ) { Text(stringResource(R.string.books_retry)) }
                    }
                }
            }
        },
    )
}
