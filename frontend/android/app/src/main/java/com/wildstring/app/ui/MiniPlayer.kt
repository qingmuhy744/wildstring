package com.wildstring.app.ui

import com.wildstring.app.R
import com.wildstring.app.data.Track
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow

internal val CatalogRailWidth = 80.dp

private class QueueHistory(var index: Int, var direction: Int = 1)

@Composable internal fun MiniPlayer(
    vm: MusicViewModel,
    state: MusicState,
    onQueue: () -> Unit,
    onCast: (() -> Unit)? = null,
    includeBottomInset: Boolean = false,
    underRail: Boolean = false,
    expand: () -> Unit,
) {
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val track = castState.displayedTrack(state.current)
    if (track == null && castState.remoteTrackId == null) return
    val casting = castState.isCasting
    val castTarget = castState.activeTarget
    val podcast = track?.isPodcast == true
    val effectivePlaying = if (casting) {
        castState.activeState?.state in setOf("playing", "buffering")
    } else {
        state.playing || (podcast && state.buffering && vm.controller?.playWhenReady == true)
    }
    val effectiveDuration = if (casting) {
        castState.activeState?.durationMs?.takeIf { it > 0L } ?: track?.durationMs ?: 0L
    } else {
        state.duration.takeIf { it > 0L } ?: track?.durationMs ?: 0L
    }
    val remotePosition = if (casting) castState.activeState?.positionMs else null
    val colors = MaterialTheme.colorScheme
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val currentQueueIndex = remember(state.entryId, state.queue) {
        state.queue.indexOfFirst { it.entryId == state.entryId }
    }
    val history = remember { QueueHistory(currentQueueIndex) }
    val previous = history.index
    val slideDirection = if (currentQueueIndex >= 0 && previous >= 0 && currentQueueIndex != previous) {
        if (currentQueueIndex < previous) -1 else 1
    } else history.direction
    SideEffect {
        if (currentQueueIndex >= 0) history.index = currentQueueIndex
        history.direction = slideDirection
    }
    val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
    var rawDragX by remember { mutableFloatStateOf(0f) }
    var draggingX by remember { mutableStateOf(false) }
    val targetDragX = if (draggingX) rawDragX * 0.35f else 0f
    val animatedDragX = animateFloatAsState(
        targetValue = targetDragX,
        animationSpec = if (!motionAllowed || draggingX) snap() else spring(stiffness = Spring.StiffnessMediumLow),
        label = "mini-player-drag-x",
    )
    val dragX = if (motionAllowed) animatedDragX.value else targetDragX
    val previousTrack = tactile {
        history.direction = -1
        vm.previous()
    }
    val nextTrack = tactile {
        history.direction = 1
        vm.next()
    }
    MiniPlayerBar(
        modifier = Modifier.fillMaxWidth().testTag("mini-player")
            .trackSwipeGestures(
                enabled = true,
                onPrevious = previousTrack,
                onNext = nextTrack,
                onDragOffset = { offset, active ->
                    rawDragX = offset
                    draggingX = active
                },
            ),
        includeBottomInset = includeBottomInset,
        underRail = underRail,
        book = false,
        positionMs = vm.position,
        remotePositionMs = remotePosition,
        durationMs = effectiveDuration,
        metadata = { coverGap ->
            val trackModifier = Modifier.fillMaxWidth().testTag("mini-player-open")
                .drawWithContent {
                    withTransform({ translate(left = dragX) }) {
                        this@drawWithContent.drawContent()
                    }
                }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = tactile(expand))
            val trackContent: @Composable (Track?) -> Unit = { currentTrack ->
                val title = currentTrack?.title ?: stringResource(R.string.cast_remote_playback)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(coverGap),
                ) {
                    val cover = Modifier.playerElement("cover").testTag("mini-player-cover")
                    if (phone) {
                        val position = vm.position.collectAsStateWithLifecycle()
                        Box(cover.drawBehind {
                            val stroke = 2.dp.toPx()
                            val arc = if (effectiveDuration > 0L) {
                                ((remotePosition ?: position.value).toFloat() / effectiveDuration).coerceIn(0f, 1f) * 360f
                            } else 0f
                            inset(stroke / 2) {
                                drawCircle(colors.outlineVariant, style = Stroke(stroke))
                                if (arc > 0f) drawArc(colors.primary, -90f, arc, false, style = Stroke(stroke, cap = StrokeCap.Round))
                            }
                        }.padding(3.dp)) {
                            Surface(shape = CircleShape, color = colors.surfaceContainerHighest) {
                                Cover(vm, currentTrack?.coverId, title, Modifier.size(36.dp))
                            }
                        }
                    } else {
                        Surface(
                            modifier = cover,
                            shape = RoundedCornerShape(8.dp),
                            color = colors.surfaceContainerHighest,
                            border = BorderStroke(1.dp, colors.outlineVariant),
                        ) {
                            Cover(vm, currentTrack?.coverId, title, Modifier.size(44.dp))
                        }
                    }
                    Column(Modifier.weight(1f).padding(vertical = 2.dp)) {
                        Text(title, Modifier.playerElement("title").testTag("mini-player-title"), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val castingLabel = if (casting) {
                            stringResource(R.string.cast_casting_to, checkNotNull(castTarget).displayName)
                        } else {
                            null
                        }
                        Text(
                            text = castingLabel ?: currentTrack?.artist.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (castingLabel != null) colors.tertiary else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = if (castingLabel != null) Modifier.testTag("mini-player-cast-status") else Modifier,
                        )
                    }
                }
            }
            if (!motionAllowed || casting) {
                Box(trackModifier) { trackContent(track) }
            } else {
                AnimatedContent(
                    targetState = track,
                    modifier = trackModifier,
                    transitionSpec = {
                        val dir = slideDirection
                        (fadeIn(tween(220)) + slideInHorizontally(tween(240, easing = FastOutSlowInEasing)) { fullWidth -> dir * (fullWidth / 4) })
                            .togetherWith(fadeOut(tween(150)) + slideOutHorizontally(tween(220, easing = FastOutSlowInEasing)) { fullWidth -> -dir * (fullWidth / 4) })
                    },
                    contentKey = { it?.id },
                    label = "mini-player-track",
                ) { trackContent(it) }
            }
        },
        transport = { expanded ->
            if (expanded && podcast) {
                PlaybackSkipButton(
                    rewind = true,
                    onClick = tactile { vm.seek((remotePosition ?: vm.position.value) - 15_000L) },
                    modifier = Modifier.testTag("mini-player-rewind"),
                    enabled = !castState.waitingForDirectStart,
                )
            } else if (expanded && track != null) {
                IconButton(
                    onClick = previousTrack,
                    modifier = Modifier.size(48.dp).testTag("mini-player-previous"),
                    enabled = !castState.waitingForDirectStart,
                ) {
                    Icon(Icons.Default.SkipPrevious, stringResource(R.string.previous_track))
                }
            }
            MiniPlaybackButton(
                playing = effectivePlaying,
                waiting = castState.waitingForDirectStart,
                buffering = podcast && (if (casting) castState.activeState?.state == "buffering" else state.buffering),
                onToggle = vm::toggle,
                flat = phone,
                modifier = Modifier.testTag("mini-player-toggle"),
            )
            if (expanded && podcast) {
                PlaybackSkipButton(
                    rewind = false,
                    onClick = tactile {
                        val target = (remotePosition ?: vm.position.value) + 30_000L
                        vm.seek(if (effectiveDuration > 0L) target.coerceAtMost(effectiveDuration) else target)
                    },
                    modifier = Modifier.testTag("mini-player-forward"),
                    enabled = !castState.waitingForDirectStart,
                )
            } else if (expanded && track != null) {
                IconButton(
                    onClick = nextTrack,
                    modifier = Modifier.size(48.dp).testTag("mini-player-next"),
                    enabled = !castState.waitingForDirectStart,
                ) {
                    Icon(Icons.Default.SkipNext, stringResource(R.string.next_track))
                }
            }
        },
        actions = { expanded ->
            if (expanded && track != null && !podcast) {
                Box(Modifier.testTag("mini-player-favorite")) {
                    FavoriteControl(track.loved, track.id in state.pendingFavorites, tactile { vm.favorite(track) })
                }
            }
            if (onCast != null) MiniCastButton(casting, onCast)
            IconButton(tactile(onQueue), Modifier.size(48.dp).testTag("mini-player-queue")) {
                val label = if (podcast) R.string.pod_player_queue_label else R.string.play_queue
                Icon(Icons.AutoMirrored.Filled.QueueMusic, stringResource(label), tint = colors.onSurfaceVariant)
            }
        },
    )
}

