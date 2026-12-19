package com.wildstring.app.ui

import com.wildstring.app.R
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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
    val effectivePlaying = if (casting) {
        castState.activeState?.state in setOf("playing", "buffering")
    } else {
        state.playing
    }
    val effectiveDuration = if (casting) {
        castState.activeState?.durationMs?.takeIf { it > 0L } ?: track?.durationMs ?: 0L
    } else {
        state.duration
    }
    val remotePosition = if (casting) castState.activeState?.positionMs else null
    val feedback = LocalTactileFeedback.current
    val colors = MaterialTheme.colorScheme
    val wide = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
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
    var rawDragX by remember { mutableFloatStateOf(0f) }
    var draggingX by remember { mutableStateOf(false) }
    val animatedDragX = animateFloatAsState(
        targetValue = if (draggingX) rawDragX * 0.35f else 0f,
        animationSpec = if (draggingX) snap() else spring(stiffness = Spring.StiffnessMediumLow),
        label = "mini-player-drag-x",
    )
    val barColor = colors.surfaceContainer
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("mini-player")
            .trackSwipeGestures(
                enabled = true,
                onPrevious = {
                    history.direction = -1
                    feedback(TactileKind.Tap)
                    vm.previous()
                },
                onNext = {
                    history.direction = 1
                    feedback(TactileKind.Tap)
                    vm.next()
                },
                onDragOffset = { offset, active ->
                    rawDragX = offset
                    draggingX = active
                },
            ),
        color = barColor,
        tonalElevation = 0.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = 0.5.dp,
                color = colors.outlineVariant.copy(alpha = 0.35f),
            )
            Box(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth()
                        .then(
                            if (includeBottomInset) {
                                Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                            } else {
                                Modifier
                            }
                        )
                        .padding(start = if (underRail) (CatalogRailWidth - 44.dp) / 2 else 16.dp, end = if (wide) 16.dp else 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AnimatedContent(
                        targetState = track,
                        modifier = Modifier.weight(1f).testTag("mini-player-open")
                            .drawWithContent {
                                withTransform({ translate(left = animatedDragX.value) }) {
                                    this@drawWithContent.drawContent()
                                }
                            }
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = tactile(expand)),
                        transitionSpec = {
                            val dir = slideDirection
                            if (casting) {
                                return@AnimatedContent androidx.compose.animation.EnterTransition.None
                                    .togetherWith(androidx.compose.animation.ExitTransition.None)
                            }
                            (fadeIn(tween(220)) + slideInHorizontally(tween(240, easing = FastOutSlowInEasing)) { fullWidth -> dir * (fullWidth / 4) })
                                .togetherWith(fadeOut(tween(150)) + slideOutHorizontally(tween(220, easing = FastOutSlowInEasing)) { fullWidth -> -dir * (fullWidth / 4) })
                        },
                        contentKey = { it?.id },
                        label = "mini-player-track",
                    ) { currentTrack ->
                        val title = currentTrack?.title ?: stringResource(R.string.cast_remote_playback)
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (underRail) (CatalogRailWidth - 44.dp) / 2 + 16.dp else 12.dp),
                        ) {
                            Surface(
                                modifier = Modifier.playerElement("cover").testTag("mini-player-cover"),
                                shape = RoundedCornerShape(8.dp),
                                color = colors.surfaceContainerHighest,
                                border = BorderStroke(1.dp, colors.outlineVariant),
                            ) {
                                Cover(vm, currentTrack?.coverId, title, Modifier.size(44.dp))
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
                                    color = if (castingLabel != null) colors.primary else colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = if (castingLabel != null) Modifier.testTag("mini-player-cast-status") else Modifier,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(4.dp))
                    Row(Modifier.miniPlayerActions(), verticalAlignment = Alignment.CenterVertically) {
                        MiniPlaybackButton(
                            playing = effectivePlaying,
                            waiting = castState.waitingForDirectStart,
                            onToggle = vm::toggle,
                            modifier = Modifier.testTag("mini-player-toggle"),
                        )
                        if (wide) Spacer(Modifier.width(12.dp))
                        if (onCast != null) {
                            MiniCastButton(casting, onCast)
                            if (wide) Spacer(Modifier.width(8.dp))
                        }
                        IconButton(tactile(onQueue), Modifier.testTag("mini-player-queue")) {
                            val label = if (track?.isPodcast == true) R.string.pod_player_queue_label else R.string.play_queue
                            Icon(Icons.AutoMirrored.Filled.QueueMusic, stringResource(label), tint = colors.onSurfaceVariant)
                        }
                    }
                }
                MiniPlayerProgress(
                    vm,
                    effectiveDuration,
                    remotePosition,
                    includeBottomInset,
                    Modifier.align(if (includeBottomInset) Alignment.TopCenter else Alignment.BottomCenter),
                )
            }
        }
    }
}

