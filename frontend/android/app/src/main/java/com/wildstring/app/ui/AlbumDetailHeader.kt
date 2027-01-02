package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException
import com.wildstring.app.ui.designsystem.DetailHeroShell

internal fun MusicState.albumCount(album: Album?): Int =
    if (albumFilter != null || (collection == "albums" && hasContent)) total else album?.trackCount ?: total

internal class AlbumDetailState(initial: Album? = null) {
    var album by mutableStateOf(initial)
    var error by mutableStateOf<String?>(null)
    var refresh by mutableIntStateOf(0)
}

@Composable
internal fun rememberAlbumDetail(vm: MusicViewModel, id: String, libraryId: String?): AlbumDetailState {
    val detail = remember(id, libraryId) { AlbumDetailState(vm.cachedAlbumDetail(id)) }
    LaunchedEffect(detail, detail.refresh) {
        detail.error = null
        try {
            val fetched = vm.repository.albumDetail(id)
            vm.rememberAlbumDetail(fetched)
            detail.album = fetched
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            if (detail.album == null) detail.error = friendlyError(failure)
        }
    }
    return detail
}

@Composable
internal fun AlbumDetailHeader(
    vm: MusicViewModel, detail: AlbumDetailState, state: MusicState, pad: Boolean,
    side: Boolean = false, play: () -> Unit, onAsk: ((AssistantEntry) -> Unit)?, onInfo: () -> Unit,
) {
    val album = detail.album
    val title = album?.title ?: state.title
    val artist = album?.artists?.joinToString(" / ").orEmpty()
    val count = stringResource(R.string.pl_tools_track_count, state.albumCount(album))
    val subtitle = listOf(artist, count).filter(String::isNotBlank).joinToString(" · ")
    val description = album?.description?.takeIf { it.isNotBlank() }
    val info = stringResource(R.string.album_info)
    val open = tactile(onInfo)
    val text: @Composable ColumnScope.() -> Unit = {
        Text(
            title,
            Modifier.fillMaxWidth().testTag("album-title").combinedClickable(
                onClickLabel = info, onClick = open,
                onLongClickLabel = stringResource(R.string.info_copy_album),
                onLongClick = copyMusicText(title, R.string.info_copy_album),
            ),
            style = if (pad) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
            fontFamily = FontFamily.Default,
            fontSize = if (pad) 26.sp else 17.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        Text(subtitle, Modifier.fillMaxWidth().testTag("catalog-count").combinedClickable(
            onClickLabel = info, onClick = open,
            onLongClickLabel = stringResource(R.string.info_copy_artist),
            onLongClick = if (artist.isEmpty()) null else copyMusicText(artist, R.string.info_copy_artist),
        ), style = WildStringType.numeric(MaterialTheme.typography.bodyMedium),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        album?.metadataLine?.takeIf { it.isNotEmpty() }?.let {
            Text(it, Modifier.fillMaxWidth().testTag("album-meta").clickable(onClickLabel = info, onClick = open),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val artworkId = album?.id ?: state.albumFilter ?: state.collectionId.orEmpty()
    val details: @Composable () -> Unit = {
        IconButton(open, Modifier.testTag("album-info")) {
            Icon(Icons.Outlined.Info, info, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    val quickActions: @Composable (Boolean) -> Unit = { compact ->
        if (onAsk != null && album != null) {
            AssistantQuickActions(vm, title, albumActions(album, state.canEditMusic(album.libraryId)), onAsk, compact = compact)
        }
    }
    DetailHeroShell(Modifier.fillMaxWidth().testTag("album-detail")
        .padding(horizontal = if (side) 20.dp else 16.dp, vertical = if (side) 20.dp else 12.dp),
        artworkId = artworkId,
        verticalArrangement = Arrangement.spacedBy(if (side) 16.dp else 8.dp)) { onArtwork ->
        val cover: @Composable (Modifier) -> Unit = { modifier ->
            Cover(vm, album?.coverTrackId ?: state.tracks.firstOrNull()?.coverId, title,
                modifier.testTag("album-artwork").clickable(onClickLabel = info, onClick = open),
                artworkId, onArtwork = onArtwork)
        }
        if (side) {
            cover(Modifier.fillMaxWidth().aspectRatio(1f))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp), content = text)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CatalogPlayButton(state, play, Modifier.weight(1f, fill = false))
                details()
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                cover(Modifier.size(if (pad) 120.dp else 88.dp))
                Column(Modifier.weight(1f).padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(3.dp), content = text)
                quickActions(true)
                details()
            }
        }
        detail.error?.let { ErrorMessage(it) { detail.refresh++ } }
        if (description != null) {
            Text(description, Modifier.widthIn(max = 760.dp).fillMaxWidth().testTag("album-description")
                .clickable(onClickLabel = info, onClick = open), maxLines = 2,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                overflow = TextOverflow.Ellipsis)
        }
        if (side) quickActions(false)
    }
}

@Composable
internal fun AlbumInfoSheet(
    vm: MusicViewModel, detail: AlbumDetailState, state: MusicState,
    close: () -> Unit, back: (() -> Unit)?, onMulti: () -> Unit, onAsk: () -> Unit,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val album = detail.album
    val editable = album != null && state.canEditMusic(album.libraryId)
    if (editing && editable) {
        AlbumDescriptionEditor(vm.repository, album, close) {
            detail.album = it
            close()
        }
        return
    }
    val title = album?.title ?: state.title
    val artist = album?.artists?.joinToString(" / ").orEmpty()
    val count = stringResource(R.string.pl_tools_track_count, state.albumCount(album))
    val description = album?.description?.takeIf(String::isNotBlank)
    MusicInfoSheet(R.string.album_info, "album-info", close, back) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).testTag("album-full-title"), style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Default)
            CopyMusicButton(title, R.string.info_copy_album)
        }
        if (artist.isNotEmpty()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(artist, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            CopyMusicButton(artist, R.string.info_copy_artist)
        }
        Text(listOfNotNull(album?.releaseDate, album?.label, album?.genres?.joinToString(" / "), count)
            .filter(String::isNotBlank).joinToString(" · "), style = WildStringType.numeric(MaterialTheme.typography.bodyMedium),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        detail.error?.let { ErrorMessage(it) { detail.refresh++ } }
        if (album == null && detail.error == null) WildProgressBar(Modifier.padding(top = 12.dp))
        if (description != null || editable) {
            HorizontalDivider(Modifier.padding(top = 14.dp))
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.album_description), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (editable) TextButton({ editing = true }, Modifier.testTag("album-edit")) {
                    Text(stringResource(R.string.info_edit))
                }
            }
            if (description != null) Text(description, Modifier.testTag("album-full-description"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        TextButton(onClick = { close(); onMulti() }, modifier = Modifier.testTag("album-select")) {
            Icon(Icons.Default.Checklist, null)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.info_multi))
        }
        if (LocalAssistantModels.current.isNotEmpty()) TextButton(onClick = { close(); onAsk() }, modifier = Modifier.testTag("catalog-ask-assistant")) {
            Icon(Icons.Default.AutoAwesome, null)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.ask_assistant))
        }
    }
}

