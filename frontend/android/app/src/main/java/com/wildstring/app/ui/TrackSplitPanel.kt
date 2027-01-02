package com.wildstring.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.wildstring.app.R
import com.wildstring.app.data.SplitAnalysis
import com.wildstring.app.data.SplitSegment
import com.wildstring.app.data.Track
import com.wildstring.app.data.formatTime
import com.wildstring.app.ui.designsystem.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrackSplitPanel(vm: MusicViewModel, track: Track, onDismiss: () -> Unit) = key(track.id) {
    val scope = rememberCoroutineScope()
    val wide = wideWorkspace()
    val list = rememberLazyListState()
    val sourceNumber = track.trackNumber?.takeIf { it > 0 }
    var analysis by remember { mutableStateOf<SplitAnalysis?>(null) }
    var segments by remember { mutableStateOf(emptyList<SplitSegment>()) }
    var numbering by remember { mutableStateOf("subtrack") }
    var expected by remember { mutableStateOf<Int?>(null) }
    var scanning by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<Long?>(null) }

    val playhead = remember(preview) { mutableLongStateOf(-1L) }

    fun edit(parts: List<SplitSegment>) {
        preview = null
        error = null
        segments = parts
    }

    fun scan(parts: Int?) {
        if (scanning || submitting) return
        preview = null
        error = null
        scanning = true
        scope.launch {
            try {
                val result = vm.analyzeSplit(track, parts)
                if (analysis == null && sourceNumber != null) numbering = result.numberingDefault
                analysis = result
                expected = parts
                segments = result.segments.ifEmpty {
                    listOf(SplitSegment(result.title, null, 0L, result.durationMs, sourceNumber, 1, 1))
                }
                list.requestScrollToItem(0)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                error = splitError(cause)
            } finally {
                scanning = false
            }
        }
    }
    LaunchedEffect(track.id) { scan(null) }

    val result = analysis
    val enabled = !scanning && !submitting
    val valid = result != null && validSplit(segments, result.durationMs)
    val close = { if (!submitting) onDismiss() }
    val colors = MaterialTheme.colorScheme
    val body: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(start = WildStringSpacing.section, end = WildStringSpacing.related),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.track_split_title), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                IconButton(tactile(close), Modifier.testTag("split-close"), enabled = !submitting) {
                    Icon(Icons.Default.Close, stringResource(R.string.close))
                }
            }
            if (scanning) {
                WildProgressBar()
                Text(stringResource(R.string.track_split_analyzing), Modifier.padding(WildStringSpacing.related),
                    style = MaterialTheme.typography.bodyMedium)
            }
            if (result != null) {
                val focus = LocalFocusManager.current
                val waveform: @Composable () -> Unit = {
                    SplitWaveform(result, segments, enabled, playhead, ::edit)
                }
                val overview: @Composable () -> Unit = {
                    SplitOverview(result, segments, sourceNumber, expected, numbering, ::scan) {
                        if (enabled) {
                            preview = null
                            error = null
                            numbering = it
                        }
                    }
                }
                // Keep the playhead visible while scrolling to a cut's preview button.
                if (!wide && WindowInsets.ime.getBottom(LocalDensity.current) == 0) waveform()
                TwoPaneSplitShell(if (wide) 360.dp else null, Modifier.weight(1f).fillMaxWidth(), sidebar = {
                    Column {
                        waveform()
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(WildStringSpacing.section)) { overview() }
                    }
                }) {
                    LazyColumn(Modifier.fillMaxSize().testTag("split-list"), state = list,
                        contentPadding = PaddingValues(WildStringSpacing.section),
                        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
                        if (!wide) item { overview() }
                        itemsIndexed(segments) { index, _ ->
                            val number = when {
                                sourceNumber == null -> null
                                numbering == "sequential" -> (sourceNumber + index).toString().padStart(2, '0')
                                else -> sourceNumber.toString().padStart(2, '0') + "." + (index + 1)
                            }
                            SplitCard(index, number, segments, result.durationMs, enabled, preview,
                                onPreview = {
                                    focus.clearFocus()
                                    preview = if (preview == it) null else it
                                },
                                onEdit = ::edit)
                        }
                    }
                }
                SplitPreview(vm, track, result.durationMs, preview, playhead) { preview = null }
            }
            error?.let {
                Row(Modifier.fillMaxWidth().padding(horizontal = WildStringSpacing.section),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(it, Modifier.weight(1f).testTag("split-error").semantics { liveRegion = LiveRegionMode.Polite },
                        color = colors.error, style = MaterialTheme.typography.bodyMedium)
                    if (result == null) TextButton(tactile { scan(null) }, Modifier.testTag("split-retry")) {
                        Text(stringResource(R.string.retry))
                    }
                }
            }
            if (result != null) {
                Column(Modifier.fillMaxWidth().padding(horizontal = WildStringSpacing.section, vertical = WildStringSpacing.related)) {
                    if (!valid && segments.size > 1 && error == null) {
                        val problem = if (segments.any { it.invalidFade }) R.string.track_split_invalid_fade
                            else R.string.track_split_invalid
                        Text(stringResource(problem), style = MaterialTheme.typography.bodySmall, color = colors.error)
                    }
                    if (track.needsSplitReencodeHint(segments)) {
                        Text(stringResource(R.string.track_split_reencode), Modifier.testTag("split-reencode-hint")
                            .padding(bottom = WildStringSpacing.inline).semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Button(tactile(TactileKind.Confirm) {
                        if (submitting || scanning) return@tactile
                        submitting = true
                        preview = null
                        error = null
                        scope.launch {
                            try {
                                vm.submitSplit(track, numbering, segments)
                                onDismiss()
                            } catch (cause: CancellationException) {
                                throw cause
                            } catch (cause: Exception) {
                                error = splitError(cause)
                                submitting = false
                            }
                        }
                    }, Modifier.align(Alignment.End).fillMaxWidth(if (wide) .5f else 1f)
                        .heightIn(min = WildStringSizes.touchTarget).testTag("split-submit"), enabled = enabled && valid) {
                        Text(when {
                            submitting -> stringResource(R.string.track_split_submitting)
                            segments.size < 2 -> stringResource(R.string.track_split_create)
                            else -> stringResource(R.string.track_split_submit, segments.size)
                        })
                    }
                }
            }
        }
    }
    if (wide) {
        Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.safeDrawingPadding().padding(WildStringSpacing.page).widthIn(max = 1080.dp)
                .fillMaxSize().testTag("split-dialog"), shape = WildStringShapes.floatingPanel,
                color = colors.surfaceContainerLow, content = body)
        }
    } else {
        ModalBottomSheet(onDismissRequest = close, sheetGesturesEnabled = !submitting,
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                confirmValueChange = { it != SheetValue.Hidden || !submitting }),
            modifier = Modifier.fillMaxHeight(.94f).testTag("split-sheet"),
            properties = systemBarSheetProperties(),
            shape = WildStringShapes.bottomSheet, containerColor = colors.surfaceContainerLow) {
            DialogSystemBars()
            body()
        }
    }
}

