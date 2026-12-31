package com.wildstring.app.ui

import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.diagnostics.CrashHandler
import com.wildstring.app.diagnostics.CrashReport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSpacing

@Suppress("DEPRECATION")
@Composable
internal fun CrashReportsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var reports by remember { mutableStateOf(CrashHandler.listReports(context)) }
    var selectedIndex by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }

    val selectedReport: CrashReport? = reports.getOrNull(selectedIndex)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.settings_crash_reports))
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
            ) {
                if (reports.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircleOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp)
                        )
                        Text(
                            text = stringResource(R.string.crash_reports_empty_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.crash_reports_empty_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Text(
                        text = stringResource(R.string.crash_reports_count, reports.size),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )

                    if (reports.size > 1) {
                        val dateFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            reports.forEachIndexed { index, report ->
                                val timeText = dateFormat.format(Date(report.timestamp))
                                FilterChip(
                                    selected = selectedIndex == index,
                                    onClick = {
                                        selectedIndex = index
                                        copied = false
                                    },
                                    label = {
                                        Text(
                                            "$timeText · ${report.summary}",
                                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                            maxLines = 1
                                        )
                                    }
                                )
                            }
                        }
                    }

                    selectedReport?.let { report ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                            shape = WildStringShapes.row,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            val vScroll = rememberScrollState()
                            val hScroll = rememberScrollState()
                            SelectionContainer {
                                Text(
                                    text = report.content,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                    modifier = Modifier
                                        .verticalScroll(vScroll)
                                        .horizontalScroll(hScroll)
                                        .padding(10.dp)
                                        .testTag("crash-report-text")
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (reports.isNotEmpty() && selectedReport != null) {
                SettingsButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(selectedReport.content))
                        copied = true
                    },
                    modifier = Modifier.testTag("copy-crash-report")
                ) {
                    Text(if (copied) stringResource(R.string.copied) else stringResource(R.string.diagnostics_copy))
                }
            }
        },
        dismissButton = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                if (reports.isNotEmpty()) {
                    SettingsButton(onClick = {
                        selectedReport?.let { report ->
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, report.content)
                                putExtra(Intent.EXTRA_SUBJECT, "WildString Crash Report")
                            }
                            context.startActivity(Intent.createChooser(intent, null))
                        }
                    }) {
                        Text(stringResource(R.string.crash_share))
                    }
                    SettingsButton(destructive = true, onClick = {
                        CrashHandler.clearAllReports(context)
                        reports = emptyList()
                        selectedIndex = 0
                        copied = false
                    }) {
                        Text(stringResource(R.string.crash_clear))
                    }
                }
                SettingsButton(onClick = onDismiss) {
                    Text(stringResource(R.string.close))
                }
            }
        }
    )
}

@Suppress("DEPRECATION")
@Composable
internal fun CrashRecoveryScreen(
    onContinue: () -> Unit,
    onSignOut: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var reports by remember { mutableStateOf(CrashHandler.listReports(context)) }
    var selectedIndex by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    val selectedReport: CrashReport? = reports.getOrNull(selectedIndex)
    val colors = if (isSystemInDarkTheme()) darkColors else lightColors

    MaterialTheme(colorScheme = colors) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .testTag("crash-recovery-screen"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(WildStringSpacing.page),
                verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
            ) {
                Text(
                    text = stringResource(R.string.crash_recovery_title),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = stringResource(R.string.crash_recovery_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (reports.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircleOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp),
                        )
                        Spacer(Modifier.height(WildStringSpacing.related))
                        Text(
                            text = stringResource(R.string.crash_reports_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(WildStringSpacing.inline))
                        Text(
                            text = stringResource(R.string.crash_reports_empty_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Text(
                        text = stringResource(R.string.crash_reports_count, reports.size),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (reports.size > 1) {
                        val dateFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            reports.forEachIndexed { index, report ->
                                val timeText = dateFormat.format(Date(report.timestamp))
                                FilterChip(
                                    selected = selectedIndex == index,
                                    onClick = {
                                        selectedIndex = index
                                        copied = false
                                    },
                                    label = {
                                        Text(
                                            "$timeText · ${report.summary}",
                                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                            maxLines = 1,
                                        )
                                    },
                                )
                            }
                        }
                    }
                    selectedReport?.let { report ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            shape = WildStringShapes.row,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        ) {
                            val vScroll = rememberScrollState()
                            val hScroll = rememberScrollState()
                            SelectionContainer {
                                Text(
                                    text = report.content,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                    modifier = Modifier
                                        .verticalScroll(vScroll)
                                        .horizontalScroll(hScroll)
                                        .padding(10.dp)
                                        .testTag("crash-recovery-report-text"),
                                )
                            }
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                    ) {
                        if (selectedReport != null) {
                            SettingsButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(selectedReport.content))
                                    copied = true
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("recovery-copy-crash-report"),
                            ) {
                                Text(if (copied) stringResource(R.string.copied) else stringResource(R.string.diagnostics_copy))
                            }
                            SettingsButton(
                                onClick = {
                                    val intent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, selectedReport.content)
                                        putExtra(Intent.EXTRA_SUBJECT, "WildString Crash Report")
                                    }
                                    context.startActivity(Intent.createChooser(intent, null))
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.crash_share))
                            }
                        }
                        SettingsButton(
                            destructive = true,
                            onClick = {
                                CrashHandler.clearAllReports(context)
                                reports = emptyList()
                                selectedIndex = 0
                                copied = false
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.crash_clear))
                        }
                    }
                }
                Button(
                    onClick = onContinue,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("crash-recovery-continue"),
                ) {
                    Text(stringResource(R.string.crash_recovery_continue))
                }
                OutlinedButton(
                    onClick = onSignOut,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("crash-recovery-sign-out"),
                ) {
                    Text(stringResource(R.string.crash_recovery_sign_out))
                }
            }
        }
    }
}
