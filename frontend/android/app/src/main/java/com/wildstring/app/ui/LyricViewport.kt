package com.wildstring.app.ui

import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import android.os.SystemClock
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.LongState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Constraints
import com.wildstring.app.data.LyricLine
import com.wildstring.app.data.LyricSize
import com.wildstring.app.data.Lyrics
import com.wildstring.app.data.formatTime
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun activeLyricIndex(lyrics: Lyrics, positionMs: Long): Int =
    if (lyrics.kind == "synced") lyrics.lines.indexOfLast { (it.timeMs ?: Long.MAX_VALUE) <= positionMs } else -1

internal fun nextLyricUpdateDelayMs(lyrics: Lyrics, positionMs: Long, wordSweepAllowed: Boolean): Long? {
    if (lyrics.kind != "synced" || lyrics.lines.isEmpty()) return null
    val activeIndex = activeLyricIndex(lyrics, positionMs)
    val activeWords = lyrics.lines.getOrNull(activeIndex)?.words?.takeIf { it.isNotEmpty() }
    val nextLineStart = lyrics.lines.mapNotNull { it.timeMs }.filter { it > positionMs }.minOrNull()
    if (wordSweepAllowed && activeWords != null) {
        val sweepStart = activeWords.minOf { it.startMs }
        val sweepEnd = activeWords.maxOf { it.endMs }
        if (positionMs in sweepStart until sweepEnd) return 16L
        if (positionMs < sweepStart) {
            val nextTarget = if (nextLineStart != null) minOf(sweepStart, nextLineStart) else sweepStart
            return (nextTarget - positionMs).coerceAtLeast(16L)
        }
    }
    return nextLineStart?.let { (it - positionMs).coerceAtLeast(16L) }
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
    val smoothPosition = remember(lyrics) { mutableLongStateOf(position) }
    val smoothBase = remember(lyrics) { mutableLongStateOf(position) }
    val clock by rememberUpdatedState(playbackClock)
    val wordSweepAllowed = playbackMotionAllowed()
    LaunchedEffect(lyrics, playing, position, wordSweepAllowed) {
        smoothBase.longValue = position
        smoothPosition.longValue = position
        if (!playing || lyrics.kind != "synced" || lines.isEmpty()) return@LaunchedEffect
        val anchor = clock()
        while (isActive) {
            val current = position + (clock() - anchor).coerceAtLeast(0L)
            if (smoothPosition.longValue != current) smoothPosition.longValue = current
            val waitMs = nextLyricUpdateDelayMs(lyrics, current, wordSweepAllowed) ?: break
            delay(waitMs)
            val after = position + (clock() - anchor).coerceAtLeast(0L)
            if (after <= current) break
        }
    }
    val scale = lyricSize.scale
    val mainStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = (22 * scale).sp, lineHeight = (34 * scale).sp,
        fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    val secondaryStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = (15 * scale).sp, lineHeight = (23 * scale).sp,
        textAlign = TextAlign.Center)
    val active by remember(lyrics, playing, position) {
        derivedStateOf {
            val current = if (playing && smoothBase.longValue == position) smoothPosition.longValue else position
            activeLyricIndex(lyrics, current)
        }
    }
    val toggleVisualsLabel = stringResource(R.string.lyric_vp_toggle_lyrics_animation)
    val viewArtworkLabel = stringResource(R.string.lyric_vp_view_artwork)
    val selectLineTimeLabel = stringResource(R.string.lyric_vp_select_line_time)
    val hasLanguageChips = remember(lines) { lines.any { !it.translation.isNullOrBlank() || !it.romanization.isNullOrBlank() } }
    Column(modifier.testTag("lyrics-viewport").clipToBounds().semantics {
        customActions = listOf(CustomAccessibilityAction(toggleVisualsLabel) { onBlank(); true },
            CustomAccessibilityAction(viewArtworkLabel) { onArtwork(); true })
    }) {
        if (hasLanguageChips) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("lyric-language-toolbar"), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            if (lines.any { !it.translation.isNullOrBlank() })
                FilterChip(showTranslation, { showTranslation = !showTranslation }, { Text(stringResource(R.string.lyric_vp_translation)) }, modifier = Modifier.testTag("lyric-translation-toggle"))
            if (lines.any { !it.romanization.isNullOrBlank() })
                FilterChip(showRomanization, { showRomanization = !showRomanization }, { Text(stringResource(R.string.lyric_vp_romanization)) }, modifier = Modifier.testTag("lyric-romanization-toggle"))
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).testTag("lyric-content").pointerInput(onBlank, onArtwork) {
            detectTapGestures(onLongPress = { onArtwork() }, onTap = { onBlank() })
        }) {
        val baseTopPadding = 24.dp
        val baseTopPaddingPx = with(density) { baseTopPadding.toPx() }
        val viewportHeightPx = with(density) { maxHeight.toPx() }
        val textWidth = with(density) { (maxWidth - 80.dp).coerceAtLeast(1.dp).roundToPx() }
        fun measuredHeight(index: Int): Int {
            val line = lines[index]
            val extra = listOfNotNull(
                line.translation?.takeIf { showTranslation && it.isNotBlank() },
                line.romanization?.takeIf { showRomanization && it.isNotBlank() })
            val original = measurer.measure(AnnotatedString(line.text.ifBlank { "♪" }), mainStyle,
                constraints = Constraints(maxWidth = textWidth)).size.height
            return original + extra.sumOf { measurer.measure(AnnotatedString(it), secondaryStyle,
                constraints = Constraints(maxWidth = textWidth)).size.height } +
                with(density) { (28.dp + 4.dp * extra.size).roundToPx() }
        }
        val totalContentHeightPx = remember(lines, showTranslation, showRomanization, textWidth, scale) {
            (0 until lines.size).sumOf { measuredHeight(it) }
        }
        val isShortLyrics = totalContentHeightPx in 1 until (viewportHeightPx - baseTopPaddingPx * 2f).roundToInt().coerceAtLeast(1)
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
        fun lineCenterFromTop(index: Int): Float {
            var sum = 0
            for (i in 0 until index) sum += measuredHeight(i)
            return sum + measuredHeight(index) / 2f
        }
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
            val layout = snapshotFlow { list.layoutInfo }.first { it.visibleItemsInfo.isNotEmpty() }
            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
            val shouldStayAtTop = isShortLyrics || index <= 0 || lineCenterFromTop(index) <= topRestCenterPx
            if (shouldStayAtTop) {
                val (targetIndex, targetOffset) = scrollPosForOffsetFromTop(topRestScrollPx)
                val item0 = layout.visibleItemsInfo.firstOrNull { it.index == 0 }
                if (!animate) {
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
                        list.animateScrollBy(distance, tween(480, easing = FastOutSlowInEasing))
                    }
                } else {
                    list.animateScrollToItem(targetIndex, targetOffset)
                }
                return
            }
            val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
            if (!animate) {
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
                    list.animateScrollBy(distance, tween(480, easing = FastOutSlowInEasing))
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
        LaunchedEffect(active, follow, lyrics, showTranslation, showRomanization, textWidth, maxHeight) {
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
                Column(Modifier.fillMaxWidth().testTag("lyric-row-$index").padding(horizontal = 40.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val selectLine = { onBlank(); Unit }
                    val selection = if (line.timeMs != null) Modifier.combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = selectLineTimeLabel, onLongClickLabel = viewArtworkLabel,
                        onLongClick = onArtwork, hapticFeedbackEnabled = false, onClick = selectLine) else Modifier
                    val translation = line.translation?.takeIf { showTranslation && it.isNotBlank() }
                    val originalColor = if (lyrics.kind == "plain" || highlighted) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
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
                        modifier = Modifier.testTag("lyric-line-$index").then(selection),
                    )
                    if (translation != null)
                        Text(translation, Modifier.testTag("lyric-translation-$index").then(selection), style = secondaryStyle,
                            color = secondaryColor)
                    if (showRomanization && !line.romanization.isNullOrBlank())
                        Text(line.romanization, Modifier.testTag("lyric-romanization-$index").then(selection), style = secondaryStyle,
                            color = secondaryColor)
                }
            }
        }
        if (!follow) {
            TextButton({ follow = true }, Modifier.align(Alignment.TopStart)) { Text(stringResource(R.string.lyric_vp_resume_follow), style = MaterialTheme.typography.labelMedium) }
            val target = candidate?.let { lines.getOrNull(it)?.timeMs }
            if (target != null) Row(Modifier.align(Alignment.Center).fillMaxWidth().testTag("lyric-seek-preview"),
                verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(target), fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider(Modifier.weight(1f).padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f))
                IconButton({ feedback(TactileKind.Tap); onSeek(target); follow = true }, Modifier.testTag("lyric-seek-confirm")) {
                    Icon(Icons.Default.PlayArrow, stringResource(R.string.lyric_vp_jump_to_time, formatTime(target)))
                }
            }
        }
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
    if (words.isNullOrEmpty() || !highlighted) {
        Text(line.text.ifBlank { "♪" }, modifier, style = style, color = color)
        return
    }
    val renderPosition = if (playing && smoothBase.longValue == position) smoothPosition.longValue else position
    val baseColor = MaterialTheme.colorScheme.onSurface
    val accentColor = MaterialTheme.colorScheme.tertiary
    val text = buildAnnotatedString {
        words.forEach { word ->
            val progress = ((renderPosition - word.startMs).toFloat() / (word.endMs - word.startMs).coerceAtLeast(1)).coerceIn(0f, 1f)
            val wordColor = androidx.compose.ui.graphics.lerp(baseColor, accentColor, progress)
            withStyle(SpanStyle(color = wordColor)) { append(word.text) }
        }
    }
    Text(text, modifier, style = style, color = color)
}
