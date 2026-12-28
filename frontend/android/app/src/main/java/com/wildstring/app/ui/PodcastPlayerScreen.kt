package com.wildstring.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandIn
import androidx.compose.animation.shrinkOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.ui.zIndex
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.EpisodeTranscriptResponse
import com.wildstring.app.data.PodcastEpisode
import kotlin.math.roundToInt
import com.wildstring.app.data.friendlyError
import kotlinx.coroutines.CancellationException

private enum class PodcastPage { Cover, Notes, Transcript }

private enum class PodcastTransportIcon { Buffering, Pause, Play }

@Composable
internal fun PodcastPlayerScreen(
    vm: MusicViewModel, state: MusicState, wide: Boolean, dragEnabled: Boolean,
    onBack: () -> Unit, onDismiss: () -> Unit, onDragOffset: (Float, Boolean) -> Unit,
    onQueue: () -> Unit, onSleep: () -> Unit, onOpenShow: () -> Unit = {}, onCast: (() -> Unit)? = null,
) {
    val track = state.current ?: return
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val motionAllowed = preferences.interfaceAnimations && playbackMotionAllowed()
    val sleep by vm.sleep.state.collectAsStateWithLifecycle()
    var page by rememberSaveable(track.id) { mutableStateOf(PodcastPage.Cover) }
    val article = page != PodcastPage.Cover
    val transcript = page == PodcastPage.Transcript
    val owner by vm.repository.session.profiles.collectAsStateWithLifecycle()
    val transcriptState = remember(owner, track.id) { mutableStateOf<EpisodeTranscriptResponse?>(null) }
    var preview by rememberSaveable(track.id) { mutableStateOf(false) }
    var episode by remember(track.id, state.serverSelection) { mutableStateOf<PodcastEpisode?>(null) }
    var loading by remember(track.id) { mutableStateOf(true) }
    var error by remember(track.id) { mutableStateOf<String?>(null) }
    var reload by remember(track.id) { mutableIntStateOf(0) }
    val duration = state.duration.takeIf { it > 0 } ?: track.durationMs
    LaunchedEffect(track.id, state.serverSelection, reload) {
        val id = track.podcastEpisodeId ?: return@LaunchedEffect
        loading = true; error = null
        try {
            episode = vm.repository.cachedPodcastEpisode(id)
            episode = vm.repository.podcastEpisode(id)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = friendlyError(e) }
        finally { loading = false }
    }
    val articleScroll = rememberScrollState()
    LaunchedEffect(track.id) { articleScroll.scrollTo(0) }
    val feedback = LocalTactileFeedback.current
    val thresholdTick = { feedback(TactileKind.Tap) }
    val swipeModifier = Modifier.dismissPlayerSwipe(dragEnabled, onDismiss, onDragOffset, thresholdTick)
    val dismissScroll = rememberPlayerDismissScroll(dragEnabled, onDismiss, onDragOffset, thresholdTick)
    Box(Modifier.fillMaxSize().testTag("podcast-player").nestedScroll(dismissScroll)) {
        ArtworkBackdrop(vm, track)
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = if (wide) 24.dp else 0.dp),
        ) {
            val favorite: @Composable () -> Unit = {
                val favoriteIds by vm.repository.podcastFavoriteIds.collectAsStateWithLifecycle()
                val pendingFavorites by vm.pendingPodcastFavorites.collectAsStateWithLifecycle()
                val favoriteOverrides by vm.podcastFavoriteOverrides.collectAsStateWithLifecycle()
                val episodeId = track.podcastEpisodeId
                val loved = episodeId != null && (
                    favoriteOverrides[episodeId] ?: (episodeId in favoriteIds || episode?.isFavorite == true)
                )
                if (episodeId != null) Box(Modifier.testTag("podcast-episode-favorite")) {
                    FavoriteControl(
                        loved = loved,
                        pending = episodeId in pendingFavorites,
                        click = tactile { vm.togglePodcastEpisodeFavorite(episodeId, !loved) },
                    )
                }
            }
            val phoneTabs: @Composable () -> Unit = {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Row(
                        modifier = Modifier.padding(3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        PlayerModeTab(
                            selected = !article,
                            label = stringResource(R.string.pod_player_tab_cover),
                            tag = "podcast-cover-tab",
                            onClick = tactile { page = PodcastPage.Cover },
                        )
                        PlayerModeTab(
                            selected = !transcript && article,
                            label = stringResource(R.string.pod_player_tab_article),
                            tag = "podcast-article-tab",
                            onClick = tactile { page = PodcastPage.Notes },
                        )
                        PlayerModeTab(
                            selected = transcript,
                            label = stringResource(R.string.pod_player_tab_transcript),
                            tag = "podcast-transcript-tab",
                            onClick = tactile { page = PodcastPage.Transcript },
                        )
                    }
                }
            }
            val navigation: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(tactile(onBack), Modifier.testTag("podcast-back")) {
                        Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.pod_player_back_to_episodes))
                    }
                    if (onCast != null) CastHeaderButton(vm, onCast)
                }
            }
            val timer: @Composable () -> Unit = {
                IconButton(tactile(onSleep), Modifier.testTag("podcast-sleep-timer")) {
                    Icon(
                        Icons.Default.Bedtime,
                        stringResource(R.string.pod_player_sleep_timer),
                        tint = if (sleep.deadline != null || sleep.entryId != null) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                    )
                }
            }
            if (!wide) Layout(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                    .testTag("podcast-player-header").then(swipeModifier),
                content = {
                    navigation()
                    phoneTabs()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Reserve one slot so the centered tabs never move when the heart changes host.
                        Box(Modifier.size(48.dp)) { if (article) favorite() }
                        timer()
                    }
                },
            ) { children, constraints ->
                // Use the safe area before wrapping. Keep the centre fixed when the heart appears.
                val (start, tabs, end) = children.map { it.measure(constraints.copy(minWidth = 0)) }
                val width = constraints.maxWidth
                val room = (width - tabs.width) / 2 - maxOf(start.width, end.width)
                val stacked = room < 0
                val inset = if (stacked) 20.dp.roundToPx() else room.coerceAtMost(20.dp.roundToPx())
                val actionsHeight = maxOf(start.height, end.height)
                val height = if (stacked) actionsHeight + tabs.height else maxOf(actionsHeight, tabs.height)
                layout(width, height) {
                    val rowHeight = if (stacked) actionsHeight else height
                    start.placeRelative(inset, (rowHeight - start.height) / 2)
                    end.placeRelative(width - inset - end.width, (rowHeight - end.height) / 2)
                    tabs.placeRelative((width - tabs.width) / 2, if (stacked) rowHeight else (height - tabs.height) / 2)
                }
            }
            val articlePane: @Composable () -> Unit = {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Surface(
                        Modifier
                            .fillMaxHeight()
                            .then(if (wide) Modifier.widthIn(max = 760.dp).fillMaxWidth() else Modifier.fillMaxWidth())
                            .testTag("podcast-article-surface"),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            if (wide) {
                                PodcastReadingHeader(
                                    transcript, motionAllowed, episode?.pubDate.orEmpty(), swipeModifier,
                                    onSelect = { page = it },
                                )
                            }
                            if (transcript) {
                                key(owner, track.id) {
                                    PodcastTranscript(vm, owner, track.id, episode?.description.orEmpty(), duration, wide, transcriptState)
                                }
                            } else PodcastArticleViewport(articleScroll, motionAllowed) { body, onSectionBounds ->
                                if (!wide) {
                                    Text(
                                        track.title,
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        PodcastShowName(
                                            name = (track.album ?: track.artist).ifBlank { stringResource(R.string.pod_player_fallback_album) },
                                            onOpen = if (track.podcast?.podcastId != null || track.podcastEpisodeId != null) tactile(onOpenShow) else null,
                                            color = MaterialTheme.colorScheme.tertiary,
                                            style = MaterialTheme.typography.labelMedium,
                                            tag = "podcast-player-article-show",
                                        )
                                        episode?.pubDate?.takeIf { it.isNotBlank() }?.let { pub ->
                                            Text(
                                                formatShortPubDate(pub),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    HorizontalDivider()
                                }
                                val description = episode?.description.orEmpty()
                                if (description.isNotBlank()) {
                                    val cast = vm.cast.state.collectAsStateWithLifecycle()
                                    val local = vm.position.collectAsStateWithLifecycle()
                                    PodcastArticleText(
                                        description, body, duration,
                                        positionMs = { cast.value.activeState?.positionMs ?: local.value },
                                        onSectionBounds = onSectionBounds,
                                        onSeek = vm::seek,
                                    )
                                } else if (loading) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(stringResource(R.string.pod_player_loading_article)) }
                                else if (error == null) Text(stringResource(R.string.pod_player_no_article), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                error?.let { message ->
                                    Text(if (episode != null) stringResource(R.string.pod_player_saved_article) else message, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    TextButton({ reload++ }) { Text(stringResource(R.string.pod_player_reload)) }
                                }
                            }
                        }
                    }
                }
            }
            val coverPane: @Composable () -> Unit = {
                Box(Modifier.fillMaxSize().testTag("podcast-cover-slot").then(swipeModifier), contentAlignment = Alignment.Center) {
                    // Column measures the unweighted text first. The square artwork uses only the
                    // remaining height; short titles and absent notices no longer leave a hidden reserve.
                    Column(
                        Modifier
                            .widthIn(max = 400.dp)
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Cover(
                            vm,
                            track.id,
                            track.album ?: track.title,
                            Modifier
                                .weight(1f, fill = false)
                                .aspectRatio(1f)
                                .clip(MaterialTheme.shapes.extraSmall)
                                .combinedClickable(
                                    onClick = tactile { page = PodcastPage.Notes },
                                    onLongClick = { preview = true },
                                ),
                        )
                        Spacer(Modifier.height(18.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    track.title,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.fillMaxWidth().testTag("podcast-player-title"),
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(6.dp))
                                val showName = track.album?.takeIf { it.isNotBlank() }
                                val authorName = track.artist.takeIf { it.isNotBlank() && it != track.album }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    if (showName != null) {
                                        PodcastShowName(
                                            name = showName,
                                            onOpen = if (track.podcast?.podcastId != null || track.podcastEpisodeId != null) tactile(onOpenShow) else null,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodyMedium,
                                            tag = "podcast-player-show",
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                    }
                                    if (showName != null && authorName != null) {
                                        Text(" · ", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (authorName != null) {
                                        Text(
                                            authorName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                    } else if (showName == null) {
                                        Text(
                                            track.artist,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            Box(Modifier.size(48.dp)) { if (wide || !article) favorite() }
                        }
                    }
                }
            }
            val content: @Composable (Modifier) -> Unit = { modifier ->
                val ms = if (motionAllowed) 240 else 0
                // Same duration and curve as the control bar so both areas settle together.
                val curve = FastOutSlowInEasing
                // Both panes fill one fixed slot, so its edges are decided by the layout alone. The
                // control bar animates its own height; a container that also animated its size
                // trailed that change and dragged the reading surface up and down.
                Box(modifier.testTag("podcast-view-slot")) {
                    PodcastSwitchPane(
                        visible = !article,
                        zIndex = if (article) 0f else 1f,
                        enter = fadeIn(tween(ms, ms / 4, curve)) + scaleIn(tween(ms, ms / 4, curve), initialScale = .96f),
                        exit = fadeOut(tween(ms * 2 / 3, easing = curve)) + scaleOut(tween(ms, easing = curve), targetScale = .98f),
                        content = coverPane,
                    )
                    PodcastSwitchPane(
                        visible = article,
                        zIndex = if (article) 1f else 0f,
                        enter = fadeIn(tween(ms, ms / 4, curve)),
                        exit = fadeOut(tween(ms * 2 / 3, easing = curve)),
                        content = articlePane,
                    )
                }
            }
            val tabSwipeModifier = Modifier.playerTabSwipe(
                enabled = !wide,
                page = page.ordinal, lastPage = PodcastPage.entries.lastIndex,
                onSwitch = { page = PodcastPage.entries[it]; feedback(TactileKind.Tap) },
            )
            if (wide) Row(
                Modifier.weight(1f).fillMaxWidth().padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                        PlayerColumnHeader(Modifier.testTag("podcast-player-header").then(swipeModifier), navigation) { timer() }
                        Box(Modifier.weight(1f).widthIn(max = PlayerColumnMaxWidth).fillMaxWidth()) { coverPane() }
                        PodcastPlayerControls(
                            vm, state, duration, onQueue, onCast, compact = false, motionAllowed = motionAllowed,
                            modifier = Modifier.widthIn(max = PlayerColumnMaxWidth).fillMaxWidth().padding(top = 8.dp).then(swipeModifier),
                        )
                    }
                }
                Box(Modifier.weight(1.25f).fillMaxHeight()) { articlePane() }
            } else {
                content(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp).then(tabSwipeModifier))
                PodcastPlayerControls(
                    vm, state, duration, onQueue, onCast, compact = article, motionAllowed = motionAllowed,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 6.dp).then(swipeModifier),
                )
            }
        }
    }
    if (preview) ArtworkPreview(vm, track) { preview = false }
}

/** One layer of the Cover/Article switch; the incoming layer is drawn above the outgoing one. */
@Composable
private fun PodcastSwitchPane(
    visible: Boolean,
    zIndex: Float,
    enter: EnterTransition,
    exit: ExitTransition,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(visible, Modifier.zIndex(zIndex), enter, exit) { content() }
}

private class PresenceData(val presence: Float) : androidx.compose.ui.layout.ParentDataModifier {
    override fun androidx.compose.ui.unit.Density.modifyParentData(parentData: Any?): Any = this@PresenceData
}

/**
 * Shows a child of [PresenceRow] at [value] of its presence, from 0 (gone) to 1 (fully shown): its
 * width, the gap in front of it and its opacity all follow the same value, and its content is
 * clipped to the width it currently occupies.
 */
private fun Modifier.presence(value: Float): Modifier {
    val shown = value.coerceIn(0f, 1f)
    return this
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val width = (placeable.width * shown).roundToInt()
            layout(width, placeable.height) { placeable.placeRelative((width - placeable.width) / 2, 0) }
        }
        .clipToBounds()
        .alpha(shown)
        .then(PresenceData(shown))
}

