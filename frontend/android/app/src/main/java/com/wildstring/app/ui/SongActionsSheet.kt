@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.Playlist
import com.wildstring.app.data.Track
import kotlinx.coroutines.launch
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSpacing

internal data class SongActionTarget(val track: Track, val fromPlayer: Boolean, val phoneLyrics: Boolean? = null)

internal enum class SongSubmenu(val title: Int, val tag: String) {
    Artists(R.string.song_choose_artist, "artist"),
    Tools(R.string.song_playback_tools, "playback-tools"),
    Manage(R.string.song_manage, "song-manage"),
}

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
    onToggleLyrics: () -> Unit,
    onSelect: () -> Unit,
    onFeature: (String) -> Unit,
    onSplit: () -> Unit,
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
    val phoneLyrics = target.phoneLyrics?.takeIf { current && !track.isPodcast }
    val canEdit = state.canEditMusic(track.libraryId)
    val splitAction: @Composable () -> Unit = {
        if (state.canSplit(track)) {
            SongActionRow(
                if (track.isSplit) R.string.unsplit_title else R.string.track_split_title,
                if (track.isSplit) Icons.AutoMirrored.Filled.Undo else Icons.Default.ContentCut,
                onClick = onSplit,
            )
        }
    }
    val loved = (if (current) shownTrack else state.tracks.firstOrNull { it.id == track.id })?.loved ?: track.loved
    val likeLabel = stringResource(if (loved) R.string.song_unlike else R.string.song_like)
    val likeIcon = if (loved) Icons.Default.Favorite else Icons.Default.FavoriteBorder
    var submenu by remember(phoneLyrics) { mutableStateOf<SongSubmenu?>(null) }
    var removal by remember { mutableStateOf<Playlist?>(null) }

    fun queue(next: Boolean) {
        vm.addToQueue(track, next) { added ->
            if (added) vm.notify(com.wildstring.app.AppLanguage.string(if (next) R.string.queued_next else R.string.queued_added))
        }
        onDismiss()
    }
    fun artist() {
        if (artists.size == 1) onArtist(artists.single()) else submenu = SongSubmenu.Artists
    }
    fun info() {
        scope.launch { sheet.hide(); onInfo() }
    }

    val title = stringResource(R.string.track_actions)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("song-actions-sheet").semantics { paneTitle = title },
        sheetState = sheet,
        // Only the list consumes vertical flings. Its velocity must never transfer to the sheet.
        sheetGesturesEnabled = false,
        dragHandle = null,
        containerColor = if (phoneLyrics != null) colors.surface else colors.surfaceContainerHigh,
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = !dark, isAppearanceLightNavigationBars = !dark,
            shouldDismissOnBackPress = submenu == null,
        ),
    ) {
        CatalogSheetEscape { if (submenu != null) submenu = null else onDismiss() }
        BackHandler(submenu != null) { submenu = null }
        MusicSheetHeader(vm, track.artworkId, track.coverId, track.title, stringResource(R.string.track_actions_close), onDismiss,
            kind = track.artworkKind,
            favorite = if (phoneLyrics == null) null else {
                {
                    IconButton(tactile(favoriteFeedback(loved)) { vm.favorite(track) },
                        Modifier.testTag("song-action-$likeLabel").semantics { selected = loved },
                        enabled = track.id !in state.pendingFavorites) {
                        Icon(likeIcon, likeLabel, tint = if (loved) colors.primary else colors.onSurface)
                    }
                }
            },
        ) {
            Text(track.artistCredit.ifBlank { track.artist }, style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant, maxLines = if (phoneLyrics != null) 1 else 2, overflow = TextOverflow.Ellipsis)
        }
        SongActionPages(submenu, motion, back = { submenu = null }, detail = { page ->
            when (page) {
                SongSubmenu.Artists -> artists.forEach { artist ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = tactile { onArtist(artist) })
                        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(artist, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
                    }
                }
                SongSubmenu.Tools -> {
                    val landscape by vm.playerLandscape.collectAsStateWithLifecycle()
                    SongActionRow(R.string.play_next, Icons.AutoMirrored.Filled.PlaylistPlay) { queue(true) }
                    SongActionRow(R.string.queue_add, Icons.AutoMirrored.Filled.QueueMusic) { queue(false) }
                    SongActionRow(if (landscape) R.string.player_landscape_exit else R.string.player_landscape_enter,
                        Icons.Default.ScreenRotation) { vm.playerLandscape.value = !landscape; onDismiss() }
                    SongActionRow(R.string.song_gain, Icons.AutoMirrored.Filled.VolumeUp) { onFeature("gain") }
                }
                SongSubmenu.Manage -> {
                    SongActionRow(R.string.lyrics_refresh, Icons.Default.Refresh) { vm.refreshLyrics(); onDismiss() }
                    if (canEdit) {
                        SongActionRow(R.string.track_edit, Icons.Default.Edit) { onFeature("metadata") }
                        SongActionRow(R.string.lyrics_edit_timing, Icons.Default.Lyrics) { onFeature("lyrics") }
                        splitAction()
                    }
                }
            }
        }) {
            val downloads by vm.repository.downloads.entries.collectAsStateWithLifecycle()
            val download = songDownloadStatus(downloads.firstOrNull { it.track.id == track.id }?.state)
            val save = stringResource(R.string.ws_app_offline_save)
            if (phoneLyrics != null) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    SongShortcut(R.string.playlist_add, Icons.AutoMirrored.Filled.PlaylistAdd, onClick = onPlaylist)
                    SongShortcut(download.label, download.icon, tag = save, enabled = download.enabled) { vm.download(listOf(track)) }
                    SongShortcut(if (phoneLyrics) R.string.player_return_cover else R.string.lyrics_view,
                        if (phoneLyrics) Icons.Default.Album else Icons.Default.Lyrics, onClick = onToggleLyrics)
                    SongShortcut(R.string.sleep_timer, Icons.Default.Bedtime, onClick = onSleep)
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.outlineVariant)
                SongActionRow(R.string.open_album, Icons.Default.Album, navigate = true, onClick = onAlbum)
                if (artists.isNotEmpty()) SongActionRow(R.string.open_artist, Icons.Default.Person, navigate = true, onClick = ::artist)
                SongActionRow(R.string.track_info, Icons.Outlined.Info, navigate = true, onClick = ::info)
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.outlineVariant)
                SongActionRow(R.string.song_playback_tools, Icons.Default.Tune, navigate = true) { submenu = SongSubmenu.Tools }
                SongActionRow(R.string.song_manage, Icons.Default.Edit, navigate = true) { submenu = SongSubmenu.Manage }
                return@SongActionPages
            }
            SongGridRow {
                QuickAction(stringResource(R.string.play_next), Icons.AutoMirrored.Filled.PlaylistPlay, motion) { queue(true) }
                QuickAction(likeLabel, likeIcon, motion, selected = loved, enabled = track.id !in state.pendingFavorites,
                    feedback = favoriteFeedback(loved)) { vm.favorite(track) }
            }
            Spacer(Modifier.height(WildStringSpacing.related))
            SongGridRow {
                QuickAction(stringResource(R.string.queue_add), Icons.AutoMirrored.Filled.QueueMusic, motion) { queue(false) }
                QuickAction(stringResource(download.label), download.icon, motion, tag = save, enabled = download.enabled) { vm.download(listOf(track)) }
            }
            Spacer(Modifier.height(WildStringSpacing.related))
            SongGridRow {
                ActionCell(stringResource(R.string.open_album), Icons.Default.Album, navigate = true, onClick = onAlbum)
                if (artists.isNotEmpty()) {
                    val artistLabel = stringResource(R.string.open_artist)
                    ActionCell(if (artists.size == 1) artistLabel else stringResource(R.string.song_artists, artists.size),
                        Icons.Default.Person, navigate = true, tag = artistLabel, onClick = ::artist)
                }
            }
            SongGridRow {
                if (!track.isPodcast) ActionCell(stringResource(R.string.track_info), Icons.Outlined.Info, navigate = true, onClick = ::info)
                ActionCell(stringResource(R.string.playlist_add), Icons.AutoMirrored.Filled.PlaylistAdd, navigate = true, onClick = onPlaylist)
            }
            if (fromPlayer && current && !track.isPodcast) {
                val landscape by vm.playerLandscape.collectAsStateWithLifecycle()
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
            if (canEdit) {
                Spacer(Modifier.height(WildStringSpacing.related))
                SongGridRow(Modifier.background(colors.surfaceContainerHighest, WildStringShapes.panel)) {
                    ActionCell(stringResource(R.string.track_edit), Icons.Default.Edit) { onFeature("metadata") }
                    ActionCell(stringResource(R.string.lyrics_edit_timing), Icons.Default.Lyrics) { onFeature("lyrics") }
                }
            }
            splitAction()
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
private fun RowScope.SongShortcut(
    label: Int, icon: ImageVector, tag: String = stringResource(label), enabled: Boolean = true, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.weight(1f).fillMaxHeight().clip(WildStringShapes.control).testTag("song-action-$tag")
        .clickable(enabled = enabled, role = Role.Button, onClick = tactile(onClick)).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val tint = if (enabled) colors.onSurface else colors.onSurfaceVariant
        Icon(icon, null, Modifier.size(44.dp).background(colors.surfaceContainerHighest, CircleShape).padding(11.dp), tint = tint)
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, color = tint)
    }
}

