package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.data.PlaybackRequest
import com.wildstring.app.data.Playlist
import com.wildstring.app.ui.designsystem.WildStringShapes
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable internal fun downloadQualityLabel(bitrate: Int) = if (bitrate == 0) stringResource(R.string.quality_original) else "AAC $bitrate kbps"

@Composable internal fun OfflineSettings(vm: MusicViewModel, allowNotifications: (() -> Unit)?) {
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    var expanded by rememberSaveable { mutableStateOf(false) }
    val downloads = vm.repository.downloads
    var quality by remember { mutableIntStateOf(downloads.bitrate) }
    var wifi by remember { mutableStateOf(downloads.wifiOnly) }
    var menu by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var playlists by remember { mutableStateOf<List<Playlist>?>(null) }
    var selected by remember { mutableStateOf<Set<String>?>(null) }
    val selectionLock = remember { Mutex() }
    LaunchedEffect(downloads) { selected = withContext(Dispatchers.IO) { downloads.followedPlaylists() } }
    val status by vm.offlineSyncStatus.collectAsStateWithLifecycle()
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    fun changeWifi(enabled: Boolean) {
        wifi = enabled
        downloads.wifiOnly = enabled
        scope.launch { action.run { vm.syncOfflinePlaylists() } }
    }
    fun choosePlaylists() {
        choosing = true
        scope.launch { action.run { playlists = vm.allPlaylists() } }
    }
    val syncStatus: @Composable () -> Unit = {
        if (status.isNotBlank()) Text(status, Modifier.padding(horizontal = if (phone) 16.dp else 0.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
        ActionStatus(action)
        if (!selected.isNullOrEmpty()) FilledTonalButton(
            { scope.launch { action.run { vm.syncOfflinePlaylists() } } },
            enabled = !action.busy,
            shape = WildStringShapes.control,
            colors = tonalActionColors(),
            modifier = if (phone) Modifier.padding(horizontal = 16.dp, vertical = 8.dp) else Modifier.padding(top = 6.dp),
        ) { Text(stringResource(R.string.playlist_check_now)) }
    }
    if (phone) {
        var capacity by remember { mutableIntStateOf(downloads.capacityGb) }
        Column(
            Modifier.fillMaxSize().testTag("offline-preferences").verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            SettingsGroup {
                SettingsChoice(
                    stringResource(R.string.download_capacity), "$capacity GB", Icons.Default.Storage,
                    listOf(1, 2, 4, 8, 16, 32, 64).map { it to "$it GB" }, capacity,
                    description = stringResource(R.string.offline_capacity_hint),
                    change = { downloads.capacityGb = it; capacity = it }, tag = "offline-capacity",
                )
                SettingsChoice(
                    stringResource(R.string.download_quality), downloadQualityLabel(quality), Icons.Default.GraphicEq,
                    PlaybackRequest.bitrates.map { it to downloadQualityLabel(it) }, quality,
                    description = stringResource(R.string.download_quality_hint),
                    change = { downloads.bitrate = it; quality = it }, tag = "offline-quality",
                )
                ListItem(
                    leadingContent = { Icon(Icons.Default.Wifi, null) },
                    headlineContent = { Text(stringResource(R.string.download_wifi_only)) },
                    trailingContent = { Switch(wifi, onCheckedChange = null) },
                    modifier = Modifier.toggleable(wifi, role = Role.Switch, onValueChange = ::changeWifi),
                )
            }
            SettingsGroup {
                SettingsAction(
                    stringResource(R.string.playlist_auto_download), Icons.Default.LibraryMusic,
                    enabled = selected != null, subtitle = selected?.let {
                        if (it.isEmpty()) stringResource(R.string.not_enabled) else stringResource(R.string.offline_playlist_count, it.size)
                    },
                    tag = "auto-playlists", action = ::choosePlaylists,
                )
                if (allowNotifications != null) SettingsAction(
                    stringResource(R.string.download_allow_notifications), Icons.Default.Notifications,
                    tag = "download-notifications", action = allowNotifications,
                )
                syncStatus()
            }
            Text(stringResource(R.string.offline_keep_hint), Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall, color = muted)
        }
    } else {
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("offline-settings")
                .clickable { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(if (expanded) R.string.download_settings_collapse else R.string.download_settings_expand),
                        style = MaterialTheme.typography.titleSmall)
                    if (!expanded) {
                        val network = stringResource(if (wifi) R.string.download_wifi_only else R.string.offline_any_network)
                        val count = selected?.let { stringResource(R.string.offline_playlist_count, it.size) }
                        Text(listOfNotNull(downloadQualityLabel(quality), network, count).joinToString(" · "),
                            style = WildStringType.numeric(MaterialTheme.typography.bodySmall), color = muted)
                    }
                }
                Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, tint = muted)
            }
            if (expanded) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.download_quality), Modifier.weight(1f))
                    Box {
                        OutlinedButton({ menu = true }, shape = WildStringShapes.control) { Text(downloadQualityLabel(quality), style = WildStringType.numeric(MaterialTheme.typography.labelLarge)) }
                        DropdownMenu(menu, { menu = false }) {
                            PlaybackRequest.bitrates.forEach { rate -> DropdownMenuItem(text = { Text(downloadQualityLabel(rate)) },
                                onClick = { downloads.bitrate = rate; quality = rate; menu = false }) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.download_wifi_only), Modifier.weight(1f))
                    Switch(wifi, ::changeWifi)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.playlist_auto_count, selected.orEmpty().size), Modifier.weight(1f), style = WildStringType.numeric(MaterialTheme.typography.bodyMedium))
                    OutlinedButton(::choosePlaylists, enabled = selected != null, shape = WildStringShapes.control) { Text(stringResource(R.string.playlist_choose)) }
                }
                Text(stringResource(R.string.offline_auto_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                syncStatus()
                Text(stringResource(R.string.offline_keep_hint), style = MaterialTheme.typography.bodySmall, color = muted)
                if (allowNotifications != null) OutlinedButton(allowNotifications, shape = WildStringShapes.control, modifier = Modifier.padding(top = 8.dp)) { Text(stringResource(R.string.download_allow_notifications)) }
            }
        }
    }
    if (choosing) AlertDialog(onDismissRequest = { choosing = false }, title = { Text(stringResource(R.string.playlist_auto_download)) }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
            if (phone) Text(stringResource(R.string.download_playlist_hint),
                Modifier.padding(bottom = 12.dp), color = muted, style = MaterialTheme.typography.bodySmall)
            if (playlists == null) Text(if (action.busy) stringResource(R.string.playlist_loading) else stringResource(R.string.playlist_loading_failed))
            playlists?.forEach { playlist ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(playlist.id in selected.orEmpty(), { enabled ->
                        val owner = vm.repository.session.cacheScope() ?: return@Checkbox
                        scope.launch {
                            selectionLock.withLock {
                                val updated = withContext(Dispatchers.IO) {
                                    downloads.followPlaylist(playlist.id, enabled, owner)
                                    downloads.followedPlaylists()
                                }
                                if (owner == vm.repository.session.cacheScope()) selected = updated
                            }
                        }
                    })
                    Column(Modifier.weight(1f)) { Text(playlist.name); Text(stringResource(R.string.track_count, playlist.trackCount), style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }, confirmButton = { TextButton({ choosing = false; scope.launch { action.run { vm.syncOfflinePlaylists() } } }) { Text(stringResource(R.string.done)) } })
}
