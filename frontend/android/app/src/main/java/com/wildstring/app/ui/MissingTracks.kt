package com.wildstring.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import retrofit2.HttpException

@Composable
internal fun MissingTracks(vm: MusicViewModel, playlistId: String?) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val action = remember(owner, playlistId) { FeatureAction() }
    val scope = rememberCoroutineScope()
    var missing by remember(owner, playlistId) { mutableStateOf<Page<MissingTrack>?>(null) }
    var open by remember(owner, playlistId) { mutableStateOf(false) }
    var target by remember { mutableStateOf<MissingTrack?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    suspend fun load(offset: Int) {
        action.run {
            val page = vm.repository.api().missingTracks(playlistId, offset, owner)
            missing = if (offset == 0) page else page.copy(items = missing?.items.orEmpty() + page.items)
        }
    }
    LaunchedEffect(owner, playlistId, revision) { load(0) }
    if (!open) {
        val total = missing?.total ?: 0
        val error = action.message
        if (total > 0) {
            TextButton({ open = true }, Modifier.padding(horizontal = 8.dp).testTag("missing-tracks")) {
                Text(stringResource(R.string.missing_count, total), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
            }
        } else if (error != null && error != DONE_STATUS && !action.busy) {
            ErrorMessage(error) { revision++ }
        }
        return
    }
    val entry = target
    fun leave() {
        if (action.busy) return
        if (entry != null) target = null else open = false
        action.message = null
    }
    AlertDialog(onDismissRequest = ::leave,
        title = { Text(stringResource(if (entry == null) R.string.music_unavailable else R.string.missing_replace)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (action.message != DONE_STATUS) ActionStatus(action)
                if (entry == null) {
                    val page = missing
                    if (page != null && page.total == 0) Text(stringResource(R.string.missing_none))
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(page?.items.orEmpty(), key = { it.id }) { item ->
                            ListItem(
                                headlineContent = { Text(item.title) },
                                supportingContent = {
                                    Text(listOfNotNull(item.artists.joinToString(" / "), item.album,
                                        stringResource(R.string.missing_stats, formatTime(item.durationMs), item.playCount, formatTime(item.listenedMs)))
                                        .filter(String::isNotBlank).joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
                                },
                                trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.missing_replace)) },
                                modifier = Modifier.testTag("missing-${item.id}").clickable(enabled = !action.busy) { target = item },
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            )
                        }
                        if (page != null && page.items.size < page.total) item {
                            TextButton({ scope.launch { load(page.items.size) } }, enabled = !action.busy) {
                                Text(stringResource(R.string.missing_more))
                            }
                        }
                    }
                } else {
                    var query by remember(entry.id) { mutableStateOf(entry.title) }
                    var choice by remember(entry.id) { mutableStateOf<Track?>(null) }
                    Text(listOfNotNull(entry.title, entry.artists.joinToString(" / "), entry.album)
                        .filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(query, { query = it }, label = { Text(stringResource(R.string.search_replacement)) },
                        modifier = Modifier.fillMaxWidth().testTag("replacement-query"), singleLine = true)
                    val term = query.trim()
                    var results by remember(term) { mutableStateOf<Page<Track>?>(null) }
                    val search = remember(term) { FeatureAction() }
                    suspend fun find(offset: Int) {
                        search.run {
                            val page = vm.repository.api().tracks(vm.repository.url("api", "v1", "tracks"), term,
                                includeUnavailable = false, offset = offset)
                            results = if (offset == 0) page else page.copy(items = results?.items.orEmpty() + page.items)
                        }
                    }
                    LaunchedEffect(term) {
                        if (term.isNotEmpty()) { delay(250); find(0) }
                    }
                    if (search.message != DONE_STATUS) ActionStatus(search)
                    val page = results
                    if (page?.total == 0) Text(stringResource(R.string.no_replacements))
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(page?.items.orEmpty(), key = { it.id }) { track ->
                            ListItem(
                                headlineContent = { Text(track.title) },
                                supportingContent = {
                                    Text(listOfNotNull(track.artist, track.album, formatTime(track.durationMs)).joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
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
                                    scope.launch {
                                        action.run {
                                            val response = vm.repository.api().replaceMissingTrack(entry.id, jsonBody("track_id" to song.id), owner)
                                            when {
                                                response.code() == 404 -> vm.notify(com.wildstring.app.AppLanguage.string(R.string.replacement_unavailable))
                                                !response.isSuccessful -> throw HttpException(response)
                                            }
                                            target = null
                                            revision++
                                            vm.load()
                                        }
                                    }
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
}
