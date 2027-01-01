package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.Track
import com.wildstring.app.data.formatTime
import com.wildstring.app.ui.designsystem.WildSlider
import java.util.Locale

private val stamp = Regex("""^\[(\d{1,4}):([0-5]\d)(?:[.:](\d{1,3}))?]""")

internal class TimingDraft(text: String) {
    val lines = text.lines().map { it.trim().replaceFirst(stamp, "").trim() }
    private val original = text.lines().map { line ->
        stamp.find(line.trim())?.destructured?.let { (minutes, seconds, fraction) ->
            minutes.toLong() * 60000 + seconds.toLong() * 1000 + fraction.padEnd(3, '0').toLong()
        }
    }
    val times = original.toMutableStateList()
    private val changes = mutableStateListOf<Pair<Int, Long?>>()
    val canUndo get() = changes.isNotEmpty()
    val dirty get() = times.toList() != original
    var cursor by mutableIntStateOf(times.indexOf(null).coerceAtLeast(0))
    var outOfOrder by mutableStateOf(false)

    fun mark(position: Long) {
        val before = (cursor - 1 downTo 0).firstNotNullOfOrNull { times[it] } ?: 0L
        val after = (cursor + 1..times.lastIndex).firstNotNullOfOrNull { times[it] } ?: Long.MAX_VALUE
        outOfOrder = position !in before..after
        if (outOfOrder) return
        changes.add(cursor to times[cursor])
        times[cursor] = position
        cursor = when {
            cursor < lines.lastIndex -> cursor + 1
            null in times -> times.indexOf(null)
            else -> cursor
        }
    }

    fun undo() {
        val (index, value) = changes.removeAt(changes.lastIndex)
        times[index] = value
        cursor = index
        outOfOrder = false
    }

    fun generate() = lines.mapIndexed { index, line ->
        val ms = checkNotNull(times[index])
        "[%02d:%02d.%03d]%s".format(Locale.ROOT, ms / 60000, ms / 1000 % 60, ms % 1000, line)
    }.joinToString("\n")
}

