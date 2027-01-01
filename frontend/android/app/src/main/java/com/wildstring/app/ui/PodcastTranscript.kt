package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.rememberDelayedLoading
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonParseException
import com.wildstring.app.R
import com.wildstring.app.data.*
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun EpisodeTranscriptResponse.transcriptionAction(): Int? = when {
    !canTranscribe -> null
    status == "queued" -> R.string.pod_speech_queued
    status == "running" -> R.string.pod_speech_running
    transcriptionAvailable && status in listOf("none", "failed") -> R.string.pod_speech_start
    else -> null
}

internal class EpisodeTranscription {
    var remote by mutableStateOf<EpisodeTranscriptResponse?>(null)
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    var reload by mutableIntStateOf(0)
    lateinit var change: () -> Unit
}

@Composable
internal fun rememberTranscription(vm: MusicViewModel, owner: String?, id: String?, visible: Boolean): EpisodeTranscription {
    val state = remember(owner, id) { EpisodeTranscription() }
    val scope = rememberCoroutineScope()
    val denied = stringResource(R.string.pod_speech_forbidden)
    val failed = stringResource(R.string.pod_transcript_load_failed)
    fun unavailable(e: Exception): Boolean {
        if (e !is retrofit2.HttpException || e.code() !in listOf(403, 404)) return false
        state.remote = null
        state.error = denied
        return true
    }
    LaunchedEffect(owner, id, state.reload, visible, state.busy) {
        if (!visible || owner == null || id == null || state.busy) return@LaunchedEffect
        // A denied write must not immediately re-enable its menu via a fresh read.
        if (state.remote == null && state.error != null) return@LaunchedEffect
        do {
            try {
                state.remote = vm.repository.podcastTranscript(id)
                state.error = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (unavailable(e)) break
                state.error = failed
            }
            if (state.remote?.status !in listOf("queued", "running")) break
            delay(5_000L)
        } while (true)
    }
    state.change = change@{
        val remote = state.remote ?: return@change
        if (state.busy || id == null || remote.transcriptionAction() == null) return@change
        val cancel = remote.status == "running" || remote.status == "queued"
        state.busy = true
        state.error = null
        scope.launch {
            try {
                state.remote = if (cancel) vm.repository.cancelPodcastTranscription(id)
                    else vm.repository.startPodcastTranscription(id, force = remote.status == "failed")
                vm.notify(com.wildstring.app.AppLanguage.string(
                    if (cancel) R.string.pod_speech_cancelled else R.string.pod_transcript_queued))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!unavailable(e)) state.error = friendlyError(e)
                vm.notify(state.error.orEmpty())
            } finally { state.busy = false }
        }
    }
    return state
}

@Composable
internal fun TranscribeMenuItem(state: EpisodeTranscription, dismiss: () -> Unit) {
    val label = state.remote?.transcriptionAction() ?: return
    DropdownMenuItem(text = { Text(stringResource(label)) },
        modifier = Modifier.heightIn(min = 48.dp).testTag("episode-transcribe"),
        enabled = !state.busy, onClick = tactile { state.change(); dismiss() })
}

@Composable
internal fun TranscribeMore(state: EpisodeTranscription) {
    if (state.remote?.transcriptionAction() == null) return
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(tactile { menu = true }, Modifier.size(48.dp).testTag("transcription-more")) {
            Icon(Icons.Default.MoreVert, stringResource(R.string.more_options))
        }
        DropdownMenu(menu, { menu = false }) { TranscribeMenuItem(state) { menu = false } }
    }
}