private fun splitTime(ms: Long) = formatTime(ms) + "." + (ms % 1000).toString().padStart(3, '0')

@Composable
private fun SplitWaveform(
    analysis: SplitAnalysis, segments: List<SplitSegment>, enabled: Boolean, playhead: LongState,
    onEdit: (List<SplitSegment>) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val duration = analysis.durationMs
    val waveform = analysis.waveform
    val cuts = remember(segments, duration) { splitCuts(segments, duration) }
    val latestSegments by rememberUpdatedState(segments)
    val latestCuts by rememberUpdatedState(cuts)
    var dragging by remember { mutableStateOf<Long?>(null) }
    val playingSecond by remember(playhead) { derivedStateOf { playhead.longValue.takeIf { it >= 0 }?.div(1_000) } }
    val numbers = WildStringType.numeric(MaterialTheme.typography.bodyMedium)
    Column(Modifier.fillMaxWidth().padding(horizontal = WildStringSpacing.section).padding(bottom = WildStringSpacing.related),
        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            Text(analysis.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            dragging?.let { Text(splitTime(it), Modifier.testTag("split-drag-time"), style = numbers, color = colors.primary) }
            playingSecond?.let { Text(formatTime(it * 1_000), style = numbers, color = colors.primary) }
            Text(splitTime(duration), style = numbers, color = colors.onSurfaceVariant)
        }
        if (waveform.isEmpty() || duration <= 0) {
            Text(stringResource(R.string.track_split_no_waveform), color = colors.onSurfaceVariant)
            return@Column
        }
        val description = stringResource(R.string.track_split_waveform, splitTime(duration))
        val cutTimes = remember(cuts) { cuts.joinToString { splitTime(it.timeMs) } }
        val status = playingSecond?.let {
            stringResource(R.string.playback_progress_time, formatTime(it * 1_000), formatTime(duration))
        } ?: cutTimes
        val inset = WildStringSizes.touchTarget / 2
        Box(Modifier.fillMaxWidth().height(WildStringSizes.phoneToolbar)
            .background(colors.surfaceContainer, WildStringShapes.compact)
            .pointerInput(enabled, duration) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val radius = inset.toPx()
                    val scale = (size.width - 2 * radius) / duration
                    val x = down.position.x - radius
                    // Pins at opposite ends let a short silence be edited even at nearly identical x.
                    val cut = latestCuts.filter { abs(it.timeMs * scale - x) <= radius }.minByOrNull {
                        val y = if (it.left != null) down.position.y else size.height - down.position.y
                        hypot(it.timeMs * scale - x, y)
                    } ?: return@awaitEachGesture
                    val original = latestSegments
                    val first = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                        ?: return@awaitEachGesture
                    // Keep the same edge and grab offset even when a gap closes mid-drag.
                    fun move(position: Float) {
                        val time = cut.timeMs + ((position - down.position.x) / scale).roundToLong()
                        dragging = time.coerceIn(cut.range)
                        onEdit(cut.move(original, time))
                    }
                    try {
                        move(first.position.x)
                        if (!horizontalDrag(first.id) { change ->
                            change.consume()
                            move(change.position.x)
                        }) onEdit(original)
                    } finally {
                        dragging = null
                    }
                }
            }.padding(horizontal = inset).testTag("split-waveform").semantics {
                contentDescription = description
                stateDescription = status
                if (playhead.longValue >= 0L) {
                    progressBarRangeInfo = ProgressBarRangeInfo(playhead.longValue.toFloat(), 0f..duration.toFloat())
                }
            }) {
            Canvas(Modifier.matchParentSize()) {
                val step = size.width / 120
                val px = size.width / duration
                val radius = WildStringSizes.sliderThumb.toPx() / 2
                analysis.trimmedSilences.forEach {
                    drawRect(colors.tertiaryContainer, Offset(it.startMs * px, 0f),
                        Size((it.durationMs * px).coerceAtLeast(step), size.height))
                }
                repeat(120) { i ->
                    val amplitude = waveform[i * waveform.size / 120].coerceIn(.04f, 1f) * (center.y - radius)
                    val x = (i + .5f) * step
                    val time = duration * (i * 2L + 1L) / 240L
                    val kept = segments.any { time in it.startMs until it.endMs }
                    drawLine(if (kept) colors.onSurfaceVariant else colors.outline, Offset(x, center.y - amplitude),
                        Offset(x, center.y + amplitude), strokeWidth = step * .68f)
                }
                for (cut in cuts) {
                    val x = cut.timeMs * px
                    drawLine(colors.primary, Offset(x, radius), Offset(x, size.height - radius), WildStringSizes.miniProgress.toPx())
                    val pin = Offset(x, if (cut.left != null) radius else size.height - radius)
                    drawCircle(colors.primary, radius, pin)
                    drawCircle(colors.onPrimary, radius / 3, pin)
                }
            }
            Canvas(Modifier.matchParentSize()) {
                val position = playhead.longValue
                if (position < 0L) return@Canvas
                val x = position * size.width / duration
                drawLine(colors.surface, Offset(x, 0f), Offset(x, size.height), WildStringSizes.inlineProgress.toPx())
                drawLine(colors.onSurface, Offset(x, 0f), Offset(x, size.height), WildStringSizes.miniProgress.toPx())
            }
        }
    }
}

