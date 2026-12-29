package com.wildstring.app.ui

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

@Composable
internal fun PodcastTranscript(
    vm: MusicViewModel, owner: String?, episodeId: String, description: String, duration: Long, wide: Boolean,
    transcriptState: MutableState<EpisodeTranscriptResponse?> = remember(owner, episodeId) { mutableStateOf(null) },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val draft by vm.localTranscript.collectAsStateWithLifecycle()
    val localSegments = draft?.takeIf { it.owner == owner && it.episodeId == episodeId }?.segments
    val serverEpisodeId = remember(episodeId) {
        if (episodeId.startsWith("podcast_ep_")) episodeId.removePrefix("podcast_ep_") else null
    }
    var remote by transcriptState
    var remoteActionError by remember(owner, serverEpisodeId) { mutableStateOf<String?>(null) }
    var reloadTick by remember(owner, serverEpisodeId) { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val actionFailedText = stringResource(R.string.pod_transcript_action_failed)
    val loadFailedText = stringResource(R.string.pod_transcript_load_failed)

    LaunchedEffect(owner, serverEpisodeId, reloadTick) {
        if (owner == null || serverEpisodeId == null) return@LaunchedEffect
        try {
            remote = vm.repository.podcastTranscript(serverEpisodeId)
            remoteActionError = null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            remote = null
            remoteActionError = loadFailedText
        }
    }

    LaunchedEffect(owner, serverEpisodeId, remote?.status) {
        if (owner == null || serverEpisodeId == null) return@LaunchedEffect
        val status = remote?.status
        if (status != "queued" && status != "running") return@LaunchedEffect
        while (true) {
            delay(5_000L)
            try {
                val updated = vm.repository.podcastTranscript(serverEpisodeId)
                remote = updated
                if (updated.status != "queued" && updated.status != "running") break
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep polling quietly on transient network hiccups
            }
        }
    }

    val serverSegments = remember(remote) { remote?.toSegments() }
    val segments = localSegments ?: serverSegments
    val hasLocalOverride = localSegments != null
    val remoteStatus = remote?.status ?: "none"
    val canStartServer = serverEpisodeId != null &&
        owner != null &&
        remote?.canTranscribe == true &&
        remote?.transcriptionAvailable == true
    val canCancelServer = serverEpisodeId != null &&
        owner != null &&
        remote?.canTranscribe == true &&
        (remoteStatus == "queued" || remoteStatus == "running")

    val startServer: (Boolean) -> Unit = { force ->
        if (serverEpisodeId != null) scope.launch {
            busy = true
            remoteActionError = null
            try {
                remote = vm.repository.startPodcastTranscription(serverEpisodeId, force = force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                remoteActionError = e.message ?: actionFailedText
            } finally {
                busy = false
            }
        }
    }
    val cancelServer: () -> Unit = {
        if (serverEpisodeId != null) scope.launch {
            busy = true
            remoteActionError = null
            try {
                remote = vm.repository.cancelPodcastTranscription(serverEpisodeId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                remoteActionError = e.message ?: actionFailedText
            } finally {
                busy = false
            }
        }
    }

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && owner != null) scope.launch {
            busy = true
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
                busy = false
            }
        }
    }
    val open = tactile { chooser.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
    Column(Modifier.fillMaxSize().testTag("podcast-transcript")) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(stringResource(it), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        remoteActionError?.let { msg ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(msg, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                if (serverEpisodeId != null) {
                    TextButton(tactile { remoteActionError = null; reloadTick++ }) {
                        Text(stringResource(R.string.pod_transcript_retry))
                    }
                }
            }
        }
        val waiting = segments == null && owner != null && serverEpisodeId != null && remote == null && remoteActionError == null
        if (waiting) {
            Box(Modifier.fillMaxSize().testTag("transcript-loading")) {
                if (delayed(true, 160)) Column(
                    Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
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
                            if (canStartServer && remoteStatus == "none") {
                                Button(tactile { startServer(false) }, enabled = !busy) {
                                    Text(stringResource(R.string.pod_transcript_generate))
                                }
                            } else if (canStartServer && remoteStatus == "failed") {
                                Button(tactile { startServer(true) }, enabled = !busy) {
                                    Text(stringResource(R.string.pod_transcript_retry))
                                }
                            } else if (canCancelServer) {
                                OutlinedButton(tactile { cancelServer() }, enabled = !busy) {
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
            TranscriptReader(segments, wide, { cast.value.activeState?.positionMs ?: local.value }, vm::seek) {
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
                val speaker: @Composable (Modifier) -> Unit = { modifier ->
                    Text(line.speaker, modifier, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.tertiary)
                }
                if (wide) speaker(Modifier.width(80.dp).alignByBaseline())
                Column(Modifier.weight(1f).alignByBaseline(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!wide && line.speaker.isNotEmpty()) speaker(Modifier)
                    Text(line.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}