@Composable
private fun MiniPlayerBar(
    modifier: Modifier,
    includeBottomInset: Boolean,
    underRail: Boolean,
    book: Boolean,
    positionMs: StateFlow<Long>,
    durationMs: Long,
    remotePositionMs: Long? = null,
    metadata: @Composable (coverGap: Dp) -> Unit,
    transport: @Composable (expanded: Boolean) -> Unit,
    actions: @Composable (expanded: Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val coverWidth = if (book) 32.dp else 44.dp
    val start = if (underRail) (CatalogRailWidth - coverWidth) / 2 else if (pad) 16.dp else 7.dp
    val bottomInset = if (includeBottomInset) {
        Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
    } else Modifier
    Surface(
        modifier = if (pad) modifier else modifier.then(bottomInset).padding(horizontal = 10.dp),
        color = if (pad) colors.surfaceContainer else colors.surfaceContainerHigh,
        shape = if (pad) androidx.compose.ui.graphics.RectangleShape else RoundedCornerShape(26.dp),
        shadowElevation = if (pad) 0.dp else 3.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            if (pad) HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val expanded = pad && maxWidth >= 840.dp
                Row(
                    Modifier.fillMaxWidth().then(if (pad) bottomInset else Modifier)
                        .padding(vertical = if (pad) 6.dp else 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Keep both insets inside the weighted sides so the play button stays centred.
                    Box(Modifier.weight(1f).padding(start = start, end = 4.dp)) {
                        metadata(if (underRail) start + 16.dp else if (pad) 12.dp else 8.dp)
                    }
                    Row(
                        Modifier.miniPlayerActions(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) { transport(expanded) }
                    Row(
                        Modifier.then(if (expanded) Modifier.weight(1f) else Modifier)
                            .miniPlayerActions()
                            .padding(start = if (pad && !expanded) 12.dp else 0.dp, end = if (pad) 16.dp else 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (pad) 8.dp else 0.dp, Alignment.End),
                    ) { actions(expanded) }
                }
                if (pad || book) MiniPlayerProgress(
                    positionMs, durationMs, remotePositionMs, includeBottomInset,
                    Modifier.align(if (pad && includeBottomInset) Alignment.TopCenter else Alignment.BottomCenter)
                        .padding(horizontal = if (pad) 0.dp else 24.dp),
                )
            }
        }
    }
}

@Composable
private fun MiniPlayerProgress(
    positionMs: StateFlow<Long>,
    duration: Long,
    remotePosition: Long?,
    includeBottomInset: Boolean,
    modifier: Modifier,
) {
    val localPosition by positionMs.collectAsStateWithLifecycle()
    val position = remotePosition ?: localPosition
    val fraction = if (duration > 0L) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
    val colors = MaterialTheme.colorScheme
    if (fraction > 0f) {
        Box(modifier.fillMaxWidth().height(2.dp).background(colors.outlineVariant)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(colors.primary.copy(alpha = 0.9f)))
        }
    } else if (!includeBottomInset) {
        HorizontalDivider(
            modifier = modifier,
            thickness = 0.5.dp,
            color = colors.outlineVariant,
        )
    }
}

