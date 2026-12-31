package com.wildstring.app.ui

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.wildstring.app.R
import com.wildstring.app.data.PdfInk
import com.wildstring.app.data.PdfInkNote
import com.wildstring.app.data.PdfStroke
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.jsonBody
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class StoredPageNote(
    val page: Int,
    val language: String,
    val inkVersion: Int,
    val recognizedText: String = "",
    val manualText: String? = null,
    val bboxes: List<List<Float>>? = null,
    val updatedAt: Long = 0L,
) {
    val effectiveText: String get() = manualText ?: recognizedText
    val edited: Boolean get() = manualText != null
}

internal fun MutableMap<Int, StoredPageNote>.mergeRemoteNotes(notes: List<PdfInkNote>) {
    for (note in notes) {
        val existing = this[note.page]
        if (existing != null && existing.inkVersion > note.inkVersion) continue
        this[note.page] = StoredPageNote(
            page = note.page,
            language = note.language,
            inkVersion = note.inkVersion,
            recognizedText = note.recognizedText,
            manualText = note.manualText,
            bboxes = note.bboxes,
        )
    }
}

/** Persistent per-account, per-book, per-edition local note store outside cacheDir so cache clears preserve notes. */
internal class NoteIndex(private val directory: File?) {
    private val gson = Gson()

    private fun fileFor(page: Int) = AtomicFile(File(directory, "page-$page.json"))

