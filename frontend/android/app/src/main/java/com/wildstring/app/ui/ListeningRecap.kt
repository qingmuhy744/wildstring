package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun ChapterTranscript(vm: MusicViewModel, id: String, state: BookPlaybackState) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    var data by remember { mutableStateOf<BookTranscript?>(null) }
    var lines by remember { mutableStateOf<List<TranscriptSegment>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var submitting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(owner, id, state.index, reload) {
        val api = vm.repository.api()
        error = null
        try {
            while (true) {
                val response = api.audioTranscript(id, state.index, owner)
                data = response
                lines = response.segments?.toTranscriptLines()
                if (response.job?.status !in listOf("running", "queued")) break
                delay(5000)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = friendlyError(e); lines = null }
    }
    val current = data
    if (error != null) {
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
        TextButton({ reload++ }) { Text(stringResource(R.string.books_retry)) }
        return
    }
    if (current == null || submitting) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val status = current.job?.status
    if (status == "queued" || status == "running") {
        Text(stringResource(if (status == "queued") R.string.pod_transcript_queued else R.string.book_transcribing))
    } else if (lines == null) {
        Text(stringResource(when {
            current.remote -> R.string.book_remote
            !current.canTranscribe -> R.string.book_read_only
            !current.configured -> R.string.book_no_worker
            status == "failed" -> R.string.book_generate_failed
            else -> R.string.book_empty
        }))
        if (current.canTranscribe && current.configured && !current.remote) {
            TextButton({
                submitting = true
                scope.launch {
                    try {
                        val chapters = JsonArray().apply { add(state.index) }
                        vm.repository.api().transcribeChapter(id, jsonBody("chapters" to chapters), owner)
                        data = null
                        reload++
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = friendlyError(e) }
                    finally { submitting = false }
                }
            }) { Text(stringResource(R.string.pod_transcript_generate)) }
        }
    }
    lines?.let { segments ->
        val position = vm.bookPlayback.positionMs.collectAsStateWithLifecycle()
        TranscriptReader(segments, false, { position.value }, vm.bookPlayback::seekTo) {}
    }
}

@Composable
internal fun ListeningRecap(vm: MusicViewModel, id: String, state: BookPlaybackState, transcript: () -> Unit) {
    val locale = companionLocale()
    var model by remember { mutableStateOf("local") }
    var cutoff by remember { mutableStateOf<Long?>(null) }
    var result by remember { mutableStateOf<JsonObject?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val busy = cutoff != null && result == null && failure == null
    fun clear() {
        cutoff = null
        result = null
        failure = null
    }
    LaunchedEffect(cutoff) {
        val ms = cutoff ?: return@LaunchedEffect
        vm.bookPlayback.positionMs.first { it < ms }
        clear()
    }
    LaunchedEffect(cutoff, model, attempt) {
        val ms = cutoff ?: return@LaunchedEffect
        try {
            val owner = RequestOwner(vm.repository.session.cacheScope())
            result = vm.repository.agentApi().audioRecap(id, jsonBody(
                "chapter_index" to state.index, "position_ms" to ms, "connection_id" to model, "locale" to locale,
            ), owner)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure = friendlyError(e) }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CompanionModel(vm, model, !busy) { model = it; clear() }
        Button({
            clear()
            cutoff = vm.bookPlayback.positionMs.value
            attempt++
        }, enabled = !state.loading && !busy, modifier = Modifier.testTag("book-recap-load")) {
            Text(stringResource(when {
                failure != null -> R.string.books_retry
                result != null -> R.string.book_reset_recap
                else -> R.string.book_recall_here
            }))
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        result?.let { answer ->
            val lines = answer.objects("passages")
            if (lines.isEmpty()) {
                Text(stringResource(R.string.book_recap_empty))
                TextButton(transcript) { Text(stringResource(R.string.pod_player_tab_transcript)) }
            } else {
                Text(stringResource(R.string.book_until, state.index + 1, formatTime(cutoff ?: 0)),
                    style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"))
                answer.text("summary").takeIf { it.isNotBlank() }?.let { Text(it) }
                lines.forEachIndexed { i, line ->
                    val chapter = line.number("chapter_index").toInt()
                    val start = line.number("start_ms")
                    HorizontalDivider()
                    TextButton({
                        val back = state.beforeAlignment ?: BookAudioPosition(state.index, vm.bookPlayback.positionMs.value)
                        vm.bookPlayback.selectChapter(chapter, state.playing, start, back)
                        transcript()
                    }, Modifier.fillMaxWidth().testTag("recap-line-$i"), enabled = state.canSeek) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                            Text(stringResource(R.string.book_source_at, i + 1, chapter + 1, formatTime(start)),
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
                            Text(line.text("text"), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
    }
}