@Composable
private fun SplitOverview(
    analysis: SplitAnalysis, segments: List<SplitSegment>, sourceNumber: Int?, expected: Int?, numbering: String,
    onScan: (Int?) -> Unit, onNumbering: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val muted = colors.onSurfaceVariant
    val type = MaterialTheme.typography
    val duration = analysis.durationMs
    Column(Modifier.fillMaxWidth().testTag("split-overview"), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        val silences = analysis.trimmedSilences
        if (silences.isNotEmpty()) {
            Text(stringResource(R.string.track_split_silence, silences.size, splitTime(silences.sumOf { it.durationMs })),
                Modifier.testTag("split-silence"), style = type.bodyMedium, color = colors.tertiary)
        }
        Text(stringResource(R.string.track_split_expected), style = type.titleSmall)
        SegmentedControl(listOf(null to stringResource(R.string.track_split_auto)) + (2..6).map { it to it.toString() },
            expected, { "split-expected-${it ?: "auto"}" }, onScan)
        Text(stringResource(R.string.track_split_rescan), style = type.bodySmall, color = muted)
        Text(stringResource(R.string.track_split_numbering), style = type.titleSmall)
        val options = buildList {
            add("subtrack" to stringResource(R.string.track_split_part, (sourceNumber ?: 1).toString().padStart(2, '0')))
            if (sourceNumber != null) add("sequential" to stringResource(R.string.track_split_sequential,
                sourceNumber.toString().padStart(2, '0'), (sourceNumber + 1).toString().padStart(2, '0')))
        }
        SegmentedControl(options, numbering, { if (it == "subtrack") "split-number-part" else "split-number-sequential" }, onNumbering)
        if (sourceNumber == null) Text(stringResource(R.string.track_split_needs_number), style = type.bodySmall, color = muted)
        if (duration < 10_000 || analysis.mode == "manual" || segments.size == 1) {
            Text(stringResource(when {
                duration < 10_000 -> R.string.track_split_too_short
                analysis.mode == "manual" -> R.string.track_split_manual
                else -> R.string.track_split_single
            }),
                Modifier.testTag("split-manual"), style = type.bodyMedium, color = colors.tertiary)
        }
        Text(stringResource(R.string.track_split_preview_hint), style = type.bodyMedium, color = muted)
    }
}

