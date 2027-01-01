package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.selected
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wildstring.app.R
import com.wildstring.app.data.Track
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.ArtworkKind

@Composable
internal fun MusicSheetHeader(
    vm: MusicViewModel,
    artworkId: String,
    coverId: String?,
    title: String,
    closeLabel: String,
    onClose: () -> Unit,
    kind: ArtworkKind = ArtworkKind.Album,
    favorite: (@Composable () -> Unit)? = null,
    subtitle: @Composable ColumnScope.() -> Unit,
) {
    val shortWindow = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() < 480.dp }
    val compact = favorite != null
    Row(Modifier.fillMaxWidth().testTag("music-sheet-header").padding(start = 16.dp, top = 16.dp, end = 8.dp, bottom = 8.dp),
        verticalAlignment = if (compact) Alignment.CenterVertically else Alignment.Top) {
        Cover(vm, coverId, title, Modifier.size(if (compact) 48.dp else 64.dp)
            .testTag("music-sheet-cover").clearAndSetSemantics {}, artworkId, kind)
        Column(Modifier.weight(1f).padding(start = if (compact) 12.dp else 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, Modifier.testTag("music-sheet-title").semantics { heading() },
                fontFamily = FontFamily.Default, fontWeight = FontWeight.Medium,
                fontSize = if (compact) 18.sp else 24.sp, lineHeight = if (compact) 24.sp else 30.sp,
                color = MaterialTheme.colorScheme.onSurface, maxLines = if (compact || shortWindow) 1 else 2, overflow = TextOverflow.Ellipsis)
            subtitle()
        }
        favorite?.invoke()
        IconButton(tactile(onClose)) { Icon(Icons.Default.Close, closeLabel, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
internal fun TrackInfoSheet(
    vm: MusicViewModel,
    track: Track,
    state: MusicState,
    shownTrack: Track?,
    fromPlayer: Boolean,
    onMore: () -> Unit,
    onEdit: () -> Unit,
    onPlaylist: () -> Unit,
    onDismiss: () -> Unit,
    onAlbum: () -> Unit,
    onArtist: (String, String) -> Unit,
    onTag: (String) -> Unit,
    onGenre: (String) -> Unit,
    onLabel: (String) -> Unit,
) {
    val supportsRichMetadataFilters = state.supportsRichMetadataFilters
    fun follow(action: () -> Unit) {
        onDismiss()
        action()
    }

    val artist = track.artistCredit.ifBlank { track.artist }
    val separateCredit = track.artists.isNotEmpty() && artist != track.artist
    val credits = listOf(
        Triple(R.string.artists, "artist", if (separateCredit) track.artists else emptyList()),
        Triple(R.string.vocalists, "vocalist", track.vocalists),
        Triple(R.string.lyricists, "lyricist", track.lyricists),
        Triple(R.string.composers, "composer", track.composers),
        Triple(R.string.arrangers, "arranger", track.arrangers),
    ).filter { it.third.isNotEmpty() }
    val release = listOf(
        R.string.album_artists to track.albumArtistCredit,
        R.string.track_info_release_date to track.releaseDate.orEmpty(),
        R.string.track_info_original_date to track.originalDate.orEmpty(),
        R.string.track_info_catalog_number to track.catalogNumber.orEmpty(),
    ).filter { it.second.isNotBlank() }
    val hasDetails = track.format.isNotBlank() || release.isNotEmpty() || !track.label.isNullOrBlank() || track.description.isNotBlank() ||
        track.tags.isNotEmpty() || track.genres.isNotEmpty() || credits.isNotEmpty() || artist != track.artist

    MusicInfoSheet(R.string.track_info, "track-info", onDismiss, fromPlayer = fromPlayer, headerAction = {
        if (!track.isPodcast && state.canEditMusic(track.libraryId)) {
            IconButton(tactile { follow(onEdit) }, Modifier.testTag("track-info-edit")) {
                Icon(Icons.Default.Edit, stringResource(R.string.track_edit))
            }
        }
        IconButton(tactile { follow(onMore) }, Modifier.testTag("track-info-more")) {
            Icon(Icons.Default.MoreVert, stringResource(R.string.info_song_more))
        }
    }, footer = {
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        val downloads by vm.repository.downloads.entries.collectAsStateWithLifecycle()
        val offline = downloads.firstOrNull { it.track.id == track.id }?.state
        val loved = (shownTrack?.takeIf { it.id == track.id } ?: state.tracks.firstOrNull { it.id == track.id })?.loved ?: track.loved
        val queued = stringResource(R.string.queued_next)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            InfoAction(R.string.info_play_next, Icons.AutoMirrored.Filled.PlaylistPlay, enabled = track.isAvailable) {
                vm.addToQueue(track, next = true) { if (it) vm.notify(queued) }
                onDismiss()
            }
            InfoAction(if (loved) R.string.song_unlike else R.string.song_like,
                if (loved) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                enabled = track.id !in state.pendingFavorites, active = loved, feedback = favoriteFeedback(loved)) { vm.favorite(track) }
            InfoAction(R.string.info_add_playlist, Icons.AutoMirrored.Filled.PlaylistAdd) { follow(onPlaylist) }
            val download = songDownloadStatus(offline)
            InfoAction(if (download.enabled) R.string.info_download else download.label, download.icon,
                enabled = track.isAvailable && download.enabled) { vm.download(listOf(track)) }
        }
    }) {
        TrackInfoGroup {
            Row(Modifier.fillMaxWidth().testTag("music-sheet-header"), verticalAlignment = Alignment.CenterVertically) {
                Cover(vm, track, track.title, Modifier.size(64.dp)
                    .testTag("music-sheet-cover").clearAndSetSemantics {})
                Text(track.title, Modifier.weight(1f).padding(start = 14.dp).testTag("music-sheet-title").semantics { heading() },
                    fontFamily = FontFamily.Default, style = MaterialTheme.typography.titleLarge)
                CopyMusicButton(track.title, R.string.info_copy_song)
            }
        }
        TrackInfoGroup {
            MetadataField(if (separateCredit) R.string.track_info_credit else R.string.artists, tag = "credit") { field ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (!separateCredit && track.artists.size > 1) {
                        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            track.artists.forEach { name -> MetadataLink(field, name) { follow { onArtist(name, "artist") } } }
                        }
                    } else {
                        MetadataLink(field, artist, Modifier.weight(1f).testTag("header-artist"),
                            header = true, enabled = track.artists.singleOrNull() == artist) { follow { onArtist(artist, "artist") } }
                    }
                    CopyMusicButton(artist, R.string.info_copy_artist)
                }
            }
            track.album?.takeIf(String::isNotBlank)?.let { album ->
                MetadataField(R.string.albums) { field ->
                    MetadataLink(field, album, Modifier.testTag("header-album"),
                        header = true, enabled = !track.albumId.isNullOrBlank(), onClick = onAlbum)
                }
            }
            credits.forEach { (label, role, names) ->
                MetadataField(label) { field ->
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        names.forEach { name -> MetadataLink(field, name) { follow { onArtist(name, role) } } }
                    }
                }
            }
        }
        TrackInfoGroup {
            release.forEach { (label, value) ->
                MetadataField(label) {
                    Text(value, Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.onSurface,
                        style = WildStringType.numeric(MaterialTheme.typography.bodyMedium))
                }
            }
            if (!track.label.isNullOrBlank()) {
                MetadataField(R.string.track_info_label) { field ->
                    MetadataLink(field, track.label,
                        enabled = supportsRichMetadataFilters && track.label.codePointCount(0, track.label.length) <= 256,
                    ) { follow { onLabel(track.label) } }
                }
            }
            listOf(
                Triple(R.string.track_info_genres, track.genres, onGenre),
                Triple(R.string.track_info_tags, track.tags, onTag),
            ).forEach { (label, values, navigate) ->
                if (values.isNotEmpty()) MetadataField(label) { field ->
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        values.forEach { value ->
                            if (supportsRichMetadataFilters && value.codePointCount(0, value.length) <= 128) {
                                Box(Modifier.metadataTarget(field, value, tactile { follow { navigate(value) } }),
                                    contentAlignment = Alignment.Center) {
                                    Text(value, Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest, WildStringShapes.pill)
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                        color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
                                }
                            } else {
                                Text(value, Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
            if (track.description.isNotBlank()) {
                Text(track.description, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
            }
            if (!hasDetails) {
                Text(stringResource(R.string.track_info_empty), Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            if (track.format.isNotBlank()) {
                MetadataField(R.string.info_format) { Text(track.format.uppercase(), Modifier.padding(vertical = 6.dp)) }
            }
        }
    }
}

@Composable
private fun TrackInfoGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(vertical = 5.dp), shape = WildStringShapes.card,
        color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(12.dp), content = content)
    }
}

@Composable
private fun RowScope.InfoAction(
    @StringRes label: Int, icon: ImageVector, enabled: Boolean = true, active: Boolean? = null,
    feedback: TactileKind = TactileKind.Tap, action: () -> Unit,
) {
    Column(Modifier.weight(1f).heightIn(min = 56.dp).clip(WildStringShapes.control)
        .semantics { if (active != null) selected = active }
        .clickable(enabled = enabled, role = Role.Button, onClick = tactile(feedback, action)).padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val tint = when {
            !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
            active == true -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurface
        }
        Icon(icon, null, Modifier.size(22.dp), tint = tint)
        Text(stringResource(label), textAlign = TextAlign.Center, color = tint, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun MetadataField(@StringRes labelRes: Int, tag: String? = null, content: @Composable (String) -> Unit) {
    val label = stringResource(labelRes)
    val modifier = Modifier.fillMaxWidth().testTag("metadata-${tag ?: label}")
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    if (LocalDensity.current.fontScale >= 1.3f) {
        Column(modifier.padding(top = 8.dp)) {
            Text(label, color = muted, style = MaterialTheme.typography.labelMedium)
            content(label)
        }
    } else {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, Modifier.width(90.dp).alignByBaseline(), color = muted, style = MaterialTheme.typography.labelMedium)
            Box(Modifier.weight(1f).alignByBaseline()) { content(label) }
        }
    }
}

private fun Modifier.metadataTarget(label: String, value: String, onClick: () -> Unit) =
    clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = "$label · $value" }
        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)

@Composable
private fun MetadataLink(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    header: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val color = if (enabled) MaterialTheme.colorScheme.tertiary else if (header) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    if (!enabled) {
        Text(value, modifier.padding(vertical = 6.dp), color = color, style = MaterialTheme.typography.bodyMedium)
        return
    }
    Row(modifier.metadataTarget(label, value, tactile(onClick)), verticalAlignment = Alignment.CenterVertically) {
        Text(value, Modifier.weight(1f, fill = false), color = color, style = MaterialTheme.typography.bodyMedium)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp),
            tint = color)
    }
}
