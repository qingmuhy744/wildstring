package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.*
import kotlinx.coroutines.launch

@Composable
internal fun PadWorkbench(vm: MusicViewModel) {
    val owner = vm.repository.session.cacheScope() ?: return
    key(owner) {
        var speakers by rememberSaveable { mutableStateOf(false) }
        val pages = rememberSaveableStateHolder()
        Column(Modifier.fillMaxSize().testTag("workbench")) {
            SegmentedControl(
                listOf(false to stringResource(R.string.workbench_drafts), true to stringResource(R.string.workbench_speakers)),
                speakers, { if (it) "workbench-speakers" else "workbench-drafts" }, { speakers = it },
                Modifier.padding(horizontal = WildStringSpacing.section, vertical = WildStringSpacing.related),
            )
            pages.SaveableStateProvider(speakers) {
                if (speakers) WorkbenchSpeakers(vm, RequestOwner(owner))
                else WorkbenchDrafts(vm, owner)
            }
        }
    }
}

@Composable
internal fun WorkbenchSplit(
    navigation: LibraryNavigation, action: FeatureAction, hasSelection: Boolean,
    sidebar: @Composable (openDetail: () -> Unit) -> Unit, detail: @Composable () -> Unit,
) {
    val wide = wideWorkspace()
    var detailOpen by rememberSaveable { mutableStateOf(wide) }
    LaunchedEffect(wide) { if (wide) detailOpen = true }
    val singleDetail = !wide && detailOpen && hasSelection
    val backToList = { detailOpen = false }
    BackHandler(singleDetail && navigation.layers.last() == LibraryLayer.Workbench, backToList)
    val panels = rememberSaveableStateHolder()
    val list: @Composable () -> Unit = {
        Box(Modifier.fillMaxSize().testTag("workbench-list")) { sidebar { detailOpen = true } }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        TwoPaneSplitShell(
            if (wide) (maxWidth * .34f).coerceIn(264.dp, 380.dp) else null,
            Modifier.fillMaxSize(), sidebar = list,
        ) {
            if (wide || singleDetail) {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .testTag("workbench-detail")) {
                    if (singleDetail) {
                        TextButton(backToList, Modifier.padding(horizontal = WildStringSpacing.related)
                            .heightIn(min = WildStringSizes.touchTarget).testTag("workbench-back-to-list")) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
                            Spacer(Modifier.width(WildStringSpacing.related))
                            Text(stringResource(R.string.workbench_back_to_list))
                        }
                        ActionStatus(action)
                    }
                    // Keep the keyed editor and its scroll position while the list replaces it.
                    if (hasSelection) panels.SaveableStateProvider("detail") { detail() } else detail()
                }
            } else {
                Column {
                    if (!hasSelection) detail()
                    list()
                }
            }
        }
    }
}

@Composable
internal fun WorkbenchItem(
    title: String, active: Boolean, tag: String, enabled: Boolean,
    subtitle: String? = null, select: () -> Unit,
) {
    val palette = MaterialTheme.colorScheme
    Surface(
        onClick = select, enabled = enabled, shape = WildStringShapes.card,
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics { selected = active },
        color = if (active) palette.primaryContainer else palette.surface,
        contentColor = if (active) palette.onPrimaryContainer else palette.onSurface,
    ) {
        Row(Modifier.heightIn(min = WildStringSizes.touchTarget).padding(WildStringSpacing.group),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.inline)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall)
            }
            if (active) Icon(Icons.Default.Check, null)
        }
    }
}

@Composable
internal fun WorkbenchCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface, shape = WildStringShapes.panel) {
        Column(Modifier.padding(WildStringSpacing.section),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related), content = content)
    }
}

@Composable
internal fun WorkbenchRefresh(enabled: Boolean, click: () -> Unit) {
    IconButton(click, Modifier.size(WildStringSizes.touchTarget).testTag("workbench-refresh"), enabled = enabled) {
        Icon(Icons.Default.Refresh, stringResource(R.string.workbench_refresh))
    }
}