@Composable
internal fun LyricTiming(vm: MusicViewModel, track: Track, text: String, dirty: Boolean,
    cancel: () -> Unit, generate: (String) -> Unit) {
    val draft = remember(track.id, text) { TimingDraft(text) }
    val list = rememberLazyListState()
    var confirm by remember { mutableStateOf(false) }
    GuardEditor(dirty || draft.dirty)
    val leave = { if (draft.dirty) confirm = true else cancel() }
    BackHandler(onBack = leave)
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.lyrics_discard_marks)) },
        confirmButton = { TextButton(cancel) { Text(stringResource(R.string.books_discard)) } },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } })

    val colors = MaterialTheme.colorScheme
    val state by vm.state.collectAsStateWithLifecycle()
    val active = state.current?.id == track.id
    fun listen(ms: Long) {
        if (!active) vm.play(listOf(track), positionMs = ms)
        else {
            vm.seek(ms)
            if (!state.playing && !state.buffering) vm.toggle()
        }
    }
    val lyrics: @Composable (Modifier) -> Unit = { modifier ->
        LazyColumn(modifier.testTag("timing-lines"), state = list, contentPadding = PaddingValues(8.dp)) {
            items(draft.lines.size) { index ->
                val chosen = index == draft.cursor
                val time = draft.times[index]
                Row(Modifier.fillMaxWidth().testTag("timing-line-$index").clip(MaterialTheme.shapes.medium)
                    .background(if (chosen) colors.secondaryContainer else colors.surface)
                    .semantics { selected = chosen }.clickable {
                        draft.cursor = index
                        draft.outOfOrder = false
                        time?.let(::listen)
                    }.heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(time?.let { formatTime(it) + "." + (it % 1000 / 10).toString().padStart(2, '0') }
                        ?: (index + 1).toString().padStart(2, '0'),
                        Modifier.widthIn(min = 68.dp), color = if (chosen) colors.onSecondaryContainer else colors.onSurfaceVariant,
                        style = WildStringType.numeric(MaterialTheme.typography.labelMedium))
                    Text(draft.lines[index].ifBlank { stringResource(R.string.lib_mgmt_interlude) }, Modifier.weight(1f),
                        color = if (chosen) colors.onSecondaryContainer else colors.onSurface,
                        style = if (chosen) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 760.dp
        val compact = !wide || maxHeight < 460.dp
        LaunchedEffect(draft.cursor, wide) {
            val visible = list.layoutInfo.visibleItemsInfo
            val line = visible.firstOrNull { it.index == draft.cursor }
            if (line == null || line.offset < 0 || line.offset + line.size > list.layoutInfo.viewportEndOffset) {
                list.scrollToItem((draft.cursor - 1).coerceAtLeast(0))
            }
        }
        val controls: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth().testTag("timing-controls").verticalScroll(rememberScrollState())
                .padding(horizontal = if (wide) 20.dp else 12.dp, vertical = if (compact) 4.dp else 20.dp),
                verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 12.dp)) {
                val count = draft.times.count { it != null }
                val complete = count == draft.lines.size
                if (!compact) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Cover(vm, track, track.title, Modifier.size(48.dp))
                        Column(Modifier.weight(1f)) {
                            Text(track.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(track.artist, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                        }
                    }
                    HorizontalDivider()
                    Text(if (complete) stringResource(R.string.lyrics_timing_ready) else
                        stringResource(R.string.lyrics_mark_count, count, draft.lines.size),
                        style = WildStringType.numeric(MaterialTheme.typography.labelLarge), color = colors.primary)
                    Text(draft.lines[draft.cursor].ifBlank { stringResource(R.string.lib_mgmt_interlude) },
                        style = MaterialTheme.typography.titleLarge, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TimingTransport(vm, track, active, state.playing, state.buffering, state.duration, ::listen)
                if (draft.outOfOrder) Text(stringResource(R.string.lib_mgmt_timing_order_error),
                    color = colors.error, style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(tactile {
                        val now = if (vm.cast.state.value.isCasting) vm.position.value else vm.controller?.currentPosition ?: vm.position.value
                        draft.mark(now)
                    }, enabled = active && state.playing && !state.buffering,
                        modifier = Modifier.weight(1f).testTag("timing-mark")) {
                        Text(stringResource(R.string.lib_mgmt_mark_next_line, draft.cursor + 1, draft.lines.size))
                    }
                    IconButton(draft::undo, enabled = draft.canUndo, modifier = Modifier.testTag("timing-undo")) {
                        Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.lib_mgmt_undo_previous_line))
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(leave) { Text(stringResource(R.string.lib_mgmt_cancel_timing)) }
                    FilledTonalButton({ generate(draft.generate()) }, enabled = complete) {
                        Text(stringResource(R.string.lib_mgmt_generate_synced_lyrics))
                    }
                }
                if (!compact) Text(stringResource(R.string.lib_mgmt_timing_hint),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        if (wide) Row(Modifier.fillMaxSize()) {
            lyrics(Modifier.weight(1f).fillMaxHeight())
            VerticalDivider()
            Surface(Modifier.width(344.dp).fillMaxHeight(), color = colors.surfaceContainerLow) { controls() }
        } else Column(Modifier.fillMaxSize()) {
            lyrics(Modifier.fillMaxWidth().weight(1f))
            HorizontalDivider()
            Surface(Modifier.heightIn(max = this@BoxWithConstraints.maxHeight * .62f), color = colors.surfaceContainerLow) { controls() }
        }
    }
}

@Composable
private fun TimingTransport(vm: MusicViewModel, track: Track, active: Boolean, playing: Boolean,
    buffering: Boolean, duration: Long, listen: (Long) -> Unit) {
    val position by vm.position.collectAsStateWithLifecycle()
    var dragging by remember { mutableStateOf<Float?>(null) }
    val end = (if (active && duration > 0) duration else track.durationMs).coerceAtLeast(1)
    val playhead = dragging?.toLong() ?: if (active) position.coerceIn(0L, end) else 0L
    val play = when {
        !active -> R.string.lib_mgmt_play_to_time
        playing -> R.string.lib_mgmt_pause
        else -> R.string.lib_mgmt_play
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalIconButton({ if (active) vm.toggle() else listen(0) }, Modifier.testTag("timing-play")) {
            if (active && buffering) WildSpinner(SpinnerSize.Md20)
            else Icon(if (active && playing) Icons.Default.Pause else Icons.Default.PlayArrow, stringResource(play))
        }
        IconButton({ vm.seek((position - 5000).coerceAtLeast(0L)) }, enabled = active) {
            Icon(Icons.Default.Replay5, stringResource(R.string.lyrics_rewind))
        }
        Text(formatTime(playhead) + " / " + formatTime(end), Modifier.weight(1f),
            style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
        IconButton({ listen(0) }) { Icon(Icons.Default.SkipPrevious, stringResource(R.string.lib_mgmt_seek_start)) }
    }
    WildSlider(playhead.toFloat(), { dragging = it }, Modifier.fillMaxWidth().testTag("timing-progress"),
        valueRange = 0f..end.toFloat(), enabled = active,
        onValueChangeFinished = { dragging?.let { vm.seek(it.toLong()) }; dragging = null })
}
