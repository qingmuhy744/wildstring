package com.wildstring.app.ui

import android.os.SystemClock
import com.wildstring.app.ui.designsystem.WildStringMotion
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wildstring.app.R
import com.wildstring.app.data.LyricLine
import com.wildstring.app.data.LyricSize
import com.wildstring.app.data.Lyrics
import com.wildstring.app.data.formatTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.roundToInt
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.WildStringShapes

private val LyricLine.sourceText: String
    get() = text.ifBlank { words.orEmpty().joinToString("") { it.text } }

/** Sorted start times with the last eligible source line at each boundary, including ties. */
internal class LyricTimeline(lyrics: Lyrics) {
    private data class Cue(val start: Long, val line: Int, val sweeps: List<LongRange>)
    private val cues = if (lyrics.kind != "synced") emptyList() else {
        var lastLine = -1
        lyrics.lines.mapIndexedNotNull { index, line ->
            val start = line.timeMs ?: return@mapIndexedNotNull null
            val sweeps = mutableListOf<LongRange>()
            for (word in line.words.orEmpty().sortedBy { it.startMs }) {
                val previous = sweeps.lastOrNull()
                if (previous == null || word.startMs > previous.last + 1) {
                    sweeps += word.startMs until word.endMs
                } else {
                    sweeps[sweeps.lastIndex] = previous.first..maxOf(previous.last, word.endMs - 1)
                }
            }
            Cue(start, index, sweeps)
        }.sortedBy { it.start }.filter { cue ->
            // indexOfLast used source order even for out-of-order timestamps.
            (cue.line > lastLine).also { if (it) lastLine = cue.line }
        }
    }

    fun interval(positionMs: Long, previous: Int = -1): Int {
        if ((previous < 0 || cues[previous].start <= positionMs) &&
            (previous == cues.lastIndex || cues[previous + 1].start > positionMs)) return previous
        var low = 0
        var high = cues.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (cues[mid].start <= positionMs) low = mid + 1 else high = mid
        }
        return low - 1
    }

    fun line(interval: Int): Int = cues.getOrNull(interval)?.line ?: -1

    fun nextDelayMs(positionMs: Long, wordSweepAllowed: Boolean, interval: Int = interval(positionMs)): Long? {
        val sweeps = cues.getOrNull(interval)?.sweeps
        val nextWord = if (wordSweepAllowed && !sweeps.isNullOrEmpty()) {
            val found = sweeps.binarySearch { range ->
                when {
                    positionMs < range.first -> 1
                    positionMs > range.last -> -1
                    else -> 0
                }
            }
            if (found >= 0) return 16L
            sweeps.getOrNull(-found - 1)?.first
        } else null
        val next = cues.getOrNull(interval + 1)?.start
        val target = if (nextWord != null) minOf(nextWord, next ?: nextWord) else next
        return target?.let { (it - positionMs).coerceAtLeast(16L) }
    }
}

/**
 * Browsing only moves the viewport. The explicit preview button is the only seek action.
 *
 * [playbackClock] is the monotonic millisecond source used to interpolate the position between
 * player updates while [playing]. The app always uses the device's elapsed realtime; tests that
 * drive the Compose test clock inject their own source so the interpolation cannot keep producing
 * new values (and recompositions) from wall time while the test waits for idle.
 */