@Composable
private fun AlbumDescriptionEditor(repository: Repository, album: Album, close: () -> Unit, saved: (Album) -> Unit) {
    var draft by rememberSaveable { mutableStateOf(album.description.orEmpty()) }
    var original by rememberSaveable { mutableStateOf(album.description.orEmpty()) }
    var version by rememberSaveable { mutableLongStateOf(album.metadataVersion) }
    var conflict by rememberSaveable { mutableStateOf(false) }
    // A restored editor can see newer metadata before the first save attempt.
    if (album.metadataVersion > version) {
        SideEffect {
            original = album.description.orEmpty()
            version = album.metadataVersion
            conflict = true
        }
    }
    val action = remember { FeatureAction() }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!action.busy) close() },
        title = { Text(stringResource(R.string.album_description_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (conflict) {
                    Text(stringResource(R.string.album_conflict))
                    Text(stringResource(R.string.album_latest), style = MaterialTheme.typography.labelLarge)
                    Text(original.ifBlank { stringResource(R.string.album_none) })
                }
                OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth().testTag("album-draft"),
                    label = { Text(stringResource(R.string.album_description)) }, minLines = 3, maxLines = 8, enabled = !action.busy)
                ActionStatus(action)
            }
        },
        confirmButton = {
            TextButton({
                scope.launch {
                    action.run {
                        try {
                            saved(repository.saveAlbumDescription(album.copy(metadataVersion = version), draft))
                        } catch (failure: HttpException) {
                            if (!failure.isAlbumMetadataConflict()) throw failure
                            val latest = repository.albumDetail(album.id)
                            original = latest.description.orEmpty()
                            version = latest.metadataVersion
                            conflict = true
                            action.message = null
                        }
                    }
                }
            }, Modifier.testTag("album-save"), enabled = !action.busy && draft != original) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(close, enabled = !action.busy) { Text(stringResource(R.string.cancel)) } })
}
