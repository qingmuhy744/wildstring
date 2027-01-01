@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.R
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.exp
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.SkeletonLine
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.MediaCard
import com.wildstring.app.ui.designsystem.ArtworkKind

/** The rail and the grid share these so the two columns can never overlap. */
internal val ALPHABET_RAIL_WIDTH = 28.dp
internal val ALPHABET_RAIL_GAP = 4.dp
internal val CATALOG_TOOLBAR_HEIGHT = WildStringSizes.touchTarget

internal val MusicState.isMusicRoot: Boolean
    get() = tab == "library" && collection == null && !canGoBack

// Include the catalog's trailing inset in the hit area. No part of a result is underneath it.
internal val ALPHABET_RAIL_TOUCH_WIDTH = 16.dp + ALPHABET_RAIL_GAP + ALPHABET_RAIL_WIDTH

/** End padding the grid must reserve when the rail is shown; 0 when it is hidden. */
internal fun alphabetGutter(indexed: Boolean): androidx.compose.ui.unit.Dp =
    if (indexed) ALPHABET_RAIL_TOUCH_WIDTH else 0.dp

/** After select-all, store only exclusions until the user actually needs the tracks. */
internal data class TrackSelection(
    val exceptions: Map<String, Track> = emptyMap(),
    val all: Boolean = false,
) {
    fun contains(id: String) = all != (id in exceptions)
    fun count(total: Int) = if (all) (total - exceptions.size).coerceAtLeast(0) else exceptions.size
    fun toggle(track: Track) = copy(exceptions =
        if (track.id in exceptions) exceptions - track.id else exceptions + (track.id to track))

    suspend fun resolve(window: com.wildstring.app.data.CatalogWindow, total: Int,
        editions: Map<String, String> = emptyMap(), load: suspend () -> List<Track>): List<Track> {
        if (!all) return exceptions.values.toList()
        val tracks = if (window.pages.values.sumOf { it.tracks.size } == total)
            window.pages.toSortedMap().values.flatMap { it.tracks }
        else load()
        return tracks.map { it.activeEdition(editions) }.filterNot { it.id in exceptions }.distinctBy { it.id }
    }
}

