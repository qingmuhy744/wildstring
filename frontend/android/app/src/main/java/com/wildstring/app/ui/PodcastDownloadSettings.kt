package com.wildstring.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.PodcastDownloadQueueInfo
import com.wildstring.app.data.PodcastDownloadSettings
import com.wildstring.app.data.PodcastDownloadTaskItem
import com.wildstring.app.data.PodcastSummary
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.jsonBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.wildstring.app.ui.designsystem.SkeletonBlock
import com.wildstring.app.ui.designsystem.SkeletonLine
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PodcastDownloadSettingsDialog(vm: MusicViewModel, podcast: PodcastSummary, onDismiss: () -> Unit, onSaved: () -> Unit) {
    val owner = vm.repository.session.cacheScope()
    val manager = podcast.managedLibrary
    val canManageServer = manager != null
    var slowDownload by remember(owner, podcast.id) { mutableStateOf(false) }
    var value by remember(owner, podcast.id) { mutableStateOf<PodcastDownloadSettings?>(null) }
    var error by remember(owner, podcast.id) { mutableStateOf<String?>(null) }
    var busy by remember(owner, podcast.id) { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var showQueueDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(owner, podcast.id, reload) {
        value = null; error = null
        try {
            val loaded = vm.repository.podcastDownloadSettings(podcast.id)
            if (owner == vm.repository.session.cacheScope()) {
                value = loaded
                slowDownload = loaded.slowDownload
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (owner == vm.repository.session.cacheScope()) error = friendlyError(e) }
    }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text(stringResource(R.string.pod_dl_dialog_title)) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text(podcast.title, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(WildStringSpacing.related))
                val current = value
                if (delayedSkeleton(current == null && error == null)) Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                    SkeletonLine(widthFraction = .35f)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        SkeletonLine(Modifier.weight(1f))
                        SkeletonBlock(Modifier.width(96.dp).height(WildStringSizes.touchTarget), WildStringShapes.control)
                    }
                    SkeletonLine(widthFraction = .42f)
                    SkeletonLine(widthFraction = .8f)
                }
                if (current != null) {
                    Text(stringResource(R.string.pod_dl_personal), style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(vertical = WildStringSpacing.related))
                    if (!current.active) Text(stringResource(R.string.pod_dl_unfollowed_notice), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val policies = listOf(
                        "none" to stringResource(R.string.pod_dl_policy_none),
                        "latest_3" to stringResource(R.string.pod_dl_policy_latest_3),
                        "latest_5" to stringResource(R.string.pod_dl_policy_latest_5),
                        "latest_10" to stringResource(R.string.pod_dl_policy_latest_10),
                        "unplayed" to stringResource(R.string.pod_dl_policy_unplayed),
                        "all" to stringResource(R.string.pod_dl_policy_all),
                    )
                    var policyMenu by remember { mutableStateOf(false) }
                    FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.pod_dl_auto_download_label), style = MaterialTheme.typography.bodyLarge)
                        Box {
                            OutlinedButton(
                                onClick = { policyMenu = true },
                                enabled = !busy && current.active,
                                shape = WildStringShapes.control,
                                contentPadding = PaddingValues(start = 14.dp, end = 8.dp),
                                modifier = Modifier.heightIn(min = 48.dp).testTag("podcast-auto-download-policy"),
                            ) {
                                Text(policies.firstOrNull { it.first == current.downloadPolicy }?.second
                                    ?: stringResource(R.string.pod_dl_policy_none),
                                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                                Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(20.dp))
                            }
                            DropdownMenu(expanded = policyMenu, onDismissRequest = { policyMenu = false }) {
                                policies.forEach { (key, label) ->
                                    DropdownMenuItem(
                                        text = { Text(label, style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum")) },
                                        leadingIcon = if (current.downloadPolicy == key) {
                                            { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                        } else null,
                                        onClick = { policyMenu = false; value = current.copy(downloadPolicy = key) },
                                    )
                                }
                            }
                        }
                    }
                    if (current.downloadPolicy != "none") {
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !busy && current.active) {
                                value = current.copy(retentionPolicy = if (current.retentionPolicy == "delete_after_played") "keep" else "delete_after_played")
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(current.retentionPolicy == "delete_after_played", enabled = !busy && current.active,
                                onCheckedChange = { value = current.copy(retentionPolicy = if (it) "delete_after_played" else "keep") })
                            Column {
                                Text(stringResource(R.string.pod_dl_delete_played))
                                Text(stringResource(R.string.pod_dl_manual_unaffected), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (canManageServer && current != null) {
                    HorizontalDivider(Modifier.padding(vertical = WildStringSpacing.group), color = MaterialTheme.colorScheme.outlineVariant)
                    Text(stringResource(R.string.pod_dl_server), style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.pod_dl_slow_download), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Switch(
                            checked = slowDownload,
                            onCheckedChange = { slowDownload = it },
                            enabled = !busy,
                            modifier = Modifier.testTag("podcast-slow-download-switch"),
                        )
                    }
                }
                if (current != null || canManageServer) {
                    TextButton(
                        onClick = { showQueueDialog = true },
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.heightIn(min = WildStringSizes.touchTarget).testTag("podcast-open-download-queue"),
                    ) {
                        Text(stringResource(R.string.pod_dl_tasks_title))
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error); TextButton(onClick = { reload++ }, enabled = !busy) { Text(stringResource(R.string.pod_dl_reload_settings)) } }
            }
        },
        confirmButton = { TextButton(enabled = !busy && value != null && (value?.active == true || canManageServer), onClick = {
            val current = value ?: return@TextButton
            scope.launch {
                busy = true; error = null
                try {
                    if (current.active) {
                        value = vm.repository.updatePodcastDownloadSettings(podcast.id, current, owner)
                    }
                    if (manager != null && slowDownload != current.slowDownload) {
                        val updated = vm.repository.updatePodcastServerSettings(podcast.id, manager.id, jsonBody("slow_download" to slowDownload), owner)
                        if (owner == vm.repository.session.cacheScope()) vm.podcastBrowser.remember(updated)
                    }
                    if (owner == vm.repository.session.cacheScope()) { onSaved(); onDismiss() }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (owner == vm.repository.session.cacheScope()) error = friendlyError(e) }
                finally { busy = false }
            }
        }) { Text(if (busy) stringResource(R.string.pod_dl_saving) else stringResource(R.string.pod_dl_save)) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.pod_dl_cancel)) } })
    if (showQueueDialog) {
        PodcastDownloadQueueDialog(vm = vm, library = manager, onDismiss = { showQueueDialog = false })
    }
}

