package com.wildstring.app.ui

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.diagnostics.DiagnosticLog
import com.wildstring.app.ui.designsystem.WildStringSpacing

@Suppress("DEPRECATION")
@Composable
internal fun DeveloperOptionsDialog(dismiss: () -> Unit) {
    val enabled by DiagnosticLog.enabled.collectAsStateWithLifecycle()
    val until by DiagnosticLog.detailUntil.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var preview by remember(enabled) { mutableStateOf<String?>(null) }
    var copied by remember(preview) { mutableStateOf(false) }
    var cleared by remember(enabled) { mutableStateOf(false) }
    val report = preview
    fun back() { if (report != null) preview = null else dismiss() }
    AlertDialog(
        onDismissRequest = ::back,
        title = { Text(stringResource(if (report == null) R.string.developer_options else R.string.diagnostics_preview)) },
        text = {
            if (report != null) {
                SelectionContainer {
                    Text(report.ifBlank { stringResource(R.string.diagnostics_empty) },
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("diagnostics-report"),
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            } else Column(Modifier.verticalScroll(rememberScrollState())) {
                DiagnosticSwitch(R.string.diagnostics_switch, "debug-log", enabled, DiagnosticLog::enable)
                Text(stringResource(R.string.diagnostics_explain), style = MaterialTheme.typography.bodySmall)
                if (enabled) {
                    Spacer(Modifier.height(WildStringSpacing.section))
                    DiagnosticSwitch(R.string.diagnostics_detail, "debug-detail", until > 0L, DiagnosticLog::detail)
                    Text(stringResource(R.string.diagnostics_detail_hint), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(WildStringSpacing.group))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                        SettingsButton({ cleared = false; preview = DiagnosticLog.report() }, Modifier.testTag("preview-log")) {
                            Text(stringResource(R.string.diagnostics_preview))
                        }
                        SettingsButton({ DiagnosticLog.clear(); cleared = true }, Modifier.testTag("clear-log"), destructive = true) {
                            Text(stringResource(if (cleared) R.string.diagnostics_cleared else R.string.clear))
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!report.isNullOrEmpty()) SettingsButton({
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
                context.startActivity(Intent.createChooser(send, null))
            }) { Text(stringResource(R.string.crash_share)) }
            else SettingsButton(::back) { Text(stringResource(if (report == null) R.string.close else R.string.diagnostics_back)) }
        },
        dismissButton = {
            if (!report.isNullOrEmpty()) {
                SettingsButton(::back) { Text(stringResource(R.string.diagnostics_back)) }
                SettingsButton({ clipboard.setText(AnnotatedString(report)); copied = true }, Modifier.testTag("copy-log")) {
                    Text(stringResource(if (copied) R.string.copied else R.string.diagnostics_copy))
                }
            }
        },
    )
}

@Composable
private fun DiagnosticSwitch(label: Int, tag: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(tag)
        .toggleable(checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked, onCheckedChange = null)
    }
}
