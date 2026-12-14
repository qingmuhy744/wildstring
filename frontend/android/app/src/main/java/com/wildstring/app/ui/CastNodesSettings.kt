package com.wildstring.app.ui

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.CastNode
import com.wildstring.app.data.CreateCastNodeResponse
import com.wildstring.app.data.friendlyError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
internal fun castPairCommand(server: String, token: String, name: String): String {
    fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    return "wildstring-cast pair --server ${quote(server)} --token ${quote(token)} --name ${quote(name)}" +
        " --interface br-lan --config /etc/wildstring-cast/config.toml"
}

@Composable
internal fun CastNodesDialog(
    vm: MusicViewModel,
    dismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val appState by vm.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val resources = LocalResources.current
    val snackbar = remember { SnackbarHostState() }

    var localNodes by remember { mutableStateOf<List<CastNode>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var nameInput by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf<CreateCastNodeResponse?>(null) }
    var confirmRevokeId by remember { mutableStateOf<String?>(null) }
    var revokingId by remember { mutableStateOf<String?>(null) }

    fun loadNodes() {
        scope.launch {
            loading = true
            error = null
            try {
                localNodes = vm.cast.listNodes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) {
        loadNodes()
    }

    val displayedNodes = if (castState.loaded) castState.nodes else localNodes
    val origin = appState.server.trimEnd('/').ifBlank { "https://your-server" }
    val pairCommand = revealed?.let { castPairCommand(origin, it.token, it.node.name) }.orEmpty()

    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val view = LocalView.current
        val focus = LocalFocusManager.current
        val darkBars = LocalDarkAppearance.current
        LaunchedEffect(view, darkBars) {
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                WindowCompat.enableEdgeToEdge(window)
                if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !darkBars
                    isAppearanceLightNavigationBars = !darkBars
                }
            }
        }
        Surface(
            modifier = Modifier.fillMaxSize().testTag("cast-nodes-dialog"),
            color = colors.surfaceContainerLow,
        ) {
            Box(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
                SettingsPage(
                    back = dismiss,
                    snackbarHost = { SnackbarHost(snackbar) },
                    title = stringResource(R.string.cast_settings_heading),
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = colors.surfaceContainer,
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it.take(64) },
                            label = { Text(stringResource(R.string.cast_node_name_label)) },
                            placeholder = { Text(stringResource(R.string.cast_node_name_placeholder)) },
                            singleLine = true,
                            enabled = !creating,
                            modifier = Modifier.fillMaxWidth().testTag("cast-node-name-input"),
                        )
                        Button(
                            onClick = {
                                val trimmed = nameInput.trim()
                                if (trimmed.isEmpty() || creating) return@Button
                                focus.clearFocus()
                                creating = true
                                error = null
                                scope.launch {
                                    try {
                                        val created = vm.cast.createNode(trimmed)
                                        revealed = created
                                        nameInput = ""
                                        localNodes = vm.cast.listNodes()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = friendlyError(e)
                                    } finally {
                                        creating = false
                                    }
                                }
                            },
                            enabled = !creating && nameInput.isNotBlank(),
                            colors = ButtonDefaults.buttonColors(
                                disabledContainerColor = colors.surfaceContainerHighest,
                                disabledContentColor = colors.onSurfaceVariant,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("cast-node-create-button"),
                        ) {
                            Text(stringResource(if (creating) R.string.cast_creating_node else R.string.cast_create_node))
                        }

                        revealed?.let { item ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = colors.surfaceContainer,
                                border = BorderStroke(1.dp, colors.outlineVariant),
                                modifier = Modifier.fillMaxWidth().testTag("cast-token-reveal"),
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.cast_token_reveal_title, item.node.name),
                                            style = MaterialTheme.typography.titleSmall,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(onClick = { revealed = null }) {
                                            Text(stringResource(R.string.cast_acknowledge_token))
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = colors.surfaceContainerLowest,
                                        border = BorderStroke(1.dp, colors.outlineVariant),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        SelectionContainer {
                                            Text(
                                                text = item.token,
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                                modifier = Modifier.padding(10.dp).testTag("cast-created-token"),
                                            )
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = colors.surfaceContainerLowest,
                                        border = BorderStroke(1.dp, colors.outlineVariant),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        SelectionContainer {
                                            Text(
                                                text = pairCommand,
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                                modifier = Modifier.padding(10.dp).testTag("cast-pair-command"),
                                            )
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                clipboard.setText(AnnotatedString(item.token))
                                                scope.launch { snackbar.showSnackbar(resources.getString(R.string.cast_copied_token)) }
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Text(stringResource(R.string.cast_copy_token))
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                clipboard.setText(AnnotatedString(pairCommand))
                                                scope.launch { snackbar.showSnackbar(resources.getString(R.string.cast_copied_pair_command)) }
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Text(stringResource(R.string.cast_copy_pair_command))
                                        }
                                    }
                                }
                            }
                        }

                        error?.let { errText ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = colors.errorContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        errText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onErrorContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { loadNodes() }) {
                                        Text(stringResource(R.string.retry), color = colors.onErrorContainer)
                                    }
                                }
                            }
                        }

                        when {
                            loading && displayedNodes.isEmpty() -> Text(
                                stringResource(R.string.cast_loading_nodes),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            displayedNodes.isEmpty() -> Text(
                                stringResource(R.string.cast_no_nodes),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            else -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                displayedNodes.forEach { node ->
                                    CastNodeRow(
                                        node = node,
                                        confirming = confirmRevokeId == node.id,
                                        revoking = revokingId == node.id,
                                        onRequestRevoke = { confirmRevokeId = node.id },
                                        onCancelRevoke = { confirmRevokeId = null },
                                        onConfirmRevoke = {
                                            revokingId = node.id
                                            error = null
                                            scope.launch {
                                                try {
                                                    vm.cast.revokeNode(node.id)
                                                    confirmRevokeId = null
                                                    if (revealed?.node?.id == node.id) revealed = null
                                                    localNodes = vm.cast.listNodes()
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    error = friendlyError(e)
                                                } finally {
                                                    revokingId = null
                                                }
                                            }
                                        },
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CastNodeRow(
    node: CastNode,
    confirming: Boolean,
    revoking: Boolean,
    onRequestRevoke: () -> Unit,
    onCancelRevoke: () -> Unit,
    onConfirmRevoke: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val details = buildString {
        append("${node.tokenPrefix}…")
        if (node.lanIp.isNotBlank()) append(" · ${node.lanIp}")
        if (node.protocols.isNotEmpty()) append(" · ${node.protocols.joinToString("/")}")
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("cast-node-row-${node.name}"),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = colors.surfaceContainerHighest,
                ) {
                    Text(
                        text = stringResource(if (node.online) R.string.cast_node_online else R.string.cast_node_offline),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (node.online) SuccessColor else colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = details,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum",
                    ),
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(end = 8.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (confirming) {
                        TextButton(
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = onConfirmRevoke,
                            enabled = !revoking,
                            destructive = true,
                        ) {
                            Text(stringResource(R.string.cast_confirm_revoke))
                        }
                        TextButton(
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = onCancelRevoke,
                            enabled = !revoking,
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                    } else {
                        TextButton(
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = onRequestRevoke,
                            destructive = true,
                        ) {
                            Text(stringResource(R.string.cast_revoke_node))
                        }
                    }
                }
            }
        }
    }
}