@Composable
fun PodcastDownloadQueueDialog(
    vm: MusicViewModel,
    library: com.wildstring.app.data.PodcastLibrary? = null,
    onDismiss: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val owner = state.serverSelection
    val scope = key(owner, library?.id) { rememberCoroutineScope() }
    var queueInfo by remember(owner, library?.id) { mutableStateOf<PodcastDownloadQueueInfo?>(null) }
    var error by remember(owner, library?.id) { mutableStateOf<String?>(null) }
    var notice by remember(owner, library?.id) { mutableStateOf<String?>(null) }
    var retryErrors by remember(owner, library?.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var tab by remember(owner, library?.id) { mutableStateOf<String?>(null) }
    var retrying by remember(owner, library?.id) { mutableStateOf(false) }

    val loadQueue: suspend () -> Unit = {
        try {
            queueInfo = if (library != null) {
                vm.repository.podcastDownloadQueue(library.id)
            } else {
                vm.repository.myPodcastDownloadQueue()
            }
            if (retryErrors.isNotEmpty()) {
                val failedIds = queueInfo?.failed.orEmpty().mapTo(mutableSetOf()) { it.episodeId }
                retryErrors = retryErrors.filterKeys { it in failedIds }
            }
            if (queueInfo?.failedCount != 0) notice = null
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = friendlyError(e)
        }
    }

    fun retry(tasks: List<PodcastDownloadTaskItem>, all: Boolean) {
        if (retrying) return
        retrying = true
        scope.launch {
            try {
                val count = if (all && library != null) {
                    vm.repository.retryFailedPodcastDownloads(library.id).retriedCount
                } else {
                    val errors = retryPodcastEpisodes(tasks) { vm.repository.savePodcastEpisode(it, true) }
                    retryErrors = (retryErrors - tasks.map { it.episodeId }.toSet()) + errors
                    tasks.size - errors.size
                }
                notice = if (all && count > 0) AppLanguage.string(R.string.pod_dl_retry_all_notice, count) else null
                loadQueue()
                if (count > 0 && queueInfo?.failedCount == 0) tab = "active"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                retrying = false
            }
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, library, state.serverSelection) {
        queueInfo = null
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                loadQueue()
                delay(2000L)
            }
        }
    }

    val activeTab = tab ?: when {
        (queueInfo?.totalPending ?: 0) > 0 -> "active"
        (queueInfo?.failedCount ?: 0) > 0 -> "failed"
        (queueInfo?.recentCompleted?.size ?: 0) > 0 -> "completed"
        else -> "active"
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .testTag("podcast-download-queue-dialog"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 840.dp)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.pod_dl_close))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.pod_dl_tasks_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = library?.name ?: stringResource(R.string.pod_dl_tasks_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { scope.launch { loadQueue() } }) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.pod_dl_refresh_desc))
                    }
                }

                if (queueInfo != null) FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = activeTab == "active",
                        onClick = { tab = "active" },
                        label = { Text(stringResource(R.string.pod_dl_tab_active, queueInfo?.totalPending ?: 0), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")) },
                    )
                    FilterChip(
                        selected = activeTab == "failed",
                        onClick = { tab = "failed" },
                        label = { Text(stringResource(R.string.pod_dl_tab_failed, queueInfo?.failedCount ?: 0), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")) },
                    )
                    FilterChip(
                        selected = activeTab == "completed",
                        onClick = { tab = "completed" },
                        label = { Text(stringResource(R.string.pod_dl_tab_completed, queueInfo?.recentCompleted?.size ?: 0), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")) },
                    )
                }

                val info = queueInfo
                val failures = info?.failedCount ?: 0
                // Announce the batch once it finishes. The tab count remains current during downloads.
                if (failures > 0 && info?.totalPending == 0 && !retrying) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                            .then(if (activeTab != "failed") Modifier.clickable { tab = "failed" } else Modifier),
                        shape = WildStringShapes.card,
                        color = MaterialTheme.colorScheme.errorContainer,
                    ) {
                        Text(
                            stringResource(R.string.pod_dl_failed_count, failures),
                            Modifier.heightIn(min = WildStringSizes.touchTarget).padding(WildStringSpacing.section),
                            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }

                notice?.let { msg ->
                    Surface(
                        shape = WildStringShapes.card,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                error?.let { msg ->
                    Surface(
                        shape = WildStringShapes.card,
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { scope.launch { loadQueue() } }) {
                                Text(stringResource(R.string.pod_dl_retry))
                            }
                        }
                    }
                }

                val showSkeleton = delayedSkeleton(info == null && error == null)
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (info == null && error == null) {
                        if (showSkeleton) items(4) {
                            Surface(shape = WildStringShapes.card, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    SkeletonBlock(Modifier.size(44.dp))
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        SkeletonLine(widthFraction = .8f)
                                        SkeletonLine(widthFraction = .5f)
                                    }
                                }
                            }
                        }
                    } else if (activeTab == "active") {
                        val downloading = info?.downloading.orEmpty()
                        val queued = info?.queued.orEmpty()
                        if (downloading.isEmpty() && queued.isEmpty()) {
                            item {
                                Surface(
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(stringResource(R.string.pod_dl_no_active_tasks), style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            stringResource(R.string.pod_dl_no_active_tasks_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            item {
                                Text(
                                    text = stringResource(R.string.pod_dl_active_summary, info?.activeCount ?: 0, info?.queuedCount ?: 0),
                                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            items(downloading, key = { "dl:${it.episodeId}" }) { task ->
                                val pct = task.progressPct?.coerceIn(0.0, 100.0)?.toInt()
                                Surface(
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    text = task.episodeTitle.ifBlank { stringResource(R.string.pod_dl_episode_fallback) },
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Text(
                                                    text = task.podcastTitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                text = if (task.status == "retrying") stringResource(R.string.pod_dl_status_retrying, task.attempt ?: 1, task.maxRetries ?: 3)
                                                else if (pct != null) "$pct%" else stringResource(R.string.pod_dl_status_downloading),
                                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                                color = MaterialTheme.colorScheme.tertiary,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                        if (pct != null) {
                                            LinearProgressIndicator(
                                                progress = { pct / 100f },
                                                modifier = Modifier.fillMaxWidth().height(WildStringSizes.taskProgress),
                                            )
                                        } else {
                                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(WildStringSizes.taskProgress))
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = (if (task.slowMode) stringResource(R.string.pod_dl_slow_prefix) else "") + (task.speedHuman ?: stringResource(R.string.pod_dl_fetching_data)),
                                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = if (!task.downloadedHuman.isNullOrBlank()) "${task.downloadedHuman} / ${task.totalHuman?.takeUnless { it == "未知大小" } ?: stringResource(R.string.pod_dl_unknown_total)}" else stringResource(R.string.pod_dl_connecting),
                                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                            itemsIndexed(queued, key = { _, item -> "q:${item.episodeId}" }) { idx, task ->
                                Surface(
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                text = task.episodeTitle.ifBlank { stringResource(R.string.pod_dl_episode_fallback) },
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = task.podcastTitle,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = stringResource(R.string.pod_dl_queued_rank, idx + 1),
                                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    } else if (activeTab == "failed") {
                        val failed = info?.failed.orEmpty()
                        if (failed.isEmpty()) {
                            item {
                                Surface(
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(stringResource(R.string.pod_dl_no_failed), style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            stringResource(R.string.pod_dl_no_failed_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            item {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    FilledTonalButton(
                                        onClick = { retry(failed, all = true) },
                                        enabled = !retrying,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(if (retrying) stringResource(R.string.pod_dl_retrying) else stringResource(R.string.pod_dl_retry_all), fontSize = 12.sp)
                                    }
                                }
                            }
                            items(failed, key = { "fail:${it.episodeId}" }) { task ->
                                Surface(
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = task.episodeTitle.ifBlank { stringResource(R.string.pod_dl_episode_fallback) },
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = task.podcastTitle,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = retryErrors[task.episodeId] ?: localizePodcastTaskError(task.error),
                                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        OutlinedButton(
                                            onClick = { retry(listOf(task), all = false) },
                                            enabled = !retrying,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Text(stringResource(R.string.pod_dl_retry), fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val completed = info?.recentCompleted.orEmpty()
                        if (completed.isEmpty()) {
                            item {
                                Surface(
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(stringResource(R.string.pod_dl_no_completed), style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            stringResource(R.string.pod_dl_no_completed_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            item {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(R.string.pod_dl_completed_count, completed.size),
                                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (library != null) {
                                        TextButton(
                                            onClick = {
                                                scope.launch {
                                                    try {
                                                        vm.repository.clearCompletedPodcastDownloads(library.id)
                                                        notice = AppLanguage.string(R.string.pod_dl_clear_completed_notice)
                                                        loadQueue()
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        error = friendlyError(e)
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(stringResource(R.string.pod_dl_clear_records), fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                            items(completed, key = { "done:${it.episodeId}" }) { task ->
                                Surface(
                                    shape = WildStringShapes.card,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                text = task.episodeTitle.ifBlank { stringResource(R.string.pod_dl_episode_fallback) },
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = task.podcastTitle,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Icon(Icons.Default.Check, null, Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.tertiary)
                                        Spacer(Modifier.width(WildStringSpacing.inline))
                                        Text(
                                            text = stringResource(R.string.pod_dl_downloaded_badge),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.tertiary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal suspend fun retryPodcastEpisodes(
    tasks: List<PodcastDownloadTaskItem>,
    save: suspend (String) -> Unit,
): Map<String, String> = buildMap {
    for (task in tasks) {
        try {
            save(task.episodeId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            put(task.episodeId, friendlyError(e))
        }
    }
}

internal fun localizePodcastTaskError(raw: String?): String {
    val error = raw?.trim().orEmpty()
    if (error.isEmpty() || error == "下载失败") return AppLanguage.string(R.string.pod_dl_default_error)
    when (error) {
        "下载任务已取消", "下载已被停止" -> return AppLanguage.string(R.string.pod_dl_err_cancelled)
        "invalid_podcast_audio_url" -> return AppLanguage.string(R.string.pod_dl_err_invalid_audio)
        "podcast_audio_upstream_failed" -> return AppLanguage.string(R.string.pod_dl_err_upstream)
        "remote_storage_account_not_found", "remote_storage_auth_required", "remote_storage_forbidden",
        "remote_storage_read_only" -> return AppLanguage.string(R.string.pod_dl_err_drive_access)
        "remote_storage_unavailable", "remote_storage_rate_limited" -> return AppLanguage.string(R.string.pod_dl_err_drive_busy)
        "podcast_download_too_large", "音频超过大小限制", "播客音频超过大小限制" -> return AppLanguage.string(R.string.pod_dl_err_size_exceeded)
        "音频文件为空" -> return AppLanguage.string(R.string.pod_dl_err_empty_file)
        "源站域名被解析为 fake-ip 地址（198.18.0.0/15），请在服务端开启 WILDSTRING_PODCAST_ALLOW_FAKE_IP 或配置出站代理" -> return AppLanguage.string(R.string.pod_dl_err_fake_ip)
        "播客音频地址指向非公网资源" -> return AppLanguage.string(R.string.pod_dl_err_non_public_url)
        "源站频繁请求限流 (HTTP 429 Too Many Requests)，已启动防限流冷却",
        "源站频繁请求限流 (HTTP 429 Too Many Requests)，已自动切换平缓下载并启动防限流冷却" -> return AppLanguage.string(R.string.pod_dl_err_http_429)
        "源站防盗链或拒绝访问 (HTTP 403 Forbidden)" -> return AppLanguage.string(R.string.pod_dl_err_http_403)
        "音频资源文件不存在 (HTTP 404 Not Found)" -> return AppLanguage.string(R.string.pod_dl_err_http_404)
        "源站服务过载不可用 (HTTP 503)" -> return AppLanguage.string(R.string.pod_dl_err_http_503)
        "网络连接超时，源站响应过慢", "网络请求超时，源站响应过慢" -> return AppLanguage.string(R.string.pod_dl_err_timeout)
        "源站 SSL 证书校验失败" -> return AppLanguage.string(R.string.pod_dl_err_ssl)
    }
    Regex("^第 (\\d+)/(\\d+) 次重试等待中 \\((\\d+)s\\): (.+)$").matchEntire(error)?.let {
        return AppLanguage.string(R.string.pod_dl_err_retry_waiting, it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt(), localizePodcastTaskError(it.groupValues[4]))
    }
    Regex("^源站 HTTP 请求失败 \\((\\d+)\\)$").matchEntire(error)?.let {
        return AppLanguage.string(R.string.pod_dl_err_upstream_http, it.groupValues[1].toInt())
    }
    return AppLanguage.string(R.string.pod_dl_default_error)
}
