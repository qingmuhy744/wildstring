package com.wildstring.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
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

internal fun MusicState.albumCount(album: Album?): Int =
    if (albumFilter != null) total else album?.trackCount ?: total

@Composable
internal fun AlbumDetailHeader(vm: MusicViewModel, id: String, state: MusicState, pad: Boolean, refresh: Int) {
    var detail by remember { mutableStateOf<Album?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var editing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(id, retry, refresh) {
        error = null
        try {
            detail = vm.repository.albumDetail(id)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = friendlyError(failure)
        }
    }
    val album = detail
    val title = album?.title ?: state.title
    val subtitle = listOfNotNull(album?.artists?.joinToString(" / ")?.takeIf { it.isNotBlank() },
        stringResource(R.string.pl_tools_track_count, state.albumCount(album))).joinToString(" · ")
    Column(Modifier.fillMaxWidth().testTag("album-detail").padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Cover(vm, album?.coverTrackId ?: state.tracks.firstOrNull()?.coverId, title, Modifier.size(if (pad) 120.dp else 88.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                var showFullTitle by rememberSaveable(title) { mutableStateOf(false) }
                var titleClipped by remember(title) { mutableStateOf(false) }
                Text(
                    title,
                    Modifier.testTag("album-title").then(
                        if (titleClipped || showFullTitle) Modifier.clickable(
                            onClickLabel = stringResource(if (showFullTitle) R.string.album_less else R.string.album_more),
                        ) { showFullTitle = !showFullTitle } else Modifier,
                    ),
                    style = if (pad) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Serif,
                    fontSize = if (pad) 26.sp else 17.sp,
                    maxLines = if (showFullTitle) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (!showFullTitle) titleClipped = it.hasVisualOverflow },
                )
                Text(subtitle, Modifier.fillMaxWidth().testTag("catalog-count"), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                album?.metadataLine?.takeIf { it.isNotEmpty() }?.let {
                    Text(it, Modifier.testTag("album-meta"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (album != null && state.account?.profile in listOf("owner", "librarian", "editor")) {
                IconButton({ editing = true }, Modifier.testTag("album-edit")) {
                    Icon(Icons.Default.Edit, stringResource(R.string.album_description_edit))
                }
            }
        }
        error?.let { ErrorMessage(it) { retry++ } }
        album?.description?.takeIf { it.isNotBlank() }?.let { text ->
            var expanded by rememberSaveable(text) { mutableStateOf(false) }
            var overflow by remember(text) { mutableStateOf(false) }
            Column(Modifier.widthIn(max = 760.dp)) {
                Text(text, Modifier.testTag("album-description"), maxLines = if (expanded) Int.MAX_VALUE else 2,
                    style = MaterialTheme.typography.bodyMedium, overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (!expanded) overflow = it.hasVisualOverflow })
                if (expanded || overflow) TextButton({ expanded = !expanded }, Modifier.testTag("album-expand")) {
                    Text(stringResource(if (expanded) R.string.album_less else R.string.album_more))
                }
            }
        }
    }
    if (editing && album != null) AlbumDescriptionEditor(vm.repository, album, { editing = false }) {
        detail = it
        editing = false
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
