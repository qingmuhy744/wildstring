package com.wildstring.app.ui

import android.content.Context
import android.util.AtomicFile
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import com.google.gson.Gson
import com.wildstring.app.R
import com.wildstring.app.data.PdfInk
import com.wildstring.app.data.PdfStroke
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import retrofit2.HttpException

/** One page, one writer. Keep editing while a previous revision is on the wire. */
internal class PdfInkState(
    private val scope: CoroutineScope,
    private val checkpoint: suspend (PdfInk?) -> Unit,
    private val pointCounter: (PdfStroke) -> Int = { 1 },
    private val save: suspend (PdfInk) -> Int,
) {
    var strokes by mutableStateOf(emptyList<PdfStroke>())
        private set
    private val undo = mutableStateListOf<List<PdfStroke>>()
    private val redo = mutableStateListOf<List<PdfStroke>>()
    var selection by mutableStateOf<InkSelection?>(null)
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()
    var error by mutableIntStateOf(0)
        private set
    var full by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set
    var dirty by mutableStateOf(false)
        private set
    var version = 0
        private set
    var onSaved: ((PdfInk) -> Unit)? = null
    private var timer: Job? = null
    private var sending = false
    private var afterSave: (() -> Unit)? = null
    private var writing = false
    private var durable: List<PdfStroke>? = null
    private var urgent = false

    fun load(ink: PdfInk) {
        selection = null
        ready = true
        strokes = ink.strokes
        version = ink.version
        undo.clear()
        redo.clear()
        dirty = false
        error = 0
        full = false
    }

    fun recover(value: PdfInk) {
        load(value)
        durable = value.strokes
        dirty = true
        flush()
    }

    fun discard() {
        timer?.cancel()
        timer = null
        ready = false
        dirty = false
        error = 0
        full = false
    }

    fun edit(value: List<PdfStroke>) {
        if (value.size > 512 || value.sumOf(pointCounter) > 64000) {
            full = true
            return
        }
        if (undo.size == 32) undo.removeAt(0)
        undo.add(strokes)
        redo.clear()
        replace(value)
    }

    fun shift(delta: Offset, aspect: Float, duplicate: Boolean = false) {
        val group = selection ?: return
        val groups = strokes.map { InkCodec.samples(it, aspect) }
        val shifted = group.translateSamples(groups, delta)
        val before = strokes.size
        val next = if (duplicate) {
            strokes + group.indices.sorted().map { idx ->
                val src = strokes[idx]
                InkCodec.strokeFromSamples(
                    src.tool, src.family, src.color, src.size, src.opacity,
                    checkNotNull(shifted[idx]), aspect, src.epsilon,
                )
            }
        } else {
            strokes.mapIndexed { idx, src ->
                val moved = shifted[idx] ?: return@mapIndexed src
                InkCodec.strokeFromSamples(
                    src.tool, src.family, src.color, src.size, src.opacity,
                    moved, aspect, src.epsilon,
                )
            }
        }
        edit(next)
        if (!full) {
            val nextGroups = next.map { InkCodec.samples(it, aspect) }
            selection = InkSelection(
                if (duplicate) (before until next.size).toSet() else group.indices,
                nextGroups,
            )
        }
    }

    fun undo() {
        if (!canUndo) return
        redo.add(strokes)
        replace(undo.removeAt(undo.lastIndex))
    }

    fun redo() {
        if (!canRedo) return
        undo.add(strokes)
        replace(redo.removeAt(redo.lastIndex))
    }

    private fun replace(value: List<PdfStroke>) {
        selection = null
        strokes = value
        full = false
        dirty = true
        persist()
        if (error == 0 && timer == null && !sending) timer = scope.launch {
            delay(1000)
            timer = null
            flush()
        }
    }

    private fun persist() {
        if (writing) return
        writing = true
        scope.launch {
            try {
                do {
                    val pending = if (dirty) PdfInk(version, strokes, "google_ink_v1") else null
                    checkpoint(pending)
                    durable = pending?.strokes
                } while (if (dirty) durable !== strokes || pending?.version != version else pending != null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                error = R.string.pdf_draft_failed
                afterSave = null
                return@launch
            } finally { writing = false }
            if (urgent) flush()
        }
    }

    fun flush(then: (() -> Unit)? = null) {
        if (then != null) afterSave = then
        if (dirty && durable !== strokes) {
            urgent = true
            persist()
            return
        }
        urgent = false
        val action = afterSave
        afterSave = null
        action?.invoke()
        if (!dirty || sending || error != 0) return
        timer?.cancel()
        timer = null
        sending = true
        scope.launch {
            val snapshot = PdfInk(version, strokes)
            try {
                version = save(snapshot)
                dirty = strokes !== snapshot.strokes
                durable = null
                urgent = dirty
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (e is HttpException && e.code() == 409) R.string.pdf_conflict else R.string.pdf_pending
            } finally {
                sending = false
            }
            if (error == 0) {
                persist()
                if (!dirty) onSaved?.invoke(snapshot.copy(version = version))
            }
        }
    }

    fun retry() {
        error = 0
        flush()
    }
}

/** Drafts live outside the cache. Only pending google_ink_v1 pages survive the reader that created them. */
internal class PdfDrafts(private val scope: CoroutineScope, private val repository: Repository, context: Context) {
    private val root = File(context.noBackupFilesDir, "pdf-drafts")
    private val gson = Gson()
    private val active = mutableStateMapOf<File, PdfInkState>()

    private fun folder(id: String, sha: String): File {
        val key = java.util.UUID.nameUUIDFromBytes("$id/$sha".toByteArray())
        return File(root, "${repository.session.storageScope()}/$key")
    }

    fun page(id: String, sha: String, index: Int, owner: RequestOwner): PdfInkState {
        val file = File(folder(id, sha), "$index.json")
        val path = "api/v1/books/$id/ebook/pdf/$sha/$index/ink"
        lateinit var state: PdfInkState
        state = active[file] ?: PdfInkState(
            scope = scope,
            checkpoint = { value ->
                if (value != null) active[file] = state
                withContext(Dispatchers.IO) {
                    val draft = AtomicFile(file)
                    if (value == null) draft.delete()
                    else {
                        val out = draft.startWrite()
                        try {
                            out.write(gson.toJson(value).toByteArray())
                            draft.finishWrite(out)
                        } catch (e: IOException) {
                            draft.failWrite(out)
                            throw e
                        }
                    }
                }
                if (value == null && !state.dirty) active.remove(file)
            },
            pointCounter = InkCodec::pointCount,
        ) { value ->
            try {
                repository.api().savePdfInk(path, value, owner).get("version").asInt
            } catch (e: HttpException) {
                if (e.code() != 409) throw e
                val latest = repository.api().pdfInk(path, owner)
                if (latest.strokes != value.strokes) throw e
                latest.version
            }
        }
        return state
    }

    suspend fun recover(id: String, sha: String, owner: RequestOwner) {
        val files = withContext(Dispatchers.IO) { folder(id, sha).listFiles().orEmpty() }
        for (file in files) {
            if (file.extension != "json" || active.containsKey(file)) continue
            val value = withContext(Dispatchers.IO) {
                try {
                    gson.fromJson(AtomicFile(file).readFully().decodeToString(), PdfInk::class.java)
                } catch (_: Exception) {
                    null
                }
            }
            // Discard incompatible pre-release legacy JSON drafts cleanly as authorized.
            if (value == null || value.format != "google_ink_v1" || value.strokes.any { it.inputs.isNullOrBlank() }) {
                withContext(Dispatchers.IO) { AtomicFile(file).delete() }
                continue
            }
            val state = page(id, sha, file.nameWithoutExtension.toInt(), owner)
            active[file] = state
            state.recover(value)
        }
    }

    suspend fun discard(id: String, sha: String, index: Int) {
        val file = File(folder(id, sha), "$index.json")
        withContext(Dispatchers.IO) { AtomicFile(file).delete() }
        active.remove(file)?.discard()
    }

    fun status(id: String, sha: String): List<Pair<Int, PdfInkState>> {
        val parent = folder(id, sha)
        return active.filterKeys { it.parentFile == parent }.map { it.key.nameWithoutExtension.toInt() to it.value }
    }

    fun changeOwner() { active.clear() }
}
