@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.gson.JsonObject
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.TwoPaneSplitShell

internal fun albumDraftTarget(before: JsonObject, payload: JsonObject): String =
    listOf(before.text("album_title"), before.getAsJsonArray("artists")?.joinToString(" / ") { it.asString }.orEmpty(),
        before.text("album_id").ifBlank { payload.text("album_id") }).filter { it.isNotBlank() }.joinToString(" · ")

/** Same authenticated business API as Web and MCP; approval always previews a concrete version. */
private const val CHAT_LIMIT = 8_000

@Composable internal fun AgentWorkspace(vm: MusicViewModel, initialTab: String = "chat", onOpenAction: (String, JsonObject?) -> Unit = { _, _ -> }) {
    val owner by vm.repository.session.profiles.collectAsStateWithLifecycle()
    key(owner) {
        var tab by remember { mutableStateOf(initialTab) }
        var selected by remember { mutableStateOf<String?>(null) }
        val tabs = listOf("chat" to stringResource(R.string.agent_ws_tab_chat), "notifications" to stringResource(R.string.agent_ws_tab_notifications), "drafts" to stringResource(R.string.agent_ws_tab_drafts), "research" to stringResource(R.string.agent_ws_tab_research), "channels" to stringResource(R.string.agent_ws_tab_channels))
        Column(Modifier.fillMaxSize().testTag("agent-workspace")) {
            PrimaryScrollableTabRow(tabs.indexOfFirst { it.first == tab }.coerceAtLeast(0), edgePadding = 8.dp) {
                tabs.forEach { (id, title) -> Tab(tab == id, { tab = id; selected = null }, text = { Text(title) }, modifier = Modifier.testTag("agent-tab-$id")) }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    "chat" -> AgentChat(vm) { draft -> selected = draft; tab = "drafts" }
                    "notifications" -> AgentNotifications(vm, { type, id -> selected = id; tab = type }, onOpenAction)
                    "drafts" -> AgentDrafts(vm, selected)
                    "tasks" -> WebManagement(vm, taskId = selected)
                    "research" -> AgentResearch(vm)
                    else -> AgentChannels(vm)
                }
            }
        }
    }
}

@Composable private fun AgentError(message: String?) { message?.let { SelectionContainer { Text(it, Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) } } }
@Composable private fun AgentTrace(value: JsonObject) {
    val code = value.text("error_code").ifBlank { value.objectOrNull("result")?.text("automatic_error").orEmpty() }
    val failed = code.isNotBlank() || value.text("severity") == "error" ||
        value.text("status") in setOf("failed", "interrupted", "partial", "unknown", "retry_wait")
    if (failed && !isExpectedFailure(code)) diagnosticId(value.text("trace_id"))?.let { DiagnosticCopy(it) }
}
@Composable private fun AgentEmpty(text: String) { Text(text, Modifier.padding(vertical = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
@Composable private fun AgentCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}
internal fun draftLabel(status: String): String = mapOf("pending" to AppLanguage.string(R.string.agent_ws_draft_status_pending), "approved" to AppLanguage.string(R.string.agent_ws_draft_status_approved), "applied" to AppLanguage.string(R.string.agent_ws_draft_status_applied), "rejected" to AppLanguage.string(R.string.agent_ws_draft_status_rejected), "reverted" to AppLanguage.string(R.string.agent_ws_draft_status_reverted))[status] ?: status
private fun localAgentTime(value: String): String = runCatching { Instant.parse(value).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) }.getOrDefault(value)

@Composable
internal fun SimpleNotificationsSheet(
    vm: MusicViewModel,
    onOpenAction: (String, JsonObject?) -> Unit = { _, _ -> },
) {
    var selectedDraft by remember { mutableStateOf<String?>(null) }
    if (selectedDraft != null) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { selectedDraft = null }) { Text(stringResource(R.string.agent_ws_back_to_notifications)) }
            }
            AgentDrafts(vm, selectedDraft)
        }
    } else {
        AgentNotifications(vm, { type, id ->
            if (type == "drafts") selectedDraft = id
        }, onOpenAction)
    }
}