    fun readPageSync(page: Int): StoredPageNote? {
        val dir = directory ?: return null
        if (!dir.isDirectory) return null
        val file = fileFor(page)
        if (!file.baseFile.exists()) return null
        return try {
            file.openRead().bufferedReader().use {
                gson.fromJson(it.readText(), StoredPageNote::class.java)
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun readAll(): Map<Int, StoredPageNote> = withContext(Dispatchers.IO) {
        val dir = directory ?: return@withContext emptyMap()
        if (!dir.isDirectory) return@withContext emptyMap()
        buildMap {
            dir.listFiles { f -> f.name.startsWith("page-") && f.extension == "json" }.orEmpty().forEach { f ->
                try {
                    val note = AtomicFile(f).openRead().bufferedReader().use {
                        gson.fromJson(it.readText(), StoredPageNote::class.java)
                    }
                    if (note != null) put(note.page, note)
                } catch (_: Exception) { /* Ignore unreadable entry so rebuild succeeds. */ }
            }
        }
    }

    suspend fun readMatching(notes: List<NotePage>, language: String): Map<Int, StoredPageNote> =
        withContext(Dispatchers.IO) {
            val all = readAll()
            buildMap {
                for (note in notes) {
                    val stored = all[note.page] ?: continue
                    if (note.version != null && stored.inkVersion == note.version &&
                        (stored.edited || stored.language == language)
                    ) {
                        put(note.page, stored)
                    }
                }
            }
        }

    suspend fun putRecognized(
        page: Int,
        version: Int,
        language: String,
        text: String,
        bboxes: List<List<Float>>?,
    ): StoredPageNote? = withContext(Dispatchers.IO) {
        val existing = readPageSync(page)
        // Never overwrite a newer revision or a user's manual correction.
        if (existing != null && existing.inkVersion > version) return@withContext existing
        val updated = StoredPageNote(
            page = page,
            language = language,
            inkVersion = version,
            recognizedText = text,
            manualText = existing?.manualText,
            bboxes = bboxes ?: existing?.bboxes,
            updatedAt = System.currentTimeMillis(),
        )
        writeAtomic(page, updated)
        updated
    }

    suspend fun putManual(
        page: Int,
        version: Int,
        language: String,
        manualText: String?,
        bboxes: List<List<Float>>? = null,
    ): StoredPageNote? = withContext(Dispatchers.IO) {
        val existing = readPageSync(page)
        val updated = StoredPageNote(
            page = page,
            language = language,
            inkVersion = maxOf(version, existing?.inkVersion ?: 0),
            recognizedText = existing?.recognizedText.orEmpty(),
            manualText = manualText,
            bboxes = bboxes ?: existing?.bboxes,
            updatedAt = System.currentTimeMillis(),
        )
        writeAtomic(page, updated)
        updated
    }

    suspend fun delete(page: Int) = withContext(Dispatchers.IO) {
        if (directory == null) return@withContext
        val file = fileFor(page)
        if (!file.baseFile.exists()) return@withContext
        file.delete()
        mutableChanges.update { it + 1 }
    }

    private fun writeAtomic(page: Int, note: StoredPageNote) {
        val dir = directory ?: return
        dir.mkdirs()
        val file = fileFor(page)
        val out = file.startWrite()
        try {
            out.write(gson.toJson(note).toByteArray())
            file.finishWrite(out)
        } catch (e: IOException) {
            file.failWrite(out)
            throw e
        }
        mutableChanges.update { it + 1 }
    }

    companion object {
        private val mutableChanges = MutableStateFlow(0L)
        val changes: StateFlow<Long> = mutableChanges.asStateFlow()

        fun directoryFor(context: Context, profile: String?, bookId: String, sha256: String): File? {
            if (profile.isNullOrBlank()) return null
            val key = java.util.UUID.nameUUIDFromBytes("$bookId/$sha256".toByteArray()).toString()
            return File(context.noBackupFilesDir, "pdf-notes/$profile/$key")
        }

        fun bookMetaFile(dir: File) = File(dir, "book-meta.json")

        fun writeBookMeta(dir: File, bookId: String, title: String, sha256: String) {
            dir.mkdirs()
            val payload = Gson().toJson(mapOf("bookId" to bookId, "title" to title, "sha256" to sha256))
            bookMetaFile(dir).writeText(payload)
        }

        /** Search local-only notes on this device across all books for the active profile. */
        suspend fun searchLocalAllBooks(
            context: Context,
            profile: String?,
            query: String,
        ): List<LocalNoteHit> = withContext(Dispatchers.IO) {
            if (profile.isNullOrBlank()) return@withContext emptyList()
            val root = File(context.noBackupFilesDir, "pdf-notes/$profile")
            if (!root.isDirectory) return@withContext emptyList()
            val term = query.trim()
            if (term.isEmpty()) return@withContext emptyList()
            val gson = Gson()
            val hits = mutableListOf<LocalNoteHit>()
            root.listFiles()?.filter { it.isDirectory }?.forEach { bookDir ->
                val metaFile = bookMetaFile(bookDir)
                if (!metaFile.isFile) return@forEach
                val meta = try {
                    @Suppress("UNCHECKED_CAST")
                    gson.fromJson(metaFile.readText(), Map::class.java) as Map<String, String>
                } catch (_: Exception) { return@forEach }
                val bookId = meta["bookId"] ?: return@forEach
                val title = meta["title"] ?: return@forEach
                val sha = meta["sha256"] ?: return@forEach
                bookDir.listFiles { f -> f.name.startsWith("page-") && f.extension == "json" }.orEmpty().forEach { f ->
                    val note = try {
                        AtomicFile(f).openRead().bufferedReader().use {
                            gson.fromJson(it.readText(), StoredPageNote::class.java)
                        }
                    } catch (_: Exception) { null } ?: return@forEach
                    val text = note.effectiveText
                    if (text.contains(term, ignoreCase = true)) {
                        hits.add(
                            LocalNoteHit(
                                bookId = bookId,
                                bookTitle = title,
                                sha256 = sha,
                                page = note.page,
                                inkVersion = note.inkVersion,
                                edited = note.edited,
                                excerpt = text,
                                bboxes = note.bboxes,
                                updatedAt = note.updatedAt,
                            )
                        )
                    }
                }
            }
            hits.sortedByDescending { it.updatedAt }
        }
    }
}

internal data class LocalNoteHit(
    val bookId: String,
    val bookTitle: String,
    val sha256: String,
    val page: Int,
    val inkVersion: Int,
    val edited: Boolean,
    val excerpt: String,
    val bboxes: List<List<Float>>?,
    val updatedAt: Long,
)

internal enum class RecognitionPhase { Idle, Running, Completed, Failed }

internal data class SelectionTaskState(
    val key: String? = null,
    val bookId: String? = null,
    val sha256: String? = null,
    val page: Int = 0,
    val language: String = "zh-Hans",
    val phase: RecognitionPhase = RecognitionPhase.Idle,
    val text: String = "",
    val bboxes: List<List<Float>> = emptyList(),
    val error: String? = null,
    val collapsed: Boolean = false,
)

internal data class BookRecognitionTaskState(
    val bookId: String? = null,
    val sha256: String? = null,
    val language: String = "zh-Hans",
    val phase: RecognitionPhase = RecognitionPhase.Idle,
    val processed: Int = 0,
    val total: Int = 0,
    val failedPages: Int = 0,
    val collapsed: Boolean = false,
)

internal sealed interface RecognitionCompletionEvent {
    data class SelectionDone(val task: SelectionTaskState) : RecognitionCompletionEvent
    data class BookDone(val task: BookRecognitionTaskState) : RecognitionCompletionEvent
}

/** The index directory already identifies the account, book and PDF edition. */
internal class IdleInkPages(private val scope: CoroutineScope, private val idleMillis: Long = 1800L) {
    private val jobs = java.util.concurrent.ConcurrentHashMap<Pair<File, Int>, Job>()

    fun schedule(directory: File, page: Int, ink: PdfInk, enabled: Boolean, recognize: suspend () -> Unit) {
        val key = directory to page
        jobs.remove(key)?.cancel()
        val job = scope.launch {
            if (ink.strokes.isEmpty()) {
                NoteIndex(directory).delete(page)
            } else if (enabled && ink.strokes.any { it.tool == "pen" }) {
                delay(idleMillis)
                recognize()
            }
        }
        jobs[key] = job
        job.invokeOnCompletion { jobs.remove(key, job) }
    }

    fun cancelAll() {
        val active = jobs.values.toList()
        jobs.clear()
        active.forEach { it.cancel() }
    }
}

/** App-scoped coordinator decoupling handwriting recognition tasks from dialog lifecycles. */
internal class InkRecognitionCoordinator(
    private val scope: CoroutineScope,
    private val context: Context,
    private val repository: Repository,
    private val models: HandwritingModelManager,
    private val notify: (String) -> Unit,
) {
    private val _selectionTask = MutableStateFlow(SelectionTaskState())
    val selectionTask: StateFlow<SelectionTaskState> = _selectionTask.asStateFlow()

    private val _bookTask = MutableStateFlow(BookRecognitionTaskState())
    val bookTask: StateFlow<BookRecognitionTaskState> = _bookTask.asStateFlow()

    private val _events = MutableSharedFlow<RecognitionCompletionEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<RecognitionCompletionEvent> = _events.asSharedFlow()

    private var selectionJob: Job? = null
    private var bookJob: Job? = null
    private val idlePages = IdleInkPages(scope)

    val isBusy: Boolean
        get() = _selectionTask.value.phase == RecognitionPhase.Running ||
            _bookTask.value.phase == RecognitionPhase.Running

    // The editor may leave composition as soon as the user taps Done.
    fun saveCorrection(
        bookId: String,
        bookTitle: String,
        sha256: String,
        page: Int,
        version: Int,
        language: String,
        text: String,
        boxes: List<List<Float>>? = null,
        onSaved: (StoredPageNote) -> Unit = {},
    ) {
        val owner = RequestOwner(repository.session.cacheScope())
        val dir = NoteIndex.directoryFor(context, repository.session.storageScope(), bookId, sha256)
        scope.launch {
            val saved = try {
                dir?.let {
                    withContext(Dispatchers.IO) { NoteIndex.writeBookMeta(it, bookId, bookTitle, sha256) }
                    NoteIndex(it).putManual(page, version, language, text, boxes)
                }
            } catch (_: IOException) {
                notify(context.getString(R.string.pdf_draft_failed))
                null
            }
            try {
                repository.api().savePdfInkNote(
                    bookId, sha256, page,
                    jsonBody("ink_version" to version, "language" to language, "mode" to "manual", "text" to text),
                    owner,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (owner.profile == repository.session.cacheScope()) notify(friendlyError(e))
            }
            // Search reloads remote notes, so wait for the write before asking it to refresh.
            if (saved != null && owner.profile == repository.session.cacheScope()) onSaved(saved)
        }
    }

    fun startSelection(
        key: String,
        bookId: String,
        sha256: String,
        page: Int,
        strokes: List<PdfStroke>,
        aspect: Float,
        language: String,
    ) {
        val current = _selectionTask.value
        if (current.phase == RecognitionPhase.Running && current.key == key && current.language == language) {
            _selectionTask.value = current.copy(collapsed = false)
            return
        }
        selectionJob?.cancel()
        _selectionTask.value = SelectionTaskState(
            key = key,
            bookId = bookId,
            sha256 = sha256,
            page = page,
            language = language,
            phase = RecognitionPhase.Running,
            collapsed = false,
        )
        selectionJob = scope.launch {
            try {
                InkRecognition(language).use { engine ->
                    if (!engine.available()) {
                        models.refresh(language)
                        _selectionTask.value = _selectionTask.value.copy(
                            phase = RecognitionPhase.Failed,
                            error = "model_missing",
                        )
                        return@launch
                    }
                    val (text, boxes) = engine.recognize(strokes, aspect)
                    val done = _selectionTask.value.copy(
                        phase = RecognitionPhase.Completed,
                        text = text,
                        bboxes = boxes,
                        error = null,
                    )
                    _selectionTask.value = done
                    if (done.collapsed) _events.tryEmit(RecognitionCompletionEvent.SelectionDone(done))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: InkRecognition.ModelUnavailable) {
                models.refresh(e.language)
                _selectionTask.value = _selectionTask.value.copy(
                    phase = RecognitionPhase.Failed,
                    error = "model_missing",
                )
            } catch (e: Exception) {
                _selectionTask.value = _selectionTask.value.copy(
                    phase = RecognitionPhase.Failed,
                    error = e.localizedMessage ?: "error",
                )
            }
        }
    }

    fun collapseSelection() {
        _selectionTask.value = _selectionTask.value.copy(collapsed = true)
    }

    fun cancelSelection() {
        selectionJob?.cancel()
        selectionJob = null
        _selectionTask.value = SelectionTaskState()
    }

    fun resetSelection() {
        if (_selectionTask.value.phase != RecognitionPhase.Running) {
            _selectionTask.value = SelectionTaskState()
        }
    }

    fun startBook(
        bookId: String,
        bookTitle: String,
        sha256: String,
        notes: List<NotePage>,
        pages: PdfPages,
        currentInk: PdfInkState?,
        currentPage: Int,
        fallbackAspect: Float,
        language: String,
        owner: RequestOwner,
        onPageUpdated: (Int, StoredPageNote) -> Unit = { _, _ -> },
    ) {
        if (bookJob?.isActive == true && _bookTask.value.bookId == bookId && _bookTask.value.language == language) {
            _bookTask.value = _bookTask.value.copy(collapsed = false)
            return
        }
        bookJob?.cancel()
        val profile = repository.session.storageScope()
        val dir = NoteIndex.directoryFor(context, profile, bookId, sha256)
        if (dir != null) NoteIndex.writeBookMeta(dir, bookId, bookTitle, sha256)
        val index = NoteIndex(dir)
        _bookTask.value = BookRecognitionTaskState(
            bookId = bookId,
            sha256 = sha256,
            language = language,
            phase = RecognitionPhase.Running,
            processed = 0,
            total = notes.size,
            collapsed = false,
        )
        bookJob = scope.launch {
            var failed = 0
            try {
                val syncEnabled = runCatching {
                    repository.api().bookNoteSettings(owner).syncRecognizedNotes
                }.getOrDefault(false)
                InkRecognition(language).use { engine ->
                    if (!engine.available()) {
                        models.refresh(language)
                        _bookTask.value = _bookTask.value.copy(
                            phase = RecognitionPhase.Failed,
                            failedPages = notes.size,
                        )
                        return@launch
                    }
                    notes.forEachIndexed { idx, note ->
                        try {
                            val strokes = note.read(pages, currentInk.takeIf { note.page == currentPage })
                            val ratio = pages.aspect(note.page, fallbackAspect)
                            val (text, boxes) = engine.recognize(strokes, ratio)
                            val version = note.version
                            if (version != null) {
                                val saved = index.putRecognized(note.page, version, language, text, boxes)
                                if (saved != null) onPageUpdated(note.page, saved)
                                if (syncEnabled) {
                                    runCatching {
                                        val body = jsonBody(
                                            "ink_version" to version,
                                            "language" to language,
                                            "mode" to "auto",
                                            "text" to text,
                                            "bboxes" to boxes.toJsonArrayOrNull(),
                                        )
                                        repository.api().savePdfInkNote(bookId, sha256, note.page, body, owner)
                                    }
                                }
                            } else {
                                onPageUpdated(
                                    note.page,
                                    StoredPageNote(note.page, language, 0, recognizedText = text, bboxes = boxes),
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            failed++
                        }
                        _bookTask.value = _bookTask.value.copy(processed = idx + 1, failedPages = failed)
                    }
                }
                val done = _bookTask.value.copy(
                    phase = RecognitionPhase.Completed,
                    failedPages = failed,
                )
                _bookTask.value = done
                if (done.collapsed) _events.tryEmit(RecognitionCompletionEvent.BookDone(done))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _bookTask.value = _bookTask.value.copy(phase = RecognitionPhase.Failed, failedPages = failed + 1)
            }
        }
    }

    /** Idle incremental recognition for one page when the language pack is ALREADY downloaded. Never downloads. */
    fun scheduleIdlePageRecognition(
        bookId: String,
        bookTitle: String,
        sha256: String,
        page: Int,
        ink: PdfInk,
        aspect: Float,
        enabled: Boolean,
        owner: RequestOwner,
    ) {
        val dir = repository.session.withStorageScope(owner.profile) {
            NoteIndex.directoryFor(context, it, bookId, sha256)
        } ?: return
        idlePages.schedule(dir, page, ink, enabled) {
            val language = "zh-Hans"
            try {
                InkRecognition(language).use { engine ->
                    if (!engine.available()) return@schedule
                    val (text, boxes) = engine.recognize(ink.strokes, aspect)
                    withContext(Dispatchers.IO) { NoteIndex.writeBookMeta(dir, bookId, bookTitle, sha256) }
                    val saved = NoteIndex(dir).putRecognized(page, ink.version, language, text, boxes)
                    if (saved?.inkVersion != ink.version) return@schedule
                    val syncEnabled = runCatching {
                        repository.api().bookNoteSettings(owner).syncRecognizedNotes
                    }.getOrDefault(false)
                    if (syncEnabled) {
                        runCatching {
                            val body = jsonBody(
                                "ink_version" to ink.version,
                                "language" to language,
                                "mode" to "auto",
                                "text" to text,
                                "bboxes" to boxes.toJsonArrayOrNull(),
                            )
                            repository.api().savePdfInkNote(bookId, sha256, page, body, owner)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { /* Silent background task; manual retry remains available. */ }
        }
    }

    fun collapseBook() {
        _bookTask.value = _bookTask.value.copy(collapsed = true)
    }

    fun cancelBook() {
        bookJob?.cancel()
        bookJob = null
        _bookTask.value = BookRecognitionTaskState()
    }

    fun changeOwner() {
        selectionJob?.cancel()
        bookJob?.cancel()
        idlePages.cancelAll()
        _selectionTask.value = SelectionTaskState()
        _bookTask.value = BookRecognitionTaskState()
    }
}

private fun List<List<Float>>.toJsonArrayOrNull(): JsonArray? {
    if (isEmpty()) return null
    return JsonArray().apply {
        this@toJsonArrayOrNull.forEach { rect ->
            add(JsonArray().apply { rect.forEach(::add) })
        }
    }
}
