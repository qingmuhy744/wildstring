package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing

/** Library access alone does not imply the library has anything to play. */
internal val MusicState.hasHomeMusic: Boolean
    get() = (!librariesSupported || libraries.any { it.displayed }) &&
        (addedTracks.isNotEmpty() || tracks.isNotEmpty() || !home?.albums.isNullOrEmpty() || home?.resumeTrack != null)

internal fun MusicState.homeTrack(positionMs: Long): Track? {
    val local = current?.takeIf { song ->
        !song.isPodcast && song.bookClip == null && song.isAvailable &&
            (playing || positionMs > 0 && (duration == 0L || positionMs < duration)) &&
            libraries.any { it.id == song.libraryId && it.displayed }
    }
    return local ?: home?.resumeTrack?.takeIf { song ->
        !librariesSupported || libraries.any { it.id == song.libraryId && it.displayed }
    }
}

@Composable
internal fun DiscoveryPage(
    vm: MusicViewModel,
    state: MusicState,
    tabReselections: Flow<String>,
    openDisplay: () -> Unit,
    openFeature: (String) -> Unit,
    openPlayer: () -> Unit,
    openBook: (BookSummary, resume: Boolean) -> Unit,
    albumActions: (Album) -> Unit,
    trackActions: (Track) -> Unit,
) {
    val home = state.home
    val spaces = state.sharing.data?.spaces
    val music = state.hasHomeMusic
    val musicError = state.error.takeIf { !state.librariesSupported || state.libraries.any { it.displayed } }
    val position = vm.position.collectAsStateWithLifecycle()
    // Progress ticks should only update the page when the resumable track changes.
    val track = remember(state, position) { derivedStateOf { state.homeTrack(position.value) } }.value
    val episode = home?.resumeEpisode
    val book = home?.resumeBook
    val resumeCount = listOfNotNull(track, episode, book).size
    val empty = !music && resumeCount == 0 && home?.episodes.isNullOrEmpty() && home?.books.isNullOrEmpty()
    val hidden = empty && !spaces.isNullOrEmpty() && spaces.none { it.displayed }
    val dailyState by vm.daily.collectAsStateWithLifecycle()
    val owner = vm.repository.session.cacheScope()
    val daily = dailyState.takeIf { it.owner == owner }
    val entries = daily?.batch?.items.orEmpty()
    val action = remember(owner) { FeatureAction() }
    val scope = rememberCoroutineScope()
    val feedback = LocalTactileFeedback.current
    val cloud by vm.podcastCloud.collectAsStateWithLifecycle()
    LaunchedEffect(cloud.notice) {
        cloud.notice?.let { vm.notify(it); vm.clearPodcastQueueNotice() }
    }
    LaunchedEffect(owner, music) { if (music) vm.ensureDaily() }
    val list = rememberLazyListState()
    LaunchedEffect(tabReselections) {
        tabReselections.collect { if (it == "search") list.requestScrollToItem(0) }
    }
    fun playEpisode(item: HomeEpisode) {
        if (state.current?.podcastEpisodeId == item.id) {
            if (!state.playing && !state.buffering) vm.toggle()
            openPlayer()
        } else vm.playHomeEpisode(item)
    }

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
        val columns = pad && maxWidth >= 760.dp
        val available = minOf(maxWidth, 1040.dp) - 40.dp
        val cardWidth = when {
            columns -> (available - 24.dp) / 3
            pad -> (available - 12.dp) / 2
            else -> available * .86f
        }
        val coverWidth = if (pad) (available - 60.dp) / 6 else (available - 24.dp) / 2.4f
        LazyColumn(Modifier.widthIn(max = 1040.dp).fillMaxSize().testTag("discovery-page"), state = list,
            contentPadding = PaddingValues(bottom = 16.dp)) {
            // Keep a stable first key when a slower response inserts a section above the current one.
            item("discovery-header") {
                if (empty && !state.loading && state.homeError == null && musicError == null) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(when {
                            hidden -> R.string.no_display
                            spaces != null && spaces.isEmpty() -> R.string.no_memberships
                            else -> R.string.home_empty
                        }))
                        TextButton(openDisplay, Modifier.testTag("open-content-display")) { Text(stringResource(R.string.content_display)) }
                    }
                }
                if (resumeCount > 0) {
                    SectionHeading(stringResource(R.string.home_continue))
                    val width = if (!pad && resumeCount == 1) available else cardWidth
                    LazyRow(Modifier.testTag("home-continue"), contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (track != null) item("music") {
                            val local = track.id == state.current?.id
                            HomeCard("home-resume-music", width, track.title,
                                if (local) track.artist else "${formatTime(home?.positionMs ?: 0L)} · ${track.artist}",
                                onClick = {
                                    if (!local) vm.play(listOf(track), positionMs = home?.positionMs)
                                    else if (!state.playing && !state.buffering) {
                                        // A restored queue may still be parked at zero. Keep its other entries.
                                        if (vm.position.value == 0L && home?.resumeTrack?.id == track.id) vm.seek(home.positionMs)
                                        vm.toggle()
                                    }
                                    openPlayer()
                                }) { Cover(vm, track, "", Modifier.size(WildStringSizes.discoveryArt)) }
                        }
                        if (episode != null) item("podcast") {
                            HomeCard("home-resume-podcast", width, episode.title ?: episode.podcastTitle,
                                "${formatTime(episode.positionSeconds * 1000L)} · ${episode.podcastTitle}",
                                onClick = { playEpisode(episode) }) { EpisodeArt(vm, episode) }
                        }
                        if (book != null) item("book") {
                            val read = book.resumeKind == "reading"
                            val progress = if (read) book.readingProgress else book.listeningProgress
                            val action = stringResource(if (read) R.string.books_continue_reading_action else R.string.books_continue_listening_action)
                            HomeCard("home-resume-book", width, book.title,
                                listOfNotNull(action, progress?.chapterTitle).joinToString(" · "), read,
                                onClick = { openBook(book, true) }) { BookCoverThumb(vm, book, Modifier.size(44.dp, WildStringSizes.discoveryArt)) }
                        }
                    }
                }
            }
            state.homeError?.let { error ->
                item("home-error") {
                    Box(Modifier.padding(horizontal = 20.dp).testTag("home-error")) {
                        ErrorMessage(stringResource(R.string.home_error, error)) { vm.load() }
                    }
                }
            }
            if (music) {
                item("home-daily") {
                    DailyPreviewHeader(vm, daily, action, scope) { openFeature("daily") }
                    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 20.dp), maxItemsInEachRow = if (columns) 3 else 1,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        entries.take(3).forEachIndexed { index, item ->
                            val song = item.track
                            val reason = localizeRecommendationReason(item.reason)
                            val active = song.id == state.current?.id
                            Row(Modifier.weight(1f).heightIn(min = WildStringSizes.trackRow).testTag("home-daily-${song.id}")
                                .catalogInput({ trackActions(song) }, Modifier.clickable(onClickLabel = stringResource(R.string.play_named, song.title),
                                    onClick = tactile { vm.play(entries.map { it.track }, index); openPlayer() }))
                                .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Cover(vm, song, "", Modifier.size(48.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall,
                                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                    val subtitle = listOf(song.artist, reason).filter(String::isNotBlank).joinToString(" · ")
                                    Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (active) PlaybackIndicator(state.playing, state.buffering)
                                else Text(formatTime(song.durationMs), style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (columns && entries.size in 1..2) repeat(3 - entries.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                item("home-music-tools") { MobileShortcuts(discovery = true, open = openFeature) }
            }
            if (!home?.episodes.isNullOrEmpty()) item("home-episodes") {
                SectionHeading(stringResource(R.string.home_episodes)) { vm.navigate("podcast") }
                LazyRow(Modifier.testTag("home-episodes"), contentPadding = PaddingValues(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(home.episodes, key = { it.id }) { item ->
                        val width = if (!pad && home.episodes.size == 1) available else cardWidth
                        HomeCard("home-episode-${item.id}", width, item.title ?: item.podcastTitle, item.podcastTitle,
                            onClick = { playEpisode(item) }) { EpisodeArt(vm, item) }
                    }
                }
            }
            if (music && !home?.albums.isNullOrEmpty()) item("discovery-albums") {
                SectionHeading(stringResource(R.string.recently_added_albums)) { vm.recentlyAdded("albums") }
                LazyRow(Modifier.testTag("discovery-albums"), contentPadding = PaddingValues(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(home.albums, key = { it.id }) { album ->
                        CoverCard(Modifier.width(coverWidth).testTag("home-album-${album.id}")
                            .catalogInput({ albumActions(album) }, Modifier.combinedClickable(
                                onClick = { vm.openAlbum(album) }, hapticFeedbackEnabled = false,
                                onLongClickLabel = stringResource(R.string.album_actions),
                                onLongClick = { feedback(TactileKind.DragStart); albumActions(album) },
                            )), album.title, album.artists) {
                            Cover(vm, album.coverTrackId, "", Modifier.fillMaxWidth().aspectRatio(1f), album.id)
                        }
                    }
                }
            }
            if (!home?.books.isNullOrEmpty()) item("discovery-books") {
                SectionHeading(stringResource(R.string.home_books)) { vm.navigate("books") }
                LazyRow(Modifier.testTag("discovery-books"), contentPadding = PaddingValues(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(home.books, key = { it.id }) { item ->
                        CoverCard(Modifier.width(coverWidth).testTag("discovery-book-${item.id}").clickable { openBook(item, false) },
                            item.title, item.authors) {
                            BookCoverThumb(vm, item, Modifier.fillMaxWidth().aspectRatio(2f / 3f))
                        }
                    }
                }
            }
            if (musicError != null && state.homeError == null) item {
                Box(Modifier.padding(horizontal = 20.dp)) { ErrorMessage(musicError) { vm.load() } }
            }
            if (!music) return@LazyColumn
            if (state.addedTracks.isNotEmpty()) item {
                SectionHeading(stringResource(R.string.recently_added_tracks)) { vm.recentlyAdded("tracks") }
            }
            itemsIndexed(state.addedTracks, key = { _, song -> "added-${song.id}" }) { index, song ->
                val play = tactile { vm.play(state.addedTracks, index); openPlayer() }
                DiscoveryTrackRow(vm, song, "added", columns, play) { trackActions(song) }
            }
            if (state.tracks.isNotEmpty()) item { SectionHeading(stringResource(R.string.recently_played), vm::recent) }
            itemsIndexed(state.tracks.take(6), key = { _, song -> "recent-${song.id}" }) { index, song ->
                val play = tactile { vm.play(state.tracks, index); openPlayer() }
                DiscoveryTrackRow(vm, song, "recent", columns, play) { trackActions(song) }
            }
        }
        if (delayedSkeleton(empty && state.loading && home == null && state.homeError == null)) DiscoverySkeleton(cardWidth, coverWidth, columns)
    }
}

@Composable
private fun DailyPreviewHeader(
    vm: MusicViewModel, state: MusicViewModel.DailyState?, action: FeatureAction,
    scope: kotlinx.coroutines.CoroutineScope, expand: () -> Unit,
) {
    val batch = state?.batch
    val entries = batch?.items.orEmpty()
    val name = stringResource(R.string.daily_playlist_name, batch?.date.orEmpty())
    val saved = stringResource(R.string.daily_saved)
    Column(Modifier.padding(start = 20.dp, end = 12.dp, top = WildStringSpacing.related)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = WildStringSizes.touchTarget).testTag("home-open-daily").clickable(onClick = expand),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.daily_recommendations), Modifier.semantics { heading() }.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.view_all))
            }
            FilledIconButton({ vm.playDaily(entries) }, Modifier.testTag("home-daily-play"), enabled = entries.isNotEmpty()) {
                Icon(Icons.Default.PlayArrow, stringResource(R.string.play_all))
            }
            IconButton({ action.message = null; vm.loadDaily(refresh = true) }, enabled = state?.busy == false && !action.busy) {
                Icon(Icons.Default.Refresh, stringResource(R.string.daily_refresh))
            }
            IconButton({ scope.launch { action.run { saveRecommendations(vm, name, entries); action.message = saved } } },
                enabled = !action.busy && entries.isNotEmpty()) {
                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.daily_save))
            }
        }
        ActionStatus(action)
        if (state?.busy != false) WildProgressBar()
        else if (state.error != null) ErrorMessage(state.error) { vm.loadDaily() }
        else if (entries.isEmpty()) Text(stringResource(R.string.daily_empty), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun EpisodeArt(vm: MusicViewModel, episode: HomeEpisode) {
    LibraryArtwork(vm, "podcast", episode.podcastId, episode.coverUrl?.takeIf(String::isNotBlank)?.let { vm.repository.podcastArtwork(episode.podcastId) },
        Modifier.size(WildStringSizes.discoveryArt))
}

@Composable
private fun HomeCard(
    tag: String, width: Dp, title: String, subtitle: String, read: Boolean = false,
    onClick: () -> Unit, artwork: @Composable () -> Unit,
) {
    Surface(onClick, Modifier.width(width).testTag(tag), shape = WildStringShapes.panel,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = if (LocalDarkAppearance.current) null else BorderStroke(WildStringSizes.hairline, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.padding(WildStringSpacing.related), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            artwork()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(if (read) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.Default.PlayArrow,
                if (read) stringResource(R.string.books_continue_reading_action) else stringResource(R.string.play_named, title),
                Modifier.padding(end = 4.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun CoverCard(modifier: Modifier, title: String, names: List<String>, artwork: @Composable () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        artwork()
        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (names.isNotEmpty()) Text(names.joinToString(" / "), style = MaterialTheme.typography.bodySmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SectionHeading(title: String, viewAll: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = WildStringSpacing.related).heightIn(min = WildStringSizes.touchTarget),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (viewAll != null) TextButton(viewAll) { Text(stringResource(R.string.view_all)) }
    }
}

@Composable
private fun DiscoveryTrackRow(vm: MusicViewModel, track: Track, section: String, columns: Boolean, play: () -> Unit, actions: () -> Unit) {
    if (columns) {
        Row(Modifier.fillMaxWidth().testTag("discovery-$section-${track.id}")
            .catalogInput(actions, Modifier.clickable(onClickLabel = stringResource(R.string.play_named, track.title), onClick = play))
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Cover(vm, track, track.title, Modifier.size(48.dp))
            Text(track.title, Modifier.weight(2.4f).padding(start = 16.dp, end = 8.dp),
                style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TrackMetadataColumns(vm, track, "discovery-$section", track.id)
        }
    } else {
        ListItem(headlineContent = { Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(listOfNotNull(track.artist, track.album).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingContent = { Cover(vm, track, track.title, Modifier.size(48.dp)) },
            trailingContent = { IconButton(play) { Icon(Icons.Default.PlayCircleOutline, stringResource(R.string.play_named, track.title)) } },
            modifier = Modifier.fillMaxWidth().testTag("discovery-$section-${track.id}").catalogInput(actions, Modifier.clickable(onClick = play)).padding(horizontal = 4.dp))
    }
}