@Composable internal fun LyricViewport(lyrics: Lyrics, position: Long, onSeek: (Long) -> Unit,
    onBlank: () -> Unit, modifier: Modifier = Modifier, onArtwork: () -> Unit = {}, followDelayMs: Long = 2_000,
    playing: Boolean = false, lyricSize: LyricSize = LyricSize.MEDIUM,
    playbackClock: () -> Long = { SystemClock.elapsedRealtime() }) {
    val feedback = LocalTactileFeedback.current
    var follow by remember(lyrics) { mutableStateOf(true) }
    var dragging by remember(lyrics) { mutableStateOf(false) }
    var interaction by remember(lyrics) { mutableIntStateOf(0) }
    var showTranslation by rememberSaveable { mutableStateOf(true) }
    var showRomanization by rememberSaveable { mutableStateOf(false) }
    val lines = lyrics.lines
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val timeline = remember(lyrics) { LyricTimeline(lyrics) }
    val initialInterval = remember(timeline, position) { timeline.interval(position) }
    var currentInterval by remember(timeline, position, playing) { mutableIntStateOf(initialInterval) }
    val active = timeline.line(currentInterval)
    val smoothPosition = remember(lyrics) { mutableLongStateOf(position) }
    val smoothBase = remember(lyrics) { mutableLongStateOf(position) }
    val clock by rememberUpdatedState(playbackClock)
    val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
    val wordSweepAllowed = motionAllowed
    LaunchedEffect(lyrics, playing, position, wordSweepAllowed) {
        smoothBase.longValue = position
        smoothPosition.longValue = position
        if (!playing || lyrics.kind != "synced" || lines.isEmpty()) return@LaunchedEffect
        val anchor = clock()
        while (isActive) {
            val current = position + (clock() - anchor).coerceAtLeast(0L)
            if (smoothPosition.longValue != current) smoothPosition.longValue = current
            currentInterval = timeline.interval(current, currentInterval)
            val waitMs = timeline.nextDelayMs(current, wordSweepAllowed, currentInterval) ?: break
            delay(waitMs)
            val after = position + (clock() - anchor).coerceAtLeast(0L)
            if (after <= current) break
        }
    }
    val scale = lyricSize.scale
    val mainStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = (17 * scale).sp, lineHeight = (24 * scale).sp, letterSpacing = 0.sp,
        fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, lineBreak = LineBreak.Heading,
    )
    val secondaryStyle = mainStyle.copy(
        fontSize = (14 * scale).sp, lineHeight = (20 * scale).sp, fontWeight = FontWeight.Normal,
    )
    val timeStyle = MaterialTheme.typography.labelSmall.copy(
        fontSize = 11.sp, fontFamily = FontFamily.Monospace, letterSpacing = 0.sp, textAlign = TextAlign.Center,
    )
    val toggleVisualsLabel = stringResource(R.string.lyric_vp_toggle_lyrics_animation)
    val viewArtworkLabel = stringResource(R.string.lyric_vp_view_artwork)
    val hasTranslation = remember(lines) { lines.any { !it.translation.isNullOrBlank() } }
    val hasRomanization = remember(lines) { lines.any { !it.romanization.isNullOrBlank() } }
    val hasLanguageChips = hasTranslation || hasRomanization
    val browsing = !follow && lyrics.kind == "synced"
    val resumeFollow = @Composable {
        IconButton({ follow = true }, Modifier.size(48.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = .82f), WildStringShapes.pill).testTag("lyric-resume-follow")) {
            Icon(Icons.Default.MyLocation, stringResource(R.string.lyric_vp_resume_follow), tint = MaterialTheme.colorScheme.tertiary)
        }
    }
    Column(modifier.testTag("lyrics-viewport").clipToBounds().semantics {
        customActions = listOf(CustomAccessibilityAction(toggleVisualsLabel) { onBlank(); true },
            CustomAccessibilityAction(viewArtworkLabel) { onArtwork(); true })
    }) {
        if (hasLanguageChips) Row(Modifier.fillMaxWidth().testTag("lyric-language-toolbar"), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp)) { if (browsing) resumeFollow() }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                if (hasTranslation)
                    FilterPill(
                        stringResource(R.string.lyric_vp_translation), showTranslation,
                        { showTranslation = !showTranslation }, Modifier.testTag("lyric-translation-toggle"),
                    )
                if (hasRomanization)
                    FilterPill(
                        stringResource(R.string.lyric_vp_romanization), showRomanization,
                        { showRomanization = !showRomanization }, Modifier.testTag("lyric-romanization-toggle"),
                    )
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).testTag("lyric-content").pointerInput(onBlank, onArtwork) {
            detectTapGestures(onLongPress = { onArtwork() }, onTap = { onBlank() })
        }) {
        val baseTopPadding = 24.dp
        val baseTopPaddingPx = with(density) { baseTopPadding.toPx() }
        val viewportHeightPx = with(density) { maxHeight.toPx() }
        // Keep both sides clear even before dragging so opening the preview never reflows a verse.
        val sideInset = remember(lines, lyrics.kind, measurer, timeStyle) {
            if (lyrics.kind != "synced") 12.dp else {
                val latest = lines.maxOfOrNull { it.timeMs ?: 0L } ?: 0L
                val timeWidth = measurer.measure(formatTime(latest), timeStyle).size.width
                with(density) { maxOf(48.dp, timeWidth.toDp() + 8.dp) }
            }
        }
        val verticalInset = 14.dp
        val lineGap = 4.dp
        val textWidth = (constraints.maxWidth - 2 * with(density) { sideInset.roundToPx() }).coerceAtLeast(1)
        val offsets = remember(lines, showTranslation, showRomanization, measurer, textWidth, mainStyle, secondaryStyle) {
            val width = Constraints.fixedWidth(textWidth)
            val padding = with(density) { verticalInset.roundToPx() * 2 }
            val gap = with(density) { lineGap.roundToPx() }
            val minimum = with(density) { 48.dp.roundToPx() }
            val tops = IntArray(lines.size + 1)
            lines.forEachIndexed { index, line ->
                val source = line.sourceText
                var height = padding + if (source.isBlank()) with(density) { mainStyle.lineHeight.roundToPx() }
                    else measurer.measure(source, mainStyle, constraints = width).size.height
                if (showTranslation && !line.translation.isNullOrBlank())
                    height += gap + measurer.measure(line.translation, secondaryStyle, constraints = width).size.height
                if (showRomanization && !line.romanization.isNullOrBlank())
                    height += gap + measurer.measure(line.romanization, secondaryStyle, constraints = width).size.height
                tops[index + 1] = tops[index] + height.coerceAtLeast(minimum)
            }
            tops
        }
        fun measuredHeight(index: Int) = offsets[index + 1] - offsets[index]
        val totalContentHeightPx = offsets.last()
        val isShortLyrics = totalContentHeightPx <= viewportHeightPx - baseTopPaddingPx * 2f
        val topPadding = if (isShortLyrics) {
            with(density) { ((viewportHeightPx - totalContentHeightPx) / 2f).coerceAtLeast(baseTopPaddingPx).toDp() }
        } else {
            maxHeight / 2
        }
        val bottomPadding = if (isShortLyrics) topPadding else maxHeight / 2
        val topPaddingPx = with(density) { topPadding.toPx() }
        val centerOffsetPx = viewportHeightPx / 2f - topPaddingPx
        val topRestCenterPx = (viewportHeightPx / 2f - baseTopPaddingPx).coerceAtLeast(0f)
        val topRestScrollPx = if (isShortLyrics) 0f else (topPaddingPx - baseTopPaddingPx).coerceAtLeast(0f)
        fun lineCenterFromTop(index: Int) = offsets[index] + measuredHeight(index) / 2f
        fun scrollPosForOffsetFromTop(offsetFromTopPx: Float): Pair<Int, Int> {
            if (lines.isEmpty()) return 0 to 0
            var remaining = offsetFromTopPx.roundToInt().coerceAtLeast(0)
            for (i in 0 until lines.lastIndex) {
                val h = measuredHeight(i)
                if (remaining < h) return i to remaining
                remaining -= h
            }
            return lines.lastIndex to remaining
        }
        val list = remember(lyrics) {
            if (active > 0 && active in lines.indices && lineCenterFromTop(active) > topRestCenterPx) {
                LazyListState(active, (measuredHeight(active) / 2f - centerOffsetPx).roundToInt())
            } else {
                val (firstIndex, firstOffset) = scrollPosForOffsetFromTop(topRestScrollPx)
                LazyListState(firstIndex, firstOffset)
            }
        }
        val candidate by remember(list) {
            derivedStateOf {
                val layout = list.layoutInfo
                val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
                layout.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2 - center) }?.index
            }
        }
        var initialPlaced by remember(lyrics) { mutableStateOf(false) }
        suspend fun centerLine(index: Int, animate: Boolean = true) {
            val shouldAnimate = animate && motionAllowed
            val layout = snapshotFlow { list.layoutInfo }.first { it.visibleItemsInfo.isNotEmpty() }
            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
            val shouldStayAtTop = isShortLyrics || index <= 0 || lineCenterFromTop(index) <= topRestCenterPx
            if (shouldStayAtTop) {
                val (targetIndex, targetOffset) = scrollPosForOffsetFromTop(topRestScrollPx)
                val item0 = layout.visibleItemsInfo.firstOrNull { it.index == 0 }
                if (!shouldAnimate) {
                    if (item0 != null) {
                        val distance = item0.offset + topRestScrollPx
                        if (abs(distance) > .5f) list.scrollBy(distance)
                    } else {
                        list.scrollToItem(targetIndex, targetOffset)
                    }
                    return
                }
                if (item0 != null) {
                    val distance = item0.offset + topRestScrollPx
                    if (abs(distance) > .5f) {
                        list.animateScrollBy(distance, WildStringMotion.lyricFollow)
                    }
                } else {
                    list.animateScrollToItem(targetIndex, targetOffset)
                }
                return
            }
            val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
            if (!shouldAnimate) {
                if (item != null) {
                    val distance = item.offset + item.size / 2f - center
                    if (abs(distance) > .5f) list.scrollBy(distance)
                } else {
                    list.scrollToItem(index, (measuredHeight(index) / 2f - center).roundToInt())
                }
                return
            }
            if (item != null) {
                val distance = item.offset + item.size / 2f - center
                if (abs(distance) > .5f)
                    list.animateScrollBy(distance, WildStringMotion.lyricFollow)
            } else {
                // One animation, with the destination height measured before scrolling.
                list.animateScrollToItem(index, (measuredHeight(index) / 2f - center).roundToInt())
            }
        }
        LaunchedEffect(list, lyrics) { list.interactionSource.interactions.collect {
            when (it) {
                is DragInteraction.Start -> { dragging = true; follow = false; interaction++ }
                is DragInteraction.Stop, is DragInteraction.Cancel -> { dragging = false; interaction++ }
            }
        } }
        LaunchedEffect(follow, dragging, list.isScrollInProgress, interaction, lyrics, followDelayMs, playing) {
            // Pause suspends the timer. Scrolling or a new drag cancels it and starts over.
            if (!follow && !dragging && !list.isScrollInProgress && playing && lyrics.kind == "synced") {
                delay(followDelayMs.coerceAtLeast(1_000)); follow = true
            }
        }
        LaunchedEffect(active, follow, lyrics, offsets, maxHeight) {
            if (lines.isEmpty()) return@LaunchedEffect
            if (follow && active >= 0) {
                centerLine(active, animate = initialPlaced)
                initialPlaced = true
            } else if (active < 0) {
                if (follow) centerLine(0, animate = false)
                initialPlaced = true
            }
        }
        val fadeEdge = with(density) { 44.dp.toPx() }
        val showTopFade by remember(list, topRestScrollPx) {
            derivedStateOf {
                val first = list.layoutInfo.visibleItemsInfo.firstOrNull() ?: return@derivedStateOf false
                first.index > 0 || first.offset < -topRestScrollPx - 1f
            }
        }
        LazyColumn(state = list, contentPadding = PaddingValues(top = topPadding, bottom = bottomPadding),
            modifier = Modifier.fillMaxSize().testTag("lyric-scroll")
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    if (size.height > fadeEdge * 2) {
                        val topRatio = if (showTopFade) (fadeEdge / size.height).coerceIn(0f, 0.25f) else 0f
                        val bottomRatio = (1f - (fadeEdge / size.height).coerceIn(0f, 0.25f)).coerceIn(0.75f, 1f)
                        drawRect(
                            brush = Brush.verticalGradient(
                                0f to if (showTopFade) Color.Transparent else Color.Black,
                                topRatio to Color.Black,
                                bottomRatio to Color.Black,
                                1f to Color.Transparent,
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    }
                }) {
            items(lines.size) { index ->
                val line = lines[index]
                // Only the line at the playback position is emphasized. Manual browsing moves the viewport.
                val highlighted = active == index
                val targetScale = if (highlighted) 1.06f else 1f
                val emphasis = if (motionAllowed) animateFloatAsState(
                    targetScale, MaterialTheme.motionScheme.fastSpatialSpec(), label = "lyric-emphasis",
                ) else null
                val intensity = when {
                    active < 0 || highlighted || lyrics.kind == "plain" -> 1f
                    kotlin.math.abs(active - index) == 1 -> .72f
                    else -> .5f
                }
                val target = line.timeMs?.takeIf { browsing && candidate == index }
                val preview = if (target != null) Modifier.background(
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .55f), WildStringShapes.row,
                ) else Modifier
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("lyric-row-$index")
                    .semantics { selected = highlighted }.then(preview), contentAlignment = Alignment.Center) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = sideInset, vertical = verticalInset)
                        .graphicsLayer {
                            scaleX = emphasis?.value ?: targetScale
                            scaleY = scaleX
                            alpha = intensity
                        },
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(lineGap)) {
                        val textModifier = Modifier.fillMaxWidth().then(if (line.timeMs != null) Modifier.combinedClickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = toggleVisualsLabel, onLongClickLabel = viewArtworkLabel,
                            onLongClick = onArtwork, hapticFeedbackEnabled = false, onClick = onBlank) else Modifier)
                        val originalColor = MaterialTheme.colorScheme.onSurface
                        val secondaryColor = if (highlighted) MaterialTheme.colorScheme.onSurface.copy(alpha = .8f) else MaterialTheme.colorScheme.onSurfaceVariant
                        LyricLineText(
                            line = line,
                            highlighted = highlighted,
                            playing = playing,
                            position = position,
                            smoothBase = smoothBase,
                            smoothPosition = smoothPosition,
                            style = mainStyle,
                            color = originalColor,
                            modifier = Modifier.testTag("lyric-line-$index").then(textModifier),
                        )
                        if (showTranslation && !line.translation.isNullOrBlank())
                            Text(line.translation, Modifier.testTag("lyric-translation-$index").then(textModifier), style = secondaryStyle,
                                color = secondaryColor)
                        if (showRomanization && !line.romanization.isNullOrBlank())
                            Text(line.romanization, Modifier.testTag("lyric-romanization-$index").then(textModifier), style = secondaryStyle,
                                color = secondaryColor)
                    }
                    if (target != null) {
                        val time = formatTime(target)
                        Row(Modifier.matchParentSize().testTag("lyric-seek-preview"), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(time, Modifier.width(sideInset).testTag("lyric-seek-time"), style = timeStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            IconButton({ feedback(TactileKind.Tap); onSeek(target); follow = true }, Modifier.size(48.dp).testTag("lyric-seek-confirm")) {
                                Icon(Icons.Default.PlayArrow, stringResource(R.string.lyric_vp_jump_to_time, time))
                            }
                        }
                    }
                }
            }
        }
        if (browsing && !hasLanguageChips) resumeFollow()
        }
    }
}

