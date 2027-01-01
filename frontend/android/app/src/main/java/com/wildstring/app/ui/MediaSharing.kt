package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.launch

@Composable
internal fun PodcastLibraryPicker(
    libraries: List<SharingSpace>, selected: SharingSpace?, enabled: Boolean = true, browsing: Boolean = false, select: (String?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val all = stringResource(R.string.podcast_all_libraries)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (!browsing) Text(stringResource(R.string.podcast_target), style = MaterialTheme.typography.labelLarge)
        if (libraries.size == 1 && selected != null) {
            Text(selected.name, Modifier.padding(start = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
        } else Box {
            TextButton({ open = true }, enabled = enabled, modifier = Modifier.testTag("podcast-library-picker")) {
                Text(selected?.name ?: all, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Default.ArrowDropDown, null)
            }
            DropdownMenu(open, { open = false }) {
                if (browsing) DropdownMenuItem(text = { Text(all) }, onClick = { select(null); open = false })
                libraries.forEach { library ->
                    DropdownMenuItem(text = { Text(library.name) }, onClick = { select(library.id); open = false })
                }
            }
        }
    }
}

@Composable
internal fun PodcastLibraryDialog(
    libraries: List<SharingSpace>, shows: List<PodcastSummary>, loading: Boolean, error: String?,
    retry: () -> Unit, close: () -> Unit, select: (String) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val library = libraries.find { it.id == selected }
    val visible = if (library == null) shows else shows.filter { show -> show.libraries?.any { it.id == library.id } == true }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.podcast_library)) },
        text = {
            Column {
                if (libraries.size > 1) PodcastLibraryPicker(libraries, library, browsing = true) { selected = it }
                when {
                    error != null -> ErrorMessage(error, retry)
                    loading -> WildProgressBar()
                    libraries.isEmpty() -> Text(stringResource(R.string.podcast_choose_display))
                    visible.isEmpty() -> Text(stringResource(R.string.podcast_library_empty))
                    else -> LazyColumn {
                        items(visible, key = { it.id }) { show ->
                            ListItem(
                                modifier = Modifier.testTag("library-show-${show.id}").clickable { select(show.id) },
                                headlineContent = { Text(show.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { if (show.author.isNotBlank()) Text(show.author) },
                                trailingContent = { if (show.followed) Text(stringResource(R.string.pod_exp_followed)) },
                                colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
internal fun PodcastInfoDialog(vm: MusicViewModel, podcast: PodcastSummary, close: () -> Unit) {
    val library = podcast.editableLibrary ?: return
    val owner = vm.repository.session.cacheScope()
    val action = remember(owner) { FeatureAction() }
    val scope = rememberCoroutineScope()
    var title by rememberSaveable(podcast.id) { mutableStateOf(podcast.title) }
    var description by rememberSaveable(podcast.id) { mutableStateOf(podcast.description) }
    val dirty = title.trim() != podcast.title || description != podcast.description
    var confirmDiscard by remember { mutableStateOf(false) }
    fun cancel() {
        if (!action.busy) {
            if (dirty) confirmDiscard = true else close()
        }
    }
    if (confirmDiscard) AlertDialog(
        onDismissRequest = { confirmDiscard = false },
        title = { Text(stringResource(R.string.books_discard_edits)) },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.books_discard)) } },
        dismissButton = { TextButton({ confirmDiscard = false }) { Text(stringResource(R.string.cancel)) } },
    )
    AlertDialog(
        onDismissRequest = ::cancel,
        title = { Text(stringResource(R.string.podcast_edit_info)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), enabled = !action.busy,
                    label = { Text(stringResource(R.string.podcast_name)) }, singleLine = true)
                OutlinedTextField(description, { description = it }, Modifier.fillMaxWidth(), enabled = !action.busy,
                    label = { Text(stringResource(R.string.podcast_description)) }, minLines = 3, maxLines = 8)
                if (podcast.libraries.orEmpty().size > 1) Text(stringResource(R.string.podcast_shared_info), style = MaterialTheme.typography.bodySmall)
                ActionStatus(action)
            }
        },
        confirmButton = {
            TextButton({
                scope.launch {
                    action.run {
                        val body = jsonBody().apply {
                            if (title.trim() != podcast.title) addProperty("title", title.trim())
                            if (description != podcast.description) addProperty("description", description)
                        }
                        vm.podcastBrowser.remember(vm.repository.updatePodcastServerSettings(podcast.id, library.id, body, owner))
                        close()
                    }
                }
            }, enabled = !action.busy && title.isNotBlank() && dirty) { Text(stringResource(R.string.pod_dl_save)) }
        },
        dismissButton = { TextButton(::cancel, enabled = !action.busy) { Text(stringResource(R.string.cancel)) } },
    )
}
