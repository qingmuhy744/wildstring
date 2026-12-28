package com.wildstring.app.ui

import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.friendlyError
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.data.Album
import com.wildstring.app.data.Track
import kotlinx.coroutines.flow.Flow

/** New library arrivals and personal listening history have independent ordering and queues. */
@Composable internal fun DiscoveryPage(vm: MusicViewModel, state: MusicState, tabReselections: Flow<String>, openDisplay: () -> Unit, play: (List<Track>, Int) -> Unit, recent: () -> Unit, header: @Composable () -> Unit = {}, albumActions: (Album) -> Unit = {}, trackActions: (Track) -> Unit = {}) {
    val feedback = LocalTactileFeedback.current
    val spaces = state.sharing.data?.spaces.orEmpty()
    val visible = spaces.filter { it.displayed }
    val bookSpaces = visible.filter { it.kind == "book" }
    val directory = visible.firstOrNull { it.kind == "podcast" }
    var books by remember(bookSpaces) { mutableStateOf<List<BookSummary>?>(null) }
    var bookError by remember(bookSpaces) { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(bookSpaces, state.shelfRevision, retry) {
        if (bookSpaces.isEmpty()) return@LaunchedEffect
        bookError = null
        try {
            books = vm.repository.api().books(limit = 6).items
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            bookError = friendlyError(e)
        }
    }
    val list = rememberLazyListState()
    LaunchedEffect(tabReselections) {
        tabReselections.collect { if (it == "search") list.requestScrollToItem(0) }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
        val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
        val columns = pad && maxWidth >= 760.dp
        LazyColumn(Modifier.widthIn(max = 1040.dp).fillMaxSize().testTag("discovery-page"), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            // Keep the first item keyed when membership arrives after the initial catalog response.
            item(key = "discovery-header") {
                if (visible.groupBy { it.kind }.any { it.value.size > 1 }) SpaceStrip(vm, visible)
                if (spaces.isNotEmpty() && visible.isEmpty()) {
                    Column(Modifier.padding(20.dp)) {
                        Text(stringResource(R.string.no_display))
                        TextButton(openDisplay, Modifier.testTag("open-content-display")) {
                            Text(stringResource(R.string.content_display))
                        }
                    }
                } else if (spaces.isEmpty() || visible.any { it.kind == "music" }) header()
            }
            if (bookSpaces.isNotEmpty()) item(key = "discovery-books") {
                SectionHeading(stringResource(R.string.nav_books), stringResource(R.string.view_all)) { vm.navigate("books") }
                when {
                    bookError != null -> ErrorMessage(checkNotNull(bookError)) { retry++ }
                    books == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                    books.isNullOrEmpty() -> Text(stringResource(R.string.books_empty), Modifier.padding(horizontal = 20.dp))
                    else -> LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(books.orEmpty(), key = { it.id }) { book ->
                            DiscoveryCard(vm, "book", book.id, book.title, book.authors.joinToString(" / "),
                                vm.repository.bookArtwork(book.id).takeIf { book.hasCover }) { vm.openBookDetail(book.id) }
                        }
                    }
                }
            }
            if (directory != null) item(key = "discovery-directory") {
                SectionHeading(stringResource(R.string.sharing_directory), stringResource(R.string.view_all)) { vm.browseSpace(directory) }
                val shows = state.sharing.data?.podcasts.orEmpty().take(6)
                if (shows.isEmpty()) Text(stringResource(R.string.sharing_directory_empty), Modifier.padding(horizontal = 20.dp))
                else LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(shows, key = { it.id }) { show ->
                        DiscoveryCard(vm, "podcast", show.id, show.title, show.author, vm.repository.podcastArtwork(show.id)) {
                            vm.openPodcast(show.id)
                        }
                    }
                }
            }
            if (spaces.isNotEmpty() && visible.none { it.kind == "music" }) return@LazyColumn
            item {
                SectionHeading(stringResource(R.string.recently_added_albums), stringResource(R.string.view_all)) { vm.recentlyAdded("albums") }
            }
            item {
                if (state.albums.isNotEmpty()) LazyRow(
                    (if (pad) Modifier.padding(horizontal = 20.dp) else Modifier).testTag("discovery-albums"),
                    contentPadding = PaddingValues(horizontal = if (pad) 0.dp else 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(state.albums, key = { it.id }) { album ->
                        Column(Modifier.width(116.dp).catalogInput({ albumActions(album) }, Modifier.combinedClickable(
                            onClick = { vm.openAlbum(album) },
                            hapticFeedbackEnabled = false,
                            onLongClickLabel = stringResource(R.string.album_actions),
                            onLongClick = { feedback(TactileKind.DragStart); albumActions(album) },
                        ))) {
                            Cover(vm, album.coverTrackId, album.title, Modifier.fillMaxWidth().aspectRatio(1f))
                            Text(album.title, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(album.artists.joinToString(" / "), Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                } else if (!state.loading && state.error == null) Text(if (state.offline) stringResource(R.string.discovery_albums_offline) else stringResource(R.string.discovery_albums_empty), Modifier.padding(horizontal = 20.dp, vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item { Spacer(Modifier.height(6.dp)); SectionHeading(stringResource(R.string.recently_added_tracks), stringResource(R.string.view_all)) { vm.recentlyAdded("tracks") } }
            if (state.addedTracks.isEmpty() && !state.loading && state.error == null) item {
                Text(if (state.offline) stringResource(R.string.discovery_added_offline) else stringResource(R.string.discovery_added_empty), Modifier.padding(horizontal = 20.dp, vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(state.addedTracks, key = { "added-${it.id}" }) { track ->
                val playTrack = tactile { play(state.addedTracks, state.addedTracks.indexOf(track)) }
                DiscoveryTrackRow(vm, track, "added", columns, playTrack) { trackActions(track) }
            }
            item { Spacer(Modifier.height(8.dp)); SectionHeading(stringResource(R.string.recently_played), stringResource(R.string.view_more), recent) }
            if (state.tracks.isEmpty() && !state.loading && state.error == null) item {
                Text(if (state.offline) stringResource(R.string.discovery_recent_offline) else stringResource(R.string.discovery_recent_empty), Modifier.padding(horizontal = 20.dp, vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(state.tracks.take(6), key = { "recent-${it.id}" }) { track ->
                val playTrack = tactile { play(state.tracks, state.tracks.indexOf(track)) }
                DiscoveryTrackRow(vm, track, "recent", columns, playTrack) { trackActions(track) }
            }
        }
        if (state.loading && state.albums.isEmpty() && state.tracks.isEmpty()) DiscoverySkeleton()
    }
}

@Composable
private fun DiscoveryCard(vm: MusicViewModel, kind: String, id: String, title: String, by: String?, cover: String?, open: () -> Unit) {
    Column(Modifier.width(116.dp).testTag("discovery-$kind-$id").clickable(onClick = open),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        LibraryArtwork(vm, kind, cover, Modifier.fillMaxWidth().aspectRatio(1f))
        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!by.isNullOrBlank()) Text(by, style = MaterialTheme.typography.bodySmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DiscoveryTrackRow(vm: MusicViewModel, track: Track, section: String, columns: Boolean, play: () -> Unit, actions: () -> Unit) {
    if (columns) {
        Row(Modifier.fillMaxWidth().testTag("discovery-$section-${track.id}")
            .catalogInput(actions, Modifier.clickable(onClickLabel = stringResource(R.string.play_named, track.title), onClick = play))
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Cover(vm, track.coverId, track.title, Modifier.size(48.dp))
            Text(track.title, Modifier.weight(2.4f).padding(start = 16.dp, end = 8.dp),
                style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TrackMetadataColumns(vm, track, "discovery-$section", track.id)
        }
    } else {
        ListItem(headlineContent = { Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(listOfNotNull(track.artist, track.album).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingContent = { Cover(vm, track.coverId, track.title, Modifier.size(48.dp)) },
            trailingContent = { IconButton(play) { Icon(Icons.Default.PlayCircleOutline, stringResource(R.string.play_named, track.title)) } },
            modifier = Modifier.fillMaxWidth().testTag("discovery-$section-${track.id}").catalogInput(actions, Modifier.clickable(onClick = play)).padding(horizontal = 4.dp))
    }
}

@Composable private fun SectionHeading(title: String, action: String, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        TextButton(click, Modifier.heightIn(min = 48.dp)) { Text(action) }
    }
}
