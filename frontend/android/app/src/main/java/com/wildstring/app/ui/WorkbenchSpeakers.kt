package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.*
import kotlinx.coroutines.launch
import retrofit2.HttpException

// Show detail has no transcript status. The speakers endpoint only returns ready transcripts.
internal suspend fun Api.readySpeakers(id: String, owner: RequestOwner): EpisodeSpeakers? = try {
    episodeSpeakers(id, owner)
} catch (error: HttpException) {
    if (error.code() == 404 && parseAgentErrorCode(extractHttpErrorDetail(error)) == "podcast_transcript_not_found") null
    else throw error
}

internal fun speakerChange(version: Long, speaker: EpisodeSpeaker, name: String, personId: String?): JsonObject {
    val change = jsonBody("speaker_id" to speaker.id)
    if (personId == null) {
        change.addProperty("action", "rename")
        change.addProperty("name", name.trim())
    } else {
        change.addProperty("action", "bind")
        change.addProperty("person_id", personId)
        if (speaker.remembered && speaker.personId == personId) change.addProperty("remember", true)
    }
    return jsonBody("transcript_version" to version, "changes" to JsonArray().apply { add(change) })
}

@Composable
internal fun WorkbenchSpeakers(vm: MusicViewModel, owner: RequestOwner) {
    val repository = vm.repository
    var shows by remember { mutableStateOf<List<PodcastSummary>>(emptyList()) }
    var showId by rememberSaveable { mutableStateOf<String?>(null) }
    var episodes by remember { mutableStateOf<List<PodcastEpisode>>(emptyList()) }
    var episodeId by rememberSaveable { mutableStateOf<String?>(null) }
    var speakerId by rememberSaveable { mutableStateOf<String?>(null) }
    var ready by remember { mutableStateOf<Map<String, EpisodeSpeakers>>(emptyMap()) }
    var checked by remember { mutableIntStateOf(0) }
    val action = remember { FeatureAction() }
    val scope = rememberCoroutineScope()
    val show = shows.firstOrNull { it.id == showId } ?: shows.firstOrNull()
    val available = episodes.filter { it.id in ready }
    val episode = available.firstOrNull { it.id == episodeId } ?: available.firstOrNull()
    val data = ready[episode?.id]
    val speaker = data?.speakers?.firstOrNull { it.id == speakerId } ?: data?.speakers?.firstOrNull()
    val list = rememberLazyListState()

    suspend fun request(block: suspend () -> Unit) = action.run {
        try {
            block()
        } catch (error: HttpException) {
            if (error.code() in listOf(401, 403, 404)) {
                shows = emptyList()
                episodes = emptyList()
                ready = emptyMap()
            }
            if (error.code() == 409) action.message = AppLanguage.string(R.string.workbench_conflict)
            else throw error
        }
    }

    suspend fun more() {
        val api = repository.api()
        val page = episodes.drop(checked).take(8)
        for (item in page) {
            api.readySpeakers(item.id, owner)?.let { ready = ready + (item.id to it) }
            checked++
        }
        action.message = null
    }
    suspend fun loadShow(id: String) {
        episodes = emptyList()
        ready = emptyMap()
        checked = 0
        episodes = repository.podcastDetail(id).episodes
        more()
    }
    suspend fun refresh() = request {
        shows = repository.podcasts().filter { it.canEdit || it.canManage }
        val selected = shows.firstOrNull { it.id == showId } ?: shows.firstOrNull()
        if (selected != null) {
            showId = selected.id
            loadShow(selected.id)
        } else {
            episodes = emptyList()
            ready = emptyMap()
            action.message = null
        }
    }
    LaunchedEffect(owner) { refresh() }

    WorkbenchSplit(vm.navigation, action, speaker != null, sidebar = { openDetail ->
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(WildStringSpacing.group),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.workbench_shows), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    WorkbenchRefresh(!action.busy) { scope.launch { refresh() } }
                }
                ActionStatus(action)
            }
            if (show != null) item {
                WorkbenchPicker(show.title, "workbench-show", !action.busy, shows.map { it.id to it.title }) {
                    if (show.id != it) {
                        showId = it
                        episodeId = null
                        speakerId = null
                        scope.launch { request { loadShow(it) } }
                    }
                }
            }
            if (episode != null) item {
                Text(stringResource(R.string.workbench_episodes), style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(vertical = WildStringSpacing.related))
                WorkbenchPicker(episode.title, "workbench-episode", !action.busy, available.map { it.id to it.title }) {
                    if (episode.id != it) {
                        episodeId = it
                        speakerId = null
                        action.message = null
                    }
                }
            }
            if (checked < episodes.size) item {
                TextButton({ scope.launch { request { more() } } }, enabled = !action.busy,
                    modifier = Modifier.heightIn(min = WildStringSizes.touchTarget).testTag("workbench-more")) {
                    Text(stringResource(R.string.workbench_more))
                }
            }
            if (data != null) {
                item { Text(stringResource(R.string.workbench_voices), style = MaterialTheme.typography.labelLarge) }
                items(data.speakers, key = { it.id }) { item ->
                    WorkbenchItem(item.name, speaker === item, "workbench-speaker-${item.id}", !action.busy) {
                        speakerId = item.id
                        action.message = null
                        openDetail()
                    }
                }
            }
        }
    }) {
        if (speaker == null || episode == null || data == null) {
            if (action.message == null && !action.busy) {
                Text(stringResource(when {
                    show == null -> R.string.workbench_no_shows
                    episode == null -> R.string.workbench_no_episodes
                    else -> R.string.workbench_no_voices
                }), Modifier.padding(WildStringSpacing.page).testTag("workbench-voices-empty"))
            }
        } else key(episode.id, speaker.id, data.version) {
            SpeakerEditor(repository, owner, episode, data, speaker, action.busy) { body ->
                scope.launch {
                    request {
                        val updated = repository.api().updateEpisodeSpeakers(episode.id, body, owner)
                        ready = ready + (episode.id to updated)
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkbenchPicker(
    title: String, tag: String, enabled: Boolean, choices: List<Pair<String, String>>, select: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ expanded = true }, enabled = enabled, shape = WildStringShapes.control,
            modifier = Modifier.fillMaxWidth().heightIn(min = WildStringSizes.touchTarget).testTag(tag)) {
            Text(title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Default.ArrowDropDown, null)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { (id, label) ->
                WildMenuItem(
                    label = label,
                    onClick = { expanded = false; select(id) },
                    modifier = Modifier.heightIn(min = WildStringSizes.touchTarget).testTag("$tag-$id"),
                )
            }
        }
    }
}

@Composable
private fun SpeakerEditor(
    repository: Repository, owner: RequestOwner, episode: PodcastEpisode,
    data: EpisodeSpeakers, speaker: EpisodeSpeaker, busy: Boolean, save: (JsonObject) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(speaker.name) }
    var personId by rememberSaveable { mutableStateOf(speaker.personId) }
    val focus = LocalFocusManager.current
    val rename = personId == null && name.trim() != speaker.name && name.isNotBlank()
    val bind = personId != null && personId != speaker.personId
    Column(Modifier.fillMaxSize().padding(WildStringSpacing.section),
        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
            Text(speaker.name, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            WorkbenchCard {
                val segment = speaker.excerpt
                val start = speaker.clip?.start ?: segment?.start
                if (start != null) SpeakerPreview(repository, owner, episode.id, start)
                if (segment != null) Text(segment.text, style = MaterialTheme.typography.bodyLarge)
            }
            WorkbenchCard {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; personId = null },
                    singleLine = true, enabled = !busy,
                    label = { Text(stringResource(R.string.workbench_name)) },
                    shape = WildStringShapes.control, colors = searchFieldColors(),
                    modifier = Modifier.fillMaxWidth().testTag("workbench-name"),
                )
                if (rename && speaker.personId != null) Text(stringResource(R.string.workbench_unlink),
                    style = MaterialTheme.typography.bodySmall)
                if (data.people.isNotEmpty()) {
                    WorkbenchPicker(data.people.find { it.id == personId }?.name ?: stringResource(R.string.workbench_person),
                        "workbench-person", !busy, data.people.map { it.id to it.name }) { id ->
                        focus.clearFocus()
                        personId = id
                        name = data.people.first { it.id == id }.name
                    }
                }
            }
        }
        Button({
            focus.clearFocus()
            save(speakerChange(data.version, speaker, name, personId))
        }, Modifier.align(Alignment.End).heightIn(min = WildStringSizes.touchTarget).testTag("workbench-save"),
            enabled = !busy && (rename || bind), shape = WildStringShapes.control) {
            Text(stringResource(R.string.save))
        }
    }
}
