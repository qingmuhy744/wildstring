package com.wildstring.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun obj(vararg values: Pair<String, Any?>): JsonObject = JsonObject().apply { values.forEach { (key, value) ->
    when(value) { null -> add(key, JsonNull.INSTANCE); is JsonElement -> add(key, value); is Boolean -> addProperty(key, value); is Number -> addProperty(key, value); else -> addProperty(key, value.toString()) }
} }
internal fun JsonObject.text(key: String): String = get(key)?.takeUnless { it.isJsonNull }?.let { if (it.isJsonPrimitive) it.asString else it.toString() }.orEmpty()

private val mainFields = mapOf(
    "title" to R.string.lib_mgmt_field_title,
    "artists" to R.string.lib_mgmt_field_artists,
    "album" to R.string.lib_mgmt_field_album,
    "album_artists" to R.string.lib_mgmt_field_album_artists,
)
private val numberFields = mapOf(
    "track_number" to R.string.lib_mgmt_field_track_number,
    "disc_number" to R.string.lib_mgmt_field_disc_number,
)
private val creditFields = mapOf(
    "vocalists" to R.string.lib_mgmt_field_vocalists,
    "lyricists" to R.string.lib_mgmt_field_lyricists,
    "composers" to R.string.lib_mgmt_field_composers,
    "arrangers" to R.string.lib_mgmt_field_arrangers,
)
private val metadataFields = mainFields + numberFields + creditFields
private val peopleFields = creditFields.keys + setOf("artists", "album_artists")

private fun fieldText(value: JsonElement?): String = when {
    value == null || value.isJsonNull -> ""
    value.isJsonArray -> value.asJsonArray.joinToString("\n") { it.asString }
    else -> value.asString
}

// Punctuation belongs to the name, including slashes in AC/DC.
private fun artistNames(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()

private fun fieldValue(key: String, text: String): JsonElement = when {
    key in peopleFields -> JsonArray().apply { artistNames(text).forEach { add(it) } }
    text.isBlank() -> JsonNull.INSTANCE
    key in numberFields -> JsonPrimitive(text.trim().toInt())
    else -> JsonPrimitive(text.trim())
}

private fun fieldError(key: String, text: String): Int? = when {
    key == "title" && text.isBlank() -> R.string.metadata_title_required
    key in numberFields && text.isNotBlank() && text.trim().toIntOrNull() !in 1..99999 -> R.string.lib_mgmt_number_range_error
    else -> null
}

@Composable
private fun EditorLayout(
    action: FeatureAction,
    saveLabel: Int?,
    canSave: Boolean,
    save: suspend () -> Unit,
    twoColumns: Boolean = true,
    content: @Composable ColumnScope.(Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val split = twoColumns && LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad && maxWidth >= 760.dp
        val width = if (split) maxWidth else if (twoColumns) 560.dp else 720.dp
        Column(Modifier.widthIn(max = width).fillMaxSize()) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                content(split)
                if (saveLabel == null) ActionStatus(action)
            }
            // FeatureDialog owns the IME inset. Keep the save action outside the scrolling form.
            if (saveLabel != null) {
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) { ActionStatus(action) }
                    Button(
                        onClick = {
                            focus.clearFocus()
                            keyboard?.hide()
                            scope.launch { action.run(save) }
                        },
                        enabled = canSave && !action.busy,
                    ) { Text(stringResource(saveLabel)) }
                }
            }
        }
    }
}

@Composable
private fun EditorColumns(
    split: Boolean,
    primary: @Composable ColumnScope.() -> Unit,
    secondary: @Composable ColumnScope.() -> Unit,
) {
    val spacing = Arrangement.spacedBy(12.dp)
    FlowRow(
        Modifier.fillMaxWidth(),
        maxItemsInEachRow = if (split) 2 else 1,
        horizontalArrangement = Arrangement.spacedBy(24.dp),
        verticalArrangement = spacing,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = spacing, content = primary)
        Column(Modifier.weight(1f), verticalArrangement = spacing, content = secondary)
    }
}