@Composable internal fun AgentNotifications(vm: MusicViewModel, open: (String, String) -> Unit, openAction: (String, JsonObject?) -> Unit) {
    val state by vm.agent.inbox.collectAsStateWithLifecycle()
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val motionAllowed = preferences.interfaceAnimations && playbackMotionAllowed()
    val scope = rememberCoroutineScope(); val action = remember { FeatureAction() }
    val owner = vm.repository.session.cacheScope()
    val valid = state.owner == owner
    var filter by rememberSaveable { mutableStateOf("unread") }
    var confirmRevert by remember { mutableStateOf<JsonObject?>(null) }
    val visible = if (!valid) emptyList() else state.items.filter { notice ->
        when (filter) { "unread" -> notice.text("read_at").isBlank(); "read" -> notice.text("read_at").isNotBlank(); else -> true }
    }
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val pull = rememberPullToRefreshState()
    var refreshing by remember(owner) { mutableStateOf(false) }
    val refreshLabel = stringResource(R.string.agent_ws_refresh_notifications)
    val initialLoading = state.loading && !action.busy && (!valid || (state.supported == null && state.items.isEmpty()))
    val showSkeleton = if (phone) delayed(initialLoading && !refreshing, 320) else delayedSkeleton(initialLoading)
    val canAct = !action.busy && !refreshing && (!state.loading || (phone && state.supported == true))

    LaunchedEffect(owner) {
        vm.refreshSharing()
        if (!valid || !state.loading) vm.agent.refreshInbox()
    }
    fun refresh(): Boolean {
        if (refreshing || state.loading || action.busy) return false
        refreshing = true
        vm.refreshSharing()
        scope.launch {
            try { vm.agent.refreshInbox(force = true) }
            finally { refreshing = false }
        }
        return true
    }

    var selectedSubmission by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    val app by vm.state.collectAsStateWithLifecycle()
    val sharing = app.sharing
    selectedSubmission?.let { initial ->
        SubmissionDialog(vm, sharing, initial, { refresh() }) { selectedSubmission = null }
    }

    val list = if (phone) Modifier.fillMaxSize()
        .pullToRefresh(
            isRefreshing = refreshing, state = pull, enabled = !action.busy && !state.loading,
            onRefresh = { refresh() },
        )
        .semantics { customActions = listOf(CustomAccessibilityAction(refreshLabel, ::refresh)) }
    else Modifier.fillMaxWidth()
    LazyColumn(list.testTag("agent-notifications"), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            if (valid && state.unread > 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.agent_ws_unread_count, state.unread), Modifier.weight(1f), fontWeight = FontWeight.Medium)
                    TextButton({ scope.launch { action.run { vm.agent.readSnapshot() } } }, enabled = canAct) { Text(stringResource(R.string.agent_ws_mark_all_read)) }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("unread" to stringResource(R.string.agent_ws_filter_unread), "read" to stringResource(R.string.agent_ws_filter_read), "all" to stringResource(R.string.agent_ws_filter_all)).forEach { (key, label) ->
                        FilterChip(filter == key, { filter = key }, { Text(label) }, modifier = Modifier.testTag("notice-filter-$key"))
                    }
                }
                if (phone) {
                    // Keep feedback beside the filters without covering a chip or changing the row height.
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        WildRefreshIndicator(refreshing, pull, Modifier.size(36.dp), topPadding = 0.dp)
                    }
                } else {
                    IconButton({ refresh() }, enabled = canAct) { Icon(Icons.Default.Refresh, refreshLabel) }
                }
            }
            if (action.busy || (!phone && state.loading && !initialLoading)) {
                Row(
                    Modifier.testTag("notice-progress").semantics(mergeDescendants = true) {
                        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                    },
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val phase = if (motionAllowed) rememberWildStringPhase() else null
                    WildStrings(Modifier.size(24.dp)) { phase?.value ?: 0f }
                    Text(stringResource(if (action.busy) R.string.agent_ws_marking_read else R.string.refreshing), style = MaterialTheme.typography.bodySmall)
                }
            }
            val count = sharing.data?.submissions.orEmpty().size
            if (count != 0) TextButton({ selectedSubmission = "" }, Modifier.testTag("open-submissions")) {
                Text(stringResource(R.string.sharing_submissions_count, count))
            }
            AgentError(state.error)
            state.diagnostic?.let { DiagnosticCopy(it) }
            if (!action.busy && action.message != stringResource(R.string.completed)) ActionStatus(action)
        }
        if (showSkeleton) item { AgentSkeleton() }
        items(visible, key = { it.text("id") }) { notice ->
            val draftStatus = notice.text("draft_status").takeIf { notice.text("draft_id").isNotBlank() && it.isNotBlank() }
            AgentCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (notice.text("read_at").isBlank()) Icon(Icons.Default.Circle, stringResource(R.string.agent_ws_unread_badge), Modifier.size(8.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(localizeNoticeTitle(notice.text("title")), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    draftStatus?.let { status ->
                        val pending = status == "pending" || status == "approved"
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (pending) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                text = draftLabel(status),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (pending) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (notice.text("severity") != "info") Icon(Icons.Default.Info, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                }
                Text(localizeNoticeSummary(notice.text("summary"))); Text(localAgentTime(notice.text("created_at")), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AgentTrace(notice)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    notice.text("draft_id").takeIf { it.isNotBlank() }?.let {
                        val processed = draftStatus != null && isProcessedDraftStatus(draftStatus)
                        TextButton({ open("drafts", it) }) {
                            Text(stringResource(if (processed) R.string.agent_ws_view_change else R.string.agent_ws_view_draft))
                        }
                    }
                    notice.text("task_id").takeIf { it.isNotBlank() }?.let { TextButton({ open("tasks", it) }) { Text(stringResource(R.string.agent_ws_task_result_web)) } }
                    notice.objects("actions").forEach { actionItem ->
                        val target = actionItem.text("target")
                        if (target == "sharing") {
                            val id = actionItem.objectOrNull("params")?.text("submission_id").orEmpty()
                            TextButton({ selectedSubmission = id }, Modifier.testTag("notice-submission-$id")) {
                                Text(stringResource(R.string.sharing_view))
                            }
                        } else if (target.isNotBlank()) TextButton({ openAction(target, actionItem.objectOrNull("params")) }) {
                            Text(localizeNoticeActionLabel(actionItem.text("label")).ifBlank { stringResource(R.string.agent_ws_view_result) })
                        }
                    }
                    if (isRevertibleAppliedNotice(notice)) {
                        TextButton(
                            { action.message = null; confirmRevert = notice },
                            enabled = canAct,
                            modifier = Modifier.testTag("notice-revert-${notice.text("id")}"),
                        ) { Text(stringResource(R.string.agent_ws_revert)) }
                    }
                    if (notice.text("read_at").isBlank()) TextButton({ scope.launch { action.run { vm.agent.readNotification(notice.text("id")) } } }, enabled = canAct,
                        modifier = Modifier.testTag("notice-read-${notice.text("id")}")) { Text(stringResource(R.string.agent_ws_mark_read)) }
                }
            }
        }
        if (valid && state.supported == true && visible.isEmpty() && state.error == null) item { AgentEmpty(when (filter) { "unread" -> stringResource(R.string.agent_ws_empty_notifications_unread); "read" -> stringResource(R.string.agent_ws_empty_notifications_read); else -> stringResource(R.string.agent_ws_empty_notifications_all) }) }
        item { Spacer(Modifier.height(WildStringSpacing.section)) }
    }
    confirmRevert?.let { target ->
        DraftRevertConfirmDialog(
            summary = localizeNoticeSummary(target.text("summary")),
            action = action,
            confirmTag = "notice-revert-confirm",
            dismiss = { if (!action.busy) confirmRevert = null },
            onConfirm = {
                scope.launch {
                    action.run {
                        vm.agent.revertDraft(target.text("draft_id"), target.number("draft_version"))
                        confirmRevert = null
                        action.message = AppLanguage.string(R.string.agent_ws_reverted_notice)
                    }
                }
            },
        )
    }
}

@Composable internal fun AgentDrafts(vm: MusicViewModel, selectedId: String?) {
    var drafts by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    var filter by rememberSaveable { mutableStateOf("pending") }
    val scope = rememberCoroutineScope(); val action = remember { FeatureAction() }
    fun isPending(draft: JsonObject) = draft.text("status") in listOf("pending", "approved")
    suspend fun load() {
        drafts = vm.agent.all("drafts")
        selectedId?.let { id ->
            selected = drafts.firstOrNull { it.text("id") == id } ?: vm.agent.request("drafts/$id")
            filter = if (selected?.let(::isPending) == true) "pending" else "history"
        }
    }
    val visible = drafts.filter { when (filter) { "pending" -> isPending(it); "history" -> !isPending(it); else -> true } }
        .sortedWith(compareByDescending<JsonObject> { it.text("updated_at").ifBlank { it.text("created_at") } }.thenByDescending { it.text("id") })
    LaunchedEffect(selectedId) { action.run { load() }; if (action.message == AppLanguage.string(R.string.completed) || action.message == "\u5df2\u5b8c\u6210") action.message = null }
    val showSkeleton = delayedSkeleton(action.busy && drafts.isEmpty())
    LazyColumn(Modifier.fillMaxSize().testTag("agent-drafts"), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.agent_ws_drafts_title), Modifier.weight(1f), fontWeight = FontWeight.Medium); IconButton({ scope.launch { action.run { load() } } }, enabled = !action.busy) { Icon(Icons.Default.Refresh, stringResource(R.string.agent_ws_refresh_drafts)) } }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("pending" to stringResource(R.string.agent_ws_drafts_tab_pending, drafts.count(::isPending)), "history" to stringResource(R.string.agent_ws_drafts_tab_history, drafts.count { !isPending(it) }), "all" to stringResource(R.string.agent_ws_filter_all)).forEach { (key, label) ->
                    FilterChip(filter == key, { filter = key }, { Text(label) }, modifier = Modifier.testTag("draft-filter-$key"))
                }
            }
            Text(stringResource(R.string.agent_ws_drafts_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ActionStatus(action)
        }
        if (showSkeleton) item { AgentSkeleton() }
        if (!action.busy && visible.isEmpty() && action.message == null) item { AgentEmpty(when (filter) { "pending" -> stringResource(R.string.agent_ws_empty_drafts_pending); "history" -> stringResource(R.string.agent_ws_empty_drafts_history); else -> stringResource(R.string.agent_ws_empty_drafts_all) }) }
        items(visible, key = { it.text("id") }) { draft ->
            val kindLabel = uploadedCoverTarget(draft) ?: draftKindLabel(draft.text("kind"))
            AgentCard {
                Text(draft.text("title"), fontWeight = FontWeight.SemiBold)
                if (kindLabel != null) {
                    Text(kindLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(draftLabel(draft.text("status")), color = MaterialTheme.colorScheme.tertiary)
                AgentTrace(draft)
                TextButton({ selected = draft }, Modifier.testTag("draft-open-${draft.text("id")}")) {
                    Text(stringResource(if (isProcessedDraftStatus(draft.text("status"))) R.string.agent_ws_view_change else R.string.agent_ws_view_diff_and_evidence))
                }
            }
        }
    }
    selected?.let { current -> AgentDraftDetail(vm, current, { selected = null }) { updated -> selected = updated; drafts = drafts.map { if (it.text("id") == updated.text("id")) updated else it } } }
}

internal fun fieldName(key: String) = mapOf("title" to AppLanguage.string(R.string.agent_ws_field_title), "artists" to AppLanguage.string(R.string.agent_ws_field_artists), "album" to AppLanguage.string(R.string.agent_ws_field_album), "album_artists" to AppLanguage.string(R.string.agent_ws_field_album_artists), "track_number" to AppLanguage.string(R.string.agent_ws_field_track_number), "disc_number" to AppLanguage.string(R.string.agent_ws_field_disc_number), "genre" to AppLanguage.string(R.string.agent_ws_field_genre), "date" to AppLanguage.string(R.string.agent_ws_field_date), "lyricists" to AppLanguage.string(R.string.agent_ws_field_lyricists), "composers" to AppLanguage.string(R.string.agent_ws_field_composers), "arrangers" to AppLanguage.string(R.string.agent_ws_field_arrangers), "name" to AppLanguage.string(R.string.agent_ws_field_name), "track_ids" to AppLanguage.string(R.string.agent_ws_field_track_ids), "add_track_ids" to AppLanguage.string(R.string.agent_ws_field_add_track_ids), "remove_track_ids" to AppLanguage.string(R.string.agent_ws_field_remove_track_ids))[key] ?: key
internal fun displayValue(value: com.google.gson.JsonElement?): String = when { value == null || value.isJsonNull -> AppLanguage.string(R.string.agent_ws_not_set); value.isJsonPrimitive -> value.asString; value.isJsonArray -> value.asJsonArray.joinToString(" / ") { displayValue(it) }; else -> value.toString() }
private fun JsonObject.arraySize(key: String): Int =
    get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0

internal fun draftKindLabel(kind: String): String? = when (kind) {
    "book_curation" -> AppLanguage.string(R.string.agent_ws_draft_kind_book_curation)
    "book_curation_batch" -> AppLanguage.string(R.string.agent_ws_draft_kind_book_curation_batch)
    "book_rule" -> AppLanguage.string(R.string.agent_ws_draft_kind_book_rule)
    "book_transcript_review" -> AppLanguage.string(R.string.agent_pol_kind_book_transcript)
    "podcast_transcript_review" -> AppLanguage.string(R.string.agent_pol_kind_podcast_transcript)
    "playlist" -> AppLanguage.string(R.string.agent_ws_draft_kind_playlist)
    "metadata" -> AppLanguage.string(R.string.agent_ws_draft_kind_metadata)
    "album_metadata" -> AppLanguage.string(R.string.album_description)
    "metadata_batch" -> AppLanguage.string(R.string.agent_ws_draft_kind_metadata_batch)
    "cover" -> AppLanguage.string(R.string.agent_ws_draft_kind_cover)
    "lyrics" -> AppLanguage.string(R.string.agent_ws_draft_kind_lyrics)
    "lyrics_batch" -> AppLanguage.string(R.string.agent_ws_draft_kind_lyrics_batch)
    "intake" -> AppLanguage.string(R.string.agent_ws_draft_kind_intake)
    else -> null
}

internal fun uploadedCoverTarget(draft: JsonObject): String? {
    if (draft.text("kind") != "cover") return null
    val before = draft.objectOrNull("before") ?: return null
    if (before.text("provider") != "upload") return null
    val payload = draft.getAsJsonObject("payload")
    val target = when {
        payload.has("book_id") -> R.string.ask_book
        payload.has("podcast_id") -> R.string.nav_podcast
        payload.has("album_id") -> R.string.ask_album
        else -> R.string.ask_song
    }
    return AppLanguage.string(R.string.agent_uploaded_cover, AppLanguage.string(target), before.text("title"))
}

internal fun summarizeBookOrRuleDraft(draft: JsonObject): List<String> {
    val payload = draft.objectOrNull("payload")
    val before = draft.objectOrNull("before")
    val lines = mutableListOf<String>()
    when (draft.text("kind")) {
        "book_curation" -> {
            before?.text("book_title")?.takeIf { it.isNotBlank() }?.let { lines += it }
            val metadataCount = payload?.objectOrNull("metadata")?.size() ?: 0
            val chapterCount = payload?.arraySize("chapters") ?: 0
            val skippedCount = payload?.arraySize("skipped_files") ?: 0
            lines += AppLanguage.string(R.string.agent_ws_book_curation_changes, metadataCount, chapterCount, skippedCount)
        }
        "book_curation_batch" -> {
            val itemCount = payload?.takeIf { it.get("items")?.isJsonArray == true }?.arraySize("items")
                ?: before?.objects("items")?.size
                ?: 0
            lines += AppLanguage.string(R.string.agent_ws_book_batch_count, itemCount)
            val sampleTitles = before?.objects("items").orEmpty()
                .mapNotNull { it.text("book_title").takeIf(String::isNotBlank) }
                .distinct()
                .take(3)
            if (sampleTitles.isNotEmpty()) {
                lines += AppLanguage.string(R.string.agent_ws_book_batch_sample, sampleTitles.joinToString(" · "))
            }
        }
        "book_rule" -> {
            val libraryLabel = listOf(
                before?.text("library_name"),
                before?.text("library_id"),
                payload?.text("library_id"),
            ).firstOrNull { !it.isNullOrBlank() }
            if (!libraryLabel.isNullOrBlank()) {
                lines += AppLanguage.string(R.string.agent_ws_book_rule_library, libraryLabel)
            }
            val proposed = payload?.objectOrNull("proposed_rules")
            val aliasCount = proposed?.objectOrNull("series_aliases")?.size() ?: 0
            val noiseCount = proposed?.arraySize("noise_words") ?: 0
            lines += AppLanguage.string(R.string.agent_ws_book_rule_summary, aliasCount, noiseCount)
            lines += if (payload?.flag("apply_to_existing") == true) {
                val evidenceCount = payload.arraySize("book_ids")
                AppLanguage.string(R.string.agent_ws_book_rule_apply_existing, evidenceCount)
            } else {
                AppLanguage.string(R.string.agent_ws_book_rule_future_only)
            }
        }
    }
    return lines
}

internal fun isProcessedDraftStatus(status: String): Boolean = status in setOf("applied", "reverted", "rejected")

internal fun isRevertibleAppliedNotice(notice: JsonObject): Boolean =
    notice.text("event_type") == "draft.applied" &&
        notice.text("draft_status") == "applied" &&
        notice.flag("draft_revertible") &&
        notice.text("draft_id").isNotBlank() &&
        notice.number("draft_version") >= 1L

internal fun summarizeProcessedDraft(draft: JsonObject): List<String> {
    val kind = draft.text("kind")
    if (kind in setOf("book_curation", "book_curation_batch", "book_rule")) {
        val lines = summarizeBookOrRuleDraft(draft).toMutableList()
        if (draft.objectOrNull("result")?.text("application_mode") == "automatic") {
            lines += AppLanguage.string(R.string.agent_ws_applied_by_auto_policy)
        }
        draft.text("reverted_at").takeIf { it.isNotBlank() }?.let {
            lines += AppLanguage.string(R.string.agent_ws_reverted_at, localAgentTime(it))
        }
        return lines
    }
    val payload = draft.objectOrNull("payload")
    val before = draft.objectOrNull("before")
    val result = draft.objectOrNull("result")
    val lines = mutableListOf<String>()
    when (kind) {
        "metadata_batch", "cover", "lyrics_batch" -> {
            uploadedCoverTarget(draft)?.let { lines += it }
            val count = result?.number("track_count")?.takeIf { it > 0 }?.toInt()
                ?: result?.arraySize("track_ids")?.takeIf { it > 0 }
                ?: (if (kind == "cover") payload?.arraySize("targets") else payload?.arraySize("items"))
                ?: 0
            if (count > 0) lines += AppLanguage.string(R.string.agent_ws_change_track_count, count)
            if (kind == "metadata_batch") {
                val fields = payload?.objects("items").orEmpty()
                    .flatMap { it.objectOrNull("overrides")?.keySet().orEmpty() }
                    .distinct()
                    .take(4)
                    .map(::fieldName)
                if (fields.isNotEmpty()) lines += AppLanguage.string(R.string.agent_ws_change_fields, fields.joinToString(" · "))
            }
        }
        "metadata" -> {
            before?.text("title")?.takeIf { it.isNotBlank() }?.let {
                lines += AppLanguage.string(R.string.agent_ws_track_label, it)
            }
            val fields = payload?.objectOrNull("overrides")?.keySet().orEmpty().take(4).map(::fieldName)
            if (fields.isNotEmpty()) lines += AppLanguage.string(R.string.agent_ws_change_fields, fields.joinToString(" · "))
        }
        "lyrics" -> {
            before?.text("title")?.takeIf { it.isNotBlank() }?.let {
                lines += AppLanguage.string(R.string.agent_ws_track_label, it)
            }
        }
        "book_transcript_review", "podcast_transcript_review" -> {
            val container = before?.text("book_title").orEmpty().ifBlank { before?.text("podcast_title").orEmpty() }
            val unit = before?.text("chapter_title").orEmpty().ifBlank { before?.text("episode_title").orEmpty() }
            listOf(container, unit).filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.let {
                lines += it.joinToString(" · ")
            }
            val patchCount = payload?.arraySize("patches") ?: 0
            if (patchCount > 0) lines += AppLanguage.string(R.string.book_review_summary_patches, patchCount)
        }
        "intake" -> {
            before?.text("source_path")?.takeIf { it.isNotBlank() }?.let {
                lines += AppLanguage.string(R.string.agent_ws_intake_source_hint, it)
            }
        }
        "playlist" -> {
            payload?.text("name").orEmpty().ifBlank { before?.text("name").orEmpty() }
                .takeIf { it.isNotBlank() }?.let { lines += it }
            val count = payload?.arraySize("track_ids")?.takeIf { it > 0 }
                ?: ((payload?.arraySize("add_track_ids") ?: 0) + (payload?.arraySize("remove_track_ids") ?: 0))
            if (count > 0) lines += AppLanguage.string(R.string.agent_ws_change_track_count, count)
        }
    }
    if (result?.text("application_mode") == "automatic") {
        lines += AppLanguage.string(R.string.agent_ws_applied_by_auto_policy)
    }
    draft.text("reverted_at").takeIf { it.isNotBlank() }?.let {
        lines += AppLanguage.string(R.string.agent_ws_reverted_at, localAgentTime(it))
    }
    return lines
}

@Composable
private fun DraftRevertConfirmDialog(
    summary: String,
    action: FeatureAction,
    confirmTag: String,
    dismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.agent_ws_revert_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (summary.isNotBlank()) Text(summary)
                Text(stringResource(R.string.agent_ws_revert_confirm_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ActionStatus(action)
            }
        },
        confirmButton = {
            TextButton(onConfirm, enabled = !action.busy, destructive = true, modifier = Modifier.testTag(confirmTag)) {
                Text(stringResource(R.string.agent_ws_confirm_revert))
            }
        },
        dismissButton = {
            TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_cancel)) }
        },
    )
}

