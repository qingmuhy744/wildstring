package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import retrofit2.HttpException

@Composable
internal fun MissingTracks(vm: MusicViewModel, playlist: Playlist?) {
    val playlistId = playlist?.id
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val action = remember(owner, playlistId) { FeatureAction() }
    val scope = rememberCoroutineScope()
    var missing by remember(owner, playlistId) { mutableStateOf(vm.cachedMissingTracks(owner.profile, playlistId)) }
    var open by remember(owner, playlistId) { mutableStateOf(false) }
    var target by remember(owner, playlistId) { mutableStateOf<MissingTrack?>(null) }
    var removing by remember(owner, playlistId) { mutableStateOf<MissingTrack?>(null) }
    suspend fun load(offset: Int) {
        val page = vm.repository.api().missingTracks(playlistId, offset, owner)
        val merged = if (offset == 0) page else page.copy(items = missing?.items.orEmpty() + page.items)
        vm.rememberMissingTracks(owner.profile, playlistId, merged)
        missing = merged
    }
    LaunchedEffect(owner, playlistId) { action.run { load(0) } }
    val total = missing?.total ?: 0
    val error = action.message
    if (total > 0) {
        TextButton({ open = true }, Modifier.padding(horizontal = 8.dp).testTag("missing-tracks")) {
            Text(stringResource(R.string.missing_count, total), style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
        }
    } else if (!open && error != null && error != DONE_STATUS && !action.busy) {
        ErrorMessage(error) { scope.launch { action.run { load(0) } } }
    }
    if (!open) return

    fun submit(item: MissingTrack, replacement: Track?) = scope.launch {
        action.run {
            val api = vm.repository.api()
            val response = if (replacement == null) api.removeMissingTrack(item.id, playlistId, owner)
                else api.replaceMissingTrack(item.id, jsonBody("track_id" to replacement.id), owner)
            if (!response.isSuccessful && response.code() != 404) throw HttpException(response)
            target = null
            missing = null
            vm.invalidateMissingTracks(owner.profile, playlistId)
            vm.refreshPlaylistCatalog(playlistId, owner.profile)
            load(0)
            if (response.code() == 404) {
                action.message = AppLanguage.string(
                    if (replacement == null) R.string.missing_unavailable else R.string.replacement_unavailable)
            }
        }
    }
    val entry = target
    fun leave() {
        if (action.busy) return
        if (entry != null) target = null else open = false
        if (missing != null) action.message = null
    }
    AlertDialog(onDismissRequest = ::leave,
        title = { Text(stringResource(if (entry == null) R.string.music_unavailable else R.string.missing_replace)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (action.message != DONE_STATUS) ActionStatus(action)
                if (entry == null) {
                    val page = missing
                    if (page == null && !action.busy) {
                        TextButton({ scope.launch { action.run { load(0) } } }) { Text(stringResource(R.string.retry)) }
                    } else if (page?.total == 0) Text(stringResource(R.string.missing_none))
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(page?.items.orEmpty(), key = { it.id }) { item ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Text(item.title, style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(listOfNotNull(item.artists.joinToString(" / "), item.album,
                                    stringResource(R.string.missing_stats, formatTime(item.durationMs), item.playCount, formatTime(item.listenedMs)))
                                    .filter(String::isNotBlank).joinToString(" · "),
                                    style = WildStringType.numeric(MaterialTheme.typography.bodySmall))
                                Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton({ action.message = null; target = item }, Modifier.testTag("missing-${item.id}"), enabled = !action.busy) {
                                        Text(stringResource(R.string.replace_track))
                                    }
                                    TextButton({ removing = item }, Modifier.testTag("remove-missing-${item.id}"),
                                        enabled = !action.busy, destructive = true) {
                                        Text(stringResource(R.string.missing_remove))
                                    }
                                }
                            }
                        }
                        if (page != null && page.items.size < page.total) item {
                            TextButton({ scope.launch { action.run { load(page.items.size) } } }, enabled = !action.busy) {
                                Text(stringResource(R.string.missing_more))
                            }
                        }
                    }
                } else {
                    var query by remember(entry.id) { mutableStateOf(entry.title) }
                    var choice by remember(entry.id) { mutableStateOf<Track?>(null) }
                    Text(listOfNotNull(entry.title, entry.artists.joinToString(" / "), entry.album)
                        .filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    OutlinedTextField(query, { query = it }, label = { Text(stringResource(R.string.search_replacement)) },
                        modifier = Modifier.fillMaxWidth().testTag("replacement-query"), singleLine = true)
                    val term = query.trim()
                    var results by remember(entry.id, term) { mutableStateOf<Page<Track>?>(null) }
                    val search = remember(entry.id, term) { FeatureAction() }
                    suspend fun find(offset: Int) {
                        search.run {
                            val page = vm.repository.api().tracks(vm.repository.url("api", "v1", "tracks"), term,
                                includeUnavailable = false, offset = offset)
                            results = if (offset == 0) page else page.copy(items = results?.items.orEmpty() + page.items)
                        }
                    }
                    LaunchedEffect(entry.id, term) {
                        if (term.isEmpty()) return@LaunchedEffect
                        if (term != entry.title.trim()) delay(250)
                        find(0)
                    }
                    if (search.message != DONE_STATUS) {
                        ActionStatus(search)
                        if (!search.busy && search.message != null && results == null) {
                            TextButton({ scope.launch { find(0) } }) { Text(stringResource(R.string.retry)) }
                        }
                    }
                    val page = results
                    if (page?.total == 0) Text(stringResource(R.string.no_replacements))
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(page?.items.orEmpty(), key = { it.id }) { track ->
                            ListItem(
                                headlineContent = { Text(track.title) },
                                supportingContent = {
                                    Text(listOfNotNull(track.artist, track.album, formatTime(track.durationMs)).joinToString(" · "),
                                        style = WildStringType.numeric(MaterialTheme.typography.bodySmall))
                                },
                                trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.replace_track)) },
                                modifier = Modifier.testTag("replacement-${track.id}").clickable(enabled = !action.busy) { choice = track },
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            )
                        }
                        if (page != null && page.items.size < page.total) item {
                            TextButton({ scope.launch { find(page.items.size) } }, enabled = !search.busy) {
                                Text(stringResource(R.string.missing_more))
                            }
                        }
                    }
                    choice?.let { song ->
                        AlertDialog(onDismissRequest = { choice = null },
                            text = { Text(stringResource(R.string.missing_prompt, listOfNotNull(song.title, song.artist, song.album).joinToString(" · "),
                                listOfNotNull(entry.title, entry.album).joinToString(" · "))) },
                            confirmButton = {
                                TextButton({
                                    choice = null
                                    submit(entry, song)
                                }, Modifier.testTag("confirm-replacement")) { Text(stringResource(R.string.replace_track)) }
                            },
                            dismissButton = { TextButton({ choice = null }) { Text(stringResource(R.string.cancel)) } })
                    }
                }
            }
        },
        confirmButton = { TextButton(::leave, enabled = !action.busy) {
            if (entry != null) Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
            Text(stringResource(if (entry != null) R.string.back else R.string.close))
        } },
    )
    removing?.let { item ->
        AlertDialog(onDismissRequest = { removing = null },
            text = {
                Text(when {
                    playlist == null -> stringResource(R.string.missing_remove_all, item.title)
                    playlist.kind == "favorites" -> stringResource(R.string.missing_remove_favorites, item.title)
                    else -> stringResource(R.string.missing_remove_playlist, item.title, playlist.name)
                })
            },
            confirmButton = {
                TextButton({
                    removing = null
                    submit(item, null)
                }, Modifier.testTag("confirm-missing-removal"), destructive = true) {
                    Text(stringResource(R.string.missing_remove))
                }
            },
            dismissButton = { TextButton({ removing = null }) { Text(stringResource(R.string.cancel)) } })
    }
}