@Composable
private fun WorkbenchDrafts(vm: MusicViewModel, owner: String) {
    var drafts by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var history by rememberSaveable { mutableStateOf(false) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val action = remember { FeatureAction() }
    val scope = rememberCoroutineScope()
    val visible = drafts.filter { isProcessedDraftStatus(it.text("status")) == history }
    val current = visible.firstOrNull { it.text("id") == selectedId } ?: visible.firstOrNull()
    val list = rememberLazyListState()

    suspend fun runRequest(block: suspend () -> Unit) = action.run {
        try {
            block()
            action.message = null
        } catch (error: AgentApiException) {
            if (error.status in listOf(401, 403, 404)) drafts = emptyList()
            throw error
        }
    }
    suspend fun refresh() = runRequest { drafts = vm.agent.all("drafts") }
    LaunchedEffect(Unit) { refresh() }

    fun decide(draft: JsonObject, operation: String) {
        scope.launch {
            runRequest {
                val id = draft.text("id")
                val version = draft.number("version")
                val updated = when (operation) {
                    "revert" -> vm.agent.revertDraft(id, version)
                    "reject" -> vm.agent.request("drafts/$id/reject", "POST", jsonBody("version" to version))
                    else -> if (draft.text("kind") == "lyrics_revision") {
                        // Line-by-line lyric revisions require the interactive session endpoint.
                        vm.acceptDraft(draft)
                    } else {
                        val body = jsonBody("version" to version)
                        draft.text("preview_digest").takeIf(String::isNotBlank)?.let { body.addProperty("preview_digest", it) }
                        if (draft.text("status") == "pending") {
                            val approved = vm.agent.request("drafts/$id/approve", "POST", body)
                            // Preserve approval if the subsequent apply fails and needs retrying.
                            drafts = drafts.map { if (it === draft) approved else it }
                            body.addProperty("version", approved.number("version"))
                        }
                        body.addProperty("idempotency_key", "android-$id-$version")
                        vm.agent.request("drafts/$id/apply", "POST", body)
                    }
                }
                drafts = listOf(updated) + drafts.filterNot { it.text("id") == id }
                if (!history) {
                    val next = visible.getOrNull(visible.indexOf(draft) + 1) ?: visible.firstOrNull { it !== draft }
                    selectedId = next?.text("id")
                    if (next != null) list.requestScrollToItem(visible.filterNot { it === draft }.indexOf(next))
                }
                if (operation == "apply") {
                    if (draft.text("kind") == "playlist") vm.refreshPlaylistCatalog(null, owner) else vm.load()
                }
                if (operation == "reject" || operation == "apply" && draft.text("kind") != "lyrics_revision") {
                    vm.agent.refreshInbox(force = true)
                }
            }
        }
    }
    WorkbenchSplit(vm.navigation, action, current != null, sidebar = { openDetail ->
        Column(Modifier.fillMaxSize().padding(WildStringSpacing.group),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SegmentedControl(
                    listOf(false to stringResource(R.string.workbench_pending), true to stringResource(R.string.workbench_history)),
                    history, { if (it) "workbench-history" else "workbench-pending" },
                    { if (!action.busy && history != it) { history = it; selectedId = null; list.requestScrollToItem(0) } },
                    Modifier.weight(1f, fill = false),
                )
                WorkbenchRefresh(!action.busy) { scope.launch { refresh() } }
            }
            ActionStatus(action)
            LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                items(visible, key = { it.text("id") }) { draft ->
                    val subtitle = listOfNotNull(draftKindLabel(draft.text("kind")), draftLabel(draft.text("status")))
                    WorkbenchItem(draft.text("title"), draft === current, "workbench-draft-${draft.text("id")}",
                        !action.busy, subtitle.joinToString(" · ")) {
                        selectedId = draft.text("id")
                        openDetail()
                    }
                }
            }
        }
    }) {
        if (current == null) {
            if (!action.busy && action.message == null) {
                Text(stringResource(if (history) R.string.agent_ws_empty_drafts_history else R.string.agent_ws_empty_drafts_pending),
                    Modifier.padding(WildStringSpacing.page).testTag("workbench-empty"))
            }
        } else key(current.text("id")) {
            WorkbenchDraftReview(current, action.busy,
                onApply = { decide(current, "apply") }, onReject = { decide(current, "reject") },
                onRevert = { decide(current, "revert") })
        }
    }
}

@Composable
internal fun WorkbenchDraftReview(
    draft: JsonObject, busy: Boolean, onApply: () -> Unit, onReject: () -> Unit, onRevert: () -> Unit,
) {
    val status = draft.text("status")
    val before = draft.objectOrNull("before") ?: JsonObject()
    val payload = draft.objectOrNull("payload") ?: JsonObject()
    val edits = payload.objectOrNull("overrides") ?: payload
    val evidence = draft.objects("evidence")
    Column(Modifier.fillMaxSize().padding(horizontal = WildStringSpacing.section)) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("workbench-comparison"),
            contentPadding = PaddingValues(vertical = WildStringSpacing.section),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
            item { Text(draft.text("title"), style = MaterialTheme.typography.headlineSmall,
                maxLines = 3, overflow = TextOverflow.Ellipsis) }
            if (draft.text("kind") in listOf("book_transcript_review", "podcast_transcript_review")) {
                item { WorkbenchCard { TranscriptReviewDraftBody(draft) } }
            } else {
                val entries = edits.entrySet().filterNot {
                    it.key in setOf("track_id", "metadata_version", "playlist_id", "playlist_version",
                        "preview_digest", "state_digest", "file_version", "candidate_id", "album_id", "library_id")
                }
                item {
                    WorkbenchCard {
                        Row(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
                            Text(stringResource(R.string.workbench_before), Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.workbench_after), Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        for ((field, value) in entries) {
                            Text(fieldName(field), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
                                Text(displayValue(before[field]), Modifier.weight(1f))
                                Text(displayValue(value), Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
            if (evidence.isNotEmpty()) item {
                WorkbenchCard {
                    Text(stringResource(R.string.workbench_evidence), style = MaterialTheme.typography.titleMedium)
                    evidence.forEach {
                        Text(stringResource(R.string.agent_ws_evidence_format, it.text("source"), it.text("summary")))
                        if (it.text("url").isNotBlank()) Text(it.text("url"), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        val control = Modifier.heightIn(min = WildStringSizes.touchTarget)
        FlowRow(Modifier.fillMaxWidth().padding(vertical = WildStringSpacing.related),
            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related, Alignment.End)) {
            if (status == "pending" || status == "approved") {
                TextButton(onReject, control.testTag("workbench-reject"), enabled = !busy) {
                    Text(stringResource(R.string.workbench_reject))
                }
                if (!draft.has("can_apply") || draft.flag("can_apply")) {
                    Button(onApply, control.testTag("workbench-apply"), enabled = !busy, shape = WildStringShapes.control) {
                        Text(stringResource(R.string.workbench_apply))
                    }
                }
            } else if (status == "applied" && draft.flag("revertible")) {
                OutlinedButton(onRevert, control.testTag("workbench-revert"), enabled = !busy, shape = WildStringShapes.control) {
                    Text(stringResource(R.string.agent_ws_revert))
                }
            }
        }
    }
}
