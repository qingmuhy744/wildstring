package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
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

private val anonymousSpeaker = Regex("""(?i)\[?(?:(?:s|spk|speaker|说话人)[ _-]*)?\d+]?|[A-Z]|说书人|讲述人|旁白|演播者""")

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
                lines = response.segments?.toTranscriptLines { name ->
                    name.takeUnless(anonymousSpeaker::matches).orEmpty()
                }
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
        var showOriginal by remember(id, state.index) { mutableStateOf(false) }
        var refBookId by remember(id) { mutableStateOf<String?>(null) }
        var refMatch by remember(id, state.index, refBookId) { mutableStateOf<TranscriptReferenceMatch?>(null) }
        var refBooks by remember { mutableStateOf<List<BookSummary>>(emptyList()) }
        var pickRefBook by remember { mutableStateOf(false) }
        var pickedSpine by remember(refMatch) { mutableStateOf<Int?>(null) }
        var refText by remember(refMatch, pickedSpine) { mutableStateOf<List<BookBlock>?>(null) }

        LaunchedEffect(owner, id, state.index, refBookId) {
            refMatch = runCatching {
                vm.repository.api().audioTranscriptReference(id, state.index, refBookId, owner)
            }.getOrNull()
        }
        LaunchedEffect(refMatch, pickedSpine, showOriginal) {
            if (!showOriginal) return@LaunchedEffect
            val match = refMatch ?: return@LaunchedEffect
            val targetBook = match.referenceBookId ?: return@LaunchedEffect
            val spine = pickedSpine ?: match.range?.firstOrNull() ?: return@LaunchedEffect
            refText = runCatching { vm.repository.api().bookChapter(targetBook, spine).blocks }.getOrNull()
        }

        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(!showOriginal, { showOriginal = false }, { Text(stringResource(R.string.book_ref_transcript)) })
                FilterChip(showOriginal, { showOriginal = true }, { Text(stringResource(R.string.book_ref_original)) })
                Spacer(Modifier.weight(1f))
                TextButton({
                    pickRefBook = true
                    scope.launch {
                        refBooks = runCatching { vm.repository.api().books().items.filter { it.hasEbook && it.ebookSummary?.format != "pdf" } }
                            .getOrDefault(emptyList())
                    }
                }) { Text(stringResource(R.string.book_ref_pick)) }
            }
            if (!showOriginal) {
                TranscriptReader(segments, false, { position.value }, vm.bookPlayback::seekTo, state.activeChapter?.title.orEmpty()) {}
            } else {
                val match = refMatch
                if (match == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    if (match.status == "insufficient" || pickedSpine == null && match.range == null) {
                        Text(stringResource(R.string.book_ref_insufficient), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (match.chapters.isNotEmpty()) {
                        var chapterMenu by remember { mutableStateOf(false) }
                        Box {
                            TextButton({ chapterMenu = true }) {
                                val currentSpine = pickedSpine ?: match.range?.firstOrNull()
                                Text(match.chapters.firstOrNull { it.index == currentSpine }?.title ?: stringResource(R.string.book_ref_pick_chapter))
                            }
                            DropdownMenu(chapterMenu, { chapterMenu = false }) {
                                match.chapters.forEach { ch ->
                                    DropdownMenuItem(text = { Text(ch.title) }, onClick = { chapterMenu = false; pickedSpine = ch.index })
                                }
                            }
                        }
                    }
                    val blocks = refText
                    if (blocks != null) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            blocks.forEach { block ->
                                Text(block.text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    } else {
                        TranscriptReader(segments, false, { position.value }, vm.bookPlayback::seekTo, state.activeChapter?.title.orEmpty()) {}
                    }
                }
            }
        }
        if (pickRefBook) {
            AlertDialog(
                onDismissRequest = { pickRefBook = false },
                title = { Text(stringResource(R.string.book_ref_pick)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        refBooks.forEach { item ->
                            TextButton({ refBookId = item.id; pickRefBook = false; showOriginal = true }, Modifier.fillMaxWidth()) {
                                Text(item.title)
                            }
                        }
                    }
                },
                confirmButton = { TextButton({ pickRefBook = false }) { Text(stringResource(R.string.close)) } },
            )
        }
    }
}

@Composable
internal fun ListeningRecap(vm: MusicViewModel, id: String, state: BookPlaybackState, transcript: () -> Unit) {
    val locale = companionLocale()
    val models = LocalAssistantModels.current
    if (models.isEmpty()) return
    var model by remember(models.map { it.text("id") }) { mutableStateOf(models.first().text("id")) }
    val focus = LocalFocusManager.current
    var question by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var cutoff by remember(model) { mutableStateOf<Long?>(null) }
    var result by remember(model) { mutableStateOf<JsonObject?>(null) }
    var failure by remember(model) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val busy = cutoff != null && result == null && failure == null
    fun clear() {
        expanded = false
        cutoff = null
        result = null
        failure = null
    }
    LaunchedEffect(cutoff) {
        val ms = cutoff ?: return@LaunchedEffect
        vm.bookPlayback.positionMs.first { it < ms }
        clear()
    }
    LaunchedEffect(cutoff, attempt) {
        val ms = cutoff ?: return@LaunchedEffect
        try {
            val owner = RequestOwner(vm.repository.session.cacheScope())
            result = vm.repository.agentApi().audioRecap(id, jsonBody(
                "question" to question.trim(), "chapter_index" to state.index, "position_ms" to ms, "connection_id" to model, "locale" to locale,
            ), owner)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure = friendlyError(e) }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CompanionModel(model, !busy, R.string.book_listen_notice) {
            model = it
            question = ""
            clear()
        }
        OutlinedTextField(
            value = question,
            onValueChange = { if (it.length <= 500) { question = it; clear() } },
            label = { Text(stringResource(R.string.book_listen_question)) },
            enabled = !busy, maxLines = 3,
            modifier = Modifier.fillMaxWidth().testTag("book-recap-question"),
        )
        Button({
            focus.clearFocus()
            clear()
            cutoff = vm.bookPlayback.positionMs.value
            attempt++
        }, enabled = !state.loading && !busy, modifier = Modifier.testTag("book-recap-load")) {
            Text(stringResource(when {
                failure != null -> R.string.books_retry
                question.isNotBlank() -> R.string.book_ask_ai
                else -> R.string.book_listen_recent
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
                val summary = answer.text("summary")
                if (summary.isNotBlank()) {
                    Text(summary, style = MaterialTheme.typography.bodyLarge)
                    TextButton({ expanded = !expanded }, Modifier.testTag("book-recap-sources")) {
                        Text(stringResource(if (expanded) R.string.book_listen_hide else R.string.book_listen_sources, lines.size))
                    }
                } else Text(stringResource(R.string.book_listen_unverified))
                if (summary.isBlank() || expanded) lines.forEachIndexed { i, line ->
                    val chapter = line.number("chapter_index").toInt()
                    val start = line.number("start_ms")
                    HorizontalDivider()
                    TextButton({
                        val back = state.beforeAlignment ?: BookAudioPosition(state.index, vm.bookPlayback.positionMs.value)
                        vm.bookPlayback.selectChapter(chapter, state.playing, start, back)
                        transcript()
                    }, Modifier.fillMaxWidth().testTag("recap-line-$i"), enabled = state.canSeek) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                            Text(stringResource(R.string.book_source_at, chapter + 1, formatTime(start)),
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