@Composable
private fun SongActionRow(label: Int, icon: ImageVector, navigate: Boolean = false, onClick: () -> Unit) {
    SongGridRow { ActionCell(stringResource(label), icon, navigate, onClick = onClick) }
}

@Composable
private fun SongGridRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
internal fun RowScope.QuickAction(
    label: String, icon: ImageVector, motion: Boolean, tag: String = label, selected: Boolean? = null,
    enabled: Boolean = true, feedback: TactileKind = TactileKind.Tap, onClick: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    // Animate the full unit interval so spring settling never rounds away part of the small scale change.
    val depth = if (motion) animateFloatAsState(if (pressed) 1f else 0f,
        MaterialTheme.motionScheme.fastSpatialSpec(), label = "key-press") else null
    val fill = if (pressed) lerp(colors.surfaceContainerHighest, colors.onSurface, .08f) else colors.surfaceContainerHighest
    Box(Modifier.weight(1f).fillMaxHeight().heightIn(min = 56.dp).testTag("song-action-$tag")
        .semantics { if (selected != null) this.selected = selected }
        .clickable(interactions, indication = null, enabled = enabled, role = Role.Button, onClick = tactile(feedback, onClick))) {
        Row(Modifier.fillMaxSize().graphicsLayer { scaleX = 1f - .03f * (depth?.value ?: 0f); scaleY = scaleX }
            .testTag("song-key-$tag").background(fill, WildStringShapes.panel).padding(horizontal = 12.dp, vertical = 8.dp),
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
    val modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp).clip(WildStringShapes.control)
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
internal fun SongActionPages(
    submenu: SongSubmenu?, motion: Boolean, back: () -> Unit, detail: @Composable (SongSubmenu) -> Unit,
    menu: @Composable ColumnScope.() -> Unit,
) {
    // Keep the measured menu viewport and scroll state while a submenu replaces its content.
    val scroll = rememberScrollState()
    var menuHeight by remember { mutableIntStateOf(0) }
    val page: @Composable (SongSubmenu?) -> Unit = { child ->
        if (child != null) {
            Column(Modifier.fillMaxWidth().height(with(LocalDensity.current) { menuHeight.toDp() })
                .testTag("${child.tag}-picker").padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("${child.tag}-back")
                    .clickable(role = Role.Button, onClick = tactile(back)), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.back))
                    Text(stringResource(child.title), style = MaterialTheme.typography.titleMedium)
                }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (child != SongSubmenu.Artists) HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    detail(child)
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().heightIn(max = 640.dp).onSizeChanged { menuHeight = it.height }
                .testTag("song-actions-scroll").verticalScroll(scroll, overscrollEffect = null)
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp), content = menu)
        }
    }
    if (motion) {
        val slideSpec = MaterialTheme.motionScheme.fastSpatialSpec<IntOffset>()
        val fadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
        AnimatedContent(submenu, transitionSpec = {
            val direction = if (targetState != null) 1 else -1
            ((slideInHorizontally(slideSpec) { direction * it / 6 } + fadeIn(fadeSpec)) togetherWith
                (slideOutHorizontally(slideSpec) { -direction * it / 6 } + fadeOut(fadeSpec))).using(null)
        }, label = "song-submenu") { page(it) }
    } else page(submenu)
}
