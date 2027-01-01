package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.WildStringShapes
import kotlinx.coroutines.launch

@Composable internal fun ResearchChoice(label: String, value: String, choices: List<Pair<String, String>>, enabled: Boolean = true, changed: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ expanded = true }, enabled = enabled) { Text(stringResource(R.string.agent_res_choice_button, label, choices.firstOrNull { it.first == value }?.second ?: value)) }
        DropdownMenu(expanded, { expanded = false }) { choices.forEach { (id, title) -> DropdownMenuItem(text = { Text(title) }, onClick = { changed(id); expanded = false }) } }
    }
}

@Composable internal fun AgentResearch(vm: MusicViewModel) {
    val access = LocalAiAccess.current
    val refreshAccess = LocalRefreshAiAccess.current
    val focus = LocalFocusManager.current; val keyboard = LocalSoftwareKeyboardController.current
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope()
    var preferences by remember { mutableStateOf<JsonObject?>(null) }
    var retention by remember { mutableStateOf("") }
    var memories by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var content by remember { mutableStateOf("") }; var editing by remember { mutableStateOf<JsonObject?>(null) }; var deleting by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(Unit) {
        action.run {
            preferences = vm.agent.request("assistant-preferences").also {
                retention = it.number("retention_days", 30).toString()
            }
            memories = vm.agent.all("memories")
            action.message = null
        }
    }
    val showSkeleton = delayedSkeleton(action.busy && preferences == null)
    LazyColumn(
        Modifier.fillMaxSize().imePadding().testTag("agent-research"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        item {
            SettingsGroup(stringResource(R.string.ai_usage)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (access == null) {
                        OutlinedButton(refreshAccess, shape = WildStringShapes.control) { Text(stringResource(R.string.ai_usage_retry)) }
                    } else if (!access.enabled) {
                        Text(stringResource(R.string.ai_access_denied), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(aiUsage(access), style = WildStringType.numeric(MaterialTheme.typography.bodyLarge))
                        if (access.remaining == 0L) Text(stringResource(R.string.ai_limit_reached), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(stringResource(R.string.ai_usage_reset, access.timezone), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (access.searchAvailable) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            val searchLabel = stringResource(R.string.research_enable)
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(searchLabel, Modifier.weight(1f))
                                Switch(access.searchEnabled, { checked ->
                                    scope.launch {
                                        action.run {
                                            vm.agent.request("access", "PUT", jsonBody("search_enabled" to checked))
                                            refreshAccess()
                                            action.message = null
                                        }
                                    }
                                }, enabled = !action.busy, modifier = Modifier.testTag("ai-search-enabled").semantics { contentDescription = searchLabel })
                            }
                        }
                    }
                    ActionStatus(action)
                }
            }
        }
        if (showSkeleton) item { AgentSkeleton(cardCount = 2) }
        item {
            SettingsGroup(stringResource(R.string.research_context_memory)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.research_memory_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    listOf("context_summary" to stringResource(R.string.research_summary_auto), "long_term_memory" to stringResource(R.string.research_memory_use)).forEachIndexed { idx, (field, label) ->
                        if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f))
                            Switch(preferences?.flag(field) ?: true, { checked -> scope.launch { action.run {
                                val value = preferences ?: return@run
                                preferences = vm.agent.request("assistant-preferences", "PUT", jsonBody("retention_days" to value.number("retention_days", 30), "context_summary" to if (field == "context_summary") checked else value.flag("context_summary"), "long_term_memory" to if (field == "long_term_memory") checked else value.flag("long_term_memory")))
                            } } }, enabled = !action.busy && preferences != null)
                        }
                    }
                }
            }
        }
        item {
            val editor = remember { BringIntoViewRequester() }
            var focused by remember { mutableStateOf(false) }
            val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
            LaunchedEffect(focused, imeBottom) {
                if (focused && imeBottom > 0) editor.bringIntoView()
            }
            SettingsGroup {
                Column(Modifier.fillMaxWidth().padding(16.dp).bringIntoViewRequester(editor), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        content, { content = it.take(1000) },
                        label = { Text(if (editing == null) stringResource(R.string.research_memory_input) else stringResource(R.string.research_memory_edit)) },
                        placeholder = { Text(stringResource(R.string.research_memory_example)) },
                        modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.testTag("agent-memory-input"),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ scope.launch { action.run {
                            val current = editing
                            val body = jsonBody("content" to content)
                            if (current != null) body.addProperty("version", current.number("version"))
                            vm.agent.request(if (current == null) "memories" else "memories/${current.text("id")}", if (current == null) "POST" else "PATCH", body)
                            memories = vm.agent.all("memories"); runCatching { focus.clearFocus(force = true); keyboard?.hide() }; content = ""; editing = null
                        } } }, enabled = !action.busy && content.isNotBlank(), shape = WildStringShapes.control, modifier = Modifier.testTag("agent-memory-save")) {
                            Text(if (editing == null) stringResource(R.string.research_memory_save) else stringResource(R.string.research_memory_update))
                        }
                        if (editing != null) OutlinedButton({ editing = null; content = "" }, shape = WildStringShapes.control) {
                            Text(stringResource(R.string.cancel_edit))
                        }
                    }
                }
            }
        }
        items(memories, key = { it.text("id") }) { memory ->
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(memory.text("content"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton({ editing = memory; content = memory.text("content") }, enabled = !action.busy, shape = WildStringShapes.control, colors = tonalActionColors()) {
                            Text(stringResource(R.string.research_memory_edit_action))
                        }
                        OutlinedButton({ deleting = memory }, enabled = !action.busy, shape = WildStringShapes.control, colors = destructiveOutlinedColors(), border = destructiveOutlinedBorder()) {
                            Text(stringResource(R.string.research_memory_delete))
                        }
                    }
                }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.agent_ws_assistant_history)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        retention, { retention = it.filter(Char::isDigit) },
                        Modifier.fillMaxWidth().testTag("agent-retention-days"),
                        label = { Text(stringResource(R.string.agent_ws_retention_days_label)) },
                        enabled = preferences != null && !action.busy, singleLine = true,
                    )
                    Text(stringResource(R.string.agent_ws_retention_days_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val days = retention.toIntOrNull()
                    Button(
                        onClick = { scope.launch { action.run {
                            preferences = vm.agent.request("assistant-preferences", "PUT", jsonBody("retention_days" to days))
                        } } },
                        enabled = !action.busy && days != null && days in 1..365 && preferences != null,
                        shape = WildStringShapes.control, modifier = Modifier.testTag("agent-retention-save"),
                    ) { Text(stringResource(R.string.agent_ws_save_retention)) }
                }
            }
        }
    }
    deleting?.let { memory -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.research_memory_delete_title)) }, text = { Text(memory.text("content")) }, confirmButton = { TextButton({ scope.launch { action.run { vm.agent.request("memories/${memory.text("id")}", "DELETE"); if (editing?.text("id") == memory.text("id")) { editing = null; content = "" }; deleting = null; memories = vm.agent.all("memories") } } }, enabled = !action.busy, destructive = true, modifier = Modifier.testTag("agent-memory-delete-confirm")) { Text(stringResource(R.string.delete)) } }, dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.cancel)) } }) }
}

