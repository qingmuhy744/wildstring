package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.IOException

internal enum class Topic(val label: Int, val first: Int, val second: Int) {
    Album(R.string.ask_album, R.string.ask_missing, R.string.ask_similar),
    Playlist(R.string.ask_playlist, R.string.ask_extend, R.string.ask_add),
    Book(R.string.ask_book, R.string.ask_outline, R.string.ask_plan),
    Song(R.string.ask_song, R.string.ask_style, R.string.ask_similar),
    Podcast(R.string.ask_episode, R.string.ask_topics, R.string.ask_related),
}

internal sealed interface AssistantEntry : java.io.Serializable
internal data class ContinueConversation(val id: String) : AssistantEntry

internal data class AssistantTopic(val kind: Topic, val title: String, val detail: String = "") : AssistantEntry {
    fun prefix(label: String) = listOf("$label《$title》", detail).filter { it.isNotBlank() }.joinToString(" · ")
}

@Composable
internal fun CompanionPrompts(
    context: AssistantTopic?, playing: Track?, enabled: Boolean, empty: Boolean,
    select: (AssistantTopic?) -> Unit, fill: (String) -> Unit,
) {
    if (context == null && playing == null) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        if (context != null) {
            InputChip(
                selected = true, enabled = enabled, onClick = { select(null) },
                label = { Text(stringResource(R.string.ask_talking, context.title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingIcon = { Icon(Icons.Default.Close, stringResource(R.string.close), Modifier.size(16.dp)) }, modifier = Modifier.testTag("assistant-context"),
            )
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(context.kind.first, context.kind.second).forEach {
                    val prompt = stringResource(it)
                    SuggestionChip(onClick = { fill(prompt) }, enabled = enabled && empty, label = { Text(prompt) })
                }
            }
        } else if (playing != null) {
            SuggestionChip(
                onClick = { select(AssistantTopic(if (playing.isPodcast) Topic.Podcast else Topic.Song, playing.title, playing.artist)) },
                enabled = enabled, modifier = Modifier.testTag("assistant-current"),
                label = { Text(stringResource(if (playing.isPodcast) R.string.ask_playing_episode else R.string.ask_playing, playing.title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

internal fun playlistPreviewIds(payload: JsonObject): List<String> {
    val key = if (payload.text("operation") == "patch") "add_track_ids" else "track_ids"
    return payload.get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull {
        if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString.takeIf(String::isNotBlank) else null
    }.orEmpty()
}

private fun IOException.companionError() = when ((this as? AgentApiException)?.status) {
    403 -> R.string.ask_denied
    409 -> R.string.ask_conflict
    else -> R.string.ask_error
}

internal suspend fun MusicViewModel.acceptDraft(draft: JsonObject): JsonObject {
    val owner = repository.session.cacheScope()
    val id = draft.text("id")
    val version = draft.number("version")
    val body = jsonBody("version" to version, "idempotency_key" to "android-$id-$version")
    draft.text("preview_digest").takeIf { it.isNotBlank() }?.let { body.addProperty("preview_digest", it) }
    val accepted = agent.request("drafts/$id/accept", "POST", body)
    if (accepted.text("kind") == "playlist") refreshPlaylistCatalog(null, owner)
    agent.refreshInbox(force = true)
    return accepted
}

@Composable
internal fun ReplyDraft(vm: MusicViewModel, id: String, open: (String) -> Unit) {
    var draft by remember { mutableStateOf<JsonObject?>(null) }
    var tracks by remember { mutableStateOf<List<Track?>?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(id, attempt) {
        error = null
        draft = null
        tracks = null
        try {
            val value = vm.agent.request("drafts/$id")
            draft = value
            if (value.text("kind") == "playlist") {
                tracks = playlistPreviewIds(value.getAsJsonObject("payload")).map { trackId ->
                    try {
                        vm.repository.previewTrack(trackId).takeIf { it.status == "available" }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: retrofit2.HttpException) { null }
                    catch (_: IOException) { null }
                }
            }
        } catch (failure: IOException) { error = failure.companionError() }
    }
    val value = draft
    val rows = tracks
    fun changePlaylist(revert: Boolean) {
        val current = value ?: return
        if (saving) return
        saving = true
        scope.launch {
            try {
                draft = if (revert) vm.agent.revertDraft(id, current.number("version")) else vm.acceptDraft(current)
            } catch (failure: IOException) { error = failure.companionError() }
            finally { saving = false }
        }
    }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            if (value == null && error == null) WildProgressBar()
            if (value?.text("kind") == "playlist") {
                val payload = value.getAsJsonObject("payload")
                val patch = payload.text("operation") == "patch"
                val editing = payload.text("playlist_id").isNotBlank()
                Text(payload.text("name").ifBlank { value.text("title") }, style = MaterialTheme.typography.titleMedium)
                if (editing) {
                    val target = value.objectOrNull("before")?.text("name").orEmpty().ifBlank { payload.text("playlist_id") }
                    val change = if (patch) stringResource(R.string.ask_patch, playlistPreviewIds(payload).size,
                        payload.get("remove_track_ids")?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0)
                    else stringResource(R.string.ask_replace)
                    val name = payload.text("name")
                    Text("$change · $target" + if (name.isNotBlank() && name != target) " → $name" else "")
                }
                val source = value.objects("evidence").mapNotNull {
                    listOf(it.text("source"), it.text("summary")).filter { part -> part.isNotBlank() }.joinToString(" · ").takeIf(String::isNotBlank)
                }.joinToString(" / ")
                if (source.isNotBlank()) Text(stringResource(R.string.ask_basis, source), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (rows == null) Text(stringResource(R.string.ask_loading))
                else {
                    val playable = rows.filterNotNull()
                    if (rows.isEmpty()) Text(stringResource(R.string.ask_empty))
                    if (playable.isNotEmpty()) {
                        val count = stringResource(R.string.pl_tools_track_count, playable.size)
                        Text("$count · ${formatTime(playable.sumOf { it.durationMs })}",
                            style = WildStringType.numeric(MaterialTheme.typography.bodySmall))
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (playable.isNotEmpty()) {
                            Button({ vm.play(playable, 0) }) { Text(stringResource(if (patch) R.string.ask_preview else R.string.ask_play)) }
                        }
                        when (value.text("status")) {
                            "pending", "approved" -> TextButton({ changePlaylist(false) }, enabled = !saving && error == null,
                                modifier = Modifier.testTag("reply-save")) {
                                Text(stringResource(if (editing) R.string.ask_accept else R.string.ask_save))
                            }
                            "applied" -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(stringResource(R.string.ask_saved))
                                if (value.flag("revertible")) {
                                    Text(" · ")
                                    TextButton({ changePlaylist(true) }, enabled = !saving && error == null,
                                        modifier = Modifier.testTag("reply-undo")) { Text(stringResource(R.string.agent_ws_revert)) }
                                }
                            }
                            else -> Text(draftLabel(value.text("status")))
                        }
                    }
                    if (saving) WildProgressBar()
                    (if (expanded) rows else rows.take(5)).forEachIndexed { index, track ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text((index + 1).toString(), style = WildStringType.numeric(LocalTextStyle.current), fontFamily = FontFamily.Monospace)
                            if (track == null) Text(stringResource(R.string.ask_unavailable))
                            else {
                                Column(Modifier.weight(1f)) {
                                    Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                    Text(track.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text(formatTime(track.durationMs), fontFamily = FontFamily.Monospace, style = WildStringType.numeric(MaterialTheme.typography.bodySmall))
                                IconButton({ vm.play(listOf(track), 0) }) {
                                    Icon(Icons.Default.PlayArrow, stringResource(R.string.ask_play_one, track.title))
                                }
                            }
                        }
                    }
                    if (rows.size > 5) TextButton({ expanded = !expanded }) {
                        Text(if (expanded) stringResource(R.string.ask_less) else stringResource(R.string.ask_rest, rows.size - 5))
                    }
                    if (playable.isNotEmpty()) TextButton({ vm.addToQueue(playable) }) { Text(stringResource(R.string.ask_queue)) }
                }
            } else if (value != null) {
                Text(value.text("title"), style = MaterialTheme.typography.titleMedium)
                Text(listOfNotNull(uploadedCoverTarget(value) ?: draftKindLabel(value.text("kind")), draftLabel(value.text("status"))).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall)
            }
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            FlowRow {
                if (value != null && value.text("kind") in webReviewKinds && !isProcessedDraftStatus(value.text("status"))) {
                    DraftWebActions(vm, value)
                } else if (value != null) TextButton({ open(id) }, enabled = !saving) {
                    Text(stringResource(when {
                        value.text("kind") == "playlist" -> R.string.agent_ws_draft_generated_banner
                        isProcessedDraftStatus(value.text("status")) -> R.string.agent_ws_view_change
                        else -> R.string.ask_review
                    }))
                }
                if (error != null || rows?.any { it == null } == true) TextButton({ attempt++ }, enabled = !saving) { Text(stringResource(R.string.ask_retry)) }
            }
        }
    }
}