@Composable
private fun SplitCard(
    index: Int, number: String?, segments: List<SplitSegment>, duration: Long, enabled: Boolean, preview: Long?,
    onPreview: (Long) -> Unit, onEdit: (List<SplitSegment>) -> Unit,
) {
    val segment = segments[index]
    val version = segment.version.orEmpty()
    val name = segment.title.trim()
    val invalidName = name.codePointCount(0, name.length) !in 1..1000
    val invalidVersion = version.trim().let { it.codePointCount(0, it.length) > 80 }
    val short = segment.endMs - segment.startMs < 5_000
    val colors = MaterialTheme.colorScheme
    fun edit(change: MutableList<SplitSegment>.() -> Unit) = onEdit(segments.toMutableList().apply(change))

    Surface(Modifier.fillMaxWidth().testTag("split-card-$index"), shape = WildStringShapes.panel,
        color = colors.surfaceContainerLow) {
        Column(Modifier.padding(WildStringSpacing.group), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(number ?: stringResource(R.string.track_split_segment, index + 1),
                    Modifier.weight(1f).semantics { heading() }, style = WildStringType.numeric(MaterialTheme.typography.titleMedium))
                TextButton(tactile {
                    val cut = segment.startMs + (segment.endMs - segment.startMs) / 2
                    edit {
                        this[index] = segment.copy(endMs = cut, fadeOutMs = 0)
                        add(index + 1, segment.copy(startMs = cut, fadeInMs = 0))
                    }
                }, Modifier.testTag("split-add-$index"), enabled = enabled && segments.size < 12 &&
                    segment.startMs >= 0 && segment.endMs <= duration && segment.endMs - segment.startMs >= 10_000) {
                    Icon(Icons.Default.ContentCut, null)
                    Spacer(Modifier.width(WildStringSpacing.inline))
                    Text(stringResource(R.string.track_split_bisect))
                }
                if (segments.size > 1) IconButton(tactile {
                    edit { removeAt(index) }
                }, Modifier.testTag("split-remove-$index"), enabled = enabled) {
                    Icon(Icons.Default.DeleteOutline, stringResource(R.string.track_split_remove, index + 1), tint = colors.onSurfaceVariant)
                }
            }
            OutlinedTextField(segment.title, { title ->
                edit { this[index] = segment.copy(title = title) }
            }, Modifier.fillMaxWidth().testTag("split-title-$index"), enabled = enabled, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                label = { Text(stringResource(R.string.track_split_name)) }, isError = invalidName,
                supportingText = if (invalidName) ({ Text(stringResource(R.string.track_split_bad_name)) }) else null)
            OutlinedTextField(version, { text ->
                edit { this[index] = segment.copy(version = text) }
            }, Modifier.fillMaxWidth().testTag("split-version-$index"), enabled = enabled, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                label = { Text(stringResource(R.string.track_split_version)) }, isError = invalidVersion,
                supportingText = if (invalidVersion) ({ Text(stringResource(R.string.track_split_bad_version)) }) else null)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                SplitFadePicker(index, true, segment.fadeInMs, enabled) { ms ->
                    edit { this[index] = segment.copy(fadeInMs = ms) }
                }
                SplitFadePicker(index, false, segment.fadeOutMs, enabled) { ms ->
                    edit { this[index] = segment.copy(fadeOutMs = ms) }
                }
            }
            for (start in listOf(true, false)) {
                val time = if (start) segment.startMs else segment.endMs
                val neighbor = if (start) index - 1 else index + 1
                val adjacent = segments.getOrNull(neighbor)
                val overlap = adjacent != null && if (start) time < adjacent.endMs else time > adjacent.startMs
                SplitTimeField(index, start, time, duration, short || overlap, enabled, preview == time,
                    onPreview = { onPreview(time) }) { value, nudge ->
                    edit {
                        this[index] = if (start) segment.copy(startMs = value) else segment.copy(endMs = value)
                        // Nudge a shared cut together. Typing edits only one edge, allowing a gap.
                        if (nudge && adjacent != null) {
                            if (start && time == adjacent.endMs) this[neighbor] = adjacent.copy(endMs = value)
                            if (!start && time == adjacent.startMs) this[neighbor] = adjacent.copy(startMs = value)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SplitFadePicker(index: Int, fadeIn: Boolean, selected: Long, enabled: Boolean, onSelect: (Long) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val tag = "split-fade-${if (fadeIn) "in" else "out"}-$index"
    val label = if (fadeIn) R.string.track_split_fade_in else R.string.track_split_fade_out
    val none = stringResource(R.string.track_split_fade_none)
    fun duration(ms: Long) = if (ms == 0L) none else (ms / 1000.0).toString().removeSuffix(".0") + "s"
    Box {
        FilterPill(stringResource(label, duration(selected)), active = selected > 0, click = tactile { expanded = true },
            modifier = Modifier.testTag(tag), enabled = enabled, trailing = Icons.Default.ArrowDropDown, role = Role.Button)
        DropdownMenu(expanded, { expanded = false }) {
            val presets = if (fadeIn) listOf(0L, 1_000L, 2_000L, 3_000L) else listOf(0L, 1_500L, 3_000L, 5_000L)
            for (ms in presets) {
                WildMenuItem(duration(ms), Modifier.testTag("$tag-$ms"), selected = selected == ms, enabled = enabled) {
                    expanded = false
                    onSelect(ms)
                }
            }
        }
    }
}

@Composable
private fun SplitTimeField(
    index: Int, start: Boolean, time: Long, duration: Long, invalid: Boolean, enabled: Boolean,
    playing: Boolean, onPreview: () -> Unit, onTime: (Long, Boolean) -> Unit,
) {
    val label = stringResource(if (start) R.string.track_split_start else R.string.track_split_end)
    val position = if (time < 0) "" else splitTime(time)
    val side = if (start) "start" else "end"
    val inRange = time in 0..duration
    val largeText = LocalDensity.current.fontScale >= 1.3f
    val numbers = WildStringType.numeric(MaterialTheme.typography.bodyMedium)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        OutlinedTextField(if (time < 0) "" else time.toString(), { value ->
            if (value.isEmpty()) onTime(-1, false)
            else if (value.all { it.isDigit() }) value.toLongOrNull()?.let { onTime(it, false) }
        }, Modifier.weight(1f).testTag("split-$side-$index"), enabled = enabled, singleLine = true,
            textStyle = numbers, label = { Text(label) }, isError = invalid || !inRange,
            supportingText = if (largeText) ({ Text(position, style = numbers) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done))
        if (!largeText) Text(position, style = numbers, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FilledTonalIconButton(tactile(onPreview), Modifier.testTag("split-preview-$side-$index"),
            enabled = enabled && inRange) {
            if (playing) Icon(Icons.Default.Stop, stringResource(R.string.track_split_stop))
            else Icon(Icons.Default.PlayArrow, stringResource(R.string.track_split_preview, position))
        }
    }
    FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (largeText) 2 else 4) {
        for (delta in listOf(-1000L, -500L, 500L, 1000L)) {
            val earlier = delta < 0
            val magnitude = kotlin.math.abs(delta)
            val seconds = if (magnitude == 500L) "0.5" else "1"
            val description = stringResource(if (earlier) R.string.track_split_earlier else R.string.track_split_later,
                label, seconds)
            val direction = if (earlier) "minus" else "plus"
            TextButton(tactile { onTime(time + delta, true) },
                Modifier.weight(1f).heightIn(min = WildStringSizes.touchTarget)
                    .testTag("split-$side-$index-$direction-$magnitude").semantics { contentDescription = description },
                enabled = enabled && time >= 0 && time + delta in 0..duration,
                contentPadding = PaddingValues(WildStringSpacing.optical)) {
                Icon(if (earlier) Icons.Default.Remove else Icons.Default.Add, null, Modifier.size(WildStringSpacing.section))
                Text(stringResource(R.string.track_split_seconds, seconds), style = WildStringType.numeric(MaterialTheme.typography.labelMedium))
            }
        }
    }
}