@Composable
private fun MiniPlayerProgress(
    vm: MusicViewModel,
    duration: Long,
    remotePosition: Long?,
    includeBottomInset: Boolean,
    modifier: Modifier = Modifier,
) {
    val localPosition by vm.position.collectAsStateWithLifecycle()
    val position = remotePosition ?: localPosition
    val fraction = if (duration > 0L) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
    MiniPlayerProgressTrack(fraction, includeBottomInset, modifier)
}

@Composable
private fun MiniPlayerProgressTrack(
    fraction: Float,
    includeBottomInset: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    if (fraction > 0f) {
        Box(modifier.fillMaxWidth().height(2.dp).background(colors.outlineVariant.copy(alpha = 0.35f))) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(colors.primary.copy(alpha = 0.9f)))
        }
    } else if (!includeBottomInset) {
        HorizontalDivider(
            modifier = modifier,
            thickness = 0.5.dp,
            color = colors.outlineVariant.copy(alpha = 0.35f),
        )
    }
}

@Composable
private fun MiniPlaybackButton(
    playing: Boolean,
    waiting: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier,
    buffering: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    FilledIconButton(tactile(onToggle), modifier.size(48.dp), enabled = !waiting,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
            disabledContainerColor = colors.primaryContainer, disabledContentColor = colors.onPrimaryContainer,
        )) {
        if (waiting || delayed(buffering, 300)) {
            val label = stringResource(R.string.playback_buffering)
            val indicator = Modifier.size(18.dp).semantics { contentDescription = label }
            if (playbackMotionAllowed()) {
                CircularProgressIndicator(indicator, color = LocalContentColor.current, strokeWidth = 2.dp)
            } else {
                CircularProgressIndicator(progress = { .75f }, modifier = indicator, color = LocalContentColor.current, strokeWidth = 2.dp)
            }
        } else {
            Icon(
                if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                if (playing) stringResource(R.string.pause) else stringResource(R.string.play),
                Modifier.size(22.dp).offset(x = if (playing) 0.dp else 1.dp),
            )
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
    val wide = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val colors = MaterialTheme.colorScheme
    val chapterTitle = bookState.activeChapter?.title ?: book.title
    val subtitle = if (bookState.activeChapter != null) book.title else book.authors.joinToString(" · ")
    val positionMs by vm.bookPlayback.positionMs.collectAsStateWithLifecycle()
    val durationMs = bookState.durationMs.takeIf { it > 0L } ?: bookState.activeChapter?.resolvedDurationMs ?: 0L
    val fraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("book-mini-player")
            .trackSwipeGestures(
                enabled = bookState.chapters.size > 1,
                onPrevious = {
                    bookState.chapters.lastOrNull { it.index < bookState.index && !it.hidden }?.let {
                        vm.bookPlayback.selectChapter(it.index, bookState.playing)
                    }
                },
                onNext = vm.bookPlayback::nextChapter,
            ),
        color = colors.surfaceContainer,
        tonalElevation = 0.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = 0.5.dp,
                color = colors.outlineVariant.copy(alpha = 0.35f),
            )
            Box(Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(
                            if (includeBottomInset) {
                                Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                            } else {
                                Modifier
                            },
                        )
                        .padding(start = if (underRail) (CatalogRailWidth - 32.dp) / 2 else 16.dp, end = if (wide) 16.dp else 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("book-mini-player-open")
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = tactile(expand),
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (underRail) (CatalogRailWidth - 32.dp) / 2 + 16.dp else 12.dp),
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
                                chapterTitle,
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
                    Spacer(Modifier.width(4.dp))
                    MiniPlaybackButton(
                        playing = bookState.playing,
                        waiting = bookState.loading || (bookState.casting && castState.waitingForDirectStart),
                        buffering = bookState.buffering,
                        onToggle = vm.bookPlayback::togglePlay,
                        modifier = Modifier.testTag("book-mini-player-toggle"),
                    )
                    if (wide) Spacer(Modifier.width(12.dp))
                    MiniCastButton(bookState.casting, onCast)
                    if (wide) Spacer(Modifier.width(8.dp))
                    IconButton(tactile(onChapters), Modifier.size(48.dp).testTag("book-mini-player-chapters")) {
                        Icon(
                            Icons.AutoMirrored.Filled.QueueMusic,
                            stringResource(R.string.books_chapters),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }
                MiniPlayerProgressTrack(
                    fraction = fraction,
                    includeBottomInset = includeBottomInset,
                    modifier = Modifier.align(if (includeBottomInset) Alignment.TopCenter else Alignment.BottomCenter),
                )
            }
        }
    }
}