internal fun draftWebLink(endpoint: okhttp3.HttpUrl?, id: String, task: Boolean = false): String? {
    if (endpoint == null || !id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return null
    val section = if (task) "tasks" else "drafts"
    return endpoint.newBuilder().fragment("agent/$section/$id").build().toString()
}

internal fun managementWebLink(endpoint: okhttp3.HttpUrl?) =
    endpoint?.newBuilder()?.setQueryParameter("manage", "1")?.build()?.toString()

@Composable
internal fun WebManagement(vm: MusicViewModel, taskId: String? = null, compact: Boolean = false) {
    val endpoint = vm.repository.session.endpoint
    val uri = if (taskId == null) managementWebLink(endpoint) else draftWebLink(endpoint, taskId, task = true)
    if (compact) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            WebLinkActions(uri, R.string.manage_open_web)
        }
    } else {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            SettingsGroup {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.manage_on_web), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    WebLinkActions(uri, R.string.manage_open_web)
                }
            }
        }
    }
}

internal val webReviewKinds = setOf(
    "metadata", "metadata_batch", "cover", "lyrics", "lyrics_batch", "intake", "book_curation", "book_curation_batch", "book_rule",
)

@Composable
internal fun DraftWebActions(vm: MusicViewModel, draft: JsonObject) {
    if (draft.text("kind") !in webReviewKinds) return
    WebLinkActions(draftWebLink(vm.repository.session.endpoint, draft.text("id")), R.string.review_web)
}

@Composable
private fun WebLinkActions(uri: String?, openLabel: Int) {
    val browser = LocalUriHandler.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var feedback by remember(uri) { mutableStateOf<Int?>(null) }
    if (uri == null) {
        Text(stringResource(R.string.review_invalid), color = MaterialTheme.colorScheme.error)
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({
            try {
                browser.openUri(uri)
                feedback = null
            } catch (_: IllegalArgumentException) { feedback = R.string.review_browser }
            catch (_: android.content.ActivityNotFoundException) { feedback = R.string.review_browser }
        }, shape = WildStringShapes.control, colors = tonalActionColors()) { Text(stringResource(openLabel)) }
        OutlinedButton({
            context.getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("WildString", uri))
            feedback = R.string.review_copied
        }, shape = WildStringShapes.control) { Text(stringResource(R.string.review_copy)) }
    }
    feedback?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable private fun AgentDraftDetail(vm: MusicViewModel, initial: JsonObject, dismiss: () -> Unit, updated: (JsonObject) -> Unit) {
    var draft by remember(initial.text("id"), initial.number("version")) { mutableStateOf(initial) }
    var confirmRevert by remember { mutableStateOf(false) }
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope()
    val kind = draft.text("kind")
    val processed = isProcessedDraftStatus(draft.text("status"))
    val revertible = draft.text("status") == "applied" && draft.flag("revertible")
    if (kind in setOf("book_curation", "book_curation_batch", "book_rule") && !processed) {
        val kindLabel = draftKindLabel(kind)
        val summaryLines = remember(draft) { summarizeBookOrRuleDraft(draft) }
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(draft.text("title")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (kindLabel != null && kindLabel != draft.text("title")) {
                        Text(kindLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(draftLabel(draft.text("status")), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                    summaryLines.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        stringResource(R.string.book_curation_review_on_web),
                        modifier = Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    AgentTrace(draft)
                    DraftWebActions(vm, draft)
                }
            },
            confirmButton = {
                TextButton(dismiss) { Text(stringResource(R.string.close)) }
            },
        )
        return
    }
    if (kind in webReviewKinds && !processed) {
        AlertDialog(onDismissRequest = dismiss,
            title = { Text(draft.text("title")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    uploadedCoverTarget(draft)?.let { Text(it) }
                    Text(stringResource(R.string.manage_on_web))
                    DraftWebActions(vm, draft)
                }
            },
            confirmButton = { TextButton(dismiss) { Text(stringResource(R.string.close)) } })
        return
    }
    if (processed && kind !in setOf("playlist", "album_metadata", "book_transcript_review", "podcast_transcript_review")) {
        val detailScroll = rememberScrollState()
        if (confirmRevert) {
            DraftRevertConfirmDialog(
                summary = draft.text("title"),
                action = action,
                confirmTag = "draft-revert-confirm",
                dismiss = { if (!action.busy) confirmRevert = false },
                onConfirm = {
                    scope.launch {
                        action.run {
                            draft = vm.agent.revertDraft(draft.text("id"), draft.number("version"))
                            updated(draft)
                            confirmRevert = false
                            action.message = AppLanguage.string(R.string.agent_ws_reverted_notice)
                        }
                    }
                },
            )
        } else {
            val kindLabel = draftKindLabel(kind)
            val summaryLines = remember(draft) { summarizeProcessedDraft(draft) }
            AlertDialog(
                onDismissRequest = { if (!action.busy) dismiss() },
                title = { Text(draft.text("title")) },
                text = {
                    Column(Modifier.heightIn(max = 500.dp).verticalScroll(detailScroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (kindLabel != null && kindLabel != draft.text("title")) {
                            Text(kindLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(draftLabel(draft.text("status")), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                        summaryLines.forEach { line -> Text(line, style = MaterialTheme.typography.bodyMedium) }
                        if (draft.text("status") == "applied" && !draft.flag("revertible")) {
                            Text(stringResource(R.string.agent_ws_not_revertible_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        DraftWebActions(vm, draft)
                        AgentTrace(draft)
                        ActionStatus(action)
                    }
                },
                confirmButton = {
                    if (revertible) {
                        TextButton({ action.message = null; confirmRevert = true }, enabled = !action.busy, destructive = true, modifier = Modifier.testTag("draft-revert")) {
                            Text(stringResource(R.string.agent_ws_revert))
                        }
                    } else {
                        TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.close)) }
                    }
                },
                dismissButton = {
                    if (revertible) {
                        TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.close)) }
                    }
                },
            )
        }
        return
    }
    var confirm by remember { mutableStateOf<String?>(null) }
    var tracks by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val payload = draft.getAsJsonObject("payload") ?: JsonObject()
    val before = draft.getAsJsonObject("before") ?: JsonObject()
    val changes = if (draft.text("kind") in listOf("metadata", "intake")) payload.getAsJsonObject("overrides") ?: JsonObject() else payload
    LaunchedEffect(draft.text("id"), draft.number("version")) {
        val ids = (
            payload.getAsJsonArray("track_ids")?.map { it.asString }.orEmpty() +
                payload.getAsJsonArray("add_track_ids")?.map { it.asString }.orEmpty() +
                payload.getAsJsonArray("remove_track_ids")?.map { it.asString }.orEmpty() +
                listOfNotNull(payload.text("track_id").takeIf { it.isNotBlank() })
        ).distinct()
        val names = linkedMapOf<String, String>()
        ids.forEach { id -> try { names[id] = vm.repository.track(id).title } catch (error: CancellationException) { throw error } catch (_: Exception) { names[id] = id } }
        tracks = names
    }
    val detailScroll = rememberScrollState()
    when {
        confirmRevert -> {
            DraftRevertConfirmDialog(
                summary = draft.text("title"),
                action = action,
                confirmTag = "draft-revert-confirm",
                dismiss = { if (!action.busy) confirmRevert = false },
                onConfirm = {
                    scope.launch {
                        action.run {
                            draft = vm.agent.revertDraft(draft.text("id"), draft.number("version"))
                            updated(draft)
                            confirmRevert = false
                            action.message = AppLanguage.string(R.string.agent_ws_reverted_notice)
                        }
                    }
                },
            )
        }
        confirm != null -> AlertDialog(onDismissRequest = { if (!action.busy) confirm = null }, title = { Text(stringResource(R.string.agent_ws_reject_draft_title)) },
            text = { Text(draft.text("title")); ActionStatus(action) },
            confirmButton = { TextButton({ scope.launch { action.run {
                draft = vm.agent.request("drafts/${draft.text("id")}/reject", "POST", jsonBody("version" to draft.number("version")))
                updated(draft); confirm = null; vm.agent.refreshInbox(force = true)
            } } }, enabled = !action.busy, destructive = true, modifier = Modifier.testTag("draft-confirm-reject")) { Text(stringResource(R.string.agent_ws_confirm_reject)) } },
            dismissButton = { TextButton({ confirm = null }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_cancel)) } })
        else -> {
            AlertDialog(onDismissRequest = { if (!action.busy) dismiss() }, title = { Text(draft.text("title")) }, text = {
                Column(Modifier.heightIn(max = 500.dp).verticalScroll(detailScroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(draftLabel(draft.text("status")), color = MaterialTheme.colorScheme.tertiary)
                    if (draft.objectOrNull("result")?.text("application_mode") == "automatic") Text(stringResource(R.string.agent_ws_applied_by_auto_policy), style = MaterialTheme.typography.bodySmall)
                    if (draft.text("kind") == "metadata") Text(stringResource(R.string.agent_ws_track_label, tracks[payload.text("track_id")] ?: stringResource(R.string.agent_ws_unnamed_track)))
                    if (draft.text("kind") == "intake") Text(stringResource(R.string.agent_ws_intake_source_hint, before.text("source_path")))
                    if (draft.text("kind") == "lyrics") {
                        Text(stringResource(R.string.agent_ws_lyrics_song_source, before.text("title"), before.text("provider")))
                        Text(stringResource(R.string.agent_ws_quality_change, lyricLevelLabel(before.objectOrNull("current_quality")).orEmpty(), lyricLevelLabel(before.objectOrNull("candidate_quality")).orEmpty()))
                        Text(stringResource(R.string.agent_ws_offset_ms, payload.number("offset_ms")))
                        Text(stringResource(R.string.agent_ws_match_basis, before.text("match")), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.agent_ws_current_lyrics_preview), fontWeight = FontWeight.Medium)
                        before.objects("current_lines").forEach { Text(it.text("text"), style = MaterialTheme.typography.bodySmall) }
                        Text(stringResource(R.string.agent_ws_candidate_lyrics_preview), fontWeight = FontWeight.Medium)
                        before.objects("candidate_lines").forEach { Text(listOf(it.text("text"), it.text("translation")).filter { v -> v.isNotBlank() }.joinToString(" / "), style = MaterialTheme.typography.bodySmall) }
                    }
                    if (kind in setOf("book_transcript_review", "podcast_transcript_review")) TranscriptReviewDraftBody(draft)
                    if (kind == "album_metadata") {
                        Text(stringResource(R.string.agent_album_target, albumDraftTarget(before, payload)),
                            modifier = Modifier.testTag("album-draft-target"), fontWeight = FontWeight.Medium)
                        Text(stringResource(R.string.album_before), style = MaterialTheme.typography.labelLarge)
                        Text(before.text("description").ifBlank { stringResource(R.string.album_none) })
                        Text(stringResource(R.string.album_after), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.tertiary)
                        Text(payload.text("description").ifBlank { stringResource(R.string.album_none) })
                    } else changes.entrySet().filter { draft.text("kind") !in listOf("lyrics", "lyrics_batch", "cover", "metadata_batch", "book_transcript_review", "podcast_transcript_review") && it.key !in listOf("track_id", "metadata_version", "playlist_id", "playlist_version", "operation", "file_version", "candidate_id") }.forEach { (field, value) ->
                        Text(fieldName(field), fontWeight = FontWeight.Medium)
                        if (field in listOf("track_ids", "add_track_ids", "remove_track_ids")) {
                            value.asJsonArray.forEachIndexed { index, id -> Text("${index + 1}. ${tracks[id.asString] ?: stringResource(R.string.agent_ws_unnamed_track)}", style = MaterialTheme.typography.bodySmall) }
                        } else Text(stringResource(R.string.agent_ws_field_value_change, displayValue(before.get(field)), displayValue(value)), style = MaterialTheme.typography.bodyMedium)
                    }
                    draft.objects("evidence").forEach { evidence -> Text(stringResource(R.string.agent_ws_evidence_format, evidence.text("source"), evidence.text("summary")), style = MaterialTheme.typography.bodySmall); evidence.text("url").takeIf { it.isNotBlank() }?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.labelSmall) } } }
                    Text(stringResource(R.string.agent_ws_draft_version_hint, draft.number("version")), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    draft.objectOrNull("result")?.text("automatic_error")?.takeIf { it.isNotBlank() }?.let { Text(stringResource(R.string.agent_ws_automatic_apply_error, agentError(409, it)), color = MaterialTheme.colorScheme.error) }
                    if (draft.text("kind") in listOf("metadata_batch", "lyrics_batch", "intake")) Text(stringResource(R.string.agent_ws_batch_intake_web_hint), style = MaterialTheme.typography.bodySmall)
                    AgentTrace(draft)
                    DraftWebActions(vm, draft)
                    ActionStatus(action)
                }
            }, confirmButton = {
                if (kind == "album_metadata" && !processed) {
                    val approved = draft.text("status") == "approved"
                    TextButton({
                        scope.launch {
                            action.run {
                                val id = draft.text("id")
                                val version = draft.number("version")
                                val body = jsonBody("version" to version, "preview_digest" to draft.text("preview_digest"))
                                if (approved) body.addProperty("idempotency_key", "android-$id-$version")
                                val operation = if (approved) "apply" else "approve"
                                draft = vm.agent.request("drafts/$id/$operation", "POST", body)
                                updated(draft)
                                vm.agent.refreshInbox(force = true)
                            }
                        }
                    }, enabled = !action.busy && draft.text("preview_digest").isNotBlank(),
                        modifier = Modifier.testTag("draft-confirm")) {
                        Text(stringResource(if (approved) R.string.books_candidate_apply else R.string.album_approve))
                    }
                } else if (draft.text("status") in listOf("pending", "approved") && draft.text("kind") !in listOf("metadata_batch", "lyrics_batch", "intake")) TextButton({ scope.launch { action.run {
                    draft = vm.acceptDraft(draft)
                    updated(draft)
                } } }, enabled = !action.busy, modifier = Modifier.testTag("draft-confirm")) { Text(stringResource(R.string.agent_ws_accept_and_apply)) }
                else if (revertible) TextButton({ action.message = null; confirmRevert = true }, enabled = !action.busy, destructive = true, modifier = Modifier.testTag("draft-revert")) { Text(stringResource(R.string.agent_ws_revert)) }
            }, dismissButton = { Row { if (draft.text("status") in listOf("pending", "approved")) TextButton({ confirm = "reject" }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_reject)) }; TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_close)) } } })
        }
    }
}

