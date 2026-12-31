package com.wildstring.app.ui

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.wildstring.app.data.BookChapterHistory
import com.wildstring.app.data.ChapterVisit
import com.wildstring.app.data.RequestOwner
import java.io.IOException
import kotlinx.coroutines.flow.*
import retrofit2.HttpException

internal class ChapterVisits(val entries: Map<Int, ChapterVisit>, val incompleteHistory: Boolean = false)

@Composable
internal fun rememberChapterVisits(vm: MusicViewModel, id: String, audio: Boolean): ChapterVisits? {
    val repository = vm.repository
    val profile = repository.session.cacheScope()
    val shelf = vm.shelf.takeIf { it.owner == profile }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var history by remember(profile, id) { mutableStateOf(shelf?.chapterHistories?.get(id)) }
    LaunchedEffect(lifecycle, profile, id) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Refresh after a confirmed chapter change, never on every playback tick.
            repository.bookProgressSaved
                .filter { it.profile == profile && it.bookId == id }
                .map { Triple(it.kind, it.checkpoint.spine, it.checkpoint.chapter) }
                .distinctUntilChanged()
                .map { Unit }
                .onStart { emit(Unit) }
                .collect {
                    try {
                        val fresh = repository.api().bookChapterProgress(id, RequestOwner(profile))
                        shelf?.chapterHistories?.put(id, fresh)
                        history = fresh
                    } catch (_: IOException) {
                        if (history == null) history = null
                    } catch (_: HttpException) {
                        // Older servers have no history endpoint. Keep the ordinary directory usable.
                        if (history == null) history = null
                    }
                }
        }
    }
    return remember(history, audio) {
        val response = history ?: return@remember null
        val incomplete = response.incomplete ?: return@remember null
        val entries = if (audio) response.listening else response.reading
        entries?.let { ChapterVisits(it, (if (audio) "listening" else "reading") in incomplete) }
    }
}