/**
 * A row that spreads its free space like `SpaceEvenly`, but divides it by the children's presence
 * instead of by their number. `SpaceEvenly` re-spaces every child in one frame when an item that
 * has finished leaving is removed; here each child carries the gap in front of it, scaled by its
 * own presence, plus one closing gap, so the layout is continuous from the first frame to the last
 * and equals `SpaceEvenly` whenever every presence is 0 or 1. Children without [presence] count as 1.
 */
@Composable
private fun PresenceRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content = content, modifier = modifier) { measurables, constraints ->
        val presences = measurables.map { (it.parentData as? PresenceData)?.presence ?: 1f }
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val free = (constraints.maxWidth - placeables.sumOf { it.width }).coerceAtLeast(0)
        val gap = free / (presences.sum() + 1f)
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(constraints.maxWidth, height) {
            var x = 0f
            placeables.forEachIndexed { index, placeable ->
                x += gap * presences[index]
                placeable.placeRelative(x.roundToInt(), (height - placeable.height) / 2)
                x += placeable.width
            }
        }
    }
}

@Composable
private fun PodcastShowName(
    name: String,
    onOpen: (() -> Unit)?,
    color: androidx.compose.ui.graphics.Color,
    style: androidx.compose.ui.text.TextStyle,
    tag: String,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.open_show_named, name)
    val open = onOpen
    Text(
        name,
        style = style,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .then(
                if (open != null && name.isNotBlank()) Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(role = Role.Button, onClickLabel = label, onClick = open)
                    .padding(vertical = 2.dp)
                else Modifier
            )
            .testTag(tag)
            .semantics { if (open != null && name.isNotBlank()) contentDescription = label },
    )
}