@Composable
internal fun TranscriptReviewDraftBody(draft: JsonObject, modifier: Modifier = Modifier) {
    val payload = draft.objectOrNull("payload") ?: JsonObject()
    val before = draft.objectOrNull("before") ?: JsonObject()
    val container = before.text("book_title").ifBlank { before.text("podcast_title") }
    val unit = before.text("chapter_title").ifBlank { before.text("episode_title") }
    val patches = payload.objects("patches")
    val beforePatches = before.objects("patches")
    val aliases = payload.objects("speaker_aliases")
    val beforeAliases = before.objects("speaker_aliases")
    val refBookTitle = before.text("reference_book_title")
    Column(modifier.fillMaxWidth().testTag("transcript-review-body"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val header = listOf(container, unit).filter { it.isNotBlank() }.joinToString(" · ")
        if (header.isNotBlank()) Text(header, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(
            stringResource(R.string.book_review_summary_patches, patches.size),
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (refBookTitle.isNotBlank()) {
            Text(
                stringResource(R.string.book_review_reference_tag, refBookTitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (aliases.isNotEmpty()) {
            Text(stringResource(R.string.book_review_speaker_aliases), style = MaterialTheme.typography.labelLarge)
            aliases.forEachIndexed { idx, alias ->
                val prev = beforeAliases.getOrNull(idx)?.text("speaker").orEmpty()
                Text(
                    stringResource(R.string.agent_ws_field_value_change, prev, alias.text("speaker")),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        patches.forEachIndexed { idx, patch ->
            val old = beforePatches.getOrNull(idx)
            val startMs = ((old?.get("start")?.asDouble ?: 0.0) * 1000.0).toLong()
            val endMs = ((old?.get("end")?.asDouble ?: 0.0) * 1000.0).toLong()
            val speaker = old?.text("speaker").orEmpty()
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().testTag("transcript-patch-$idx"),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${formatTime(startMs)} – ${formatTime(endMs)}",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (speaker.isNotBlank()) {
                            Text(speaker, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    val oldText = old?.text("text").orEmpty()
                    if (oldText.isNotBlank()) {
                        Text(stringResource(R.string.book_review_original_asr), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(oldText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val suggested = patch.text("text")
                    if (suggested.isNotBlank()) {
                        Text(stringResource(R.string.book_review_suggested), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                        Text(suggested, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}

internal fun generateFollowUpSuggestions(content: String, allowSearch: Boolean): List<Pair<String, String>> {
    val result = mutableListOf<Pair<String, String>>()
    val text = content.lowercase()

    // 1. 联网查询建议
    if (allowSearch && (text.contains("联网") || text.contains("平台") || text.contains("全网") || text.contains("日期") || text.contains("榜单") || text.contains("具体平台") || text.contains("未能"))) {
        result.add(AppLanguage.string(R.string.agent_ws_suggestion_web_search) to AppLanguage.string(R.string.agent_ws_suggestion_web_search_prompt))
    }

    // 2. 歌单整理建议
    if (text.contains("歌单") || text.contains("做歌单") || text.contains("整理") || text.contains("合并") || text.contains("版本") || text.contains("《") || text.contains("收藏")) {
        result.add(AppLanguage.string(R.string.agent_ws_suggestion_playlist) to AppLanguage.string(R.string.agent_ws_suggestion_playlist_prompt))
    }

    // 3. 歌曲播放建议
    if (text.contains("《") || text.contains("播放次数") || text.contains("首") || text.contains("专辑")) {
        result.add(AppLanguage.string(R.string.agent_ws_suggestion_play) to AppLanguage.string(R.string.agent_ws_suggestion_play_prompt))
    }

    // 4. 风格拓展
    if (text.contains("风格") || text.contains("艺人") || text.contains("歌手") || text.contains("摇滚") || text.contains("民谣") || text.contains("流行")) {
        result.add(AppLanguage.string(R.string.agent_ws_suggestion_style) to AppLanguage.string(R.string.agent_ws_suggestion_style_prompt))
    } else {
        result.add(AppLanguage.string(R.string.agent_ws_suggestion_background) to AppLanguage.string(R.string.agent_ws_suggestion_background_prompt))
    }

    return result.distinctBy { it.first }.take(3)
}

internal fun summarizeConversationTitle(userText: String): String {
    val raw = userText.trim().replace(Regex("\\s+"), " ")
    if (raw.isEmpty()) return AppLanguage.string(R.string.agent_ws_conversation_new)
    var cleaned = raw.replace(
        Regex("^(?:请帮我|帮我|麻烦帮我|麻烦你|麻烦|请问一下|请问|我想让你|我想请你|我想|能不能帮我|能不能|可以帮我|可以|能否帮我|能否|试试这样问我[：:]?)\\s*"),
        ""
    ).trim()
    if (Regex("^查漏补缺[：:]\\s*").containsMatchIn(cleaned)) {
        val topic = cleaned
            .replace(Regex("^查漏补缺[：:]\\s*"), "")
            .replace(Regex("(?:我缺了哪几首|缺了哪几首|缺哪几首|有哪些缺口|缺哪些|我还没有)[？?！!。.]*$"), "")
            .trim()
        if (topic.isNotEmpty()) {
            cleaned = "${topic.take(18).trimEnd()} " + AppLanguage.string(R.string.agent_ws_gap_analysis)
        }
    } else {
        cleaned = cleaned.replace(
            Regex("(?:我缺了哪几首|缺了哪几首|缺哪几首|好吗|可以吗|行吗|好不好|谢谢|一下吧|一下)[？?！!。.]*$"),
            ""
        ).trim()
    }
    cleaned = cleaned.trim(' ', '\t', '\r', '\n', '，', ',', '。', '！', '？', '?', '!', '：', ':', '；', ';', '、', '“', '”', '"', '\'', '‘', '’')
    var firstClause = cleaned.split(Regex("[。！？?!\\n；;]")).firstOrNull()?.trim(' ', '\t', '，', ',', '：', ':').orEmpty()
    if (firstClause.length > 20 && firstClause.contains(Regex("[，,]"))) {
        val subClause = firstClause.split(Regex("[，,]")).firstOrNull()?.trim().orEmpty()
        if (subClause.length >= 4) firstClause = subClause
    }
    val candidate = firstClause.ifEmpty { cleaned.ifEmpty { raw } }
    return if (candidate.length > 24) {
        candidate.take(24).trimEnd(' ', '\t', '，', ',', '：', ':', '、') + "…"
    } else {
        candidate.ifEmpty { AppLanguage.string(R.string.agent_ws_conversation_new) }
    }
}

internal fun catalogGapArtist(content: String): String? {
    if (listOf("查漏补缺", "缺哪几首", "代表作").none(content::contains)) return null
    return listOf("许嵩", "周杰伦", "陈奕迅", "林俊杰", "王菲", "落日飞车").singleOrNull(content::contains)
}

@Composable internal fun AgentChat(
    vm: MusicViewModel,
    onNotifications: (() -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
    unread: Int = 0,
    onPlayer: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    incoming: AssistantEntry? = null,
    consumed: () -> Unit = {},
    standalone: Boolean = false,
    openDraft: (String) -> Unit,
) {
    val links = LocalUriHandler.current
    var showSummary by remember { mutableStateOf(false) }
    var conversations by remember { mutableStateOf<List<JsonObject>>(emptyList()) }; var conversation by remember { mutableStateOf<JsonObject?>(null) }
    val connections = LocalAssistantModels.current
    val access = LocalAiAccess.current
    val exhausted = access?.remaining == 0L
    val allowSearch = access?.searchAvailable == true && access.searchEnabled
    val refreshAccess = LocalRefreshAiAccess.current
    if (connections.isEmpty()) return
    var selectedModel by rememberSaveable { mutableStateOf<String?>(null) }
    val role = conversation?.text("model_role").orEmpty().ifBlank { "auto" }
    val locale = companionLocale()
    var input by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    fun fillPrompt(prompt: String) { input = TextFieldValue(prompt, TextRange(prompt.length)) }
    var history by remember { mutableStateOf(false) }
    var selectedConversationId by rememberSaveable { mutableStateOf((incoming as? ContinueConversation)?.id) }
    var topic by rememberSaveable { mutableStateOf(incoming as? AssistantTopic) }
    var restoringConversation by remember { mutableStateOf(selectedConversationId != null) }
    val messagesScroll = rememberLazyListState()
    val historyScroll = rememberLazyListState()
    var gapArtist by remember { mutableStateOf<String?>(null) }
    fun selectConversation(value: JsonObject?) {
        if (selectedConversationId != value?.text("id")) gapArtist = null
        conversation = value
        selectedConversationId = value?.text("id")
    }
    var deleting by remember { mutableStateOf<JsonObject?>(null) }; var renaming by remember { mutableStateOf<JsonObject?>(null) }
    var title by remember { mutableStateOf("") }; var historyMenu by remember { mutableStateOf<String?>(null) }
    var conversationMenu by remember { mutableStateOf(false) }
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope()
    suspend fun loadConversationsWithSummarizedTitles(): List<JsonObject> {
        return vm.agent.all("conversations").map { item ->
            if (item.text("title") == "\u65b0\u5bf9\u8bdd" || item.text("title") == AppLanguage.string(R.string.agent_ws_conversation_new)) {
                runCatching {
                    val detail = if (conversation?.text("id") == item.text("id")) conversation!! else vm.agent.request("conversations/${item.text("id")}")
                    val firstUser = detail.objects("messages").firstOrNull { it.text("role") == "user" }?.text("content").orEmpty()
                    val summarized = summarizeConversationTitle(firstUser)
                    if (summarized.isNotBlank() && summarized != "\u65b0\u5bf9\u8bdd" && summarized != AppLanguage.string(R.string.agent_ws_conversation_new)) {
                        val patched = vm.agent.request("conversations/${item.text("id")}", "PATCH", jsonBody("title" to summarized))
                        if (conversation?.text("id") == item.text("id")) selectConversation(patched)
                        patched
                    } else item
                }.getOrDefault(item)
            } else item
        }
    }
    LaunchedEffect(Unit) {
        if (incoming != null) consumed()
        action.run {
            selectedConversationId?.let { selectConversation(vm.agent.request("conversations/$it")) }
            conversations = loadConversationsWithSummarizedTitles()
        }
        restoringConversation = false
        if (action.message == AppLanguage.string(R.string.completed) || action.message == "\u5df2\u5b8c\u6210") action.message = null
    }
    val running = conversation?.objects("runs")?.any { it.text("status") == "running" } == true
    val playback by vm.state.collectAsStateWithLifecycle()
    val handoffClearance = if (playback.handoff != null && !playback.playing) 72.dp else 0.dp
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, conversation?.text("id"), action.busy, running, playback.account?.profile) {
        val id = conversation?.text("id") ?: return@LaunchedEffect
        if (!action.busy && !running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(650)
                try {
                    val latest = vm.agent.request("conversations/$id")
                    if (conversation?.text("id") == id) selectConversation(latest)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* The send operation retains its diagnostic. */ }
            }
        }
    }
    val pageChrome = standalone || onNotifications != null || onSettings != null
    val historyContent: @Composable (Modifier) -> Unit = { modifier ->
        LazyColumn(modifier.testTag("agent-history"), state = historyScroll) {
            item {
                if (action.busy || (!action.message.isNullOrBlank() && action.message != AppLanguage.string(R.string.completed) && action.message != "\u5df2\u5b8c\u6210")) ActionStatus(action)
            }
            if (conversations.isEmpty() && !action.busy) item { Box(Modifier.padding(horizontal = 16.dp)) { AgentEmpty(stringResource(R.string.agent_ws_empty_history)) } }
            items(conversations, key = { it.text("id") }) { item ->
                ListItem(headlineContent = { Text(item.text("title"), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    colors = ListItemDefaults.colors(containerColor = if (conversation?.text("id") == item.text("id")) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow),
                    modifier = Modifier.testTag("history-open-${item.text("id")}").semantics { selected = conversation?.text("id") == item.text("id") }.clickable(enabled = !action.busy) { topic = null; history = false; scope.launch { action.run { selectConversation(vm.agent.request("conversations/${item.text("id")}")); selectedModel = conversation?.manualModel() } } },
                    trailingContent = { Box {
                        IconButton({ historyMenu = item.text("id") }, enabled = !action.busy, modifier = Modifier.testTag("history-actions-${item.text("id")}")) { Icon(Icons.Default.MoreVert, stringResource(R.string.agent_ws_conversation_actions, item.text("title"))) }
                        DropdownMenu(historyMenu == item.text("id"), { historyMenu = null }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.agent_ws_rename)) }, leadingIcon = { Icon(Icons.Default.Edit, null) }, onClick = { renaming = item; title = item.text("title"); historyMenu = null; action.message = null })
                            DropdownMenuItem(text = { Text(stringResource(R.string.agent_ws_delete)) }, leadingIcon = { Icon(Icons.Default.DeleteOutline, null) }, onClick = { deleting = item; historyMenu = null; action.message = null })
                        }
                    } },
                )
            }
        }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .then(if (pageChrome) Modifier.windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars)) else Modifier),
    ) {
        val split = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad && maxWidth >= 760.dp
        TwoPaneSplitShell(if (split) 240.dp else null,
            Modifier.fillMaxSize().testTag(if (split) "agent-two-pane" else "agent-single-pane"), sidebar = {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.agent_ws_history), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        IconButton({ scope.launch { action.run { conversations = loadConversationsWithSummarizedTitles(); action.message = null } } }, enabled = !action.busy) {
                            Icon(Icons.Default.Refresh, stringResource(R.string.agent_ws_refresh))
                        }
                    }
                    historyContent(Modifier.weight(1f).fillMaxWidth())
                }
            }) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                    val showBack = pageChrome && (playback.canGoBack || onBack != null)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("assistant-toolbar").padding(start = if (showBack) 4.dp else 12.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (showBack) {
                            IconButton(
                                onClick = onBack ?: vm::back,
                                modifier = Modifier.testTag("assistant-back"),
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.agent_ws_back))
                            }
                        }
                        Box(Modifier.weight(1f).testTag("assistant-model"), contentAlignment = Alignment.CenterStart) {
                            AgentConnectionChoice(connections, selectedModel, !action.busy, compact = true) { selectedModel = it }
                        }
                        val historyInMenu = !split && onPlayer != null && onSettings != null
                        fun openHistory() {
                            scope.launch { action.run { conversations = loadConversationsWithSummarizedTitles(); history = true; action.message = null } }
                        }
                        if (!split && !historyInMenu) IconButton(
                            ::openHistory,
                            enabled = !action.busy,
                        ) { Icon(Icons.Default.History, stringResource(R.string.agent_ws_history)) }
                        IconButton({ topic = null; selectConversation(null); input = TextFieldValue() }, enabled = !action.busy) {
                            Icon(Icons.Default.Add, stringResource(R.string.agent_ws_new_chat))
                        }
                        onPlayer?.let { open ->
                            IconButton(open, Modifier.testTag("assistant-paused-player")) {
                                Icon(Icons.Default.PlayArrow, stringResource(R.string.agent_ws_open_paused_player))
                            }
                        }
                        onNotifications?.let { open ->
                            IconButton(open, Modifier.testTag("open-notifications")) {
                                BadgedBox(badge = { if (unread > 0) Badge { Text(if (unread > 99) "99+" else unread.toString()) } }) {
                                    Icon(Icons.Default.NotificationsNone, stringResource(R.string.agent_ws_notifications))
                                }
                            }
                        }
                        if (conversation != null || onSettings != null) Box {
                            IconButton({ conversationMenu = true }) {
                                Icon(Icons.Default.MoreVert, stringResource(R.string.agent_ws_more))
                            }
                            DropdownMenu(conversationMenu, { conversationMenu = false }) {
                                if (historyInMenu) DropdownMenuItem(
                                    text = { Text(stringResource(R.string.agent_ws_history)) },
                                    leadingIcon = { Icon(Icons.Default.History, null) },
                                    enabled = !action.busy,
                                    onClick = { conversationMenu = false; openHistory() },
                                )
                                onSettings?.let { open ->
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.agent_ws_settings)) },
                                        leadingIcon = { Icon(Icons.Default.Settings, null) },
                                        onClick = { conversationMenu = false; open() },
                                    )
                                }
                                conversation?.let { current ->
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.agent_ws_refresh)) },
                                        leadingIcon = { Icon(Icons.Default.Refresh, stringResource(R.string.agent_ws_refresh_conversation)) },
                                        enabled = !action.busy,
                                        onClick = {
                                            conversationMenu = false
                                            scope.launch { action.run { selectConversation(vm.agent.request("conversations/${current.text("id")}")); action.message = null } }
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.agent_ws_delete)) },
                                        leadingIcon = { Icon(Icons.Default.DeleteOutline, stringResource(R.string.agent_ws_delete_conversation)) },
                                        enabled = !action.busy,
                                        onClick = { conversationMenu = false; deleting = current; action.message = null },
                                    )
                                }
                            }
                        }
                    }
                    val allMessages = conversation?.objects("messages") ?: emptyList()
                    val lastAssistantId = allMessages.lastOrNull { it.text("role") == "assistant" }?.text("id")

                    var activeGapData by remember(selectedConversationId) { mutableStateOf<CatalogGapUiData?>(null) }
                    var gapError by remember(selectedConversationId) { mutableStateOf<Int?>(null) }
                    var gapAttempt by remember { mutableIntStateOf(0) }
                    LaunchedEffect(selectedConversationId, gapArtist, gapAttempt) {
                        val artistName = gapArtist ?: return@LaunchedEffect
                        gapError = null
                        try {
                            val json = vm.repository.checkCatalogGaps(artistName)
                            val artist = json.get("artist")?.asString ?: artistName
                            val totalTarget = json.get("total_target")?.asInt ?: 0
                            val matchedCount = json.get("matched_count")?.asInt ?: 0
                            val missingCount = json.get("missing_count")?.asInt ?: 0
                            val coveragePercent = json.get("coverage_percent")?.asInt ?: 0

                            val matched = json.getAsJsonArray("matched")?.mapNotNull { el ->
                                if (!el.isJsonObject) null else {
                                    val obj = el.asJsonObject
                                    MatchedTrackUi(
                                        title = obj.text("matched_title"),
                                        trackId = obj.get("track_id")?.asString ?: "",
                                        album = obj.get("album")?.takeUnless { it.isJsonNull }?.asString,
                                        format = obj.get("format")?.asString ?: "",
                                    )
                                }
                            } ?: emptyList()
                            val missing = json.getAsJsonArray("missing")?.mapNotNull { el ->
                                if (!el.isJsonObject) null else {
                                    val obj = el.asJsonObject
                                    MissingTrackUi(
                                        title = obj.get("title")?.asString ?: "",
                                        album = obj.get("album")?.takeUnless { it.isJsonNull }?.asString ?: "",
                                        year = obj.get("year")?.asString ?: "",
                                        rank = obj.get("rank")?.asInt ?: 0,
                                    )
                                }
                            } ?: emptyList()
                            activeGapData = CatalogGapUiData(artist, totalTarget, matchedCount, missingCount, coveragePercent, matched, missing)
                        } catch (cause: CancellationException) {
                            throw cause
                        } catch (cause: Exception) {
                            gapError = if (cause is retrofit2.HttpException && cause.code() in listOf(401, 403)) {
                                R.string.gap_denied
                            } else R.string.gap_failed
                        }
                    }

                    val prefix = topic?.let { it.prefix(AppLanguage.string(it.kind.label)) + "\n\n" }.orEmpty()
                    val limit = (CHAT_LIMIT - prefix.codePointCount(0, prefix.length)).coerceAtLeast(0)
                    val draft = input.text.trim()
                    val tooLong = draft.codePointCount(0, draft.length) > limit
                    fun canSend() = !exhausted && !action.busy && !running && !tooLong && draft.isNotEmpty()
                    fun sendMessage() {
                        if (!canSend()) return
                        val text = input.text
                        val content = prefix + draft
                        gapArtist = null
                        activeGapData = null
                        gapError = null
                        scope.launch { action.run {
                            var current = conversation ?: vm.agent.request("conversations", "POST", jsonBody("title" to summarizeConversationTitle(text)).withAssistantModel(selectedModel, role)).also { selectConversation(it) }
                            gapArtist = catalogGapArtist(content)
                            gapAttempt++
                            val id = current.text("id")
                            try {
                                current = vm.agent.request("conversations/$id/messages", "POST", jsonBody("content" to content, "locale" to locale).withAssistantModel(selectedModel, role))
                                selectConversation(current)
                                conversations = listOf(current) + conversations.filterNot { it.text("id") == id }
                                input = TextFieldValue()
                                topic = null
                                action.message = null
                                vm.agent.refreshInbox()
                            } catch (error: CancellationException) { throw error }
                            catch (error: Exception) {
                                try { selectConversation(vm.agent.request("conversations/$id")) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { /* The original operation still supplies its diagnostic ID. */ }
                                throw error
                            } finally { refreshAccess() }
                        } }
                    }

                    // Do not clamp a restored scroll anchor against the temporary welcome page.
                    if (restoringConversation) Box(Modifier.weight(1f).fillMaxWidth()) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp).testTag("agent-messages"), state = messagesScroll, verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(top = 2.dp, bottom = 4.dp + handoffClearance)) {
                        conversation?.get("context_summary")?.takeIf { it.isJsonObject }?.asJsonObject?.let { summary -> item {
                            TextButton({ showSummary = !showSummary }) { Text(stringResource(R.string.agent_ws_context_summary_collapsed)) }
                            if (showSummary) { Text(summary.text("summary"), style = MaterialTheme.typography.bodySmall); TextButton({ scope.launch { action.run { val id = conversation!!.text("id"); vm.agent.request("conversations/$id/summary", "DELETE"); selectConversation(vm.agent.request("conversations/$id")) } } }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_clear_summary)) } }
                        } }
                        if (conversation == null && topic == null) item {
                            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    stringResource(R.string.agent_ws_assistant_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(bottom = 4.dp),
                                )
                                listOf(
                                    stringResource(R.string.agent_ws_prompt_example_1),
                                    stringResource(R.string.agent_ws_prompt_example_2),
                                    stringResource(R.string.agent_ws_prompt_example_3),
                                ).forEach { prompt ->
                                    Surface(
                                        onClick = { fillPrompt(prompt) },
                                        enabled = !running && !action.busy && input.text.isBlank(),
                                        shape = MaterialTheme.shapes.medium,
                                        color = MaterialTheme.colorScheme.surface,
                                    ) {
                                        Row(
                                            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            Text(prompt, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                            Icon(Icons.Default.ArrowOutward, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                        gapError?.let { message ->
                            item {
                                Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                                if (message == R.string.gap_failed) {
                                    TextButton(onClick = { gapAttempt++ }) { Text(stringResource(R.string.retry)) }
                                }
                            }
                        }
                        if (gapArtist != null && activeGapData == null && gapError == null) item {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        activeGapData?.let { data -> item {
                            CatalogGapCard(
                                data = data,
                                onPlayTrack = { trackId ->
                                    scope.launch {
                                        try {
                                            val track = vm.repository.track(trackId)
                                            gapError = null
                                            vm.play(listOf(track), 0)
                                        } catch (cause: CancellationException) {
                                            throw cause
                                        } catch (_: Exception) {
                                            gapError = R.string.gap_play_failed
                                        }
                                    }
                                },
                            )
                        } }
                        items(allMessages, key = { it.text("id") }) { message ->
                            val isAssistant = message.text("role") == "assistant"
                            val isLatestAssistant = isAssistant && message.text("id") == lastAssistantId
                            if (isAssistant) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (message.flag("partial")) Text(stringResource(R.string.agent_ws_generating_partial), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    SelectionContainer { AssistantMarkdown(message.text("content")) }
                                    message.objects("sources").forEach { source ->
                                        source.text("url").takeIf { it.startsWith("https://") }?.let { url ->
                                            Box(
                                                modifier = Modifier
                                                    .heightIn(min = 48.dp)
                                                    .clickable { runCatching { links.openUri(url) }.onFailure { action.message = AppLanguage.string(R.string.agent_ws_cannot_open_source) } },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Surface(
                                                    shape = WildStringShapes.row,
                                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                                ) {
                                                    Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                        Icon(Icons.Default.Public, null, modifier = Modifier.size(12.dp), tint = MaterialTheme.colorScheme.primary)
                                                        Text(stringResource(R.string.agent_ws_source_label, source.text("title").ifBlank { url }), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    val runs = conversation?.objects("runs").orEmpty()
                                    val linked = runs.firstOrNull { it.text("id") == message.text("run_id") }
                                        ?: runs.singleOrNull()?.takeIf { message.text("run_id").isBlank() && isLatestAssistant }
                                    linked?.getAsJsonArray("draft_ids")?.forEach { draft ->
                                        key(selectedConversationId, draft.asString) { ReplyDraft(vm, draft.asString, openDraft) }
                                    }
                                    if (isLatestAssistant && !message.flag("partial") && !running) {
                                        val suggestions = remember(message.text("content"), allowSearch) { generateFollowUpSuggestions(message.text("content"), allowSearch) }
                                        if (suggestions.isNotEmpty()) {
                                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                suggestions.forEach { (label, prompt) ->
                                                    SuggestionChip(
                                                        onClick = { fillPrompt(prompt) }, enabled = !action.busy && input.text.isEmpty(),
                                                        label = { Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                                                        shape = WildStringShapes.pill,
                                                        colors = SuggestionChipDefaults.suggestionChipColors(
                                                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                                        ),
                                                        border = null,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                                    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.widthIn(max = 300.dp)) {
                                        SelectionContainer {
                                            Text(message.text("content"), Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                }
                            }
                        }
                        conversation?.objects("runs")?.forEach { run ->
                            val runStatus = run.text("status")
                            val errorCode = run.text("error_code")
                            val failed = errorCode.isNotBlank() || runStatus in setOf("failed", "interrupted")
                            if (!failed) return@forEach
                            item(key = "run-${run.text("id")}") {
                                val mapped = if (errorCode.isNotBlank()) agentError(0, errorCode) else ""
                                val generic = AppLanguage.string(R.string.agent_plat_err_generic, 0)
                                val message = when {
                                    mapped.isNotBlank() && mapped != generic -> mapped
                                    runStatus == "interrupted" -> stringResource(R.string.agent_ws_run_interrupted)
                                    else -> stringResource(R.string.agent_ws_run_failed)
                                }
                                Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                AgentTrace(run)
                            }
                        }
                        item {
                            if (!action.busy && !action.message.isNullOrBlank() && action.message != AppLanguage.string(R.string.completed) && action.message != "\u5df2\u5b8c\u6210") ActionStatus(action)
                        }
                    }
                    conversation?.objects("runs")?.firstOrNull { it.text("status") == "running" }?.let { run ->
                        Text(when (run.text("stage")) { "search" -> stringResource(R.string.agent_ws_stage_search); "tools" -> stringResource(R.string.agent_ws_stage_tools); "writing" -> stringResource(R.string.agent_ws_stage_writing); else -> stringResource(R.string.agent_ws_stage_analyzing) }, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    CompanionPrompts(topic, playback.current?.takeIf { playback.playing }, !action.busy && !running,
                        input.text.isEmpty(), { topic = it }, ::fillPrompt)
                    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
                        TextField(
                            input,
                            { input = it },
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).testTag("agent-chat-input"),
                            placeholder = { Text(stringResource(R.string.agent_ws_chat_placeholder)) },
                            shape = MaterialTheme.shapes.large,
                            maxLines = 4,
                            enabled = !action.busy && !running,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            isError = tooLong,
                            supportingText = when {
                                exhausted -> { { Text(stringResource(R.string.ai_limit_reached)) } }
                                tooLong -> { { DraftLengthError(limit) } }
                                else -> null
                            },
                            // Candidate confirmation can arrive as an IME action. A button tap is explicit.
                            keyboardActions = KeyboardActions(onSend = { if (input.composition == null) sendMessage() }),
                            trailingIcon = {
                                IconButton(
                                    onClick = ::sendMessage,
                                    enabled = canSend(),
                                    modifier = Modifier.testTag("agent-chat-send"),
                                ) {
                                    if (action.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    else Icon(Icons.AutoMirrored.Filled.Send, stringResource(R.string.agent_ws_chat_send))
                                }
                            },
                            colors = TextFieldDefaults.colors(
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                unfocusedIndicatorColor = Color.Transparent,
                                focusedIndicatorColor = MaterialTheme.colorScheme.primary,
                                disabledIndicatorColor = Color.Transparent,
                            ),
                        )
                    }
                }
            }
        }
        if (history && !split) AlertDialog(modifier = Modifier.testTag("agent-history-dialog"), onDismissRequest = { if (!action.busy) history = false }, title = { Text(stringResource(R.string.agent_ws_history_dialog_title)) }, text = {
            historyContent(Modifier.heightIn(max = 400.dp))
        }, confirmButton = { TextButton({ history = false }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_close)) } })
    }
    renaming?.let { item -> AlertDialog(onDismissRequest = { if (!action.busy) renaming = null }, title = { Text(stringResource(R.string.agent_ws_rename_dialog_title)) }, text = {
        Column { OutlinedTextField(title, { title = it.take(200) }, label = { Text(stringResource(R.string.agent_ws_conversation_name_label)) }, singleLine = true, enabled = !action.busy, modifier = Modifier.testTag("conversation-title")); ActionStatus(action) }
    }, confirmButton = { TextButton({ scope.launch { action.run {
        val changed = vm.agent.request("conversations/${item.text("id")}", "PATCH", jsonBody("title" to title.trim()))
        conversations = conversations.map { if (it.text("id") == item.text("id")) changed else it }
        if (conversation?.text("id") == item.text("id")) selectConversation(changed)
        renaming = null
    } } }, enabled = !action.busy && title.isNotBlank()) { Text(stringResource(R.string.agent_ws_save)) } }, dismissButton = { TextButton({ renaming = null }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_cancel)) } }) }
    deleting?.let { item -> AlertDialog(onDismissRequest = { if (!action.busy) deleting = null }, title = { Text(stringResource(R.string.agent_ws_delete_conversation_title)) }, text = {
        Column { Text(stringResource(R.string.agent_ws_delete_conversation_confirm, item.text("title"))); ActionStatus(action) }
    }, confirmButton = { TextButton({ scope.launch { action.run {
        vm.agent.request("conversations/${item.text("id")}", "DELETE")
        if (conversation?.text("id") == item.text("id")) { topic = null; selectConversation(null) }
        conversations = conversations.filterNot { it.text("id") == item.text("id") }; deleting = null
    } } }, enabled = !action.busy, destructive = true) { Text(stringResource(R.string.agent_ws_delete)) } }, dismissButton = { TextButton({ deleting = null }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_cancel)) } }) }
}

/** Every AI entry point uses the same permission-filtered connection list. */
@Composable
internal fun AgentConnectionChoice(
    connections: List<JsonObject>, selected: String?, enabled: Boolean = true,
    compact: Boolean = false, allowLocal: Boolean = false, choose: (String?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val chosen = connections.firstOrNull { it.text("id") == selected }
    val defaultLabel = stringResource(if (allowLocal) R.string.rec_local_rules else R.string.ai_model_auto)
    Column {
        Box {
            TextButton(
                { open = true },
                enabled = enabled,
                modifier = Modifier.testTag("ai-connection-choice").then(
                    if (compact) Modifier.fillMaxWidth().heightIn(min = WildStringSizes.touchTarget) else Modifier
                ),
                contentPadding = if (compact) PaddingValues(horizontal = WildStringSpacing.related) else ButtonDefaults.TextButtonContentPadding,
            ) {
                Text(
                    chosen?.let { "${it.text("name")} · ${it.text("model")}" }
                        ?: if (selected == null) defaultLabel else stringResource(if (allowLocal) R.string.rec_panel_issue_connection else R.string.ask_unavailable),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = compact),
                )
                Icon(Icons.Default.ArrowDropDown, null)
            }
            DropdownMenu(open, { open = false }) {
                DropdownMenuItem(
                    modifier = Modifier.testTag(if (allowLocal) "ai-connection-local" else "ai-connection-auto"),
                    text = { Text(defaultLabel) },
                    onClick = { choose(null); open = false },
                )
                connections.forEach { item ->
                    DropdownMenuItem(
                        modifier = Modifier.testTag("ai-connection-${item.text("id")}"),
                        text = { Text("${item.text("name")} · ${item.text("model")}") },
                        onClick = { choose(item.text("id")); open = false },
                    )
                }
            }
        }
        if (!compact && chosen != null) {
            LocalAiAccess.current?.let { access ->
                Text(aiUsage(access), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
            }
        }
    }
}

internal fun aiUsage(access: AiAccess): String = access.dailyLimit?.let {
    AppLanguage.string(R.string.ai_usage_limited, access.usedToday, it)
} ?: AppLanguage.string(R.string.ai_usage_unlimited, access.usedToday)

@Composable internal fun AgentChannels(vm: MusicViewModel) {
    var targets by remember { mutableStateOf<List<JsonObject>>(emptyList()) }; var deliveries by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var preferences by remember { mutableStateOf<JsonObject?>(null) }; var edit by remember { mutableStateOf(false) }; var add by remember { mutableStateOf(false) }
    var verify by remember { mutableStateOf<JsonObject?>(null) }; var code by remember { mutableStateOf("") }; var deleting by remember { mutableStateOf<JsonObject?>(null) }
    var retry by remember { mutableStateOf<JsonObject?>(null) }; var retention by remember { mutableStateOf("30") }
    val scope = rememberCoroutineScope(); val action = remember { FeatureAction() }
    suspend fun load() {
        targets = vm.agent.all("telegram-targets"); deliveries = vm.agent.all("deliveries"); preferences = vm.agent.request("notification-preferences")
        retention = vm.agent.request("assistant-preferences").number("retention_days", 30).toString()
    }
    LaunchedEffect(Unit) { action.run { load() }; if (action.message == AppLanguage.string(R.string.completed) || action.message == "\u5df2\u5b8c\u6210") action.message = null }
    LazyColumn(
        Modifier.fillMaxSize().testTag("agent-channels"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        item {
            SettingsGroup(stringResource(R.string.agent_ws_in_app_notifications_always_on)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(R.string.agent_ws_in_app_notifications_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            { edit = true },
                            enabled = preferences != null,
                            shape = WildStringShapes.control,
                            colors = tonalActionColors(),
                        ) { Text(stringResource(R.string.agent_ws_telegram_sub_and_quiet)) }
                        OutlinedIconButton({ scope.launch { action.run { load() } } }, enabled = !action.busy) {
                            Icon(Icons.Default.Refresh, stringResource(R.string.agent_ws_refresh_channel_settings))
                        }
                    }
                    ActionStatus(action)
                }
            }
        }
        item {
            SettingsGroup(
                title = stringResource(R.string.agent_ws_telegram_targets),
                trailing = {
                    FilledTonalButton(
                        { add = true },
                        shape = WildStringShapes.control,
                        colors = tonalActionColors(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                        modifier = Modifier.heightIn(min = 36.dp),
                    ) { Text(stringResource(R.string.agent_ws_add)) }
                },
            ) {
                if (targets.isEmpty()) {
                    Text(
                        stringResource(R.string.agent_ws_no_targets),
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    targets.forEachIndexed { idx, target ->
                        if (idx > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(target.text("name"), fontWeight = FontWeight.Medium)
                            Text(
                                if (!target.flag("verified")) stringResource(R.string.agent_ws_target_pending_verify)
                                else if (target.flag("enabled")) stringResource(R.string.agent_ws_target_verified_enabled)
                                else stringResource(R.string.agent_ws_target_verified_disabled),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!target.flag("verified")) FilledTonalButton({ scope.launch { action.run { vm.agent.request("telegram-targets/${target.text("id")}/verify-send", "POST"); verify = target; code = ""; action.message = AppLanguage.string(R.string.agent_ws_verify_code_sent) } } }, enabled = !action.busy, shape = WildStringShapes.control, colors = tonalActionColors()) { Text(stringResource(R.string.agent_ws_send_verify_code)) }
                                else {
                                    FilledTonalButton({ scope.launch { action.run { vm.agent.request("telegram-targets/${target.text("id")}/test", "POST"); action.message = AppLanguage.string(R.string.agent_ws_test_submitted); load() } } }, enabled = !action.busy, shape = WildStringShapes.control, colors = tonalActionColors()) { Text(stringResource(R.string.agent_ws_send_test)) }
                                    OutlinedButton({ scope.launch { action.run { vm.agent.request("telegram-targets/${target.text("id")}", "PATCH", jsonBody("enabled" to !target.flag("enabled"), "version" to target.number("version"))); load() } } }, enabled = !action.busy, shape = WildStringShapes.control) { Text(if (target.flag("enabled")) stringResource(R.string.agent_ws_disable) else stringResource(R.string.agent_ws_enable)) }
                                }
                                OutlinedButton({ deleting = target }, enabled = !action.busy, shape = WildStringShapes.control, colors = destructiveOutlinedColors(), border = destructiveOutlinedBorder()) { Text(stringResource(R.string.agent_ws_delete)) }
                            }
                        }
                    }
                }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.agent_ws_delivery_history)) {
                if (deliveries.isEmpty()) {
                    Text(
                        stringResource(R.string.agent_ws_no_deliveries),
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    deliveries.forEachIndexed { idx, delivery ->
                        if (idx > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(mapOf("queued" to AppLanguage.string(R.string.agent_ws_delivery_status_queued), "sending" to AppLanguage.string(R.string.agent_ws_delivery_status_sending), "retry_wait" to AppLanguage.string(R.string.agent_ws_delivery_status_retry_wait), "sent" to AppLanguage.string(R.string.agent_ws_delivery_status_sent), "failed" to AppLanguage.string(R.string.agent_ws_delivery_status_failed), "unknown" to AppLanguage.string(R.string.agent_ws_delivery_status_unknown), "cancelled" to AppLanguage.string(R.string.agent_ws_delivery_status_cancelled))[delivery.text("status")] ?: delivery.text("status"), fontWeight = FontWeight.Medium)
                            Text(stringResource(R.string.agent_ws_delivery_attempts, delivery.number("attempt")), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            delivery.text("error_code").takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                            AgentTrace(delivery)
                            if (delivery.text("status") in listOf("failed", "unknown", "retry_wait")) {
                                OutlinedButton({ retry = delivery }, enabled = !action.busy, shape = WildStringShapes.control) { Text(stringResource(R.string.agent_ws_retry_delivery)) }
                            }
                        }
                    }
                }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.agent_ws_assistant_history)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        retention,
                        { retention = it.filter(Char::isDigit) },
                        Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.agent_ws_retention_days_label)) },
                        singleLine = true,
                    )
                    Text(
                        stringResource(R.string.agent_ws_retention_days_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        { scope.launch { action.run { vm.agent.request("assistant-preferences", "PUT", jsonBody("retention_days" to (retention.toIntOrNull() ?: 0))) } } },
                        enabled = !action.busy && (retention.toIntOrNull() ?: 0) in 1..365,
                        shape = WildStringShapes.control,
                    ) { Text(stringResource(R.string.agent_ws_save_retention)) }
                }
            }
        }
    }
    if (add) AgentTelegramForm(vm, { add = false }) { scope.launch { action.run { load() } } }
    if (edit && preferences != null) AgentNotificationPreferences(vm, preferences!!, { edit = false }) { scope.launch { action.run { load() } } }
    verify?.let { target -> AlertDialog(onDismissRequest = { verify = null }, title = { Text(stringResource(R.string.agent_ws_verify_target_title)) }, text = { Column {
        Text(stringResource(R.string.agent_ws_verify_target_desc, target.text("name")))
        OutlinedTextField(code, { code = it }, label = { Text(stringResource(R.string.agent_ws_verify_code_label)) }, singleLine = true); ActionStatus(action)
    } }, confirmButton = { TextButton({ scope.launch { action.run { vm.agent.request("telegram-targets/${target.text("id")}/verify", "POST", jsonBody("code" to code.trim())); code = ""; verify = null; load() } } }, enabled = !action.busy && code.isNotBlank()) { Text(stringResource(R.string.agent_ws_verify_and_enable)) } }, dismissButton = { TextButton({ verify = null; code = "" }) { Text(stringResource(R.string.agent_ws_cancel)) } }) }
    deleting?.let { target -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.agent_ws_delete_target_title)) }, text = { Text(stringResource(R.string.agent_ws_delete_target_confirm, target.text("name"))) }, confirmButton = { TextButton({ scope.launch { action.run { vm.agent.request("telegram-targets/${target.text("id")}", "DELETE"); deleting = null; load() } } }, enabled = !action.busy, destructive = true) { Text(stringResource(R.string.agent_ws_delete)) } }, dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.agent_ws_cancel)) } }) }
    retry?.let { delivery -> AlertDialog(onDismissRequest = { retry = null }, title = { Text(stringResource(R.string.agent_ws_resend_delivery_title)) }, text = { Text(if (delivery.text("status") == "unknown") stringResource(R.string.agent_ws_resend_delivery_unknown) else stringResource(R.string.agent_ws_resend_delivery_confirm)) }, confirmButton = { TextButton({ scope.launch { action.run { vm.agent.request("deliveries/${delivery.text("id")}/retry", "POST", jsonBody("acknowledge_unknown" to (delivery.text("status") == "unknown"))); retry = null; load() } } }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_confirm_retry)) } }, dismissButton = { TextButton({ retry = null }) { Text(stringResource(R.string.agent_ws_cancel)) } }) }
}