@Composable
internal fun MiniPlaybackButton(
    playing: Boolean,
    waiting: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier,
    buffering: Boolean = false,
    flat: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val action = stringResource(if (playing) R.string.pause else R.string.play)
    val status = stringResource(when {
        waiting || buffering -> R.string.playback_buffering
        playing -> R.string.playback_playing
        else -> R.string.playback_paused
    })
    val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
    FilledIconButton(
        onClick = tactile(onToggle),
        modifier = modifier.size(48.dp).semantics {
            contentDescription = action
            stateDescription = status
        },
        enabled = !waiting,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (flat) Color.Transparent else colors.primary,
            contentColor = if (flat) colors.onSurface else colors.onPrimary,
            disabledContainerColor = if (flat) Color.Transparent else colors.primaryContainer,
            disabledContentColor = if (flat) colors.onSurfaceVariant else colors.onPrimaryContainer,
        ),
    ) {
        if (waiting || delayed(buffering, 300)) {
            val indicator = Modifier.size(18.dp).clearAndSetSemantics {}
            if (motionAllowed) {
                CircularProgressIndicator(indicator, color = LocalContentColor.current, strokeWidth = 2.dp)
            } else {
                CircularProgressIndicator(progress = { .75f }, modifier = indicator, color = LocalContentColor.current, strokeWidth = 2.dp)
            }
        } else {
            val glyph: @Composable (Boolean) -> Unit = { isPlaying ->
                Icon(
                    if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    null,
                    Modifier.size(22.dp).offset(x = if (isPlaying) 0.dp else 1.dp),
                )
            }
            if (!motionAllowed) {
                glyph(playing)
            } else {
                val fade = tween<Float>(240, easing = FastOutSlowInEasing)
                AnimatedContent(
                    targetState = playing,
                    contentAlignment = Alignment.Center,
                    transitionSpec = {
                        (fadeIn(fade) + scaleIn(tween(240, easing = FastOutSlowInEasing), initialScale = .88f))
                            .togetherWith(fadeOut(fade)).using(null)
                    },
                    label = "mini-playback-icon",
                ) { glyph(it) }
            }
        }
    }
}

