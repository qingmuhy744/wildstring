package com.wildstring.app.ui

import androidx.compose.ui.res.stringResource
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.data.*
import kotlinx.coroutines.launch

@Composable
internal fun PlaylistEditor(vm: MusicViewModel, existing: Playlist?, dismiss: () -> Unit) {
    var serverRecord by remember(existing?.id) { mutableStateOf(existing) }
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var smart by remember { mutableStateOf(existing?.kind == "smart") }
    var definition by remember { mutableStateOf(existing?.definition?.toString() ?: "{\"all\":[{\"is\":{\"loved\":true}}],\"sort\":\"lastPlayed\",\"order\":\"asc\",\"limit\":100}") }
    var artist by remember { mutableStateOf("") }
    var tag by remember { mutableStateOf("") }
    var genre by remember { mutableStateOf("") }
    var onlyLoved by remember { mutableStateOf(true) }
    var days by remember { mutableStateOf("30") }
    var advanced by remember { mutableStateOf(existing?.kind == "smart") }
    val scope = rememberCoroutineScope(); val action = remember { FeatureAction() }
    LaunchedEffect(existing?.id) {
        if (existing != null) action.run {
            val full = vm.repository.api().playlist(vm.repository.url("api", "v1", "playlists", existing.id))
            serverRecord = full; name = full.name; definition = full.definition?.toString() ?: definition
        }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        OutlinedTextField(name, { name = it.take(100) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pl_tools_playlist_name)) }, singleLine = true, enabled = !action.busy)
        if (existing == null) Row(Modifier.fillMaxWidth().clickable { smart = !smart }, verticalAlignment = Alignment.CenterVertically) { Switch(smart, { smart = it }); Text(stringResource(R.string.pl_tools_smart_playlist), Modifier.padding(start = 12.dp)) }
        if (smart) {
            Text(stringResource(R.string.pl_tools_smart_playlist_hint), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().clickable { advanced = !advanced }, verticalAlignment = Alignment.CenterVertically) { Switch(advanced, { advanced = it }); Text(stringResource(R.string.pl_tools_advanced_json), Modifier.padding(start = 12.dp)) }
            if (advanced) OutlinedTextField(definition, { definition = it.take(32000) }, Modifier.fillMaxWidth().heightIn(min = 220.dp), label = { Text(stringResource(R.string.pl_tools_rules_label)) })
            else {
                Row(Modifier.fillMaxWidth().clickable { onlyLoved = !onlyLoved }, verticalAlignment = Alignment.CenterVertically) { Checkbox(onlyLoved, { onlyLoved = it }); Text(stringResource(R.string.pl_tools_only_loved)) }
                OutlinedTextField(artist, { artist = it.take(200) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pl_tools_artist_contains)) })
                OutlinedTextField(tag, { tag = it.take(200) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pl_tools_tag_contains)) }, singleLine = true)
                OutlinedTextField(genre, { genre = it.take(200) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pl_tools_genre_contains)) }, singleLine = true)
                OutlinedTextField(days, { days = it.filter(Char::isDigit).take(4) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pl_tools_days_unplayed)) })
                Text(stringResource(R.string.pl_tools_smart_sort_hint), style = MaterialTheme.typography.bodySmall)
            }
        }
        ActionStatus(action)
        Button({ scope.launch { action.run {
            val rule = when {
                !smart -> null
                advanced -> JsonParser.parseString(definition).asJsonObject
                else -> simplePlaylistRules(onlyLoved, artist, tag, genre, days)
            }
            vm.savePlaylist(name.trim(), rule, serverRecord); dismiss()
        } } }, enabled = !action.busy && name.isNotBlank()) { Text(if (action.busy) stringResource(R.string.pl_tools_saving) else stringResource(R.string.pl_tools_save_playlist)) }
    }
}

internal fun simplePlaylistRules(onlyLoved: Boolean, artist: String, tag: String, genre: String, days: String) = JsonObject().apply {
    val all = JsonArray()
    if (onlyLoved) all.add(JsonObject().apply { add("is", JsonObject().apply { addProperty("loved", true) }) })
    for ((field, value) in listOf("artist" to artist, "tag" to tag, "genre" to genre)) {
        if (value.isNotBlank()) all.add(JsonObject().apply {
            add("contains", JsonObject().apply { addProperty(field, value.trim()) })
        })
    }
    days.toIntOrNull()?.takeIf { it > 0 }?.let { number ->
        all.add(JsonObject().apply { add("notInTheLast", JsonObject().apply { addProperty("lastPlayed", number) }) })
    }
    require(all.size() > 0) { AppLanguage.string(R.string.pl_tools_set_at_least_one_condition) }
    add("all", all)
    addProperty("sort", "lastPlayed")
    addProperty("order", "asc")
    addProperty("limit", 100)
}

@Composable
internal fun PlaylistOrder(vm: MusicViewModel, playlist: Playlist, dismiss: () -> Unit) {
    var record by remember { mutableStateOf(playlist) }
    var tracks by remember { mutableStateOf<List<Track>>(emptyList()) }
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope()
    val feedback = LocalTactileFeedback.current
    LaunchedEffect(playlist.id) { action.run { tracks = vm.playlistTracks(playlist) } }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        ActionStatus(action)
        if (action.busy && tracks.isEmpty()) CatalogSkeleton("tracks", Modifier.weight(1f))
        else QueueList(tracks.mapIndexed { index, t -> QueueRow(t.id, t.id, t.title, t.artist, index) }, null, Modifier.weight(1f),
                onPlay = {}, onRemove = { row ->
                    if (!action.busy) tracks.firstOrNull { it.id == row.trackId }?.let { track -> scope.launch { action.run {
                        vm.removePlaylistTrack(track, record)
                        record = vm.repository.api().playlist(vm.repository.url("api", "v1", "playlists", playlist.id))
                        tracks = tracks.filter { it.id != row.trackId }
                    } } }
                }, onMove = { id, destination ->
                    val from = tracks.indexOfFirst { it.id == id }
                    if (!action.busy && from >= 0 && destination in tracks.indices) tracks = tracks.toMutableList().apply { add(destination, removeAt(from)) }
                }, onHaptic = feedback, allowRemove = !action.busy, title = stringResource(R.string.pl_tools_drag_to_reorder))
        Button({ scope.launch { action.run { vm.reorderPlaylist(record, tracks.map { it.id }); dismiss() } } }, enabled = !action.busy && tracks.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.pl_tools_save_order)) }
    }
}