@Composable private fun AgentTelegramForm(vm: MusicViewModel, dismiss: () -> Unit, saved: () -> Unit) {
    val defaultTgName = stringResource(R.string.agent_ws_default_telegram_name)
    var name by remember { mutableStateOf(defaultTgName) }; var token by remember { mutableStateOf("") }; var chat by remember { mutableStateOf("") }; var topic by remember { mutableStateOf("") }; var direct by remember { mutableStateOf(false) }
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!action.busy) dismiss() }, title = { Text(stringResource(R.string.agent_ws_add_telegram_title)) }, text = {
        Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.agent_ws_name_label)) }, singleLine = true)
            OutlinedTextField(token, { token = it }, label = { Text(stringResource(R.string.agent_ws_bot_token_label)) }, singleLine = true, visualTransformation = PasswordVisualTransformation())
            OutlinedTextField(chat, { chat = it }, label = { Text(stringResource(R.string.agent_ws_chat_id_label)) }, singleLine = true)
            OutlinedTextField(topic, { topic = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.agent_ws_topic_id_label)) }, singleLine = true)
            Row(Modifier.fillMaxWidth().clickable { direct = !direct }, verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.agent_ws_direct_telegram), Modifier.weight(1f)); Switch(direct, { direct = it }) }
            Text(if (direct) stringResource(R.string.agent_ws_direct_telegram_hint) else stringResource(R.string.agent_ws_inherit_proxy_hint), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.agent_ws_telegram_verify_notice), style = MaterialTheme.typography.bodySmall)
            ActionStatus(action)
        }
    }, confirmButton = { TextButton({ scope.launch { action.run {
        vm.agent.request("telegram-targets", "POST", jsonBody("name" to name, "bot_token" to token.trim(), "chat_id" to chat.trim(), "topic_id" to topic.toLongOrNull(), "proxy_mode" to if (direct) "direct" else "inherit", "enabled" to false)); token = ""; saved(); dismiss()
    } } }, enabled = !action.busy && name.isNotBlank() && token.isNotBlank() && chat.isNotBlank()) { Text(stringResource(R.string.agent_ws_save_target)) } }, dismissButton = { TextButton({ token = ""; dismiss() }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_cancel)) } })
}
@Composable private fun AgentNotificationPreferences(vm: MusicViewModel, initial: JsonObject, dismiss: () -> Unit, saved: () -> Unit) {
    var enabled by remember { mutableStateOf(initial.flag("telegram_enabled")) }; var severity by remember { mutableStateOf(initial.text("min_severity", "info")) }
    var start by remember { mutableStateOf(initial.text("quiet_start")) }; var end by remember { mutableStateOf(initial.text("quiet_end")) }; var timezone by remember { mutableStateOf(initial.text("timezone", java.util.TimeZone.getDefault().id)) }
    var events by remember { mutableStateOf(initial.getAsJsonArray("event_types")?.map { it.asString }?.toSet() ?: emptySet()) }
    val choices = listOf("draft.pending" to stringResource(R.string.agent_ws_event_draft_pending), "draft.applied" to stringResource(R.string.agent_ws_event_draft_applied), "draft.reverted" to stringResource(R.string.agent_ws_event_draft_reverted), "task.completed" to stringResource(R.string.agent_ws_event_task_completed), "task.partial" to stringResource(R.string.agent_ws_event_task_partial), "task.failed" to stringResource(R.string.agent_ws_event_task_failed), "task.paused" to stringResource(R.string.agent_ws_event_task_paused))
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!action.busy) dismiss() }, title = { Text(stringResource(R.string.agent_ws_telegram_sub_title)) }, text = {
        Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().clickable { enabled = !enabled }, verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.agent_ws_receive_telegram_notifications), Modifier.weight(1f)); Switch(enabled, { enabled = it }) }
            Text(stringResource(R.string.agent_ws_event_types_label), style = MaterialTheme.typography.labelLarge)
            choices.forEach { (id, title) -> Row(Modifier.fillMaxWidth().clickable { events = if (id in events) events - id else events + id }, verticalAlignment = Alignment.CenterVertically) { Checkbox(id in events, { checked -> events = if (checked) events + id else events - id }); Text(title) } }
            Row { listOf("info" to stringResource(R.string.agent_ws_severity_all), "warning" to stringResource(R.string.agent_ws_severity_warning), "error" to stringResource(R.string.agent_ws_severity_error)).forEach { (id, title) -> FilterChip(severity == id, { severity = id }, label = { Text(title) }, modifier = Modifier.padding(end = 4.dp)) } }
            OutlinedTextField(start, { start = it }, label = { Text(stringResource(R.string.agent_ws_quiet_start_label)) }, singleLine = true)
            OutlinedTextField(end, { end = it }, label = { Text(stringResource(R.string.agent_ws_quiet_end_label)) }, singleLine = true)
            OutlinedTextField(timezone, { timezone = it }, label = { Text(stringResource(R.string.agent_ws_timezone_label)) }, singleLine = true)
            Text(stringResource(R.string.agent_ws_quiet_hours_hint), style = MaterialTheme.typography.bodySmall)
            ActionStatus(action)
        }
    }, confirmButton = { TextButton({ scope.launch { action.run {
        vm.agent.request("notification-preferences", "PUT", jsonBody("telegram_enabled" to enabled, "event_types" to jsonStrings(events.toList()), "min_severity" to severity,
            "quiet_start" to start.takeIf { it.isNotBlank() }, "quiet_end" to end.takeIf { it.isNotBlank() }, "timezone" to timezone)); saved(); dismiss()
    } } }, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_save)) } }, dismissButton = { TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.agent_ws_cancel)) } })
}