@Composable
internal fun PodcastTranscript(
    vm: MusicViewModel, owner: String?, episodeId: String, description: String, duration: Long, wide: Boolean,
    transcription: EpisodeTranscription = rememberTranscription(vm, owner, episodeId.takeIf { it.startsWith("podcast_ep_") }?.removePrefix("podcast_ep_"), true),
    onSpeaker: ((String, String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val draft by vm.localTranscript.collectAsStateWithLifecycle()
    val localSegments = draft?.takeIf { it.owner == owner && it.episodeId == episodeId }?.segments
    // The player owns the request across tabs. Recheck cached lines when the reader reopens.
    LaunchedEffect(transcription) {
        if (transcription.remote != null && !transcription.busy) transcription.reload++
    }
    val remote = transcription.remote
    val remoteStatus = remote?.status ?: "none"
    val remoteActionError = transcription.error
    val serverSegments = remember(remote) { remote?.toSegments() }
    val segments = localSegments ?: serverSegments
    val hasLocalOverride = localSegments != null
    var importing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val busy = importing || transcription.busy
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && owner != null) scope.launch {
            importing = true
            error = null
            try {
                val lines = withContext(Dispatchers.IO) {
                    readPodcastTranscript(context.contentResolver.openInputStream(uri) ?: throw IOException())
                }
                if (owner == vm.repository.session.cacheScope()) {
                    vm.localTranscript.value = LocalTranscript(owner, episodeId, lines)
                }
            } catch (_: TranscriptTooLarge) {
                error = R.string.pod_transcript_too_large
            } catch (_: SecurityException) {
                error = R.string.pod_transcript_permission
            } catch (_: IOException) {
                error = R.string.pod_transcript_unreadable
            } catch (_: JsonParseException) {
                error = R.string.pod_transcript_invalid
            } catch (_: IllegalArgumentException) {
                error = R.string.pod_transcript_invalid
            } finally {
                importing = false
            }
        }
    }
    val open = tactile { chooser.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
    Column(Modifier.fillMaxSize().testTag("podcast-transcript")) {
        val waiting = segments == null && owner != null && episodeId.startsWith("podcast_ep_") && remote == null && remoteActionError == null
        if (busy && !waiting) WildProgressBar()
        error?.let { Text(stringResource(it), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        remoteActionError?.let { msg ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(msg, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                if (episodeId.startsWith("podcast_ep_")) {
                    TextButton(tactile { transcription.error = null; transcription.reload++ }) {
                        Text(stringResource(R.string.pod_transcript_retry))
                    }
                }
            }
        }
        if (waiting) {
            Box(Modifier.fillMaxSize().testTag("transcript-loading")) {
                if (rememberDelayedLoading(true)) Column(
                    Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    WildSpinner(SpinnerSize.Lg28)
                    Text(stringResource(R.string.pod_transcript_loading), style = MaterialTheme.typography.bodyMedium)
                }
            }
        } else if (segments == null) {
            val timeline = remember(description, duration) {
                val text = buildPodcastArticleText(description, duration) {}
                text.podcastSections().distinctBy { it.positionMs }.map { marker ->
                    marker.positionMs to text.substring(marker.start, marker.end)
                        .dropWhile { it.isDigit() || it == ':' }.trimStart(']', ' ', '】', '-', '–', '—')
                }
            }
            val timeStyle = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")
            val lastTime = remember(timeline) { timeline.maxOfOrNull { it.first } ?: 0L }
            val timeWidth = timestampWidth(lastTime, timeStyle, if (lastTime >= 3_600_000L) 72.dp else 48.dp)
            val job = remote?.job
            val statusMessage = when (remoteStatus) {
                "queued" -> if (remote?.transcriptionOnline != true) {
                    stringResource(R.string.pod_transcript_queued_offline)
                } else {
                    stringResource(R.string.pod_transcript_queued)
                }
                "running" -> if (job != null && job.totalChunks > 0) {
                    stringResource(R.string.pod_transcript_running_chunks, job.progressChunk, job.totalChunks)
                } else {
                    stringResource(R.string.pod_transcript_running)
                }
                "failed" -> stringResource(
                    R.string.pod_transcript_failed,
                    job?.errorDetail?.takeIf { it.isNotBlank() } ?: job?.errorCode ?: "",
                )
                else -> stringResource(R.string.pod_transcript_reason)
            }
            LazyColumn(contentPadding = PaddingValues(16.dp)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (remoteStatus == "none" && remoteActionError == null)
                            Text(stringResource(R.string.pod_transcript_empty), style = MaterialTheme.typography.titleLarge)
                        if (remote != null || remoteActionError == null) Text(
                            statusMessage,
                            color = if (remoteStatus == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (remote?.transcriptionAction()) {
                                R.string.pod_speech_start -> Button(tactile(transcription.change), enabled = !busy) {
                                    Text(stringResource(if (remoteStatus == "failed") R.string.pod_transcript_retry else R.string.pod_transcript_generate))
                                }
                                R.string.pod_speech_running, R.string.pod_speech_queued ->
                                    OutlinedButton(tactile(transcription.change), enabled = !busy) {
                                        Text(stringResource(R.string.pod_transcript_cancel))
                                    }
                            }
                            FilledTonalButton(open, enabled = !busy && owner != null) {
                                Text(stringResource(R.string.pod_transcript_open))
                            }
                        }
                        HorizontalDivider()
                        Text(stringResource(R.string.pod_transcript_timeline), style = MaterialTheme.typography.titleMedium)
                        if (timeline.isEmpty()) {
                            Text(stringResource(R.string.pod_transcript_no_timeline), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                items(timeline) { (position, label) ->
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = tactile { vm.seek(position) })
                        .heightIn(min = 48.dp).padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(formatTime(position), Modifier.width(timeWidth).alignByBaseline(), style = timeStyle,
                            color = MaterialTheme.colorScheme.tertiary)
                        Text(label, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } else key(segments) {
            val cast = vm.cast.state.collectAsStateWithLifecycle()
            val local = vm.position.collectAsStateWithLifecycle()
            TranscriptReader(segments, wide, { cast.value.activeState?.positionMs ?: local.value }, vm::seek, onSpeaker = onSpeaker) {
                IconButton(open, enabled = !busy) { Icon(Icons.Default.FolderOpen, stringResource(R.string.pod_transcript_open)) }
                if (hasLocalOverride) {
                    IconButton(tactile { vm.localTranscript.value = null; error = null }, enabled = !busy) {
                        Icon(Icons.Default.Close, stringResource(R.string.pod_transcript_close))
                    }
                }
            }
        }
    }
}

// Android scales a large sp column width differently from the smaller timestamp glyphs.
@Composable
private fun timestampWidth(lastMs: Long, style: TextStyle, minimum: Dp): Dp {
    val measurer = rememberTextMeasurer()
    val width = remember(measurer, lastMs, style) {
        measurer.measure(formatTime(lastMs), style, softWrap = false).size.width
    }
    return with(LocalDensity.current) { maxOf(minimum, width.toDp()) }
}

@Composable
internal fun TranscriptReader(
    segments: List<TranscriptSegment>, wide: Boolean, positionMs: () -> Long, onSeek: (Long) -> Unit,
    chapterTitle: String? = null,
    onSpeaker: ((String, String) -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit,
) {
    val position by rememberUpdatedState(positionMs)
    val list = rememberLazyListState()
    var following by remember { mutableStateOf(true) }
    val current by remember(segments) {
        derivedStateOf {
            val index = segments.binarySearchBy(position()) { it.startMs }
            if (index >= 0) index else (-index - 2).coerceAtLeast(0)
        }
    }
    val browse = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) following = false
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(following, current) {
        if (!following) return@LaunchedEffect
        val layout = list.layoutInfo
        val row = layout.visibleItemsInfo.firstOrNull { it.index == current }
        if (row == null || row.offset < layout.viewportStartOffset || row.offset + row.size > layout.viewportEndOffset) {
            list.scrollToItem(current)
        }
    }
    val heading = chapterTitle ?: run {
        val speakers = remember(segments) { segments.mapTo(mutableSetOf()) { it.speaker }.count { it.isNotBlank() } }
        if (speakers > 0) stringResource(R.string.pod_transcript_speakers, speakers) else ""
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(heading, Modifier.weight(1f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(tactile { following = !following }, Modifier.semantics { selected = following }) {
            Text(stringResource(if (following) R.string.pod_transcript_following else R.string.pod_transcript_follow))
        }
        actions()
    }
    val timeStyle = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")
    val lastTime = segments.last().endMs
    val timeWidth = timestampWidth(lastTime, timeStyle, if (lastTime >= 3_600_000L) 64.dp else 44.dp)
    val accent = MaterialTheme.colorScheme.primary
    LazyColumn(Modifier.fillMaxSize().nestedScroll(browse).testTag("transcript-lines"), state = list,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
        itemsIndexed(segments) { index, line ->
            val active by remember(line) { derivedStateOf { position() in line.startMs until line.endMs } }
            Row(Modifier.fillMaxWidth().testTag("transcript-line-$index").semantics { selected = active }
                .background(if (active) accent.copy(alpha = .12f) else Color.Transparent)
                .drawBehind {
                    if (active) {
                        val x = 1.5.dp.toPx()
                        drawLine(accent, Offset(x, 0f), Offset(x, size.height), 3.dp.toPx())
                    }
                }
                .clickable(role = Role.Button, onClick = tactile { onSeek(line.startMs); following = true })
                .heightIn(min = 48.dp).padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.width(timeWidth).alignByBaseline()) {
                    Text(formatTime(line.startMs), style = timeStyle, color = if (active) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                    if (chapterTitle == null) Text(formatTime(line.endMs), style = timeStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val confirmed = line.personId != null && onSpeaker != null
                if (wide && !confirmed) Text(line.speaker, Modifier.width(80.dp).alignByBaseline(),
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.tertiary)
                Column(Modifier.weight(1f).alignByBaseline(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (line.personId != null && onSpeaker != null) {
                        FilledTonalButton(
                            onClick = tactile { onSpeaker(line.personId, line.speaker) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("speech-speaker-$index"),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                        ) { Text(line.speaker, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    } else if (!wide && line.speaker.isNotEmpty()) Text(line.speaker, style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.tertiary)
                    Text(line.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}
