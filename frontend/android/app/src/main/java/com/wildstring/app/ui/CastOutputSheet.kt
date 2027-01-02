@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.cast.CastUiState
import com.wildstring.app.cast.DlnaDevice
import com.wildstring.app.data.CastDevice
import com.wildstring.app.data.CastNode
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import com.wildstring.app.ui.designsystem.WildSlider
import com.wildstring.app.ui.designsystem.WildStringShapes

internal val CastDevicePillMinHeight = 48.dp

@Composable
internal fun CastDevicePill(cast: CastUiState, tag: String, onCast: () -> Unit) {
    val target = cast.activeTarget ?: return
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.heightIn(min = CastDevicePillMinHeight).testTag(tag).clickable(
            role = Role.Button,
            onClickLabel = stringResource(R.string.cast_output_aria),
            onClick = tactile(onCast),
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.clip(CircleShape).background(colors.primaryContainer).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Default.CastConnected, null, Modifier.size(16.dp), tint = colors.onPrimaryContainer)
            Text(target.displayName, color = colors.onPrimaryContainer, style = MaterialTheme.typography.labelMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val error = if (cast.errorCode == "device_offline") stringResource(R.string.cast_device_offline) else cast.error
    if (!error.isNullOrBlank() && !cast.busy && cast.directPlaybackNotice == null) {
        Text(error, color = colors.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun CastOutputSheet(
    vm: MusicViewModel,
    floating: Boolean,
    bookOutput: Boolean = false,
    onDismiss: () -> Unit,
) {
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(Unit) {
        vm.cast.refreshLocalDiscovery()
        vm.cast.refreshBridge(silent = true)
    }

    val refreshAll: () -> Unit = {
        vm.cast.refreshLocalDiscovery()
        scope.launch { vm.cast.refreshBridge(silent = false) }
    }

    if (floating) {
        BackHandler(onBack = onDismiss)
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.24f))
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                .safeDrawingPadding(),
        ) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 24.dp, top = 24.dp, bottom = 24.dp)
                    .width(380.dp)
                    .testTag("cast-output-panel")
                    .pointerInput(Unit) { detectTapGestures {} },
                shape = WildStringShapes.panel,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                CastOutputContent(
                    vm = vm,
                    castState = castState,
                    bookOutput = bookOutput,
                    onRefreshAll = refreshAll,
                    onDismiss = onDismiss,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = WildStringShapes.bottomSheet,
            modifier = Modifier.testTag("cast-output-sheet"),
            properties = systemBarSheetProperties(),
        ) {
            DialogSystemBars()
            CastOutputContent(
                vm = vm,
                castState = castState,
                bookOutput = bookOutput,
                onRefreshAll = refreshAll,
                onDismiss = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun CastOutputContent(
    vm: MusicViewModel,
    castState: CastUiState,
    bookOutput: Boolean,
    onRefreshAll: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CastDeviceList(vm, castState, bookOutput, onRefreshAll, onDismiss, Modifier.weight(1f, fill = false))
        if (castState.isCasting) {
            HorizontalDivider(color = colors.outlineVariant)
            RemoteVolumePanel(vm = vm, castState = castState)
        }
    }
}

@Composable
private fun CastDeviceList(
    vm: MusicViewModel,
    castState: CastUiState,
    bookOutput: Boolean,
    onRefreshAll: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val onlineNodes = remember(castState.nodes) { castState.nodes.filter { it.online } }
    val bridgeByNode = remember(castState.bridgeDevices) { castState.bridgeDevices.groupBy { it.nodeId } }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.cast_output_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = tactile(onRefreshAll),
                modifier = Modifier.testTag("cast-sheet-refresh"),
            ) {
                Icon(Icons.Default.Refresh, stringResource(R.string.cast_refresh), tint = colors.onSurfaceVariant)
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("cast-sheet-close"),
            ) {
                Icon(Icons.Default.Close, stringResource(R.string.close), tint = colors.onSurfaceVariant)
            }
        }

        val bannerText = when {
            castState.errorCode == "device_offline" -> stringResource(R.string.cast_device_offline)
            !castState.error.isNullOrBlank() -> castState.error
            else -> null
        }
        if (bannerText != null) {
            Surface(
                shape = WildStringShapes.card,
                color = colors.errorContainer,
                border = BorderStroke(1.dp, colors.outlineVariant),
                modifier = Modifier.fillMaxWidth().testTag("cast-error-banner"),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = bannerText,
                        color = colors.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    val retry = castState.retryStart
                    if (retry != null && castState.directPlaybackNotice != null) {
                        SettingsButton(onClick = { vm.cast.retryStart(retry) }, enabled = !castState.busy) {
                            Text(stringResource(R.string.retry), color = colors.onErrorContainer)
                        }
                    } else if (castState.isCasting) {
                        SettingsButton(onClick = { vm.selectCastLocal() }) {
                            Text(stringResource(R.string.cast_back_to_local), color = colors.onErrorContainer)
                        }
                    } else {
                        SettingsButton(onClick = onRefreshAll) {
                            Text(stringResource(R.string.retry), color = colors.onErrorContainer)
                        }
                    }
                }
            }
        }

        OutputRowCard(
            title = stringResource(R.string.cast_this_device),
            subtitle = stringResource(R.string.cast_this_device_hint),
            badge = null,
            selected = !castState.isCasting,
            icon = {
                Icon(
                    Icons.Default.Smartphone,
                    null,
                    tint = if (!castState.isCasting) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            },
            tag = "cast-option-local",
            onClick = { vm.selectCastLocal() },
        )

        if (onlineNodes.isNotEmpty()) {
            Text(
                text = stringResource(R.string.cast_my_nodes_section),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
            )
            onlineNodes.forEach { node ->
                BridgeNodeGroup(
                    node = node,
                    devices = bridgeByNode[node.id].orEmpty(),
                    activeTargetId = (castState.activeTarget as? ActiveCastTarget.Bridge)?.device?.targetId,
                    busy = castState.busy,
                    onRefreshNode = { vm.cast.refreshNodeDevices(node.id) },
                    onSelect = { dev ->
                        if (bookOutput) vm.bookPlayback.selectOutput(ActiveCastTarget.Bridge(dev))
                        else vm.selectCastBridge(dev)
                    },
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.cast_nearby_dlna_section),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
            )
            when {
                !castState.wifiConnected -> CalmStatusBox(stringResource(R.string.cast_wifi_required))
                castState.discoveringLocal && castState.directDevices.isEmpty() -> {
                    Surface(
                        shape = WildStringShapes.card,
                        color = colors.surfaceContainer,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            WildSpinner(SpinnerSize.Sm16)
                            Text(
                                stringResource(R.string.cast_searching_local),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
                castState.directDevices.isEmpty() -> CalmStatusBox(
                    stringResource(
                        if (castState.allLocalDevices.isNotEmpty() && onlineNodes.isNotEmpty()) {
                            R.string.cast_nearby_covered_by_bridge
                        } else {
                            R.string.cast_nearby_empty
                        },
                    ),
                )
                else -> castState.directDevices.forEach { dev ->
                    val selected = (castState.activeTarget as? ActiveCastTarget.LocalDlna)?.device?.normalizedId == dev.normalizedId
                    OutputRowCard(
                        title = dev.friendlyName,
                        subtitle = dev.modelName.takeIf { it.isNotBlank() },
                        badge = stringResource(R.string.cast_direct_dlna_badge),
                        selected = selected,
                        icon = {
                            Icon(
                                Icons.Default.Speaker,
                                null,
                                tint = if (selected) colors.primary else colors.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                        tag = "cast-direct-device-${dev.normalizedId}",
                        onClick = {
                            if (bookOutput) vm.bookPlayback.selectOutput(ActiveCastTarget.LocalDlna(dev))
                            else vm.selectCastDirect(dev)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun BridgeNodeGroup(
    node: CastNode,
    devices: List<CastDevice>,
    activeTargetId: String?,
    busy: Boolean,
    onRefreshNode: () -> Unit,
    onSelect: (CastDevice) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(SuccessColor))
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SettingsButton(
                onClick = onRefreshNode,
                enabled = !busy,
            ) {
                Text(stringResource(R.string.cast_refresh))
            }
        }

        if (devices.isEmpty()) {
            CalmStatusBox(stringResource(R.string.cast_no_speakers))
        } else {
            devices.forEach { dev ->
                val selected = activeTargetId == dev.targetId
                val protocolBadge = if (dev.protocol == "airplay2") {
                    stringResource(R.string.cast_protocol_airplay2)
                } else {
                    stringResource(R.string.cast_protocol_dlna)
                }
                OutputRowCard(
                    title = dev.name,
                    subtitle = dev.model.takeIf { it.isNotBlank() },
                    badge = protocolBadge,
                    selected = selected,
                    icon = {
                        Icon(
                            if (selected) Icons.Default.CastConnected else Icons.Default.Speaker,
                            null,
                            tint = if (selected) colors.primary else colors.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    tag = "cast-bridge-device-${dev.id}",
                    onClick = { onSelect(dev) },
                )
            }
        }
    }
}

@Composable
private fun OutputRowCard(
    title: String,
    subtitle: String?,
    badge: String?,
    selected: Boolean,
    icon: @Composable () -> Unit,
    tag: String,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = WildStringShapes.card,
        color = if (selected) colors.secondaryContainer else colors.surfaceContainer,
        border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(WildStringShapes.card)
            .testTag(tag)
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = tactile(onClick)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            icon()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) colors.onSecondaryContainer else colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!badge.isNullOrBlank() || !subtitle.isNullOrBlank()) {
                    val line = listOfNotNull(badge, subtitle).joinToString(" · ")
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = if (!badge.isNullOrBlank()) FontFamily.Monospace else FontFamily.Default,
                            fontFeatureSettings = "tnum",
                        ),
                        color = if (selected) colors.onSecondaryContainer.copy(alpha = 0.8f) else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (selected) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun CalmStatusBox(text: String) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = WildStringShapes.card,
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun RemoteVolumePanel(
    vm: MusicViewModel,
    castState: CastUiState,
) {
    val colors = MaterialTheme.colorScheme
    val volume = castState.activeState?.volume
    val muted = castState.activeState?.muted
    var draggingValue by remember(castState.activeTarget?.targetKey) { mutableStateOf<Float?>(null) }
    val shownVol = draggingValue?.roundToInt() ?: volume

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.cast_remote_volume),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = when {
                    muted == true -> stringResource(R.string.cast_muted)
                    shownVol != null -> "$shownVol%"
                    else -> stringResource(R.string.cast_volume_unknown)
                },
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontFeatureSettings = "tnum",
                ),
                color = colors.onSurfaceVariant,
                modifier = Modifier.testTag("cast-volume-readout"),
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (muted != null) OutlinedButton(
                onClick = tactile { vm.cast.setMute(!muted) },
                modifier = Modifier.defaultMinSize(minHeight = 48.dp).testTag("cast-mute-button")
                    .semantics { selected = muted },
            ) {
                Icon(
                    if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(stringResource(if (muted) R.string.cast_unmute else R.string.cast_mute))
            }
            if (volume != null) WildSlider(
                value = draggingValue ?: volume.toFloat(),
                onValueChange = { draggingValue = it },
                onValueChangeFinished = {
                    val target = (draggingValue?.roundToInt() ?: volume).coerceIn(0, 100)
                    draggingValue = null
                    vm.cast.setVolume(target)
                },
                valueRange = 0f..100f,
                modifier = Modifier.weight(1f).testTag("cast-volume-slider"),
            )
        }
    }
}