internal fun localizeNoticeTitle(title: String): String = when (title) {
    "整理方式已更新", "整理结果的自动处理方式已更新" -> AppLanguage.string(R.string.agent_ws_notice_title_policy_updated)
    "曲库巡检完成", "曲库巡检已完成" -> AppLanguage.string(R.string.agent_ws_notice_title_inspection_done)
    "曲库巡检需要处理", "曲库巡检未完全完成" -> AppLanguage.string(R.string.agent_ws_notice_title_inspection_partial)
    "草案待确认", "曲库整理草案待确认", "导入整理草案待确认" -> AppLanguage.string(R.string.agent_ws_notice_title_curation_draft_pending)
    "系列识别规则草案待确认", "系列规则草案待确认" -> AppLanguage.string(R.string.agent_ws_notice_title_book_rule_pending)
    "书目整理草案待确认", "整批书目整理草案待确认", "单书整理草案待确认" -> AppLanguage.string(R.string.agent_ws_notice_title_book_curation_pending)
    "草案已应用", "曲库整理已自动应用" -> AppLanguage.string(R.string.agent_ws_notice_title_curation_auto_applied)
    "草案已撤销" -> AppLanguage.string(R.string.agent_ws_notice_title_draft_reverted)
    "歌词补全与洗版扫描结束", "全库歌词扫描已完成", "专辑歌词扫描已完成" -> AppLanguage.string(R.string.agent_ws_notice_title_lyric_library_done)
    "导入任务结束", "扫描任务结束", "曲库导入或扫描已完成" -> AppLanguage.string(R.string.agent_ws_notice_title_import_done)
    "元数据查询结束", "元数据批量查询已完成" -> AppLanguage.string(R.string.agent_ws_notice_title_metadata_batch_done)
    else -> title
}

