@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wildstring.app.update

import com.wildstring.app.ui.designsystem.WildMenuItem
import com.wildstring.app.ui.designsystem.formatBytes
import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.BuildConfig
import com.wildstring.app.ui.AssistantMarkdown
import com.wildstring.app.ui.LocalDarkAppearance
import com.wildstring.app.ui.SettingsButton
import com.wildstring.app.ui.designsystem.WildStringShapes
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

object UpdateInstaller {
    fun launch(context: Context, apk: File): String {
        if (!context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return context.getString(R.string.update_permission)
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .apply { clipData = ClipData.newRawUri("WildString update", uri); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION) })
        return context.getString(R.string.update_system_confirm)
    }
}

@Composable
internal fun UpdateSettings(updater: AppUpdater) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val context = LocalContext.current
    val state by updater.state.collectAsStateWithLifecycle()
    var details by remember(state.channel, state.release) { mutableStateOf(false) }
    var installation by remember(state.channel) { mutableStateOf<String?>(null) }
    var installing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    UpdateSettingsContent(
        state, check = { updater.check() }, chooseChannel = updater::selectChannel, details = { details = true },
        cancel = updater::cancelDownload,
        install = {
            installing = true
            scope.launch {
                try {
                    installation = UpdateInstaller.launch(context, updater.installationFile())
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    installation = updateMessage(error)
                } finally {
                    installing = false
                }
            }
        },
        repository = {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, UpdatePolicy.REPOSITORY.toUri())) }
                .onFailure { installation = resources.getString(R.string.update_browser_failed) }
        },
        installing = installing,
    )
    installation?.let { Text(it, Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall) }
    val release = state.release
    if (details && release != null && !state.isBusy) {
        ReleaseDialog(release, confirm = { details = false; updater.requestDownload() }, dismiss = { details = false })
    }
}

@Composable
internal fun UpdateSettingsContent(
    state: UpdateState,
    check: () -> Unit,
    chooseChannel: (UpdateChannel) -> Unit,
    details: () -> Unit,
    cancel: () -> Unit,
    install: () -> Unit,
    repository: () -> Unit,
    installing: Boolean = false,
) {
    val enabled = !state.isBusy && !installing
    var choose by remember { mutableStateOf(false) }
    ListItem(
        supportingContent = { Text(stringResource(state.channel.label)) },
        leadingContent = { Icon(Icons.Default.Tune, null) },
        trailingContent = {
            Box {
                Icon(Icons.Default.ArrowDropDown, null)
                DropdownMenu(expanded = choose && enabled, onDismissRequest = { choose = false }) {
                    for (channel in UpdateChannel.entries) {
                        WildMenuItem(
                            label = stringResource(channel.label),
                            selected = channel == state.channel,
                            onClick = { choose = false; chooseChannel(channel) },
                            modifier = Modifier.testTag("app-update-channel-${channel.name}"),
                        )
                    }
                }
            }
        },
        modifier = Modifier.testTag("app-update-channel").clickable(enabled, role = Role.Button) { choose = true },
    ) { Text(stringResource(R.string.update_channel)) }
    ListItem(
        supportingContent = {
            val version = state.release?.let { stringResource(R.string.update_available_version, it.version, BuildConfig.VERSION_NAME) }
                ?: stringResource(R.string.update_current_version, BuildConfig.VERSION_NAME)
            Text(version, style = WildStringType.numeric(LocalTextStyle.current))
        },
        leadingContent = { Icon(Icons.Default.Update, null) },
        modifier = Modifier.testTag("app-check-update").clickable(enabled, role = Role.Button, onClick = check),
    ) { Text(stringResource(if (state.phase == UpdatePhase.Checking) R.string.update_checking else R.string.update_check)) }
    state.message?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall,
            color = if (state.phase == UpdatePhase.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (state.phase == UpdatePhase.Downloading || state.phase == UpdatePhase.Verifying) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val status = when {
                state.phase == UpdatePhase.Verifying -> stringResource(R.string.update_verifying)
                state.total > 0 -> stringResource(R.string.update_progress, formatBytes(state.downloaded, state.total), state.downloaded * 100 / state.total)
                else -> stringResource(R.string.upd_dl_progress_fetching)
            }
            Text(status, style = WildStringType.numeric(MaterialTheme.typography.bodyMedium))
            if (state.total > 0) WildProgressBar(progress = { state.downloaded.toFloat() / state.total })
            else WildProgressBar()
            SettingsButton(cancel, Modifier.testTag("app-cancel-update")) { Text(stringResource(R.string.update_cancel_download)) }
        }
    }
    if (state.release != null && !state.isBusy) {
        val ready = state.phase == UpdatePhase.Ready
        Button(if (ready) install else details, Modifier.padding(horizontal = 16.dp).testTag("app-update-action"), enabled = !installing, shape = WildStringShapes.control) {
            Icon(Icons.Default.CloudDownload, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(if (ready) R.string.update_install else R.string.update_view_release))
        }
    }
    ListItem(
        supportingContent = { Text("github.com/qingmuhy744/wildstring") },
        leadingContent = { Icon(Icons.Default.Code, null) },
        modifier = Modifier.testTag("app-repository").clickable(role = Role.Button, onClick = repository),
    ) { Text(stringResource(R.string.update_repository)) }
}

private val UpdateChannel.label: Int
    get() = when (this) {
        UpdateChannel.Stable -> R.string.update_channel_stable
        UpdateChannel.Beta -> R.string.update_channel_beta
        UpdateChannel.Alpha -> R.string.update_channel_alpha
    }

@Composable
internal fun UpdateSettingsDialog(dismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        val dark = LocalDarkAppearance.current
        LaunchedEffect(view, dark) {
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                WindowCompat.enableEdgeToEdge(window)
                if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
        }
        Scaffold(
            modifier = Modifier.fillMaxSize().testTag("app-update-screen"),
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.update_title)) },
                    navigationIcon = {
                        IconButton(dismiss, Modifier.testTag("app-update-back")) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                        }
                    },
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().verticalScroll(rememberScrollState())) {
                    content()
                }
            }
        }
    }
}

@Composable
internal fun UpdatePrompt(updater: AppUpdater) {
    val state by updater.state.collectAsStateWithLifecycle()
    val release = state.release
    if (state.prompt && release != null) ReleaseDialog(release,
        confirm = { updater.dismissPrompt(); updater.requestDownload() }, dismiss = updater::dismissPrompt)
}

@Composable private fun ReleaseDialog(release: AppRelease, confirm: () -> Unit, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.update_release_title, release.version)) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (release.notes.isBlank()) Text(stringResource(R.string.upd_pol_no_release_notes))
                else AssistantMarkdown(release.notes)
                Text(
                    stringResource(R.string.update_download_hint, formatBytes(release.apk.size)),
                    style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (BuildConfig.DEBUG) {
                    Text(
                        stringResource(R.string.update_debug_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = { Button(confirm, enabled = !BuildConfig.DEBUG, shape = WildStringShapes.control) { Text(stringResource(R.string.update_confirm_download)) } },
        dismissButton = { SettingsButton(dismiss) { Text(stringResource(R.string.later)) } },
    )
}