@Composable
private fun MiniCastButton(casting: Boolean, onCast: () -> Unit) {
    IconButton(tactile(onCast), Modifier.size(48.dp).testTag("mini-player-cast")) {
        Icon(
            if (casting) Icons.Default.CastConnected else Icons.Default.Cast,
            stringResource(R.string.cast_output_aria),
            tint = if (casting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun BookMiniPlayer(
    vm: MusicViewModel,
    bookState: BookPlaybackState,
    includeBottomInset: Boolean = false,
    underRail: Boolean = false,
    onCast: () -> Unit,
    onChapters: () -> Unit,
    expand: () -> Unit,
) {
    val book = bookState.book ?: return
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val chapterTitle = bookState.activeChapter?.title ?: book.title
    val subtitle = if (bookState.activeChapter != null) book.title else book.authors.joinToString(" · ")
    val previousChapter = remember(bookState.chapters, bookState.index) {
        bookState.chapters.lastOrNull { it.index < bookState.index && !it.hidden }
    }
    val selectPrevious = tactile {
        previousChapter?.let { vm.bookPlayback.selectChapter(it.index, bookState.playing) }
    }
    val selectNext = tactile(vm.bookPlayback::nextChapter)
    val waiting = bookState.loading || (bookState.casting && castState.waitingForDirectStart)
    val canSeek = bookState.activeChapter != null && !waiting && bookState.canSeek
    val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
    val chapterHistory = remember(book.id) { QueueHistory(bookState.index) }
    val previousIndex = chapterHistory.index
    val chapterSlideDirection = if (bookState.index >= 0 && previousIndex >= 0 && bookState.index != previousIndex) {
        if (bookState.index < previousIndex) -1 else 1
    } else chapterHistory.direction
    SideEffect {
        if (bookState.index >= 0) chapterHistory.index = bookState.index
        chapterHistory.direction = chapterSlideDirection
    }
    MiniPlayerBar(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("book-mini-player")
            .trackSwipeGestures(
                enabled = bookState.chapters.size > 1,
                onPrevious = selectPrevious,
                onNext = selectNext,
            ),
        includeBottomInset = includeBottomInset,
        underRail = underRail,
        book = true,
        positionMs = vm.bookPlayback.positionMs,
        durationMs = bookState.durationMs.takeIf { it > 0L } ?: bookState.activeChapter?.resolvedDurationMs ?: 0L,
        metadata = { coverGap ->
            val metadataModifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("book-mini-player-open")
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = tactile(expand),
                )
            val metadataContent: @Composable (String) -> Unit = { displayTitle ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(coverGap),
                ) {
                    BookCoverThumb(
                        vm = vm,
                        book = book,
                        modifier = Modifier.size(width = 32.dp, height = 44.dp),
                        cornerRadius = 6.dp,
                        monogramSize = 16.sp,
                    )
                    Column(Modifier.weight(1f).padding(vertical = 2.dp)) {
                        Text(
                            displayTitle,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (subtitle.isNotBlank()) {
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (!motionAllowed || bookState.casting) {
                Box(metadataModifier) { metadataContent(chapterTitle) }
            } else {
                AnimatedContent(
                    targetState = bookState.index to chapterTitle,
                    modifier = metadataModifier,
                    transitionSpec = {
                        val dir = chapterSlideDirection
                        (fadeIn(tween(220)) + slideInHorizontally(tween(240, easing = FastOutSlowInEasing)) { fullWidth -> dir * (fullWidth / 4) })
                            .togetherWith(fadeOut(tween(150)) + slideOutHorizontally(tween(220, easing = FastOutSlowInEasing)) { fullWidth -> -dir * (fullWidth / 4) })
                    },
                    contentKey = { (idx, title) -> "${book.id}:$idx:$title" },
                    label = "book-mini-player-chapter",
                ) { (_, displayTitle) -> metadataContent(displayTitle) }
            }
        },
        transport = { expanded ->
            if (expanded) {
                IconButton(
                    onClick = selectPrevious,
                    enabled = previousChapter != null && !waiting,
                    modifier = Modifier.size(48.dp).testTag("book-mini-player-previous"),
                ) {
                    Icon(Icons.Default.SkipPrevious, stringResource(R.string.books_prev_chapter))
                }
                PlaybackSkipButton(
                    rewind = true,
                    onClick = tactile { vm.bookPlayback.seekBy(-15_000L) },
                    modifier = Modifier.testTag("book-mini-player-rewind"),
                    enabled = canSeek,
                )
            }
            MiniPlaybackButton(
                playing = bookState.playing,
                waiting = waiting,
                buffering = bookState.buffering,
                onToggle = vm.bookPlayback::togglePlay,
                flat = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone,
                modifier = Modifier.testTag("book-mini-player-toggle"),
            )
            if (expanded) {
                PlaybackSkipButton(
                    rewind = false,
                    onClick = tactile { vm.bookPlayback.seekBy(30_000L) },
                    modifier = Modifier.testTag("book-mini-player-forward"),
                    enabled = canSeek,
                )
                IconButton(
                    onClick = selectNext,
                    enabled = bookState.index < bookState.chapters.lastIndex && !waiting,
                    modifier = Modifier.size(48.dp).testTag("book-mini-player-next"),
                ) {
                    Icon(Icons.Default.SkipNext, stringResource(R.string.books_next_chapter))
                }
            }
        },
        actions = {
            MiniCastButton(bookState.casting, onCast)
            IconButton(tactile(onChapters), Modifier.size(48.dp).testTag("book-mini-player-chapters")) {
                Icon(
                    Icons.AutoMirrored.Filled.QueueMusic,
                    stringResource(R.string.books_chapters),
                    tint = colors.onSurfaceVariant,
                )
            }
        },
    )
}