/** One absolute slot per server result. Placeholders cannot start playback or open an item. */
@Composable internal fun CatalogBrowser(
    vm: MusicViewModel, state: MusicState, tabReselections: Flow<String>, header: @Composable () -> Unit,
    foreground: Boolean, play: (Track, Int) -> Unit, actions: (Track) -> Unit, select: (Track) -> Unit,
    selection: TrackSelection?, selectionEnabled: Boolean, toggleSelection: (Track) -> Unit,
    albumArtist: String?,
    playlistActions: (Playlist) -> Unit = {},
    albumActions: (Album) -> Unit = {},
) {
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val playlistFeedback = LocalTactileFeedback.current
    val tracksById = remember(state.tracks) { state.tracks.associateBy { it.id } }
    val playlistsById = remember(state.playlists) { state.playlists.associateBy { it.id } }
    val groups = state.browseIndex?.groups.orEmpty()
    // The keyboard leaves too little height for 28 readable letter targets.
    val indexed = state.total > 5 && groups.isNotEmpty() && WindowInsets.ime.getBottom(LocalDensity.current) == 0
    val albumGrid = state.kind == "albums"
    val mediaGrid = albumGrid || state.kind == "playlists"
    var jumpJob by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(tabReselections, state.tab, foreground) {
        if (!foreground) return@LaunchedEffect
        tabReselections.collect { tab ->
            if (tab == state.tab) {
                jumpJob?.cancel()
                grid.requestScrollToItem(0)
            }
        }
    }
    val activeKey by remember(groups, grid) {
        derivedStateOf {
            val first = (grid.firstVisibleItemIndex - 1).coerceAtLeast(0)
            groups.lastOrNull { it.count > 0 && it.offset != null && it.offset <= first }?.key
        }
    }
    // Page ownership lives in the ViewModel; changing visible positions never changes the route.
    LaunchedEffect(foreground, state.contentKey, albumGrid, state.total, state.loading, state.window.pages.keys, state.rangeErrors.keys) {
        if (!foreground) return@LaunchedEffect
        snapshotFlow {
            var first = state.total
            var last = -1
            for (item in grid.layoutInfo.visibleItemsInfo) {
                val index = item.index - 1
                if (index !in 0 until state.total) continue
                first = minOf(first, index)
                last = maxOf(last, index)
            }
            first..last
        }.collect { visible ->
            if (!visible.isEmpty()) {
                val first = (visible.first - 5).coerceAtLeast(0)
                val last = (visible.last + 10).coerceAtMost(state.total - 1)
                for (index in first..last step CATALOG_PAGE_SIZE) vm.ensureRange(index)
                vm.ensureRange(last)
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
        val trackColumns = pad && maxWidth >= 760.dp
        val cardGrid = pad && state.kind == "artists"
        val gutter = alphabetGutter(indexed)
        // On phones the song sort control uses the same trailing edge with or without an index.
        val phoneSongs = !pad && state.isMusicRoot && state.kind == "tracks"
        val density = LocalDensity.current
        var songHeaderHeight by remember { mutableStateOf(CATALOG_TOOLBAR_HEIGHT) }
        // One grid and one absolute item index in every mode retain the viewport on resize.
        val bottom = LocalCatalogBottomPadding.current
        LazyVerticalGrid(
            columns = when { mediaGrid -> if (pad) GridCells.Adaptive(140.dp) else GridCells.Fixed(2); cardGrid -> GridCells.Adaptive(260.dp); else -> GridCells.Fixed(1) },
            state = grid,
            // Same 1180dp reading width as the Web shell, so ultra-wide windows do not stretch rows apart.
            modifier = Modifier.widthIn(max = 1180.dp).fillMaxSize().padding(end = if (phoneSongs) 0.dp else gutter).testTag(if (albumGrid) "album-grid" else "catalog-list"),
            horizontalArrangement = Arrangement.spacedBy(if (mediaGrid || cardGrid) 16.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(if (mediaGrid) 16.dp else if (cardGrid) 8.dp else 0.dp),
            contentPadding = when {
                mediaGrid -> PaddingValues(start = 16.dp, end = if (indexed) 0.dp else 16.dp, bottom = bottom + 16.dp)
                else -> PaddingValues(bottom = bottom + 12.dp)
            },
        ) {
            item(key = "catalog-header", span = { GridItemSpan(maxLineSpan) }) {
                Column(if (phoneSongs) Modifier.onSizeChanged {
                    songHeaderHeight = with(density) { it.height.toDp() }
                } else Modifier) {
                    header()
                    if (trackColumns && !mediaGrid && !cardGrid && state.total > 0 && !state.catalogAccessDenied) {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = if (indexed) 0.dp else 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(if (state.collection == "albums" || state.albumFilter != null) 30.dp else LocalSongListSize.current.coverDp.dp))
                            Text(stringResource(R.string.sort_track_name), Modifier.weight(2.4f).padding(start = 14.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(stringResource(R.string.artists), Modifier.weight(1.4f).padding(start = 24.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (state.collection != "albums" && state.albumFilter == null)
                                Text(stringResource(R.string.agent_ws_field_album), Modifier.weight(1.7f).padding(start = 24.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(stringResource(R.string.sort_duration), Modifier.width(52.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(48.dp))
                        }
                    }
                }
            }
            items(state.total, key = { "catalog-position-$it" }) { index ->
                if (albumGrid) {
                    val album = state.window.albumAt(index)
                    if (album == null) CatalogPlaceholder(vm, state, index, grid = true)
                    else MediaCard(album.title, album.artists.joinToString(" / "), Modifier.testTag("catalog-item-$index").catalogInput({ albumActions(album) }, Modifier.combinedClickable(
                        onClick = { vm.openAlbum(album) },
                        hapticFeedbackEnabled = false,
                        onLongClickLabel = stringResource(R.string.album_actions),
                        onLongClick = { playlistFeedback(TactileKind.DragStart); albumActions(album) },
                    ))) {
                        Cover(vm, album.coverTrackId, album.title, Modifier.fillMaxSize().testTag("album-cover-$index"),
                            album.id, shape = WildStringShapes.card)
                    }
                } else {
                    when (state.kind) {
                        "artists" -> state.window.artistAt(index)?.let { artist ->
                            ListItem(headlineContent = { Text(artist.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                colors = ListItemDefaults.colors(containerColor = if (pad) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.background),
                                supportingContent = { Text(stringResource(R.string.track_count, artist.trackCount)) },
                                leadingContent = { Cover(vm, artist.coverTrackId, artist.name, Modifier.size(44.dp).testTag("artist-cover-$index"), artist.id) },
                                modifier = Modifier.testTag("catalog-item-$index").clickable { vm.openArtist(artist) })
                        } ?: CatalogPlaceholder(vm, state, index)
                        "playlists" -> state.window.playlistAt(index)?.let { cached ->
                            val playlist = playlistsById[cached.id] ?: cached
                            val favorite = playlist.kind == "favorites"
                            val byline = stringResource(R.string.track_count, playlist.trackCount) +
                                if (playlist.kind == "smart") stringResource(R.string.smart_playlist_suffix) else ""
                            MediaCard(playlist.name, byline, Modifier.testTag("catalog-item-$index")
                                .catalogInput({ playlistActions(playlist) }, Modifier.combinedClickable(
                                    onClick = { vm.openPlaylist(playlist) },
                                    hapticFeedbackEnabled = false,
                                    onLongClickLabel = stringResource(R.string.playlist_actions),
                                    onLongClick = { playlistFeedback(TactileKind.DragStart); playlistActions(playlist) },
                                ))) {
                                Cover(vm, playlist.coverTrackId.takeUnless { favorite }, playlist.name, Modifier.fillMaxSize(),
                                    playlist.id, if (favorite) ArtworkKind.Favorites else ArtworkKind.Playlist, WildStringShapes.card)
                            }
                        } ?: CatalogPlaceholder(vm, state, index, grid = true)
                        else -> Column(if (phoneSongs) Modifier.padding(end = gutter) else Modifier) {
                            val track = state.window.trackAt(index)
                            if (track == null) {
                                CatalogPlaceholder(vm, state, index)
                            } else {
                                val active = track.activeEdition(state.albumEditions)
                                val display = tracksById[active.id] ?: active
                                if (state.discs.size > 1 && state.sort in listOf("title", "track_number")) {
                                    state.discs.firstOrNull { it.offset == index }?.let { disc ->
                                        DiscHeading(disc)
                                    }
                                }
                                TrackRow(vm, track, display, state, index, indexed, { play(display, index) }, { actions(display) }, columns = trackColumns, albumArtist = albumArtist, select = { select(display) },
                                    checked = selection?.contains(display.id), selectionEnabled = selectionEnabled, toggle = { toggleSelection(display) })
                            }
                        }
                    }
                }
            }
        }
        if (indexed) {
            val motion = preferences.interfaceAnimations && playbackMotionAllowed()
            val railTop = when {
                state.kind == "artists" -> 0.dp
                phoneSongs -> songHeaderHeight
                else -> CATALOG_TOOLBAR_HEIGHT
            }
            AlphabetRail(groups, activeKey, Modifier.align(Alignment.CenterEnd).padding(top = railTop, bottom = bottom + 12.dp).fillMaxHeight().width(ALPHABET_RAIL_TOUCH_WIDTH),
                jump = { offset ->
                    vm.ensureRange(offset, retry = true)
                    jumpJob?.cancel()
                    jumpJob = scope.launch {
                        grid.scrollToItem(offset + 1)
                    }
                },
                scrolling = grid.isScrollInProgress, motionAllowed = motion)
        }
        if (!state.loading && state.total == 0 && state.error == null) Text(
            stringResource(when {
                state.kind == "artists" && state.query.isNotBlank() -> R.string.artist_no_matches
                state.query.isNotBlank() || state.tagFilter != null || state.genreFilter != null || state.labelFilter != null ||
                    (state.isMusicRoot && state.selectedLibraryId != null) -> R.string.catalog_no_matches
                state.kind == "artists" -> R.string.artist_role_empty
                state.kind == "playlists" -> R.string.catalog_no_playlists
                else -> R.string.catalog_empty
            }),
            Modifier.align(Alignment.Center).padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (delayedSkeleton(state.loading && !state.hasContent)) CatalogSkeleton(state.kind, tab = state.tab, musicRoot = state.isMusicRoot)
    }
}

@Composable private fun CatalogPlaceholder(vm: MusicViewModel, state: MusicState, index: Int, grid: Boolean = false) {
    val error = state.rangeErrors[index / CATALOG_PAGE_SIZE * CATALOG_PAGE_SIZE]
    Column(Modifier.fillMaxWidth().then(if (grid) Modifier.aspectRatio(.8f) else Modifier.heightIn(min = if (state.kind in listOf("artists", "playlists")) 72.dp else LocalSongListSize.current.rowDp.dp))
        .testTag("catalog-placeholder-$index").then(if (error != null) Modifier.clickable { vm.ensureRange(index, retry = true) } else Modifier)
        .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.Center) {
        if (error != null) {
            Text(stringResource(R.string.load_failed_retry), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Text(error, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        } else {
            SkeletonLine(widthFraction = .6f)
            Spacer(Modifier.height(WildStringSpacing.inline))
            SkeletonLine(widthFraction = .35f)
        }
    }
}

/** The rail rests quieter than the list and returns to full strength for a moment after use. */
internal val ALPHABET_RAIL_IDLE_ALPHA = .35f
internal const val ALPHABET_RAIL_IDLE_DELAY_MS = 1_200L
private const val ALPHABET_RAIL_DISABLED_ALPHA = .6f
private val AlphabetRailLetterHeight = 14.dp

/** Normalized Gaussian with a standard deviation of 1.5 letter slots. */
internal fun alphabetLift(distance: Int): Float = exp(-distance.toFloat() * distance / 4.5f)

/** Crossing a populated letter jumps immediately; empty/repeated letters never buzz. */
@Composable internal fun AlphabetRail(
    groups: List<BrowseGroup>, activeKey: String?, modifier: Modifier, jump: (Int) -> Unit,
    scrolling: Boolean = false, motionAllowed: Boolean = playbackMotionAllowed(),
) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    var height by remember { mutableIntStateOf(1) }
    var preview by remember(groups) { mutableStateOf<Int?>(null) }
    var previewY by remember { mutableFloatStateOf(0f) }
    var lastKey by remember { mutableStateOf<String?>(null) }
    // A new value restarts the idle timer; every gesture and an active-letter change refreshes it.
    var lastTouch by remember { mutableIntStateOf(0) }
    var idle by remember { mutableStateOf(false) }
    val currentJump by rememberUpdatedState(jump)
    val feedback = LocalTactileFeedback.current
    val density = LocalDensity.current
    val bubbleSize = with(density) { 72.dp.toPx() }
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    fun touched() { lastTouch = lastTouch + 1 }
    LaunchedEffect(lastTouch, hovered, scrolling, activeKey, motionAllowed) {
        if (!motionAllowed) { idle = false; return@LaunchedEffect }
        idle = false
        if (!hovered && !scrolling) { delay(ALPHABET_RAIL_IDLE_DELAY_MS); idle = true }
    }
    val scheme = MaterialTheme.motionScheme
    val railAlpha = if (motionAllowed) animateFloatAsState(
        if (idle) ALPHABET_RAIL_IDLE_ALPHA else 1f, scheme.fastEffectsSpec(), label = "alphabet-fade",
    ) else null
    fun select(y: Float) {
        if (groups.isEmpty()) return
        val index = (y / height * groups.size).toInt().coerceIn(groups.indices)
        val group = groups[index]
        preview = index
        previewY = y.coerceIn(0f, height.toFloat())
        if (group.count > 0 && group.offset != null && group.key != lastKey) {
            lastKey = group.key
            feedback(TactileKind.ScrollTick)
            currentJump(group.offset)
        }
    }
    Box(modifier.hoverable(interactions)) {
        Column(Modifier.fillMaxSize()
            .onSizeChanged { height = it.height.coerceAtLeast(1) }.graphicsLayer { alpha = railAlpha?.value ?: 1f }
            .testTag("alphabet-rail").semantics {
                stateDescription = resources.getString(if (idle) R.string.alphabet_rail_idle else R.string.alphabet_rail_active)
            }.pointerInput(Unit) {
                // Pressing anywhere on the rail restores it before a drag or click is recognised.
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.any { it.changedToDownIgnoreConsumed() }) touched()
                    }
                }
            }.pointerInput(groups) {
                detectDragGestures(onDragStart = { lastKey = null; touched(); select(it.y) }, onDragEnd = {
                    lastKey = null; preview = null; touched()
                }, onDragCancel = { lastKey = null; preview = null; touched() }) { change, _ -> change.consume(); select(change.position.y) }
            }, horizontalAlignment = Alignment.CenterHorizontally) {
            groups.forEachIndexed { index, group ->
                val enabled = group.count > 0 && group.offset != null
                val active = group.key == activeKey
                val lift = if (motionAllowed) {
                    val target = preview?.let { alphabetLift(index - it) } ?: 0f
                    animateFloatAsState(target, scheme.defaultSpatialSpec(), label = "alphabet-lift")
                } else null
                Box(Modifier.fillMaxWidth().weight(1f).testTag("alphabet-${group.key}")
                    .semantics { contentDescription = resources.getString(R.string.jump_to, group.key); selected = active }
                    .clickable(interactionSource = null, indication = null, enabled = enabled) {
                        touched()
                        feedback(TactileKind.ScrollTick)
                        group.offset?.let(currentJump)
                    }, contentAlignment = Alignment.CenterStart) {
                    Box(Modifier.padding(start = ALPHABET_RAIL_GAP).height(AlphabetRailLetterHeight).width(ALPHABET_RAIL_WIDTH)
                        .graphicsLayer {
                            val amount = lift?.value ?: 0f
                            translationX = -8.dp.toPx() * amount
                            scaleX = 1f + .18f * amount
                            scaleY = scaleX
                        }.testTag("alphabet-visual-${group.key}"), contentAlignment = Alignment.Center) {
                        Text(group.key, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) MaterialTheme.colorScheme.tertiary
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else ALPHABET_RAIL_DISABLED_ALPHA))
                    }
                }
            }
        }
        preview?.let { index ->
            val top = (previewY - bubbleSize / 2).coerceIn(0f, (height - bubbleSize).coerceAtLeast(0f))
            val animatedTop = if (motionAllowed) animateFloatAsState(
                top, scheme.fastSpatialSpec(), label = "alphabet-bubble",
            ) else null
            Surface(Modifier.align(Alignment.TopStart).requiredSize(72.dp).graphicsLayer {
                translationX = -(bubbleSize + 4.dp.toPx())
                translationY = animatedTop?.value ?: top
            }.testTag("alphabet-preview"), shape = WildStringShapes.card, color = MaterialTheme.colorScheme.primaryContainer) {
                Box(contentAlignment = Alignment.Center) { Text(groups[index].key, style = MaterialTheme.typography.headlineLarge) }
            }
        }
    }
}

/** A restrained divider, leaving song positions and paging indices unchanged. */
@Composable private fun DiscHeading(disc: DiscSummary) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 20.dp, top = 14.dp, bottom = 4.dp).heightIn(min = 24.dp)
        .testTag("disc-heading-${disc.number}").semantics { contentDescription = resources.getString(R.string.disc_summary, disc.number, disc.trackCount) },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("DISC ${disc.number.toString().padStart(2, '0')}", color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall, fontSize = 11.sp, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
        Text(
            stringResource(R.string.track_count, disc.trackCount),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
    }
}