@Composable
private fun LyricLineText(
    line: LyricLine,
    highlighted: Boolean,
    playing: Boolean,
    position: Long,
    smoothBase: LongState,
    smoothPosition: LongState,
    style: TextStyle,
    color: Color,
    modifier: Modifier,
) {
    val words = line.words
    val source = line.sourceText
    if (source.isBlank()) {
        Box(modifier.height(with(LocalDensity.current) { style.lineHeight.toDp() }), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.MusicNote, stringResource(R.string.lib_mgmt_interlude), tint = color)
        }
        return
    }
    if (words.isNullOrEmpty() || !highlighted) {
        Text(source, modifier, style = style, color = color)
        return
    }
    val renderPosition = if (playing && smoothBase.longValue == position) smoothPosition.longValue else position
    val baseColor = MaterialTheme.colorScheme.onSurface
    val accentColor = MaterialTheme.colorScheme.tertiary
    // Word timestamps may omit spaces or punctuation. Tint the source without changing its layout.
    val text = buildAnnotatedString {
        append(source)
        var cursor = 0
        words.forEach { word ->
            val start = source.indexOf(word.text, cursor)
            if (start < 0) return@forEach
            cursor = start + word.text.length
            val progress = ((renderPosition - word.startMs).toFloat() / (word.endMs - word.startMs).coerceAtLeast(1)).coerceIn(0f, 1f)
            val wordColor = androidx.compose.ui.graphics.lerp(baseColor, accentColor, progress)
            addStyle(SpanStyle(color = wordColor), start, cursor)
        }
    }
    Text(text, modifier, style = style, color = color)
}
