package com.wildstring.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException

internal data class SharingState(val data: Sharing? = null, val error: String? = null)

@Composable
internal fun rememberSharing(vm: MusicViewModel, revision: Int, refreshing: Boolean): SharingState {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    var state by remember(owner) { mutableStateOf(SharingState()) }
    LaunchedEffect(owner, revision, refreshing) {
        if (!refreshing) {
            state = try {
                SharingState(data = vm.repository.api().sharing(owner))
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                if (cause is HttpException && cause.code() == 404) SharingState(data = Sharing())
                else SharingState(error = friendlyError(cause))
            }
        }
    }
    return state
}

@Composable
internal fun SharedShowsDialog(
    sharing: SharingState, retry: () -> Unit, close: () -> Unit, select: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.sharing_directory)) },
        text = {
            when {
                sharing.error != null -> ErrorMessage(sharing.error, retry)
                sharing.data == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                sharing.data.directory == null -> Text(stringResource(R.string.sharing_permission))
                sharing.data.podcasts.isEmpty() -> Text(stringResource(R.string.sharing_directory_empty))
                else -> LazyColumn {
                    items(sharing.data.podcasts, key = { it.id }) { show ->
                        ListItem(
                            modifier = Modifier.testTag("directory-${show.id}").clickable { select(show.id) },
                            headlineContent = { Text(show.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { show.author?.takeIf { it.isNotBlank() }?.let { Text(it) } },
                            trailingContent = { if (show.followed) Text(stringResource(R.string.pod_exp_followed)) },
                            colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
internal fun ShareShowDialog(
    vm: MusicViewModel, podcast: PodcastSummary, directory: SharingSpace, listed: Boolean,
    close: () -> Unit, changed: () -> Unit,
) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val action = remember(owner) { FeatureAction() }
    val scope = rememberCoroutineScope()
    val review = directory.mode == "collaboration"
    var publicFeed by rememberSaveable(podcast.id, podcast.feedUrl) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!action.busy) close() },
        title = { Text(stringResource(if (listed) R.string.sharing_unlist else R.string.sharing_list)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(podcast.title, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(when {
                    listed -> R.string.sharing_unlist_notice
                    review -> R.string.sharing_show_review
                    else -> R.string.sharing_show_notice
                }, directory.name))
                if (!listed) {
                    Text(podcast.feedUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("public-feed")
                            .toggleable(publicFeed, !action.busy, Role.Checkbox) { publicFeed = it },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(publicFeed, null, enabled = !action.busy)
                        Text(stringResource(R.string.sharing_public_feed))
                    }
                }
                ActionStatus(action)
            }
        },
        confirmButton = {
            TextButton({
                scope.launch {
                    action.run {
                        val api = vm.repository.api()
                        val message = if (listed) {
                            api.unsharePodcast(podcast.id, owner)
                            R.string.sharing_unlisted
                        } else {
                            val result = api.sharePodcast(podcast.id, owner)
                            if (result.text("status") == "pending") R.string.sharing_submitted else R.string.sharing_published
                        }
                        vm.notify(AppLanguage.string(message))
                        vm.podcastBrowser.refresh(podcast.id, synchronize = false)
                        changed()
                        close()
                    }
                }
            }, Modifier.testTag("podcast-share-confirm"), enabled = !action.busy && (listed || publicFeed), destructive = listed) {
                Text(stringResource(when {
                    listed -> R.string.sharing_unlist
                    review -> R.string.sharing_submit
                    else -> R.string.sharing_list
                }))
            }
        },
        dismissButton = { TextButton(close, enabled = !action.busy) { Text(stringResource(R.string.cancel)) } },
    )
}
