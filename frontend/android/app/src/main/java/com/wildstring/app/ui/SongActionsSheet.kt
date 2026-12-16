@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.Playlist
import com.wildstring.app.data.Track
import kotlinx.coroutines.launch

internal data class SongActionTarget(val track: Track, val fromPlayer: Boolean)

internal data class SongDownloadStatus(val label: Int, val icon: ImageVector, val enabled: Boolean = false)

internal fun songDownloadStatus(state: String?) = when (state) {
    "complete" -> SongDownloadStatus(R.string.song_saved, Icons.Default.DownloadDone)
    "queued" -> SongDownloadStatus(R.string.download_waiting, Icons.Default.Schedule)
    "downloading" -> SongDownloadStatus(R.string.song_downloading, Icons.Default.Schedule)
    else -> SongDownloadStatus(R.string.ws_app_offline_save, Icons.Default.Download, enabled = true)
}

@Composable
internal fun SongActionsSheet(
    vm: MusicViewModel,
    target: SongActionTarget,
    state: MusicState,
    shownTrack: Track?,
    onDismiss: () -> Unit,
    onAlbum: () -> Unit,
    onArtist: (String) -> Unit,
    onInfo: () -> Unit,
    onSleep: () -> Unit,
    onSelect: () -> Unit,
    onFeature: (String) -> Unit,
    onPlaylist: () -> Unit,
    onRemove: (Playlist) -> Unit,
) {
    val (track, fromPlayer) = target
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val scope = rememberCoroutineScope()
    val dark = LocalDarkAppearance.current
    val colors = MaterialTheme.colorScheme
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val motion = preferences.interfaceAnimations && playbackMotionAllowed()
    val current = track.id == shownTrack?.id
    val artists = track.artists.filter(String::isNotBlank)
    var picking by remember { mutableStateOf(false) }
    var removal by remember { mutableStateOf<Playlist?>(null) }

    val title = stringResource(R.string.track_actions)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("song-actions-sheet").semantics { paneTitle = title },
        sheetState = sheet,
        // Only the list consumes vertical flings. Its velocity must never transfer to the sheet.
        sheetGesturesEnabled = false,
        dragHandle = null,
        containerColor = colors.surfaceContainerHigh,
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = !dark, isAppearanceLightNavigationBars = !dark,
            shouldDismissOnBackPress = !picking,
        ),
    ) {
        BackHandler(picking) { picking = false }
        MusicSheetHeader(vm, track.coverId, track.title, stringResource(R.string.track_actions_close), onDismiss) {
            Text(track.artistCredit.ifBlank { track.artist }, style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        SongActionPages(picking, motion, artists, { picking = false }, onArtist) {
            val downloads by vm.repository.downloads.entries.collectAsStateWithLifecycle()
            val offline = downloads.firstOrNull { it.track.id == track.id }?.state
            val loved = (if (current) shownTrack else state.tracks.firstOrNull { it.id == track.id })?.loved ?: track.loved
            SongGridRow {
                QuickAction(stringResource(R.string.play_next), Icons.AutoMirrored.Filled.PlaylistPlay, motion) {
                    vm.addToQueue(track, next = true) { if (it) vm.notify(com.wildstring.app.AppLanguage.string(R.string.queued_next)) }
                    onDismiss()
                }
                QuickAction(stringResource(if (loved) R.string.song_unlike else R.string.song_like),
                    if (loved) Icons.Default.Favorite else Icons.Default.FavoriteBorder, motion,
                    selected = loved, enabled = track.id !in state.pendingFavorites) { vm.favorite(track) }
            }
            Spacer(Modifier.height(8.dp))
            SongGridRow {
                QuickAction(stringResource(R.string.queue_add), Icons.AutoMirrored.Filled.QueueMusic, motion) {
                    vm.addToQueue(track) { if (it) vm.notify(com.wildstring.app.AppLanguage.string(R.string.queued_added)) }
                    onDismiss()
                }
                val save = stringResource(R.string.ws_app_offline_save)
                val download = songDownloadStatus(offline)
                QuickAction(stringResource(download.label), download.icon, motion, tag = save, enabled = download.enabled) { vm.download(listOf(track)) }
            }
            Spacer(Modifier.height(8.dp))
            SongGridRow {
                ActionCell(stringResource(R.string.open_album), Icons.Default.Album, navigate = true, onClick = onAlbum)
                if (artists.isNotEmpty()) {
                    val artistLabel = stringResource(R.string.open_artist)
                    ActionCell(if (artists.size == 1) artistLabel else stringResource(R.string.song_artists, artists.size),
                        Icons.Default.Person, navigate = true, tag = artistLabel) {
                        if (artists.size == 1) onArtist(artists.single()) else picking = true
                    }
                }
            }
            SongGridRow {
                if (!track.isPodcast) ActionCell(stringResource(R.string.track_info), Icons.Outlined.Info, navigate = true) {
                    scope.launch { sheet.hide(); onInfo() }
                }
                ActionCell(stringResource(R.string.playlist_add), Icons.AutoMirrored.Filled.PlaylistAdd, navigate = true, onClick = onPlaylist)
            }
            if (fromPlayer && current && !track.isPodcast) {
                val landscape by vm.playerLandscape.collectAsStateWithLifecycle()
                PlaybackSkinSelector(preferences.playbackStyle, motion, vm.settings::playbackStyle)
                SongGridRow {
                    ActionCell(stringResource(if (landscape) R.string.player_landscape_exit else R.string.player_landscape_enter),
                        Icons.Default.ScreenRotation) { vm.playerLandscape.value = !landscape; onDismiss() }
                    ActionCell(stringResource(R.string.sleep_timer), Icons.Default.Bedtime, onClick = onSleep)
                }
                SongGridRow {
                    ActionCell(stringResource(R.string.song_gain), Icons.AutoMirrored.Filled.VolumeUp) { onFeature("gain") }
                    ActionCell(stringResource(R.string.lyrics_refresh), Icons.Default.Refresh) { vm.refreshLyrics(); onDismiss() }
                }
            } else if (!fromPlayer) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp), color = colors.outlineVariant)
                val selectable = state.kind in listOf("tracks", "recent")
                SongGridRow {
                    ActionCell(stringResource(R.string.song_gain), Icons.AutoMirrored.Filled.VolumeUp, compact = selectable && current) { onFeature("gain") }
                    if (selectable) ActionCell(stringResource(R.string.track_select_multiple), Icons.Default.Checklist, compact = current, onClick = onSelect)
                    if (current) ActionCell(stringResource(R.string.lyrics_refresh), Icons.Default.Refresh, compact = selectable) {
                        vm.refreshLyrics(); onDismiss()
                    }
                }
            }
            if (state.account?.profile in listOf("owner", "librarian", "editor")) {
                Spacer(Modifier.height(8.dp))
                SongGridRow(Modifier.background(colors.surfaceContainerHighest, RoundedCornerShape(16.dp))) {
                    ActionCell(stringResource(R.string.track_edit), Icons.Default.Edit) { onFeature("metadata") }
                    ActionCell(stringResource(R.string.lyrics_edit_timing), Icons.Default.Lyrics) { onFeature("lyrics") }
                }
            }
            if (!fromPlayer && state.activePlaylist?.kind == "manual") {
                val label = stringResource(R.string.playlist_remove_track)
                TextButton({ removal = state.activePlaylist }, Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag("song-action-$label"), destructive = true) {
                    Icon(Icons.Default.RemoveCircleOutline, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(label)
                }
            }
        }
    }
    removal?.let { playlist ->
        AlertDialog(onDismissRequest = { removal = null },
            title = { Text(stringResource(R.string.playlist_remove_track)) },
            text = { Text(stringResource(R.string.song_remove_confirm, track.title, playlist.name)) },
            confirmButton = { TextButton(tactile { removal = null; onRemove(playlist) }, destructive = true) { Text(stringResource(R.string.queue_remove)) } },
            dismissButton = { TextButton({ removal = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

@Composable
private fun SongGridRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
internal fun RowScope.QuickAction(
    label: String, icon: ImageVector, motion: Boolean, tag: String = label, selected: Boolean? = null,
    enabled: Boolean = true, onClick: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    // Animate the full unit interval so spring settling never rounds away part of the small scale change.
    val depth = if (motion) animateFloatAsState(if (pressed) 1f else 0f,
        MaterialTheme.motionScheme.fastSpatialSpec(), label = "key-press").value else 0f
    val fill = if (pressed) lerp(colors.surfaceContainerHighest, colors.onSurface, .08f) else colors.surfaceContainerHighest
    Box(Modifier.weight(1f).fillMaxHeight().heightIn(min = 56.dp).testTag("song-action-$tag")
        .semantics { if (selected != null) this.selected = selected }
        .clickable(interactions, indication = null, enabled = enabled, role = Role.Button, onClick = tactile(onClick))) {
        Row(Modifier.fillMaxSize().graphicsLayer { scaleX = 1f - .03f * depth; scaleY = scaleX }
            .testTag("song-key-$tag").background(fill, RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, null, Modifier.size(22.dp), tint = if (selected == true) colors.primary else colors.onSurface)
            Text(label, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun RowScope.ActionCell(
    label: String, icon: ImageVector, navigate: Boolean = false, tag: String = label, compact: Boolean = false, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
        .testTag("song-action-$tag").clickable(role = Role.Button, onClick = tactile(onClick))
    if (compact) {
        Column(modifier.padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    } else {
        Row(modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (navigate) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun PlaybackSkinSelector(style: String, motion: Boolean, select: (String) -> Unit) {
    val styles = listOf("vinyl", "cassette", "cover")
    val target = styles.indexOf(style).coerceAtLeast(0).toFloat()
    val position = if (motion) animateFloatAsState(target, MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "skin-position").value else target
    val colors = MaterialTheme.colorScheme
    val feedback = LocalTactileFeedback.current
    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("sheet-playback-style")
        .background(colors.surfaceContainerHighest, RoundedCornerShape(18.dp)).padding(4.dp)) {
        Box(Modifier.matchParentSize()) {
            Box(Modifier.fillMaxWidth(1f / styles.size).fillMaxHeight()
                .graphicsLayer { translationX = size.width * position }
                .testTag("skin-thumb").background(colors.surfaceContainerHigh, RoundedCornerShape(14.dp)))
        }
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            styles.forEach { key ->
                val active = style == key
                Box(Modifier.weight(1f).heightIn(min = 48.dp).testTag("skin-$key")
                    .selectable(active, interactionSource = null, indication = null, role = Role.RadioButton) {
                        if (!active) { feedback(TactileKind.Tap); select(key) }
                    }, contentAlignment = Alignment.Center) {
                    Text(stringResource(playbackStyleLabel(key)), style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold, color = if (active) colors.tertiary else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun SongActionPages(
    picking: Boolean, motion: Boolean, artists: List<String>, back: () -> Unit, onArtist: (String) -> Unit,
    menu: @Composable ColumnScope.() -> Unit,
) {
    // Keep the measured menu viewport and scroll state while the artist page replaces its content.
    val scroll = rememberScrollState()
    var menuHeight by remember { mutableIntStateOf(0) }
    val page: @Composable (Boolean) -> Unit = { choose ->
        if (choose) {
            Column(Modifier.fillMaxWidth().height(with(LocalDensity.current) { menuHeight.toDp() })
                .testTag("artist-picker").padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("artist-back")
                    .clickable(onClick = tactile(back)), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null)
                    Text(stringResource(R.string.song_choose_artist), style = MaterialTheme.typography.titleMedium)
                }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    artists.forEach { artist ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = tactile { onArtist(artist) })
                            .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(artist, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().heightIn(max = 640.dp).onSizeChanged { menuHeight = it.height }
                .testTag("song-actions-scroll").verticalScroll(scroll, overscrollEffect = null)
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp), content = menu)
        }
    }
    if (motion) {
        AnimatedContent(picking, transitionSpec = {
            val direction = if (targetState) 1 else -1
            ((slideInHorizontally(tween(200)) { direction * it / 6 } + fadeIn(tween(200))) togetherWith
                (slideOutHorizontally(tween(200)) { -direction * it / 6 } + fadeOut(tween(200)))).using(null)
        }, label = "artist-page") { page(it) }
    } else page(picking)
}