@Composable
private fun EditorHeader(vm: MusicViewModel, coverId: String?, title: String, subtitle: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Cover(vm, coverId, title, Modifier.size(56.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun EditorDisclosure(label: Int, expanded: Boolean, toggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(
            role = Role.Button,
            onClickLabel = stringResource(if (expanded) R.string.metadata_collapse else R.string.metadata_expand),
            onClick = toggle,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RestoreFileValue(label: Int, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        Modifier.heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(stringResource(label), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun EditorLoading(action: FeatureAction, load: suspend () -> Unit) {
    val scope = rememberCoroutineScope()
    if (action.busy || action.message == null) {
        repeat(3) { SkeletonBlock(Modifier.fillMaxWidth().height(56.dp)) }
    } else {
        OutlinedButton({ scope.launch { action.run(load) } }) { Text(stringResource(R.string.retry)) }
    }
}

@Composable
private fun OnlineMetadataMatcher(
    vm: MusicViewModel,
    track: Track,
    version: Long,
    enabled: Boolean,
    onApply: (Map<String, String>, Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val action = remember { FeatureAction() }
    var expanded by remember { mutableStateOf(false) }
    var results by remember(version) { mutableStateOf<JsonObject?>(null) }

    suspend fun load() {
        do {
            val response = vm.repository.api().objectGet(vm.repository.url("api", "v1", "manage", "providers", "tracks", track.id))
            results = response
            val running = response.objects("jobs").any { it.text("status") in listOf("queued", "running") }
            if (running) delay(1500)
        } while (running && expanded)
        action.message = null
    }

    EditorDisclosure(R.string.lib_mgmt_online_matcher_title, expanded) { expanded = !expanded }
    if (!expanded) return
    LaunchedEffect(track.id, version) { action.run { load() } }
    val suggestions = results?.objects("suggestions").orEmpty().filter {
        it.text("status") == "pending" && it.number("metadata_version") == version
    }
    val names = results?.getAsJsonObject("provider_names")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = {
                scope.launch {
                    action.run {
                        vm.repository.api().objectPost(
                            vm.repository.url("api", "v1", "manage", "providers", "query"),
                            obj("track_ids" to JsonArray().apply { add(track.id) }),
                        )
                        load()
                    }
                }
            },
            enabled = enabled && !action.busy,
        ) {
            Text(stringResource(when {
                action.busy -> R.string.lib_mgmt_searching
                suggestions.isEmpty() -> R.string.lib_mgmt_online_match
                else -> R.string.lib_mgmt_requery
            }))
        }
        if (suggestions.isNotEmpty()) {
            Text(stringResource(R.string.lib_mgmt_candidates_count, suggestions.size),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    ActionStatus(action)
    if (results != null && suggestions.isEmpty() && !action.busy && action.message == null) {
        Text(stringResource(R.string.lib_mgmt_no_online_candidates), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    suggestions.take(3).forEachIndexed { index, candidate ->
        val fields = candidate.getAsJsonObject("fields")
        val updates = metadataFields.keys.associateWith { fieldText(fields[it]) }.filterValues { it.isNotBlank() }
        val provider = candidate.text("provider")
        val score = candidate.getAsJsonObject("match")?.get("score")?.takeUnless { it.isJsonNull }?.asDouble
        val source = names?.text(provider).orEmpty().ifBlank { provider }
        val summary = listOfNotNull(
            updates["artists"]?.replace("\n", " / "),
            updates["album"],
            fields.text("release_date").take(4).ifBlank { null },
        ).joinToString(" · ")
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(updates["title"] ?: track.title, style = MaterialTheme.typography.titleSmall)
                if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (score == null) source else "$source · " + stringResource(R.string.lib_mgmt_score_match, (score * 100).toInt()),
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    )
                    TextButton({ onApply(updates, index + 1) }, enabled = enabled && updates.isNotEmpty()) {
                        Text(stringResource(R.string.lib_mgmt_apply_to_form))
                    }
                }
            }
        }
    }
}

@Composable
internal fun MetadataPanel(vm: MusicViewModel, track: Track) {
    val state by vm.state.collectAsStateWithLifecycle()
    val action = remember(track.id) { FeatureAction() }
    val url = vm.repository.url("api", "v1", "manage", "tracks", track.id, "metadata")
    var original by remember(track.id) { mutableStateOf<JsonObject?>(null) }
    val edits = remember(track.id) { mutableStateMapOf<String, String>() }
    var restore by remember(track.id) { mutableStateOf(emptySet<String>()) }
    var more by remember(track.id) { mutableStateOf(false) }
    var fileInfo by remember(track.id) { mutableStateOf(false) }
    suspend fun load() {
        original = vm.repository.api().objectGet(url)
        action.message = null
    }
    LaunchedEffect(track.id) { action.run { load() } }

    val effective = original?.getAsJsonObject("effective")
    val pending = edits.filterKeys { it !in restore }
    val errors = pending.mapNotNull { (key, text) -> fieldError(key, text)?.let { key to it } }.toMap()
    val changed = pending.filterKeys { it !in errors }
        .mapValues { (key, text) -> fieldValue(key, text) }
        .filter { (key, value) -> fieldText(value) != fieldText(effective?.get(key)) }
    val dirty = errors.isNotEmpty() || changed.isNotEmpty() || restore.isNotEmpty()
    GuardEditor(dirty)
    EditorLayout(
        action, R.string.lib_mgmt_save_changes,
        canSave = dirty && errors.isEmpty(),
        save = {
            val record = checkNotNull(original)
            // PUT replaces the complete override set, including fields outside this form.
            val overrides = record.getAsJsonObject("overrides").deepCopy()
            restore.forEach { overrides.remove(it) }
            changed.forEach { (key, value) -> overrides.add(key, value) }
            original = vm.repository.api().objectPut(url, obj("version" to record["version"], "overrides" to overrides))
            edits.clear()
            restore = emptySet()
            vm.load()
            action.message = AppLanguage.string(R.string.lib_mgmt_metadata_saved)
        },
    ) { split ->
        val record = original
        val title = effective?.text("title").orEmpty().ifBlank { track.title }
        val artists = effective?.let { fieldText(it["artists"]).replace("\n", " / ") } ?: track.artist
        val album = if (effective == null) track.album.orEmpty() else effective.text("album")
        EditorHeader(vm, track.coverId, title, listOf(artists, album).filter { it.isNotBlank() }.joinToString(" · "))
        if (record == null || effective == null) {
            EditorLoading(action) { load() }
            return@EditorLayout
        }

        val field: @Composable (String, Int) -> Unit = { key, label ->
            val restoring = key in restore
            val value = if (restoring) fieldText(record.getAsJsonObject("observed")[key]) else edits[key] ?: fieldText(effective[key])
            val error = errors[key]
            val number = key in numberFields
            Column(Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = value,
                    onValueChange = { edits[key] = it; action.message = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(label)) },
                    enabled = !action.busy && !restoring,
                    singleLine = key !in peopleFields,
                    maxLines = if (key in peopleFields) 5 else 1,
                    keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
                    textStyle = if (number) MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum") else MaterialTheme.typography.bodyLarge,
                    isError = error != null,
                    supportingText = if (error != null) { { Text(stringResource(error)) } } else null,
                )
                if (record.getAsJsonObject("overrides").has(key)) {
                    RestoreFileValue(R.string.lib_mgmt_restore_file_value, restoring, !action.busy) {
                        restore = if (it) restore + key else restore - key
                        action.message = null
                    }
                }
            }
        }
        EditorColumns(split, primary = {
            mainFields.forEach { (key, label) -> field(key, label) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                numberFields.forEach { (key, label) ->
                    Column(Modifier.weight(1f)) { field(key, label) }
                }
            }
        }, secondary = {
            if (split) {
                Text(stringResource(R.string.metadata_credits), style = MaterialTheme.typography.titleSmall)
            } else {
                EditorDisclosure(R.string.metadata_more_fields, more) { more = !more }
            }
            if (split || more) creditFields.forEach { (key, label) -> field(key, label) }
            if (state.account?.isOwner == true) {
                OnlineMetadataMatcher(vm, track, record.number("version"), enabled = !action.busy) { updates, index ->
                    edits.putAll(updates)
                    restore = restore - updates.keys
                    if (updates.keys.any { it in creditFields }) more = true
                    action.message = AppLanguage.string(R.string.lib_mgmt_applied_candidate_message, index)
                }
            }
            EditorDisclosure(R.string.metadata_file_info, fileInfo) { fileInfo = !fileInfo }
            if (fileInfo) {
                record.text("path").takeIf { it.isNotBlank() }?.let {
                    Text(stringResource(R.string.lib_mgmt_file_path, it), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(stringResource(R.string.lib_mgmt_metadata_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        })
    }
}

@Composable
internal fun LyricsEditorPanel(vm: MusicViewModel, track: Track) {
    val scope = rememberCoroutineScope()
    val action = remember(track.id) { FeatureAction() }
    val url = vm.repository.url("api", "v1", "manage", "tracks", track.id, "lyrics")
    var tabIndex by remember { mutableIntStateOf(0) }
    var record by remember(track.id) { mutableStateOf<JsonObject?>(null) }
    var text by remember(track.id) { mutableStateOf("") }
    var restore by remember(track.id) { mutableStateOf(false) }
    var timing by remember(track.id) { mutableStateOf(false) }
    var lines by remember { mutableStateOf<List<String>>(emptyList()) }
    var times by remember { mutableStateOf<List<Long?>>(emptyList()) }
    var cursor by remember { mutableIntStateOf(0) }
    suspend fun load() {
        val latest = vm.repository.api().objectGet(url)
        // Selecting online lyrics must not discard an in-progress manual edit or its timestamps.
        if (!timing && text == record?.text("text").orEmpty()) text = latest.text("text")
        record = latest
        action.message = null
    }
    LaunchedEffect(track.id) { action.run { load() } }

    val dirty = restore || text != record?.text("text").orEmpty()
    GuardEditor(dirty || (timing && times.any { it != null }))
    EditorLayout(
        action, saveLabel = R.string.lib_mgmt_save_lyrics.takeIf { tabIndex == 0 && !timing },
        canSave = record != null && dirty,
        save = {
            val current = checkNotNull(record)
            val updated = vm.repository.api().objectPut(url, obj(
                "version" to current["version"],
                "file_version" to current["file_version"],
                "text" to if (restore) null else text,
            ))
            record = updated
            text = updated.text("text")
            vm.refreshLyrics()
            action.message = AppLanguage.string(if (restore) R.string.lib_mgmt_restored_file_lyrics else R.string.lib_mgmt_lyrics_saved)
            restore = false
        },
        twoColumns = false,
    ) {
        EditorHeader(vm, track.coverId, track.title, track.artist)
        val current = record
        if (current == null) {
            EditorLoading(action) { load() }
            return@EditorLayout
        }
        val hasCandidate = current["selected_candidate"]?.isJsonNull == false
        val hasOverride = current["override"]?.isJsonNull == false
        PrimaryTabRow(selectedTabIndex = tabIndex) {
            Tab(selected = tabIndex == 0, enabled = !action.busy, onClick = { tabIndex = 0; action.message = null },
                text = { Text(stringResource(R.string.lib_mgmt_lyrics_tab_manual)) })
            Tab(selected = tabIndex == 1, enabled = !action.busy, onClick = { tabIndex = 1; action.message = null },
                text = { Text(stringResource(R.string.lib_mgmt_lyrics_tab_online)) })
        }

        if (tabIndex == 0) {
            if (!timing) {
                OutlinedTextField(
                    if (restore) current.text("observed_text") else text, { text = it; action.message = null },
                    Modifier.fillMaxWidth().heightIn(min = 240.dp),
                    label = { Text(stringResource(R.string.lib_mgmt_paste_lyrics_label)) },
                    enabled = !action.busy && !restore,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({
                        lines = text.lines().map { it.replace(Regex("\\[[^]]*]"), "").trim() }
                        times = lines.map { null }
                        cursor = 0
                        timing = true
                        action.message = null
                    }, enabled = text.isNotBlank() && !action.busy && !restore) {
                        Text(stringResource(R.string.lib_mgmt_start_timing))
                    }
                    TextButton({
                        scope.launch {
                            action.run {
                                val preview = vm.repository.api().objectPost("$url/preview", obj("text" to if (restore) null else text))
                                action.message = AppLanguage.string(R.string.lib_mgmt_preview_passed, preview.objects("lines").size)
                            }
                        }
                    }, enabled = !action.busy) { Text(stringResource(R.string.lib_mgmt_verify_preview)) }
                }
                if (hasCandidate || hasOverride) {
                    RestoreFileValue(R.string.lib_mgmt_restore_file_lyrics, restore, !action.busy) {
                        restore = it
                        action.message = null
                    }
                }
            } else {
                val state by vm.state.collectAsStateWithLifecycle()
                val position by vm.position.collectAsStateWithLifecycle()
                Text(stringResource(R.string.lib_mgmt_timing_hint), style = MaterialTheme.typography.bodySmall)
                if (state.current?.id != track.id) Button({ vm.play(listOf(track)) }) { Text(stringResource(R.string.lib_mgmt_play_to_time)) }
                else Row(verticalAlignment = Alignment.CenterVertically) { TextButton(vm::toggle) { Text(if (state.playing) stringResource(R.string.lib_mgmt_pause) else stringResource(R.string.lib_mgmt_play)) }; Text(formatTime(position), style = TextStyle(fontFeatureSettings = "tnum")); TextButton({ vm.seek(0) }) { Text(stringResource(R.string.lib_mgmt_seek_start)) } }
                lines.forEachIndexed { index, line -> Row(Modifier.fillMaxWidth().clickable { cursor = index }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(cursor == index, { cursor = index }); Text((times.getOrNull(index)?.let(::formatTime) ?: stringResource(R.string.lib_mgmt_unmarked)) + "  " + line.ifBlank { stringResource(R.string.lib_mgmt_interlude) }, Modifier.weight(1f), color = if (cursor == index) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface, style = TextStyle(fontFeatureSettings = "tnum"))
                } }
                Button({
                    if (cursor < lines.size) {
                        val previous = times.take(cursor).filterNotNull().lastOrNull() ?: 0
                        val next = times.drop(cursor + 1).filterNotNull().firstOrNull() ?: Long.MAX_VALUE
                        if (position in previous..next) { times = times.toMutableList().apply { this[cursor] = position }; cursor = (cursor + 1).coerceAtMost(lines.size) }
                        else action.message = AppLanguage.string(R.string.lib_mgmt_timing_order_error)
                    }
                }, enabled = state.current?.id == track.id && state.playing && !state.buffering && cursor < lines.size) { Text(stringResource(R.string.lib_mgmt_mark_next_line, cursor + 1, lines.size)) }
                Row {
                    TextButton({ val target = (cursor - 1).coerceAtLeast(0); times = times.toMutableList().apply { this[target] = null }; cursor = target }, enabled = times.any { it != null }) { Text(stringResource(R.string.lib_mgmt_undo_previous_line)) }
                    TextButton({ timing = false }) { Text(stringResource(R.string.lib_mgmt_cancel_timing)) }
                }
                Button({ text = lines.mapIndexed { i, line -> val ms = times[i]!!; "[%02d:%02d.%03d]%s".format(ms / 60_000, ms / 1000 % 60, ms % 1000, line) }.joinToString("\n"); timing = false }, enabled = times.isNotEmpty() && times.all { it != null }) { Text(stringResource(R.string.lib_mgmt_generate_synced_lyrics)) }
            }
        } else {
            val eff = current.getAsJsonObject("effective")
            val kind = eff?.text("kind") ?: "none"
            val hasWords = eff?.objects("lines")?.any { it.objects("words").isNotEmpty() } == true
            val hasTrans = eff?.objects("lines")?.any { it.text("translation").isNotBlank() } == true
            val hasRoman = eff?.objects("lines")?.any { it.text("romanization").isNotBlank() } == true
            val hasRichStructure = hasWords || hasTrans || hasRoman
            val hasPortableSidecar = !hasCandidate && hasOverride && hasRichStructure
            val kindText = if (hasWords) stringResource(R.string.lib_mgmt_lyric_kind_word_timed) else if (kind == "synced") stringResource(R.string.lib_mgmt_lyric_kind_synced) else stringResource(R.string.lib_mgmt_lyric_kind_plain)
            val bilingualText = if (hasTrans || hasRoman) stringResource(R.string.lib_mgmt_lyric_kind_bilingual_suffix) else ""

            val statusText = if (hasCandidate) {
                stringResource(R.string.lib_mgmt_lyric_status_candidate, kindText + bilingualText)
            } else if (hasPortableSidecar) {
                stringResource(R.string.lib_mgmt_lyric_status_sidecar, kindText + bilingualText)
            } else if (hasOverride) {
                stringResource(R.string.lib_mgmt_lyric_status_override)
            } else if (kind == "synced") {
                stringResource(R.string.lib_mgmt_lyric_status_file_synced)
            } else if (kind == "plain") {
                stringResource(R.string.lib_mgmt_lyric_status_file_plain)
            } else {
                stringResource(R.string.lib_mgmt_lyric_status_none)
            }

            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(statusText, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (hasCandidate || hasOverride) {
                        TextButton({
                            restore = true
                            tabIndex = 0
                            action.message = null
                        }, enabled = !action.busy && !timing) { Text(stringResource(R.string.lib_mgmt_restore_file_lyrics)) }
                    }
                }
            }
            OnlineLyricsPanel(vm, track) { scope.launch { action.run { load() } } }
        }
    }
}

@Composable
internal fun AlbumMetadataPanel(vm: MusicViewModel, albumId: String, dismiss: () -> Unit) {
    val action = remember(albumId) { FeatureAction() }
    val url = vm.repository.url("api", "v1", "manage", "metadata", "albums")
    var detail by remember(albumId) { mutableStateOf<JsonObject?>(null) }
    var editedAlbum by remember(albumId) { mutableStateOf<String?>(null) }
    var editedArtists by remember(albumId) { mutableStateOf<String?>(null) }
    val original = detail
    val tracks = remember(original) { original?.objects("tracks").orEmpty() }
    val originalTitle = original?.text("primary_title").orEmpty()
    // The album-level variant list is sorted. Keep the order of the actual credits.
    val originalArtists = remember(original) {
        tracks.flatMap { it.getAsJsonArray("album_artists").map { name -> name.asString } }.distinct()
    }
    suspend fun load() {
        detail = vm.repository.api().objectGet(url + "?album_id=" + java.net.URLEncoder.encode(albumId, "UTF-8"))
        action.message = null
    }
    LaunchedEffect(albumId) { action.run { load() } }

    val album = editedAlbum ?: originalTitle
    val artists = editedArtists ?: originalArtists.joinToString("\n")
    val titleChanged = album.trim() != originalTitle
    val artistsChanged = artistNames(artists) != originalArtists
    val dirty = titleChanged || artistsChanged
    val differingValues = remember(original, titleChanged, artistsChanged) {
        tracks.any {
            (titleChanged && it.text("album") != originalTitle) ||
                (artistsChanged && it["album_artists"] != tracks.first()["album_artists"])
        }
    }
    GuardEditor(dirty)
    EditorLayout(
        action, R.string.lib_mgmt_save_album, canSave = original != null && dirty,
        save = {
            val overrides = JsonObject()
            if (titleChanged) overrides.add("album", fieldValue("album", album))
            if (artistsChanged) overrides.add("album_artists", fieldValue("album_artists", artists))
            val versions = JsonArray().apply {
                tracks.forEach { add(obj("track_id" to it["track_id"], "version" to it["metadata_version"])) }
            }
            vm.repository.api().objectPut(url, obj("album_id" to albumId, "tracks" to versions, "overrides" to overrides))
            // Editing album identity can retire the original ID. Leave the editor after success.
            vm.load()
            vm.notify(AppLanguage.string(R.string.lib_mgmt_folder_updated_message, tracks.size))
            dismiss()
        },
    ) { split ->
        if (original == null) {
            EditorLoading(action) { load() }
            return@EditorLayout
        }
        EditorHeader(vm, original.text("cover_track_id").ifBlank { null },
            originalTitle.ifBlank { stringResource(R.string.lib_mgmt_unnamed_album) },
            listOf(stringResource(R.string.track_count, tracks.size), originalArtists.joinToString(" / "))
                .filter { it.isNotBlank() }.joinToString(" · "))
        EditorColumns(split, primary = {
            OutlinedTextField(
                album, { editedAlbum = it; action.message = null }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.lib_mgmt_album_label)) }, enabled = !action.busy, singleLine = true,
            )
            OutlinedTextField(
                artists, { editedArtists = it; action.message = null }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.lib_mgmt_album_artists_label)) }, enabled = !action.busy, maxLines = 6,
            )
            if (differingValues) {
                Text(stringResource(R.string.lib_mgmt_album_warning), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
        }, secondary = {
            Text(stringResource(R.string.lib_mgmt_album_scope_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            tracks.take(10).forEachIndexed { index, item ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text((index + 1).toString(), Modifier.widthIn(min = 24.dp), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(item.text("title"), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (tracks.size > 10) Text(stringResource(R.string.metadata_remaining_tracks, tracks.size - 10),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        })
    }
}

@Composable
internal fun MetadataRefreshPrompt(vm: MusicViewModel, scopeName: String, id: String?, dismiss: () -> Unit) {
    var missing by remember { mutableStateOf(true) }; var force by remember { mutableStateOf(false) }
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!action.busy) dismiss() }, title = { Text(stringResource(R.string.lib_mgmt_refresh_prompt_title)) }, text = {
        Column {
            Row(Modifier.fillMaxWidth().clickable { missing = !missing }, verticalAlignment = Alignment.CenterVertically) { Checkbox(missing, { missing = it }); Text(stringResource(R.string.lib_mgmt_refresh_missing_only)) }
            Row(Modifier.fillMaxWidth().clickable { force = !force }, verticalAlignment = Alignment.CenterVertically) { Checkbox(force, { force = it }); Text(stringResource(R.string.lib_mgmt_refresh_force_requery)) }
            Text(stringResource(R.string.lib_mgmt_refresh_prompt_hint), style = MaterialTheme.typography.bodySmall)
            ActionStatus(action)
        }
    }, confirmButton = { TextButton({ scope.launch { action.run {
        val result = vm.repository.api().objectPost(vm.repository.url("api", "v1", "manage", "providers", "refresh"), obj("scope" to scopeName, "id" to id, "mode" to if (missing) "missing" else "all", "force" to force))
        val queued = result.number("queued").toInt(); val active = result.number("already_active").toInt(); val upgraded = result.number("upgraded").toInt(); val intents = result.number("refresh_intents").toInt()
        action.message = if (queued == 0 && active == result.number("total").toInt() && upgraded + intents == 0) {
            AppLanguage.string(R.string.lib_mgmt_refresh_already_active, result.number("total").toInt())
        } else {
            AppLanguage.string(R.string.lib_mgmt_refresh_queued_summary, queued, active) + if (upgraded + intents > 0) AppLanguage.string(R.string.lib_mgmt_refresh_intents_suffix, upgraded + intents) else ""
        }; vm.notify(action.message!!); dismiss()
    } } }, enabled = !action.busy) { Text(if (action.busy) stringResource(R.string.lib_mgmt_submitting) else stringResource(R.string.lib_mgmt_start_refresh)) } }, dismissButton = { TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.lib_mgmt_cancel)) } })
}
