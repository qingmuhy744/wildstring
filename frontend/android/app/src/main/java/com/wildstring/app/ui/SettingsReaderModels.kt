@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.wildstring.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.wildstring.app.data.readerNativeSupported
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.ReaderEngine
import com.wildstring.app.data.ReaderModelDownloadSource
import com.wildstring.app.data.ReaderModelError
import com.wildstring.app.data.ReaderModelInstall
import com.wildstring.app.data.ReaderModelManager
import com.wildstring.app.data.ReaderModelPack
import com.wildstring.app.data.ReaderModelSource
import com.wildstring.app.data.ReaderModelState
import com.wildstring.app.data.ReaderModelStatus
import com.wildstring.app.ui.designsystem.SegmentedControl
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildProgressBar
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.formatBytes

@Composable
internal fun ReaderModelsPage(
    manager: ReaderModelManager,
    mode: ReaderEngine? = null,
    onModeChange: ((ReaderEngine) -> Unit)? = null,
    nativeSupported: Boolean? = null,
    back: () -> Unit,
) {
    SettingsPage(back = back, section = SettingsSection.ReaderModels) {
        ReaderModelSettings(manager, mode, onModeChange, nativeSupported)
    }
}

@Composable
internal fun ReaderModelSettings(
    manager: ReaderModelManager,
    mode: ReaderEngine? = null,
    onModeChange: ((ReaderEngine) -> Unit)? = null,
    nativeSupported: Boolean? = null,
) {
    val default by manager.defaultEngine.collectAsStateWithLifecycle()
    val downloadSource by manager.downloadSource.collectAsStateWithLifecycle()
    val detected by produceState<Boolean?>(initialValue = nativeSupported, nativeSupported) {
        if (nativeSupported == null) value = withContext(Dispatchers.IO) { readerNativeSupported() }
    }
    val canDownload = nativeSupported ?: (detected != false)
    SettingsGroup(stringResource(if (mode == null) R.string.reader_models_engine else R.string.reader_models_book_engine)) {
        Column(Modifier.padding(WildStringSpacing.group), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            ReaderEnginePicker(mode ?: default, onModeChange ?: manager::setDefaultEngine, fillWidth = true)
        }
    }
    SettingsGroup(stringResource(R.string.reader_models_source)) {
        Column(Modifier.padding(WildStringSpacing.group), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            SegmentedControl(
                listOf(
                    ReaderModelDownloadSource.Auto to stringResource(R.string.reader_models_source_auto),
                    ReaderModelDownloadSource.ModelScope to stringResource(R.string.reader_models_source_modelscope),
                    ReaderModelDownloadSource.HuggingFace to stringResource(R.string.reader_models_source_huggingface),
                    ReaderModelDownloadSource.ServerOnly to stringResource(R.string.reader_models_source_server),
                ),
                downloadSource,
                {
                    when (it) {
                        ReaderModelDownloadSource.Auto -> "reader-source-auto"
                        ReaderModelDownloadSource.ModelScope -> "reader-source-modelscope"
                        ReaderModelDownloadSource.HuggingFace -> "reader-source-huggingface"
                        ReaderModelDownloadSource.ServerOnly -> "reader-source-server"
                    }
                },
                manager::setDownloadSource,
            )
            val hint = when (downloadSource) {
                ReaderModelDownloadSource.Auto -> R.string.reader_models_source_auto_hint
                ReaderModelDownloadSource.ServerOnly -> R.string.reader_models_source_server_hint
                ReaderModelDownloadSource.ModelScope,
                ReaderModelDownloadSource.HuggingFace -> null
            }
            if (hint != null) {
                Text(stringResource(hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    for (install in manager.installs.values) {
        SettingsGroup { ModelDownloadRow(install, canDownload) }
    }
}

@Composable
internal fun ReaderModelInstall.observeModelState(): ReaderModelState {
    LaunchedEffect(this) {
        if (state.value.status == ReaderModelStatus.Checking) readyDirectory()
    }
    return state.collectAsStateWithLifecycle().value
}

@Composable
internal fun ReaderModelState.statusLabel(): String =
    when (status) {
        ReaderModelStatus.Checking -> stringResource(R.string.reader_models_checking)
        ReaderModelStatus.Missing -> stringResource(R.string.reader_models_missing)
        ReaderModelStatus.Ready -> stringResource(R.string.reader_models_ready)
        ReaderModelStatus.Paused -> stringResource(R.string.reader_models_paused)
        ReaderModelStatus.Removing -> stringResource(R.string.reader_models_removing)
        ReaderModelStatus.Downloading -> when (source) {
            ReaderModelSource.Server -> stringResource(R.string.reader_models_server)
            ReaderModelSource.ModelScope -> stringResource(R.string.reader_models_upstream, "ModelScope")
            ReaderModelSource.HuggingFace -> stringResource(R.string.reader_models_upstream, "Hugging Face")
            null -> stringResource(if (bytes > 0) R.string.reader_models_checking else R.string.reader_models_starting)
        }
        ReaderModelStatus.Failed -> stringResource(when (error) {
            ReaderModelError.Catalog -> R.string.reader_models_error_manifest
            ReaderModelError.Integrity -> R.string.reader_models_error_integrity
            ReaderModelError.Storage -> R.string.reader_models_error_storage
            ReaderModelError.NotCached -> R.string.reader_models_error_not_cached
            else -> R.string.reader_models_error_network
        })
    }

@Composable
private fun ModelDownloadRow(install: ReaderModelInstall, canDownload: Boolean) {
    val state = install.observeModelState()
    val speech = install.pack == ReaderModelPack.Speech
    val tag = "reader-model-${install.pack.name.lowercase()}"
    val partial = state.status == ReaderModelStatus.Downloading || state.status == ReaderModelStatus.Paused ||
        (state.status == ReaderModelStatus.Failed && state.bytes > 0)
    val progress = state.bytes.toFloat() / state.total
    val size = if (partial) {
        stringResource(R.string.reader_models_amount, formatBytes(state.bytes, state.total), (progress * 100).toInt())
    } else formatBytes(state.total)
    Column(Modifier.fillMaxWidth().testTag(tag).padding(WildStringSpacing.section),
        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            Icon(if (speech) Icons.Default.RecordVoiceOver else Icons.Default.Translate, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(if (speech) R.string.reader_models_speech else R.string.reader_models_translation),
                style = WildStringType.numeric(MaterialTheme.typography.titleMedium))
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
        ) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                Text(state.statusLabel(), Modifier.testTag("$tag-${state.status.name.lowercase()}"),
                    style = MaterialTheme.typography.bodyMedium, color = if (state.status == ReaderModelStatus.Failed)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(size, style = WildStringType.numeric(MaterialTheme.typography.bodyMedium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
            ) {
                when (state.status) {
                    ReaderModelStatus.Downloading -> SettingsButton(install::pause, Modifier.testTag("$tag-pause")) {
                        Text(stringResource(R.string.pause))
                    }
                    ReaderModelStatus.Paused -> SettingsButton(install::start, Modifier.testTag("$tag-resume")) {
                        Text(stringResource(R.string.download_continue))
                    }
                    ReaderModelStatus.Missing -> SettingsButton(install::start, Modifier.testTag("$tag-download"), enabled = canDownload) {
                        Text(stringResource(R.string.reader_fonts_download))
                    }
                    ReaderModelStatus.Ready -> SettingsButton(install::remove, Modifier.testTag("$tag-remove"), destructive = true) {
                        Text(stringResource(R.string.reader_models_remove))
                    }
                    ReaderModelStatus.Failed -> SettingsButton(install::start, Modifier.testTag("$tag-retry")) {
                        Text(stringResource(R.string.retry))
                    }
                    ReaderModelStatus.Checking, ReaderModelStatus.Removing -> WildSpinner(SpinnerSize.Md20)
                }
                if (partial) SettingsButton(install::remove, Modifier.testTag("$tag-cancel"), destructive = true) {
                    Text(stringResource(R.string.reader_models_cancel))
                }
            }
        }
        if (partial) {
            WildProgressBar(progress = { progress }, modifier = Modifier.testTag("$tag-progress"))
        }
    }
}