/** Leave edge gestures to Android and move one tab per horizontal swipe. */
internal fun Modifier.playerTabSwipe(
    enabled: Boolean,
    page: Int,
    lastPage: Int,
    onSwitch: (Int) -> Unit,
): Modifier = if (!enabled) this else pointerInput(page) {
    val edgeGuardPx = 28.dp.toPx()
    val thresholdPx = 56.dp.toPx()
    var distance = 0f
    var active = false
    detectHorizontalDragGestures(
        onDragStart = { start ->
            distance = 0f
            active = start.x >= edgeGuardPx && start.x <= (size.width - edgeGuardPx)
        },
        onHorizontalDrag = { change, amount ->
            if (!active) return@detectHorizontalDragGestures
            val next = distance + amount
            if ((next <= 0f && page < lastPage) || (next >= 0f && page > 0)) {
                distance += amount
                change.consume()
            }
        },
        onDragEnd = {
            if (active) {
                if (distance <= -thresholdPx) onSwitch(page + 1)
                else if (distance >= thresholdPx) onSwitch(page - 1)
            }
            active = false
            distance = 0f
        },
        onDragCancel = {
            active = false
            distance = 0f
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PodcastReadingHeader(
    transcript: Boolean,
    motionAllowed: Boolean,
    pubDate: String,
    modifier: Modifier,
    onSelect: (PodcastPage) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val labels = listOf(stringResource(R.string.pod_player_tab_article), stringResource(R.string.pod_player_tab_transcript))
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val labelWidth = with(LocalDensity.current) {
        labels.maxOf { measurer.measure(it, style, softWrap = false).size.width }.toDp()
    }
    val segmentWidth = maxOf(112.dp, labelWidth + 20.dp + 4.dp + 24.dp)
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).then(modifier),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.background(colors.onSurface.copy(alpha = .07f), CircleShape).padding(horizontal = 4.dp)) {
            val target = if (transcript) 1f else 0f
            val position = if (motionAllowed) animateFloatAsState(
                target, tween(240, easing = FastOutSlowInEasing), label = "podcast-reading-tab",
            ) else null
            // Only the inset highlight moves. The row owns both touch targets and sizes to its longest label.
            Spacer(
                Modifier.matchParentSize().padding(vertical = 4.dp)
                    .layout { measurable, constraints ->
                        val width = constraints.maxWidth
                        val pill = measurable.measure(constraints.copy(minWidth = width / 2, maxWidth = width / 2))
                        layout(width, pill.height) {
                            pill.placeRelative(((width - pill.width) * (position?.value ?: target)).roundToInt(), 0)
                        }
                    }
                    .testTag("podcast-reading-indicator")
                    .shadow(1.dp, CircleShape).background(colors.surface, CircleShape),
            )
            Row(Modifier.width(segmentWidth * 2).selectableGroup()) {
                labels.forEachIndexed { index, label ->
                    val notes = index == 0
                    val active = if (notes) !transcript else transcript
                    Row(
                        Modifier.weight(1f).heightIn(min = 48.dp).clip(CircleShape)
                            .selectable(active, role = Role.Tab, onClick = tactile {
                                onSelect(if (notes) PodcastPage.Notes else PodcastPage.Transcript)
                            })
                            .testTag(if (notes) "podcast-article-tab" else "podcast-transcript-tab")
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (notes) Icons.AutoMirrored.Filled.Notes else Icons.Default.GraphicEq,
                            contentDescription = null, modifier = Modifier.size(20.dp),
                            tint = if (active) colors.primary else colors.onSurfaceVariant,
                        )
                        Text(
                            label, style = style,
                            color = if (active) colors.onSurface else colors.onSurfaceVariant,
                            softWrap = false, maxLines = 1,
                        )
                    }
                }
            }
        }
        if (pubDate.isNotBlank()) Text(
            formatShortPubDate(pubDate), Modifier.padding(start = 8.dp),
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
internal fun PlayerModeTab(
    selected: Boolean,
    label: String,
    tag: String,
    onClick: () -> Unit,
) {
    val bg = if (selected) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent
    val fg = when {
        selected -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Tab
                this.selected = selected
            }
            .testTag(tag)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun PodcastSeekSection(
    vm: MusicViewModel,
    duration: Long,
    remotePosition: Long?,
    casting: Boolean,
    actions: @Composable RowScope.() -> Unit,
) {
    val localPosition by vm.position.collectAsStateWithLifecycle()
    val buffered by vm.buffered.collectAsStateWithLifecycle()
    val position = remotePosition ?: localPosition
    val feedback = LocalTactileFeedback.current
    var scrub by remember { mutableStateOf<Float?>(null) }
    PlaybackSlider(
        value = scrub ?: position.coerceAtMost(duration).toFloat(),
        bufferedValue = if (casting) 0f else buffered.toFloat(),
        onValueChange = { scrub = it },
        onValueChangeFinished = {
            scrub?.let {
                feedback(TactileKind.Tap)
                vm.seek(it.toLong())
            }
            scrub = null
        },
        valueRange = 0f..duration.coerceAtLeast(0).toFloat(),
        enabled = duration > 0,
    )
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            formatPodcastTime(scrub?.toLong() ?: position),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
        actions()
        Text(
            formatPodcastTime(duration),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun PodcastPlayerControls(
    vm: MusicViewModel,
    state: MusicState,
    duration: Long,
    onQueue: () -> Unit,
    onCast: (() -> Unit)?,
    compact: Boolean,
    motionAllowed: Boolean,
    modifier: Modifier,
) {
    val cast by vm.cast.state.collectAsStateWithLifecycle()
    fun position() = vm.cast.state.value.activeState?.positionMs ?: vm.position.value
    val progressConflict by vm.podcastProgress.conflict.collectAsStateWithLifecycle()
    val progressMessage by vm.podcastProgress.message.collectAsStateWithLifecycle()
    // The inline line repeats the page notice, so opening the player takes it off the page behind.
    LaunchedEffect(progressMessage) { if (progressMessage != null) vm.podcastProgress.clearPageNotice() }
    val context = LocalContext.current
    fun speedLabel(rate: Float) = rate.toString().removeSuffix(".0") + "×"
    var speedMenu by remember(cast.isCasting) { mutableStateOf(false) }
    var speed by remember(vm.controller) { mutableFloatStateOf(vm.controller?.playbackParameters?.speed ?: 1f) }
    val playActionLabel = stringResource(if (state.playing || (cast.isCasting && state.buffering) || vm.controller?.playWhenReady == true) R.string.pod_player_pause else R.string.pod_player_play)
    val buffering = state.buffering || cast.waitingForDirectStart
    val playbackStateLabel = stringResource(when {
        buffering -> R.string.playback_buffering
        state.playing -> R.string.playback_playing
        else -> R.string.playback_paused
    })
    val ms = if (motionAllowed) 240 else 0
    val fade = tween<Float>(ms, easing = FastOutSlowInEasing)
    val dpSpec = tween<Dp>(ms, easing = FastOutSlowInEasing)
    val sizeSpec = tween<IntSize>(ms, easing = FastOutSlowInEasing)
    var moreMenu by remember { mutableStateOf(false) }
    val podcastId = state.current?.podcast?.podcastId
    var gainDialog by remember(podcastId, state.serverSelection) { mutableStateOf(false) }
    val gainRevision by vm.settings.gainRevision.collectAsStateWithLifecycle()
    val gainDb = remember(podcastId, gainRevision) { podcastId?.let(vm.settings::podcastGainDb) ?: 0 }
    val gainText = if (gainDb == 0) "0 dB" else "+$gainDb dB"
    val moreButton: @Composable () -> Unit = {
        Box {
            IconButton(tactile { moreMenu = true }, Modifier.testTag("podcast-controls-more")) {
                Icon(Icons.Default.MoreVert, stringResource(R.string.more_options))
            }
            DropdownMenu(moreMenu, { moreMenu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.podcast_gain_title)) },
                    trailingIcon = { Text(gainText, fontFamily = FontFamily.Monospace) },
                    modifier = Modifier.alpha(if (cast.isCasting) 0.68f else 1f),
                    enabled = podcastId != null,
                    onClick = tactile {
                        moreMenu = false
                        if (cast.isCasting) android.widget.Toast.makeText(context, R.string.cast_podcast_gain, android.widget.Toast.LENGTH_SHORT).show()
                        else gainDialog = true
                    },
                )
                if (compact) {
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text(stringResource(R.string.podcast_previous_episode)) }, onClick = tactile { moreMenu = false; vm.skipPodcastEpisode(-1) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.podcast_next_episode)) }, onClick = tactile { moreMenu = false; vm.skipPodcastEpisode(1) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pod_player_queue_label)) }, onClick = tactile { moreMenu = false; onQueue() })
                    if (cast.isCasting) {
                        DropdownMenuItem(
                            modifier = Modifier.alpha(0.68f),
                            text = { Text("1×") },
                            onClick = tactile {
                                moreMenu = false
                                android.widget.Toast.makeText(context, R.string.cast_fixed_speed, android.widget.Toast.LENGTH_SHORT).show()
                            },
                        )
                    } else listOf(.75f, 1f, 1.25f, 1.5f, 1.75f, 2f).forEach { rate ->
                        DropdownMenuItem(
                            text = { Text(speedLabel(rate), color = if (rate == speed) MaterialTheme.colorScheme.tertiary else Color.Unspecified) },
                            onClick = tactile { vm.controller?.setPlaybackSpeed(rate); speed = rate; moreMenu = false },
                        )
                    }
                }
            }
        }
    }
    if (gainDialog && podcastId != null) AlertDialog(
        onDismissRequest = { gainDialog = false },
        title = { Text(stringResource(R.string.podcast_gain_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(state.current.album.orEmpty(), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.podcast_gain_local), style = MaterialTheme.typography.bodySmall)
                Text(gainText, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
                val gainLabel = stringResource(R.string.podcast_gain_title)
                Slider(
                    value = gainDb.toFloat(),
                    onValueChange = { vm.settings.podcastGainDb(podcastId, it.roundToInt()) },
                    valueRange = 0f..12f,
                    steps = 11,
                    modifier = Modifier.testTag("podcast-gain-slider").semantics { contentDescription = gainLabel; stateDescription = gainText },
                )
                if (gainDb > 0) Text(stringResource(R.string.podcast_gain_distortion), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(tactile { gainDialog = false }) { Text(stringResource(R.string.done)) } },
        dismissButton = { TextButton(tactile { vm.settings.podcastGainDb(podcastId, 0) }, enabled = gainDb != 0) { Text(stringResource(R.string.gain_panel_reset)) } },
    )
    val sideIcon by animateDpAsState(if (compact) 24.dp else 28.dp, dpSpec, label = "podcast-side-icon")
    val skipArrow by animateDpAsState(if (compact) 16.dp else 18.dp, dpSpec, label = "podcast-skip-icon")
    val playButton by animateDpAsState(if (compact) 48.dp else 64.dp, dpSpec, label = "podcast-play-size")
    val playIcon by animateDpAsState(if (compact) 26.dp else 34.dp, dpSpec, label = "podcast-play-icon")
    val rowGap by animateDpAsState(if (compact) 0.dp else 8.dp, dpSpec, label = "podcast-row-gap")
    val sideShown by animateFloatAsState(if (compact) 0f else 1f, fade, label = "podcast-side-controls")
    val moreShown by animateFloatAsState(if (compact) 1f else 0f, fade, label = "podcast-more-control")
    run {
        Column(modifier.fillMaxWidth().testTag(if (compact) "podcast-controls-compact" else "podcast-controls-full")) {
            PodcastSeekSection(vm, duration, cast.activeState?.positionMs, cast.isCasting) {
                // Size both axes with the same curve as everything else in the control area: the
                // 48dp "more" button would otherwise keep this row tall until the exit finishes
                // and then drop it in one frame, taking the reading surface with it.
                AnimatedVisibility(
                    !compact,
                    enter = fadeIn(fade) + expandIn(sizeSpec, Alignment.Center) { IntSize(0, 0) },
                    exit = fadeOut(fade) + shrinkOut(sizeSpec, Alignment.Center) { IntSize(0, 0) },
                ) { Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClick = tactile {
                                    if (cast.isCasting) android.widget.Toast.makeText(context, R.string.cast_fixed_speed, android.widget.Toast.LENGTH_SHORT).show()
                                    else speedMenu = true
                                })
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("podcast-speed"),
                        ) {
                            Text(
                                text = speedLabel(if (cast.isCasting) 1f else speed),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (!cast.isCasting && speed != 1f) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.wrapContentSize().padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                        DropdownMenu(speedMenu, { speedMenu = false }) {
                            listOf(.75f, 1f, 1.25f, 1.5f, 1.75f, 2f).forEach { rate ->
                                DropdownMenuItem(
                                    text = { Text(speedLabel(rate)) },
                                    onClick = tactile {
                                        vm.controller?.setPlaybackSpeed(rate)
                                        speed = rate
                                        speedMenu = false
                                    },
                                )
                            }
                        }
                    }
                    IconButton(tactile(onQueue), Modifier.size(48.dp).testTag("podcast-next-queue")) {
                        Icon(Icons.AutoMirrored.Filled.QueueMusic, stringResource(R.string.pod_player_queue_label))
                    }
                    moreButton()
                } }
            }
            PresenceRow(Modifier.fillMaxWidth().padding(top = rowGap)) {
                // Items that come and go carry a 0..1 presence on the shared 240ms curve, and the row
                // spreads its free space by presence instead of by item count. Removing a finished
                // item then never re-spaces the others in a single frame.
                if (sideShown > 0f) Box(Modifier.presence(sideShown)) {
                    IconButton(tactile { vm.skipPodcastEpisode(-1) }, Modifier.testTag("podcast-skip-previous")) {
                        Icon(Icons.Default.SkipPrevious, stringResource(R.string.podcast_previous_episode), Modifier.size(sideIcon))
                    }
                }
                PlaybackSkipButton(
                    rewind = true,
                    onClick = tactile { vm.seek((position() - 15_000).coerceAtLeast(0)) },
                    modifier = Modifier.testTag("podcast-rewind"),
                    arrowSize = skipArrow,
                )
                FilledIconButton(
                    onClick = tactile(vm::toggle),
                    enabled = !cast.waitingForDirectStart,
                    colors = playbackButtonColors(),
                    modifier = Modifier.size(playButton).testTag("podcast-play-pause")
                        .semantics {
                            contentDescription = playActionLabel
                            stateDescription = playbackStateLabel
                        },
                    shape = CircleShape,
                ) {
                    val iconState = when {
                        buffering -> PodcastTransportIcon.Buffering
                        state.playing -> PodcastTransportIcon.Pause
                        else -> PodcastTransportIcon.Play
                    }
                    val glyph: @Composable (PodcastTransportIcon) -> Unit = { icon ->
                        if (icon == PodcastTransportIcon.Buffering) {
                            if (motionAllowed) CircularProgressIndicator(
                                Modifier.size(playIcon * .8f), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary,
                            )
                            else CircularProgressIndicator(
                                progress = { .75f }, modifier = Modifier.size(playIcon * .8f),
                                strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Icon(if (icon == PodcastTransportIcon.Pause) Icons.Default.Pause else Icons.Default.PlayArrow, null, Modifier.size(playIcon))
                        }
                    }
                    Box(Modifier.size(playIcon).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                        // A zero-duration AnimatedContent still retains the departing content for a
                        // frame. Reduced motion renders the current glyph directly instead.
                        if (!motionAllowed) glyph(iconState)
                        else AnimatedContent(
                            targetState = iconState,
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                            transitionSpec = {
                                (fadeIn(fade) + scaleIn(fade, initialScale = .88f))
                                    .togetherWith(fadeOut(fade)).using(null)
                            },
                            label = "podcast-transport-icon",
                        ) { glyph(it) }
                    }
                }
                PlaybackSkipButton(
                    rewind = false,
                    onClick = tactile { vm.seek((position() + 30_000).let { if (duration > 0) it.coerceAtMost(duration) else it }) },
                    modifier = Modifier.testTag("podcast-forward"),
                    arrowSize = skipArrow,
                )
                if (sideShown > 0f) Box(Modifier.presence(sideShown)) {
                    IconButton(tactile { vm.skipPodcastEpisode(1) }, Modifier.testTag("podcast-skip-next")) {
                        Icon(Icons.Default.SkipNext, stringResource(R.string.podcast_next_episode), Modifier.size(sideIcon))
                    }
                }
                if (moreShown > 0f) Box(Modifier.presence(moreShown)) { moreButton() }
            }
            Column(Modifier.fillMaxWidth()) {
            if (cast.isCasting && onCast != null) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    CastDevicePill(cast, "podcast-cast-status", onCast)
                }
            }
            if (progressConflict || progressMessage != null) {
                Surface(modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("podcast-progress-notice"), shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (progressConflict) stringResource(R.string.pod_prog_conflict_resolution_notice) else progressMessage.orEmpty(),
                            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        if (progressConflict) TextButton(tactile(vm.podcastProgress::useLocalProgress)) { Text(stringResource(R.string.podcast_use_local_progress)) }
                    }
                }
            }
            state.playbackError?.let { message ->
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            message,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        TextButton(tactile(vm::toggle)) {
                            Text(stringResource(R.string.pod_player_retry))
                        }
                    }
                }
            }
            }
        }
    }
}

private fun formatPodcastTime(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSeconds / 3600L
    val m = (totalSeconds % 3600L) / 60L
    val s = totalSeconds % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
