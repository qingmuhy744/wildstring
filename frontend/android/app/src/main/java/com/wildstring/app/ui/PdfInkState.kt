package com.wildstring.app.ui

import androidx.compose.runtime.*
import com.wildstring.app.R
import com.wildstring.app.data.PdfInk
import com.wildstring.app.data.PdfStroke
import kotlinx.coroutines.*
import retrofit2.HttpException

/** One page, one writer. Keep editing while a previous revision is on the wire. */
internal class PdfInkState(
    private val scope: CoroutineScope,
    private val save: suspend (PdfInk) -> Int,
) {
    var strokes by mutableStateOf(emptyList<PdfStroke>())
        private set
    private val undo = mutableStateListOf<List<PdfStroke>>()
    private val redo = mutableStateListOf<List<PdfStroke>>()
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
    private var version = 0
    private var timer: Job? = null
    private var sending = false
    private var afterSave: (() -> Unit)? = null

    fun load(ink: PdfInk) {
        ready = true
        strokes = ink.strokes
        version = ink.version
        undo.clear()
        redo.clear()
        dirty = false
        error = 0
        full = false
    }

    fun discard() {
        ready = false
        dirty = false
        error = 0
        full = false
    }

    fun edit(value: List<PdfStroke>) {
        if (value.size > 512 || value.sumOf { it.points.size } > 64000) {
            full = true
            return
        }
        if (undo.size == 32) undo.removeAt(0)
        undo.add(strokes)
        redo.clear()
        replace(value)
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
        strokes = value
        full = false
        dirty = true
        if (error == 0 && timer == null && !sending) timer = scope.launch {
            delay(1000)
            timer = null
            flush()
        }
    }

    fun flush(then: (() -> Unit)? = null) {
        if (!dirty) {
            then?.invoke()
            return
        }
        if (error != 0) return
        if (then != null) afterSave = then
        if (sending) return
        timer?.cancel()
        timer = null
        sending = true
        scope.launch {
            try {
                do {
                    val snapshot = strokes
                    version = save(PdfInk(version, snapshot))
                    dirty = strokes !== snapshot
                } while (dirty)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (e is HttpException && e.code() == 409) R.string.pdf_conflict else R.string.pdf_unsaved
            } finally {
                sending = false
                val action = afterSave
                afterSave = null
                if (!dirty) action?.invoke()
            }
        }
    }

    fun retry() {
        error = 0
        flush()
    }
}
