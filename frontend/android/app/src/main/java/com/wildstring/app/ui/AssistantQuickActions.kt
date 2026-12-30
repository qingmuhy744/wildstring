package com.wildstring.app.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.google.gson.JsonObject
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.WildStringSpacing

internal data class AssistantShortcut(@StringRes val label: Int, val role: String, val prompt: String)

internal fun albumActions(album: Album, editable: Boolean) = buildList {
    val credit = album.artists.joinToString(" / ")
    add(AssistantShortcut(R.string.quick_similar, "chat",
        AppLanguage.string(R.string.quick_similar_prompt, album.id, album.title, credit)))
    if (editable && album.libraryId != null) {
        add(AssistantShortcut(R.string.quick_album, "deep",
            AppLanguage.string(R.string.quick_album_prompt, album.id, album.title, credit, album.libraryId)))
    }
}

internal fun bookActions(book: BookSummary): List<AssistantShortcut> {
    val credit = book.authors.joinToString(" / ")
    return listOf(
        AssistantShortcut(R.string.quick_guide, "deep", AppLanguage.string(R.string.quick_guide_prompt, book.id, book.title, credit)),
        AssistantShortcut(R.string.quick_plan, "deep", AppLanguage.string(R.string.quick_plan_prompt, book.id, book.title, credit)),
    )
}

@Composable
internal fun AssistantQuickActions(
    vm: MusicViewModel, title: String, actions: List<AssistantShortcut>, onAsk: (AssistantEntry) -> Unit,
    compact: Boolean = false,
) {
    val exhausted = LocalAiAccess.current?.remaining == 0L
    var open by remember { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<Int?>(null) }
    Box {
        if (compact) {
            IconButton({ open = true }, Modifier.testTag("assistant-quick")) {
                Icon(Icons.Default.AutoAwesome, stringResource(R.string.ai_quick), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            TextButton({ open = true }, Modifier.testTag("assistant-quick")) {
                Icon(Icons.Default.AutoAwesome, null)
                Spacer(Modifier.width(WildStringSpacing.inline))
                Text(stringResource(R.string.ai_quick))
            }
        }
        DropdownMenu(open, { open = false }) {
            if (exhausted) DropdownMenuItem(text = { Text(stringResource(R.string.ai_limit_reached)) }, onClick = {}, enabled = false)
            actions.forEach { shortcut ->
                DropdownMenuItem(
                    text = { Text(stringResource(shortcut.label)) },
                    enabled = !exhausted,
                    onClick = { open = false; selected = shortcut.label },
                )
            }
        }
    }
    val shortcut = actions.firstOrNull { it.label == selected } ?: return
    val action = remember { FeatureAction() }
    val refreshAccess = LocalRefreshAiAccess.current
    val locale = companionLocale()
    val label = stringResource(shortcut.label)
    var started by rememberSaveable { mutableStateOf(false) }
    var conversationId by rememberSaveable { mutableStateOf<String?>(null) }
    var answer by remember { mutableStateOf<JsonObject?>(null) }
    var review by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        action.run {
            // Restoring the sheet must never repeat a paid call.
            if (started) {
                answer = conversationId?.let { vm.agent.request("conversations/$it") }
            } else {
                started = true
                val request = jsonBody("title" to summarizeConversationTitle("$label · $title")).withAssistantModel(null, shortcut.role)
                val id = vm.agent.request("conversations", "POST", request).text("id")
                conversationId = id
                try {
                    val body = jsonBody("content" to shortcut.prompt, "locale" to locale).withAssistantModel(null, shortcut.role)
                    answer = vm.agent.request("conversations/$id/messages", "POST", body)
                } finally {
                    refreshAccess()
                }
                vm.agent.refreshInbox()
            }
            action.message = null
        }
    }
    MusicInfoSheet(shortcut.label, "assistant-quick", close = { selected = null }, footer = {
        conversationId?.let { id ->
            TextButton({
                selected = null
                onAsk(ContinueConversation(id))
            }, Modifier.testTag("quick-continue"), enabled = !action.busy) {
                Text(stringResource(R.string.quick_continue))
            }
        }
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            ActionStatus(action)
            val message = answer?.objects("messages")?.lastOrNull { it.text("role") == "assistant" }
            if (message != null) SelectionContainer { AssistantMarkdown(message.text("content")) }
            val run = answer?.objects("runs")?.firstOrNull()
            if (!action.busy && action.message == null) {
                when {
                    run?.text("status") == "running" -> Text(stringResource(R.string.agent_ws_stage_analyzing))
                    run?.text("status") != "succeeded" || message == null -> Text(
                        run?.text("error_code")?.takeIf { it.isNotBlank() }?.let { agentError(0, it) }
                            ?: stringResource(R.string.agent_ws_run_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            run?.getAsJsonArray("draft_ids")?.forEach { id ->
                key(id.asString) { ReplyDraft(vm, id.asString) { review = it } }
            }
        }
    }
    review?.let { FeatureDialog(vm, "drafts", initialBatchId = it) { review = null } }
}
