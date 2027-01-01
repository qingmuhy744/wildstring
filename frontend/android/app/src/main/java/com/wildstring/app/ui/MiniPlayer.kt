package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.rememberDelayedLoading
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.R
import com.wildstring.app.data.formatTime
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedContent
import com.wildstring.app.ui.designsystem.WildStringMotion.glyphChange
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes

internal val CatalogRailWidth = 80.dp

private class QueueHistory(var index: Int, var direction: Int = 1)

@Composable internal fun MiniPlayer(
    vm: MusicViewModel,
    state: MusicState,
    onQueue: () -> Unit,
    onCast: (() -> Unit)? = null,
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
    // Keep the shared artwork in the same slot when the covered catalog stops animating.
    val motionAllowed = LocalPlayerTransition.current != null || LocalWaveformMotion.current && playbackMotionAllowed()
    val swipe = rememberTrackSwipe(track?.id, motionAllowed && !casting)
    val openPlayer = tactile(expand)
    val previousTrack = tactile {
        history.direction = -1
        vm.previous()
    }
    val nextTrack = tactile {
        history.direction = 1
        vm.next()
    }
    MiniPlayerBar(
        modifier = Modifier.fillMaxWidth()
            .trackSwipeGestures(
                enabled = true,
                onPrevious = previousTrack,
                onNext = nextTrack,
                onDragOffset = swipe::onDragOffset,
                onExpand = openPlayer,
            ),
        book = false,
        positionMs = vm.position,
        remotePositionMs = remotePosition,
        durationMs = effectiveDuration,
        metadata = { coverGap ->
            val trackModifier = Modifier.fillMaxWidth().testTag("mini-player-open")
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = openPlayer)
            TrackSwipeContent(track, swipe, trackModifier, direction = slideDirection) { currentTrack ->
                val title = currentTrack?.title ?: stringResource(R.string.cast_remote_playback)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(coverGap),
                ) {
                    val cover = Modifier.playerElement("cover").testTag("mini-player-cover")
                    Cover(vm, currentTrack, title, cover.size(WildStringSizes.miniCover), shape = WildStringShapes.smallCover)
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
                    FavoriteControl(track.loved, track.id in state.pendingFavorites) { vm.favorite(track) }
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
    book: Boolean,
    positionMs: StateFlow<Long>,
    durationMs: Long,
    remotePositionMs: Long? = null,
    metadata: @Composable (coverGap: Dp) -> Unit,
    transport: @Composable (expanded: Boolean) -> Unit,
    actions: @Composable (expanded: Boolean) -> Unit,
) {
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    BoxWithConstraints(
        modifier.height(WildStringSizes.miniPlayer).testTag(if (book) "book-mini-player" else "mini-player"),
    ) {
        val expanded = pad && maxWidth >= 720.dp
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            // Equal weights keep the play button centred on a wide stage.
            Box(Modifier.weight(1f).padding(start = 10.dp, end = 4.dp)) {
                metadata(if (pad) 12.dp else 8.dp)
            }
            Row(
                Modifier.miniPlayerActions(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) { transport(expanded) }
            Row(
                Modifier.then(if (expanded) Modifier.weight(1f) else Modifier)
                    .miniPlayerActions().padding(end = if (pad) 16.dp else 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (pad) 8.dp else 0.dp, Alignment.End),
            ) { actions(expanded) }
        }
        MiniPlayerProgress(
            positionMs, durationMs, remotePositionMs,
            Modifier.align(Alignment.BottomCenter).padding(horizontal = 24.dp),
        )
    }
}

@Composable
private fun MiniPlayerProgress(
    positionMs: StateFlow<Long>,
    duration: Long,
    remotePosition: Long?,
    modifier: Modifier,
) {
    val position = positionMs.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val resources = androidx.compose.ui.platform.LocalResources.current
    Box(modifier.fillMaxWidth().height(WildStringSizes.miniProgress)
        .testTag("mini-player-progress")
        .semantics {
            if (duration > 0L) stateDescription = resources.getString(
                R.string.playback_progress_time, formatTime(remotePosition ?: position.value), formatTime(duration),
            )
        }
        .drawBehind {
            drawRect(colors.outlineVariant)
            if (duration > 0L) {
                val fraction = ((remotePosition ?: position.value).toFloat() / duration).coerceIn(0f, 1f)
                drawRect(colors.primary, size = size.copy(width = size.width * fraction))
            }
        })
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
        if (waiting || rememberDelayedLoading(buffering, 300)) {
            WildSpinner(
                SpinnerSize.Md20,
                modifier = Modifier.clearAndSetSemantics {},
                color = LocalContentColor.current,
                motionAllowed = motionAllowed,
            )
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
                AnimatedContent(
                    targetState = playing,
                    contentAlignment = Alignment.Center,
                    transitionSpec = { glyphChange() },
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
    val selectPrevious = tactile(if (previousChapter == null) TactileKind.Reject else TactileKind.Select) {
        previousChapter?.let { vm.bookPlayback.selectChapter(it.index, bookState.playing) }
    }
    val selectNext = tactile(if (bookState.index < bookState.chapters.lastIndex) TactileKind.Select else TactileKind.Reject,
        vm.bookPlayback::nextChapter)
    val waiting = bookState.loading || (bookState.casting && castState.waitingForDirectStart)
    val canSeek = bookState.activeChapter != null && !waiting && bookState.canSeek
    val motionAllowed = LocalPlayerTransition.current != null || LocalWaveformMotion.current && playbackMotionAllowed()
    val swipe = rememberTrackSwipe(book.id to bookState.index, motionAllowed && !bookState.casting)
    val openPlayer = tactile(expand)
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
            .trackSwipeGestures(
                enabled = bookState.chapters.size > 1,
                onPrevious = selectPrevious,
                onNext = selectNext,
                onDragOffset = swipe::onDragOffset,
                onExpand = openPlayer,
            ),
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
                    onClick = openPlayer,
                )
            TrackSwipeContent(chapterTitle, swipe, metadataModifier, direction = chapterSlideDirection) { displayTitle ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(coverGap),
                ) {
                    BookCoverThumb(
                        vm = vm,
                        book = book,
                        modifier = Modifier.playerElement("book-cover").testTag("book-mini-player-cover").size(WildStringSizes.miniCover),
                        shape = WildStringShapes.smallCover,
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
