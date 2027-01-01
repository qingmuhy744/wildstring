package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.DialogProperties
import com.google.gson.JsonObject
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.SegmentedControl
import com.wildstring.app.ui.designsystem.WildMenuItem
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.WildStringType
import kotlinx.coroutines.launch

private val channels = mapOf("zhi" to "吱 Zhi", "webhook" to "Webhook", "telegram" to "Telegram")

@Composable
internal fun AgentChannels(vm: MusicViewModel) {
    val agent = vm.agent
    val scope = rememberCoroutineScope()
    val targetAction = remember { FeatureAction() }
    val prefsAction = remember { FeatureAction() }
    val deliveryAction = remember { FeatureAction() }
    var targets by remember { mutableStateOf<List<JsonObject>?>(null) }
    var preferences by remember { mutableStateOf<JsonObject?>(null) }
    var deliveries by remember { mutableStateOf<List<JsonObject>?>(null) }
    var adding by remember { mutableStateOf(false) }
    var verify by remember { mutableStateOf<JsonObject?>(null) }
    var deleting by remember { mutableStateOf<JsonObject?>(null) }
    var retry by remember { mutableStateOf<JsonObject?>(null) }
    var savingQuiet by remember { mutableStateOf(false) }

    suspend fun loadTargets() = targetAction.run {
        targets = agent.all(NOTIFICATION_TARGETS)
        targetAction.message = null
    }
    suspend fun loadDeliveries() = deliveryAction.run {
        deliveries = agent.all("deliveries")
        deliveryAction.message = null
    }
    suspend fun loadPreferences() = prefsAction.run {
        preferences = agent.request(NOTIFICATION_PREFERENCES)
        prefsAction.message = null
    }
    fun save(subscription: NotificationSubscription, quiet: QuietHours, quietCard: Boolean) {
        scope.launch {
            prefsAction.run {
                savingQuiet = quietCard
                val body = notificationPreferences(subscription, quiet)
                agent.request(NOTIFICATION_PREFERENCES, "PUT", body)
                preferences = body
                scope.launch { loadDeliveries() }
            }
        }
    }
    fun updateTarget(target: JsonObject, method: String, path: String = "", body: JsonObject = jsonBody()) {
        scope.launch {
            targetAction.run {
                agent.request("$NOTIFICATION_TARGETS/${target.text("id")}$path", method, body)
                verify = null
                deleting = null
                targets = agent.all(NOTIFICATION_TARGETS)
                targetAction.message = null
                scope.launch { loadDeliveries() }
            }
        }
    }
    LaunchedEffect(agent) {
        launch { loadTargets() }
        launch { loadPreferences() }
        launch { loadDeliveries() }
    }
    LazyColumn(
        Modifier.fillMaxSize().imePadding().testTag("agent-channels"),
        contentPadding = PaddingValues(WildStringSpacing.section),
        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.page),
    ) {
        item {
            SettingsGroup(stringResource(R.string.push_channels), trailing = {
                FilledTonalButton(
                    { adding = true }, enabled = !targetAction.busy, shape = WildStringShapes.control,
                    colors = tonalActionColors(), modifier = Modifier.testTag("channel-add"),
                ) { Text(stringResource(R.string.agent_ws_add)) }
            }) {
                Column(Modifier.fillMaxWidth().padding(WildStringSpacing.section),
                    verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                    val rows = targets
                    if (rows == null && !targetAction.busy) {
                        OutlinedButton({ scope.launch { loadTargets() } }) { Text(stringResource(R.string.retry)) }
                    } else if (rows?.isEmpty() == true) ChannelHint(R.string.agent_ws_no_targets)
                    rows?.forEachIndexed { i, target ->
                        if (i > 0) HorizontalDivider()
                        val id = target.text("id")
                        val kind = target.text("kind")
                        val name = target.text("name")
                        val action = target.channelAction()
                        val pending = action == ChannelAction.Verify
                        val enabled = target.flag("enabled")
                        val status = stringResource(when {
                            pending -> R.string.push_pending
                            enabled -> R.string.push_enabled
                            else -> R.string.push_disabled
                        })
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                            Column(Modifier.weight(1f)) {
                                Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${channels[kind] ?: kind} · $status", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            OutlinedButton(onClick = { scope.launch { targetAction.run {
                                if (pending) {
                                    agent.request("$NOTIFICATION_TARGETS/$id/verify-send", "POST")
                                    verify = target
                                    targetAction.message = null
                                } else {
                                    agent.request("$NOTIFICATION_TARGETS/$id/test", "POST")
                                    targetAction.message = AppLanguage.string(R.string.push_test_sent)
                                    scope.launch { loadDeliveries() }
                                }
                            } } }, enabled = !targetAction.busy && action != ChannelAction.Disabled, modifier = Modifier.testTag("channel-test-$id"),
                                shape = WildStringShapes.control, contentPadding = PaddingValues(horizontal = WildStringSpacing.group)) {
                                Text(stringResource(if (pending) R.string.push_verify else R.string.push_test))
                            }
                            Box {
                                var menu by remember(id) { mutableStateOf(false) }
                                IconButton({ menu = true }, enabled = !targetAction.busy, modifier = Modifier.testTag("channel-more-$id")) {
                                    Icon(Icons.Default.MoreVert, stringResource(R.string.push_more, name))
                                }
                                DropdownMenu(menu, { menu = false }) {
                                    if (!pending) WildMenuItem(stringResource(if (enabled) R.string.agent_ws_disable else R.string.agent_ws_enable)) {
                                        menu = false
                                        updateTarget(target, "PATCH", body = jsonBody("enabled" to !enabled, "version" to target.number("version")))
                                    }
                                    WildMenuItem(stringResource(R.string.delete)) {
                                        menu = false
                                        targetAction.message = null
                                        deleting = target
                                    }
                                }
                            }
                        }
                    }
                    if (verify == null && deleting == null) ActionStatus(targetAction)
                }
            }
        }
        item {
            val current = preferences
            if (current == null) {
                ActionStatus(prefsAction)
                if (!prefsAction.busy) OutlinedButton({ scope.launch { loadPreferences() } }) { Text(stringResource(R.string.retry)) }
            } else SubscriptionCard(NotificationSubscription(current), prefsAction, !savingQuiet) {
                save(it, QuietHours(current), false)
            }
        }
        item {
            preferences?.let { current ->
                QuietHoursCard(QuietHours(current), prefsAction, savingQuiet) {
                    save(NotificationSubscription(current), it, true)
                }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.agent_ws_delivery_history), trailing = {
                IconButton({ scope.launch { loadDeliveries() } }, enabled = !deliveryAction.busy) {
                    Icon(Icons.Default.Refresh, stringResource(R.string.push_refresh_history))
                }
            }) {
                Column(Modifier.fillMaxWidth().padding(WildStringSpacing.section),
                    verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                    if (deliveries?.isEmpty() == true) ChannelHint(R.string.push_no_deliveries)
                    deliveries?.forEachIndexed { i, delivery ->
                        if (i > 0) HorizontalDivider()
                        DeliveryRow(delivery, !deliveryAction.busy) { deliveryAction.message = null; retry = delivery }
                    }
                    if (retry == null) ActionStatus(deliveryAction)
                }
            }
        }
    }
    if (adding) AddChannel(agent, dismiss = { adding = false }, saved = { scope.launch { loadTargets() } })
    verify?.let { target ->
        var code by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { if (!targetAction.busy) verify = null },
            properties = DialogProperties(decorFitsSystemWindows = false),
            modifier = Modifier.safeDrawingPadding(),
            title = { Text(stringResource(R.string.agent_ws_verify_target_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                    Text(stringResource(R.string.agent_ws_verify_target_desc, target.text("name")))
                    OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth().testTag("channel-code"),
                        label = { Text(stringResource(R.string.agent_ws_verify_code_label)) }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                    ActionStatus(targetAction)
                }
            },
            confirmButton = {
                TextButton({ updateTarget(target, "POST", "/verify", jsonBody("code" to code.trim())) },
                    enabled = !targetAction.busy && code.isNotBlank()) { Text(stringResource(R.string.agent_ws_verify_and_enable)) }
            },
            dismissButton = { TextButton({ verify = null }, enabled = !targetAction.busy) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deleting?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!targetAction.busy) deleting = null },
            title = { Text(stringResource(R.string.agent_ws_delete_target_title)) },
            text = { Column { Text(stringResource(R.string.agent_ws_delete_target_confirm, target.text("name"))); ActionStatus(targetAction) } },
            confirmButton = {
                TextButton({ updateTarget(target, "DELETE") }, enabled = !targetAction.busy, destructive = true,
                    modifier = Modifier.testTag("channel-delete-confirm")) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton({ deleting = null }, enabled = !targetAction.busy) { Text(stringResource(R.string.cancel)) } },
        )
    }
    retry?.let { delivery ->
        val unknown = delivery.text("status") == "unknown"
        AlertDialog(
            onDismissRequest = { if (!deliveryAction.busy) retry = null },
            title = { Text(stringResource(R.string.agent_ws_resend_delivery_title)) },
            text = { Column {
                Text(stringResource(if (unknown) R.string.push_unknown_retry else R.string.agent_ws_resend_delivery_confirm))
                ActionStatus(deliveryAction)
            } },
            confirmButton = {
                TextButton({ scope.launch { deliveryAction.run {
                    agent.request("deliveries/${delivery.text("id")}/retry", "POST", jsonBody("acknowledge_unknown" to unknown))
                    retry = null
                    deliveries = agent.all("deliveries")
                } } }, enabled = !deliveryAction.busy) { Text(stringResource(R.string.agent_ws_confirm_retry)) }
            },
            dismissButton = { TextButton({ retry = null }, enabled = !deliveryAction.busy) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun ChannelHint(label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun DeliveryRow(delivery: JsonObject, enabled: Boolean, retry: () -> Unit) {
    val status = delivery.text("status")
    val kind = delivery.text("target_kind")
    val label = stringResource(when (status) {
        "queued" -> R.string.agent_ws_delivery_status_queued
        "sending" -> R.string.agent_ws_delivery_status_sending
        "retry_wait" -> R.string.agent_ws_delivery_status_retry_wait
        "sent" -> R.string.push_sent
        "failed" -> R.string.agent_ws_delivery_status_failed
        "cancelled" -> R.string.agent_ws_delivery_status_cancelled
        else -> R.string.agent_ws_delivery_status_unknown
    })
    val time = delivery.text("created_at").ifBlank { delivery.text("updated_at") }
    val detail = listOf(channels[kind] ?: kind, label, localAgentTime(time), stringResource(R.string.agent_ws_delivery_attempts, delivery.number("attempt")))
    Text(delivery.text("target_name"), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Text(detail.filter(String::isNotBlank).joinToString(" · "), style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    delivery.text("error_code").takeIf { it.isNotBlank() }?.let {
        Text(stringResource(notificationErrorResource(it) ?: R.string.push_error_delivery),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    AgentTrace(delivery)
    if (status in listOf("failed", "unknown", "retry_wait")) {
        OutlinedButton(retry, enabled = enabled, shape = WildStringShapes.control,
            modifier = Modifier.testTag("delivery-retry-${delivery.text("id")}")) { Text(stringResource(R.string.agent_ws_retry_delivery)) }
    }
}

@Composable
private fun ChannelSwitch(title: Int, checked: Boolean, tag: String, enabled: Boolean, changed: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = WildStringSizes.touchTarget).testTag(tag)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = changed),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        Text(stringResource(title), Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun AddChannel(agent: AgentPlatform, dismiss: () -> Unit, saved: () -> Unit) {
    val action = remember { FeatureAction() }
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf("zhi") }
    var direct by remember { mutableStateOf(false) }
    val defaultName = if (kind == "telegram") stringResource(R.string.agent_ws_default_telegram_name) else channels.getValue(kind)
    var name by remember(kind) { mutableStateOf(defaultName) }
    // Credentials only live in the active form and never enter saved instance state.
    val fields = remember(kind) {
        mutableStateMapOf<String, String>().apply { if (kind == "zhi") put("server_url", "https://push.qingmuhy.com") }
    }
    val valid = name.isNotBlank() && when (kind) {
        "zhi" -> !fields["server_url"].isNullOrBlank() && !fields["target_key"].isNullOrBlank()
        "webhook" -> !fields["webhook_url"].isNullOrBlank()
        else -> !fields["bot_token"].isNullOrBlank() && !fields["chat_id"].isNullOrBlank() &&
            (fields["topic_id"].isNullOrBlank() || fields["topic_id"]?.toLongOrNull() != null)
    }
    AlertDialog(
        onDismissRequest = { if (!action.busy) dismiss() },
        properties = DialogProperties(decorFitsSystemWindows = false),
        modifier = Modifier.safeDrawingPadding(),
        title = { Text(stringResource(R.string.push_add_channel)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
                SegmentedControl(channels.toList(), kind, { "channel-kind-$it" }, onSelect = {
                    if (!action.busy) { kind = it; action.message = null }
                })
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().testTag("channel-name"),
                    label = { Text(stringResource(R.string.agent_ws_name_label)) }, singleLine = true, enabled = !action.busy)
                val inputs = when (kind) {
                    "zhi" -> listOf("server_url" to R.string.push_server, "target_key" to R.string.push_key, "aes_key" to R.string.push_aes)
                    "webhook" -> listOf("webhook_url" to R.string.push_url, "secret" to R.string.push_secret, "bearer_token" to R.string.push_bearer)
                    else -> listOf("bot_token" to R.string.agent_ws_bot_token_label, "chat_id" to R.string.agent_ws_chat_id_label,
                        "topic_id" to R.string.agent_ws_topic_id_label)
                }
                inputs.forEach { (field, label) ->
                    val password = field != "server_url"
                    key(field) {
                        OutlinedTextField(
                            fields[field].orEmpty(), { fields[field] = if (field == "topic_id") it.filter(Char::isDigit) else it },
                            Modifier.fillMaxWidth().testTag("channel-$field"), label = { Text(stringResource(label)) },
                            singleLine = true, enabled = !action.busy,
                            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                            keyboardOptions = KeyboardOptions(keyboardType = when (field) {
                                "server_url" -> KeyboardType.Uri
                                "topic_id" -> KeyboardType.NumberPassword
                                else -> KeyboardType.Password
                            }),
                        )
                    }
                }
                when (kind) {
                    "zhi" -> ChannelHint(R.string.push_zhi_hint)
                    "telegram" -> ChannelHint(R.string.agent_ws_telegram_verify_notice)
                }
                ChannelSwitch(R.string.push_direct, direct, "channel-direct", !action.busy) { direct = it }
                ChannelHint(if (direct) R.string.agent_ws_direct_telegram_hint else R.string.agent_ws_inherit_proxy_hint)
                ActionStatus(action)
            }
        },
        confirmButton = {
            Button(onClick = { scope.launch { action.run {
                agent.request(NOTIFICATION_TARGETS, "POST", notificationTarget(kind, name, direct, fields))
                saved()
                dismiss()
            } } }, enabled = !action.busy && valid, shape = WildStringShapes.control, modifier = Modifier.testTag("channel-create")) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(dismiss, enabled = !action.busy) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun SubscriptionCard(initial: NotificationSubscription, action: FeatureAction, showStatus: Boolean, save: (NotificationSubscription) -> Unit) {
    var enabled by rememberSaveable { mutableStateOf(initial.enabled) }
    var severity by rememberSaveable { mutableStateOf(initial.severity) }
    var events by rememberSaveable { mutableStateOf(initial.events.toList()) }
    val levels = listOf("info" to R.string.agent_ws_severity_all, "warning" to R.string.agent_ws_severity_warning,
        "error" to R.string.agent_ws_severity_error)
    val choices = listOf(
        "draft.pending" to R.string.agent_ws_event_draft_pending, "draft.applied" to R.string.agent_ws_event_draft_applied,
        "draft.reverted" to R.string.agent_ws_event_draft_reverted, "task.completed" to R.string.agent_ws_event_task_completed,
        "task.partial" to R.string.agent_ws_event_task_partial, "task.failed" to R.string.agent_ws_event_task_failed,
        "task.paused" to R.string.agent_ws_event_task_paused,
    )
    SettingsGroup(stringResource(R.string.push_subscriptions)) {
        Column(Modifier.fillMaxWidth().padding(WildStringSpacing.section),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            ChannelSwitch(R.string.push_outbound, enabled, "channel-outbound", !action.busy) { enabled = it }
            Text(stringResource(R.string.push_minimum), style = MaterialTheme.typography.labelLarge)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                levels.forEach { (level, label) ->
                    FilterPill(
                        stringResource(label), severity == level, { severity = level },
                        Modifier.testTag("channel-level-$level"), enabled = !action.busy,
                    )
                }
            }
            Text(stringResource(R.string.agent_ws_event_types_label), style = MaterialTheme.typography.labelLarge)
            Column {
                choices.forEach { (id, label) ->
                    val selected = id in events
                    Row(Modifier.fillMaxWidth().heightIn(min = WildStringSizes.touchTarget).testTag("channel-event-$id")
                        .toggleable(selected, enabled = !action.busy, role = Role.Checkbox) { events = if (it) events + id else events - id },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
                        Checkbox(selected, onCheckedChange = null, enabled = !action.busy)
                        Text(stringResource(label))
                    }
                }
            }
            Button({ save(NotificationSubscription(enabled, severity, events.toSet())) }, enabled = !action.busy,
                modifier = Modifier.testTag("channel-save-subscription"), shape = WildStringShapes.control) {
                Text(stringResource(R.string.push_save_subscription))
            }
            if (showStatus) ActionStatus(action)
        }
    }
}

@Composable
private fun QuietHoursCard(initial: QuietHours, action: FeatureAction, showStatus: Boolean, save: (QuietHours) -> Unit) {
    var start by rememberSaveable { mutableStateOf(initial.start) }
    var end by rememberSaveable { mutableStateOf(initial.end) }
    var timezone by rememberSaveable { mutableStateOf(initial.timezone) }
    val quiet = QuietHours(start, end, timezone)
    val focus = LocalFocusManager.current
    SettingsGroup(stringResource(R.string.push_quiet)) {
        Column(Modifier.fillMaxWidth().padding(WildStringSpacing.section),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
            ChannelHint(R.string.agent_ws_quiet_hours_hint)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                FlowRow(
                    maxItemsInEachRow = if (maxWidth >= 304.dp * LocalDensity.current.fontScale) 2 else 1,
                    horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.group),
                    verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group),
                ) {
                    OutlinedTextField(start, { start = it }, Modifier.weight(1f).testTag("channel-start"),
                        label = { Text(stringResource(R.string.agent_ws_quiet_start_label)) }, singleLine = true, enabled = !action.busy)
                    OutlinedTextField(end, { end = it }, Modifier.weight(1f).testTag("channel-end"),
                        label = { Text(stringResource(R.string.agent_ws_quiet_end_label)) }, singleLine = true, enabled = !action.busy)
                }
            }
            OutlinedTextField(timezone, { timezone = it }, Modifier.fillMaxWidth().testTag("channel-timezone"),
                label = { Text(stringResource(R.string.agent_ws_timezone_label)) }, singleLine = true, enabled = !action.busy)
            if (!quiet.valid) Text(stringResource(R.string.push_quiet_error), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
            Button({ focus.clearFocus(); save(quiet) }, enabled = !action.busy && quiet.valid, modifier = Modifier.testTag("channel-save-quiet"),
                shape = WildStringShapes.control) { Text(stringResource(R.string.push_save_quiet)) }
            if (showStatus) ActionStatus(action)
        }
    }
}
