package com.wildstring.app.ui

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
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
import com.wildstring.app.ui.designsystem.WildStringShapes
import kotlinx.coroutines.launch

@Composable
internal fun PlaylistEditor(vm: MusicViewModel, existing: Playlist?, supportsRichMetadataFilters: Boolean, dismiss: () -> Unit) {
    var serverRecord by remember(existing?.id) { mutableStateOf(existing) }
    var name by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var smart by remember(existing?.id) { mutableStateOf(existing?.kind == "smart") }
    val defaultDefinition = remember { simplePlaylistRules(true, "", "", "", "30").toString() }
    var definition by remember(existing?.id) { mutableStateOf(existing?.definition?.toString() ?: defaultDefinition) }
    var advanced by remember(existing?.id) { mutableStateOf(parseSimplePlaylistRules(definition) == null) }
    var loaded by remember(existing?.id) { mutableStateOf(existing == null) }
    val simple = remember(definition) { parseSimplePlaylistRules(definition) }
    val scope = rememberCoroutineScope()
    val action = remember { FeatureAction() }
    LaunchedEffect(existing?.id) {
        if (existing != null) action.run {
            val full = vm.repository.api().playlist(vm.repository.url("api", "v1", "playlists", existing.id))
            serverRecord = full
            name = full.name
            if (full.kind == "smart") {
                definition = checkNotNull(full.definition).toString()
                advanced = parseSimplePlaylistRules(definition) == null
            }
            loaded = true
        }
    }
    val dirty = loaded && (name != serverRecord?.name.orEmpty() || smart != (serverRecord?.kind == "smart") ||
        (smart && definition != (serverRecord?.definition?.toString() ?: defaultDefinition)))
    GuardEditor(dirty)
    val editable = loaded && !action.busy
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SettingsGroup {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it.take(100) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pl_tools_playlist_name)) }, singleLine = true, enabled = editable)
                if (existing == null) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = editable) { smart = !smart }, verticalAlignment = Alignment.CenterVertically) {
                    Switch(smart, { smart = it }, Modifier.testTag("playlist-smart"), enabled = editable)
                    Text(stringResource(R.string.pl_tools_smart_playlist), Modifier.padding(start = 12.dp))
                }
            }
        }
        if (smart && loaded) {
            SettingsGroup(stringResource(R.string.pl_tools_smart_playlist)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.pl_tools_smart_playlist_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val canSwitchMode = editable && (!advanced || simple != null)
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = canSwitchMode) { advanced = !advanced }, verticalAlignment = Alignment.CenterVertically) {
                        Switch(advanced, { advanced = it }, Modifier.testTag("playlist-advanced"), enabled = canSwitchMode)
                        Text(stringResource(R.string.pl_tools_advanced_json), Modifier.padding(start = 12.dp))
                    }
                    if (advanced) {
                        OutlinedTextField(definition, { definition = it.take(32000) }, Modifier.fillMaxWidth().heightIn(min = 220.dp).testTag("playlist-rule-json"), label = { Text(stringResource(R.string.pl_tools_rules_label)) }, enabled = editable)
                        if (simple == null) Text(stringResource(R.string.pl_tools_simple_mode_unavailable), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (simple != null) {
                        fun update(rules: SimplePlaylistRules) {
                            definition = simplePlaylistRules(rules.onlyLoved, rules.artist, rules.tag, rules.genre, rules.days).toString()
                        }
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = editable) { update(simple.copy(onlyLoved = !simple.onlyLoved)) }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(simple.onlyLoved, { update(simple.copy(onlyLoved = it)) }, enabled = editable)
                            Text(stringResource(R.string.pl_tools_only_loved))
                        }
                        OutlinedTextField(simple.artist, { update(simple.copy(artist = it.take(200))) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pl_tools_artist_contains)) }, enabled = editable)
                        if (supportsRichMetadataFilters) {
                            OutlinedTextField(simple.tag, { update(simple.copy(tag = it.take(200))) }, Modifier.fillMaxWidth().testTag("playlist-rule-tag"), label = { Text(stringResource(R.string.pl_tools_tag_contains)) }, singleLine = true, enabled = editable)
                            OutlinedTextField(simple.genre, { update(simple.copy(genre = it.take(200))) }, Modifier.fillMaxWidth().testTag("playlist-rule-genre"), label = { Text(stringResource(R.string.pl_tools_genre_contains)) }, singleLine = true, enabled = editable)
                        }
                        OutlinedTextField(simple.days, { update(simple.copy(days = it.filter { digit -> digit in '0'..'9' }.take(4))) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pl_tools_days_unplayed)) }, enabled = editable)
                        Text(stringResource(R.string.pl_tools_smart_sort_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        ActionStatus(action)
        Button({
            scope.launch { action.run {
                val rule = if (smart) JsonParser.parseString(definition).asJsonObject else null
                if (smart && !advanced) require(checkNotNull(rule).getAsJsonArray("all").size() > 0) {
                    AppLanguage.string(R.string.pl_tools_set_at_least_one_condition)
                }
                vm.savePlaylist(name.trim(), rule, serverRecord)
                dismiss()
            } }
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = WildStringShapes.control, enabled = editable && dirty && name.isNotBlank()) {
            Text(if (action.busy) stringResource(R.string.pl_tools_saving) else stringResource(R.string.pl_tools_save_playlist))
        }
    }
}

internal data class SimplePlaylistRules(
    val onlyLoved: Boolean,
    val artist: String,
    val tag: String,
    val genre: String,
    val days: String,
)

internal fun parseSimplePlaylistRules(definition: String): SimplePlaylistRules? {
    val rule = runCatching { JsonParser.parseString(definition).asJsonObject }.getOrNull() ?: return null
    val conditions = rule.get("all")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
    val fields = mutableMapOf<Pair<String, String>, String>()
    for (condition in conditions) {
        val (operator, arguments) = condition.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.singleOrNull() ?: return null
        val (field, value) = arguments.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.singleOrNull() ?: return null
        if (!value.isJsonPrimitive || fields.put(operator to field, value.asString) != null) return null
    }
    val simple = SimplePlaylistRules(
        onlyLoved = fields["is" to "loved"] == "true",
        artist = fields["contains" to "artist"].orEmpty(),
        tag = fields["contains" to "tag"].orEmpty(),
        genre = fields["contains" to "genre"].orEmpty(),
        days = fields["notInTheLast" to "lastPlayed"].orEmpty(),
    )
    val rebuilt = simplePlaylistRules(simple.onlyLoved, simple.artist, simple.tag, simple.genre, simple.days)
    val rebuiltConditions = rebuilt.remove("all").asJsonArray
    val settings = rule.deepCopy().apply { remove("all") }
    return simple.takeIf {
        settings == rebuilt && conditions.size() == rebuiltConditions.size() &&
            conditions.all { it in rebuiltConditions }
    }
}

internal fun simplePlaylistRules(onlyLoved: Boolean, artist: String, tag: String, genre: String, days: String) = JsonObject().apply {
    val all = JsonArray()
    if (onlyLoved) all.add(JsonObject().apply { add("is", JsonObject().apply { addProperty("loved", true) }) })
    for ((field, value) in listOf("artist" to artist, "tag" to tag, "genre" to genre)) {
        if (value.isNotBlank()) all.add(JsonObject().apply {
            add("contains", JsonObject().apply { addProperty(field, value) })
        })
    }
    days.toIntOrNull()?.takeIf { it > 0 }?.let { number ->
        all.add(JsonObject().apply { add("notInTheLast", JsonObject().apply { addProperty("lastPlayed", number) }) })
    }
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
    var original by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(playlist.id) { action.run {
        tracks = vm.playlistTracks(playlist)
        original = tracks.map { it.id }
    } }
    val dirty = tracks.map { it.id } != original
    GuardEditor(dirty)
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        ActionStatus(action)
        if (action.busy && tracks.isEmpty()) {
            if (delayedSkeleton(true)) CatalogSkeleton("tracks", Modifier.weight(1f))
            else Spacer(Modifier.weight(1f))
        } else QueueList(tracks.mapIndexed { index, t -> QueueRow(t.id, t.id, t.title, t.artist, index) }, null, Modifier.weight(1f),
                onPlay = {}, onRemove = { row ->
                    if (!action.busy) tracks.firstOrNull { it.id == row.trackId }?.let { track -> scope.launch { action.run {
                        vm.removePlaylistTrack(track, record)
                        record = vm.repository.api().playlist(vm.repository.url("api", "v1", "playlists", playlist.id))
                        tracks = tracks.filter { it.id != row.trackId }
                        original = original - row.trackId
                    } } }
                }, onMove = { id, destination ->
                    val from = tracks.indexOfFirst { it.id == id }
                    if (!action.busy && from >= 0 && destination in tracks.indices) tracks = tracks.toMutableList().apply { add(destination, removeAt(from)) }
                }, onHaptic = feedback, allowRemove = !action.busy, title = stringResource(R.string.pl_tools_drag_to_reorder))
        Button({ scope.launch { action.run { vm.reorderPlaylist(record, tracks.map { it.id }); dismiss() } } }, enabled = !action.busy && dirty, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.pl_tools_save_order)) }
    }
}