internal fun localizeNoticeSummary(summary: String): String {
    when (summary) {
        "自动应用" -> return AppLanguage.string(R.string.agent_ws_notice_summary_auto_apply)
        "审核后应用" -> return AppLanguage.string(R.string.agent_ws_notice_summary_manual_review)
        "任务已完成，请到曲库管理查看逐项结果。" -> return AppLanguage.string(R.string.agent_ws_notice_summary_lib_success)
        "任务已结束，存在需要处理的项目，请到曲库管理查看结果。" -> return AppLanguage.string(R.string.agent_ws_notice_summary_lib_warning)
    }
    Regex("^已检查 (\\d+) 首，发现 (\\d+) 项，失败 (\\d+) 首。(?: 错误：(.+))?$").matchEntire(summary)?.let { m ->
        val base = AppLanguage.string(R.string.agent_ws_notice_summary_insp_counts, m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        return if (m.groupValues[4].isNotEmpty()) base + AppLanguage.string(R.string.agent_ws_notice_summary_insp_err_suffix, m.groupValues[4]) else base
    }
    Regex("^可升级 (\\d+) 首，待核对 (\\d+) 首，未匹配 (\\d+) 首，失败 (\\d+) 首。请到歌词补全查看并确认。$").matchEntire(summary)?.let { m ->
        return AppLanguage.string(R.string.agent_ws_notice_summary_lyric_counts, m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4].toInt())
    }
    Regex("^查询结束：建议已生成 (\\d+) 首，未匹配 (\\d+) 首，失败 (\\d+) 首，已变化 (\\d+) 首。建议需要确认后应用。(?:其中 (\\d+) 首有来源警告。)?$").matchEntire(summary)?.let { m ->
        val base = AppLanguage.string(R.string.agent_ws_notice_summary_meta_counts, m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4].toInt())
        return if (m.groupValues[5].isNotEmpty()) base + AppLanguage.string(R.string.agent_ws_notice_summary_meta_warn_suffix, m.groupValues[5].toInt()) else base
    }
    return summary
}

internal fun localizeNoticeActionLabel(label: String): String = when (label) {
    "查看扫描结果" -> AppLanguage.string(R.string.agent_ws_notice_action_lyric_scan)
    "查看候选" -> AppLanguage.string(R.string.agent_ws_notice_action_candidates)
    else -> label
}