@Composable
internal fun ModelRoleSettings(vm: MusicViewModel, account: String?) = key(account) {
    var open by remember { mutableStateOf(false) }
    SettingsAction(stringResource(R.string.ai_model_roles), Icons.Default.AutoAwesome, tag = "model-roles") { open = true }
    if (open) ModelRoleDialog(
        load = { vm.agent.request("model-roles") to vm.agent.all("connections") },
        save = { vm.agent.request("model-roles", "PUT", it) },
        dismiss = { open = false },
    )
}

@Composable
internal fun ModelRoleDialog(
    load: suspend () -> Pair<JsonObject, List<JsonObject>>,
    save: suspend (JsonObject) -> Unit,
    dismiss: () -> Unit,
) {
    var roles by remember { mutableStateOf<JsonObject?>(null) }
    var connections by remember { mutableStateOf(emptyList<JsonObject>()) }
    val action = remember { FeatureAction() }
    val scope = rememberCoroutineScope()
    suspend fun reload() = action.run {
        val (settings, models) = load()
        roles = settings
        connections = models.filter { it.flag("enabled") && !it.flag("read_only") }
        action.message = null
    }
    LaunchedEffect(Unit) { reload() }
    AlertDialog(
        onDismissRequest = { if (!action.busy) dismiss() },
        title = { Text(stringResource(R.string.ai_model_roles)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                roles?.let { values ->
                    if (connections.isEmpty()) Text(stringResource(R.string.ai_no_models))
                    listOf("chat" to R.string.ai_role_chat, "deep" to R.string.ai_role_deep, "vision" to R.string.ai_role_vision).forEach { (role, label) ->
                        Column(Modifier.testTag("model-role-$role")) {
                            Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
                            AgentConnectionChoice(connections, values.text(role).ifBlank { null }, !action.busy, compact = true) { id ->
                                roles = values.deepCopy().apply { addProperty(role, id) }
                            }
                        }
                    }
                }
                ActionStatus(action)
                if (!action.busy && action.message != null) TextButton({ scope.launch { reload() } }) {
                    Text(stringResource(R.string.refresh))
                }
            }
        },
        confirmButton = {
            TextButton({
                val values = roles ?: return@TextButton
                scope.launch { action.run { save(values); dismiss() } }
            }, enabled = !action.busy && roles != null, modifier = Modifier.testTag("model-roles-save")) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun ModelRoutingSettings(vm: MusicViewModel, account: String?) = key(account) {
    var open by remember { mutableStateOf(false) }
    val title = stringResource(R.string.ai_model_network)
    SettingsAction(title, Icons.Default.Dns, tag = "model-routing") { open = true }
    if (open) {
        val refresh = LocalRefreshAiAccess.current
        ModelRoutingDialog(
            load = { vm.agent.all("connections") },
            save = { id, version, direct ->
                vm.agent.request("connections/$id", "PATCH", jsonBody("version" to version, "direct_connection" to direct))
                    .also { refresh() }
            },
            dismiss = { open = false },
        )
    }
}

@Composable
internal fun ModelRoutingDialog(
    load: suspend () -> List<JsonObject>,
    save: suspend (String, Long, Boolean) -> JsonObject,
    dismiss: () -> Unit,
) {
    var connections by remember { mutableStateOf<List<JsonObject>?>(null) }
    val action = remember { FeatureAction() }
    val scope = rememberCoroutineScope()
    suspend fun reload() = action.run {
        connections = load().filter { !it.flag("read_only") }
        action.message = null
    }
    LaunchedEffect(Unit) { reload() }
    AlertDialog(
        onDismissRequest = { if (!action.busy) dismiss() },
        title = { Text(stringResource(R.string.ai_model_network)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (connections?.isEmpty() == true) Text(stringResource(R.string.ai_no_models))
                if (!connections.isNullOrEmpty()) Text(stringResource(R.string.ai_direct_hint))
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(connections.orEmpty(), key = { it.text("id") }) { item ->
                        val direct = item.flag("direct_connection")
                        ListItem(
                            headlineContent = { Text(item.text("name")) },
                            supportingContent = { Text(item.text("model")) },
                            trailingContent = { Switch(checked = direct, onCheckedChange = null, enabled = !action.busy) },
                            modifier = Modifier.toggleable(direct, enabled = !action.busy, role = Role.Switch) { checked ->
                                scope.launch {
                                    action.run {
                                        val updated = save(item.text("id"), item.number("version"), checked)
                                        connections = connections?.map { if (it === item) updated else it }
                                        action.message = null
                                    }
                                }
                            },
                        )
                    }
                }
                ActionStatus(action)
            }
        },
        dismissButton = {
            if (!action.busy && action.message != null) TextButton({ scope.launch { reload() } }) { Text(stringResource(R.string.refresh)) }
        },
        confirmButton = { TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.close)) } },
    )
}
