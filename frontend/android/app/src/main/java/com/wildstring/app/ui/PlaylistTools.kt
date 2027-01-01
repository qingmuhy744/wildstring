package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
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
import kotlinx.coroutines.CancellationException
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.wildstring.app.ui.designsystem.WildStringSpacing

internal enum class PlaylistRecovery { Retry, Refresh, Denied }

internal fun playlistRecovery(cause: Exception): PlaylistRecovery = when (cause) {
    is CancellationException -> throw cause
    is java.net.ConnectException, is java.net.UnknownHostException -> PlaylistRecovery.Retry
    is retrofit2.HttpException -> when (cause.code()) {
        401, 403 -> PlaylistRecovery.Denied
        400, 404, 413, 422, 429 -> PlaylistRecovery.Retry
        else -> PlaylistRecovery.Refresh
    }
    else -> PlaylistRecovery.Refresh
}

@Composable
internal fun PlaylistAddDialog(vm: MusicViewModel, tracks: List<Track>, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val action = remember { FeatureAction() }
    var choices by remember { mutableStateOf<List<Playlist>?>(null) }
    var creating by remember { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var target by remember { mutableStateOf<Playlist?>(null) }
    var recovery by remember { mutableStateOf<PlaylistRecovery?>(null) }
    val checking = recovery == PlaylistRecovery.Refresh
    val editable = !action.busy && !checking && recovery != PlaylistRecovery.Denied

    suspend fun refresh() = action.run {
        val fresh = vm.playlistsForAdd()
        if (checking) {
            // A pre-existing namesake cannot confirm a create whose response was lost.
            val candidate = if (creating) {
                val oldIds = choices.orEmpty().mapTo(mutableSetOf()) { it.id }
                fresh.firstOrNull { it.name == name.trim() && it.id !in oldIds }
            } else fresh.firstOrNull { it.id == target?.id }
            if (candidate != null && vm.confirmPlaylistTracks(candidate, tracks)) {
                dismiss()
                return@run
            }
            target = candidate
            if (candidate != null) creating = false
            recovery = PlaylistRecovery.Retry
            action.message = AppLanguage.string(if (creating) R.string.playlist_not_found_after_refresh else R.string.playlist_check_selection)
        } else {
            action.message = null
        }
        choices = fresh
    }
    LaunchedEffect(Unit) { refresh() }

    fun submit(playlist: Playlist?) {
        scope.launch {
            action.run {
                target = playlist
                try {
                    if (playlist == null) vm.createPlaylistAndAdd(name, tracks)
                    else vm.addTracksToPlaylist(tracks, playlist)
                    dismiss()
                } catch (cause: Exception) {
                    recovery = playlistRecovery(cause)
                    if (recovery != PlaylistRecovery.Refresh || (cause as? retrofit2.HttpException)?.code() == 409) throw cause
                    action.message = AppLanguage.string(R.string.playlist_unconfirmed)
                }
            }
        }
    }

    fun close() {
        if (action.busy && choices != null) return
        if (creating && !checking) {
            creating = false
            action.message = null
            recovery = null
        } else dismiss()
    }
    AlertDialog(
        onDismissRequest = ::close,
        title = { Text(stringResource(if (creating) R.string.playlist_create_add else R.string.playlist_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                Text(stringResource(R.string.pl_tools_selected_count, tracks.size), style = WildStringType.numeric(MaterialTheme.typography.bodySmall))
                if (creating) OutlinedTextField(
                    name, { name = it.take(100); action.message = null; recovery = null },
                    modifier = Modifier.testTag("playlist-create-name"),
                    label = { Text(stringResource(R.string.playlist_name)) }, singleLine = true, readOnly = !editable,
                )
                Box(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) { ActionStatus(action) }
                if (!creating) Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    if (choices?.isEmpty() == true) Text(stringResource(R.string.playlist_empty_hint), style = MaterialTheme.typography.bodySmall)
                    choices.orEmpty().forEach { playlist ->
                        ListItem(
                            headlineContent = { Text(playlist.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(stringResource(R.string.track_count, playlist.trackCount)) },
                            leadingContent = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) },
                            colors = ListItemDefaults.colors(containerColor = if (playlist.id == target?.id) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent),
                            modifier = Modifier.fillMaxWidth().clip(WildStringShapes.row).clickable(enabled = editable, onClick = tactile { submit(playlist) }),
                        )
                    }
                }
            }
        },
        confirmButton = {
            when {
                choices == null || checking -> TextButton({ scope.launch { refresh() } }, enabled = !action.busy) { Text(stringResource(R.string.refresh)) }
                creating -> TextButton({ submit(null) }, enabled = editable && name.isNotBlank()) {
                    Text(stringResource(if (recovery == PlaylistRecovery.Retry) R.string.retry else R.string.save))
                }
                else -> TextButton({ creating = true; recovery = null; action.message = null }, enabled = editable) {
                    Icon(Icons.Default.Add, null)
                    Spacer(Modifier.width(WildStringSpacing.inline))
                    Text(stringResource(R.string.playlist_new))
                }
            }
        },
        dismissButton = {
            TextButton(::close, enabled = !action.busy || choices == null) {
                Text(stringResource(if (creating && !checking) R.string.cancel else R.string.close))
            }
        },
    )
}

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
                    Text(stringResource(R.string.pl_tools_smart_playlist), Modifier.weight(1f).padding(end = 12.dp))
                    Switch(smart, { smart = it }, Modifier.testTag("playlist-smart"), enabled = editable)
                }
            }
        }
        if (smart && loaded) {
            SettingsGroup(stringResource(R.string.pl_tools_smart_playlist)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.pl_tools_smart_playlist_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val canSwitchMode = editable && (!advanced || simple != null)
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = canSwitchMode) { advanced = !advanced }, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.pl_tools_advanced_json), Modifier.weight(1f).padding(end = 12.dp))
                        Switch(advanced, { advanced = it }, Modifier.testTag("playlist-advanced"), enabled = canSwitchMode)
                    }
                    if (advanced) {
                        OutlinedTextField(definition, { definition = it.take(32000) }, Modifier.fillMaxWidth().heightIn(min = 220.dp).testTag("playlist-rule-json"), label = { Text(stringResource(R.string.pl_tools_rules_label)) }, enabled = editable)
                        if (simple == null) Text(stringResource(R.string.pl_tools_simple_mode_unavailable), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (simple != null) {
                        fun update(rules: SimplePlaylistRules) {
                            definition = simplePlaylistRules(rules.onlyLoved, rules.artist, rules.tag, rules.genre, rules.days).toString()
                        }
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = editable) { update(simple.copy(onlyLoved = !simple.onlyLoved)) }, verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.pl_tools_only_loved), Modifier.weight(1f).padding(end = 12.dp))
                            Checkbox(simple.onlyLoved, { update(simple.copy(onlyLoved = it)) }, enabled = editable)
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
