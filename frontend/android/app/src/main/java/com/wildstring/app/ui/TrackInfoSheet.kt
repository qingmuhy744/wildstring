package com.wildstring.app.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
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
import kotlinx.coroutines.launch

@Composable
internal fun MusicSheetHeader(
    vm: MusicViewModel,
    coverId: String?,
    title: String,
    closeLabel: String,
    onClose: () -> Unit,
    subtitle: @Composable ColumnScope.() -> Unit,
) {
    val shortWindow = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() < 480.dp }
    Row(Modifier.fillMaxWidth().testTag("music-sheet-header").padding(start = 16.dp, top = 16.dp, end = 8.dp, bottom = 8.dp)) {
        Cover(vm, coverId, title, Modifier.size(64.dp).clip(RoundedCornerShape(12.dp))
            .testTag("music-sheet-cover").clearAndSetSemantics {})
        Column(Modifier.weight(1f).padding(start = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, Modifier.testTag("music-sheet-title").semantics { heading() },
                fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium, fontSize = 24.sp, lineHeight = 30.sp,
                color = MaterialTheme.colorScheme.onSurface, maxLines = if (shortWindow) 1 else 2, overflow = TextOverflow.Ellipsis)
            subtitle()
        }
        IconButton(tactile(onClose)) { Icon(Icons.Default.Close, closeLabel, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrackInfoSheet(
    vm: MusicViewModel,
    track: Track,
    supportsRichMetadataFilters: Boolean,
    onDismiss: () -> Unit,
    onAlbum: () -> Unit,
    onArtist: (String, String) -> Unit,
    onTag: (String) -> Unit,
    onGenre: (String) -> Unit,
    onLabel: (String) -> Unit,
) {
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val dark = LocalDarkAppearance.current
    val scope = rememberCoroutineScope()
    var leaving by remember { mutableStateOf(false) }
    fun follow(action: () -> Unit) {
        if (leaving) return
        leaving = true
        scope.launch {
            sheet.hide()
            onDismiss()
            action()
        }
    }

    val artist = track.artistCredit.ifBlank { track.artist }
    val singleArtist = track.artists.singleOrNull() == artist
    val credits = listOf(
        Triple(R.string.artists, "artist", if (singleArtist) emptyList() else track.artists),
        Triple(R.string.vocalists, "vocalist", track.vocalists),
        Triple(R.string.lyricists, "lyricist", track.lyricists),
        Triple(R.string.composers, "composer", track.composers),
        Triple(R.string.arrangers, "arranger", track.arrangers),
    ).filter { it.third.isNotEmpty() }
    val release = listOf(
        R.string.album_artists to track.albumArtistCredit,
        R.string.track_info_release_date to track.releaseDate.orEmpty(),
        R.string.track_info_original_date to track.originalDate.orEmpty(),
        R.string.track_info_catalog_number to track.catalogNumber,
    ).filter { it.second.isNotBlank() }
    val hasDetails = release.isNotEmpty() || track.label.isNotBlank() || track.description.isNotBlank() ||
        track.tags.isNotEmpty() || track.genres.isNotEmpty() || credits.isNotEmpty() || artist != track.artist

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("track-info-sheet"),
        sheetState = sheet,
        sheetGesturesEnabled = false,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = !dark,
            isAppearanceLightNavigationBars = !dark,
        ),
        dragHandle = null,
    ) {
        MusicSheetHeader(vm, track.coverId, track.title, stringResource(R.string.close), onClose = { follow {} }) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                MetadataLink(stringResource(R.string.artists), artist, Modifier.testTag("header-artist"),
                    header = true, enabled = singleArtist) { follow { onArtist(artist, "artist") } }
                track.album?.takeIf(String::isNotBlank)?.let { album ->
                    MetadataLink(stringResource(R.string.albums), album, Modifier.testTag("header-album"),
                        header = true, enabled = !track.albumId.isNullOrBlank()) { follow(onAlbum) }
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().testTag("track-info-scroll").verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        ) {
            credits.forEach { (label, role, names) ->
                MetadataField(label) { field ->
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        names.forEach { name -> MetadataLink(field, name) { follow { onArtist(name, role) } } }
                    }
                }
            }
            release.forEach { (label, value) ->
                MetadataField(label) {
                    Text(value, Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
                }
            }
            if (track.label.isNotBlank()) {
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
                                    Text(value, Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(50))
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
        }
    }
}

@Composable
private fun MetadataField(@StringRes labelRes: Int, content: @Composable (String) -> Unit) {
    val label = stringResource(labelRes)
    val modifier = Modifier.fillMaxWidth().testTag("metadata-${label}")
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
    val maxLines = if (header) 1 else Int.MAX_VALUE
    if (!enabled) {
        Text(value, modifier.padding(vertical = 6.dp), color = color, style = MaterialTheme.typography.bodyMedium,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        return
    }
    Row(modifier.metadataTarget(label, value, tactile(onClick)), verticalAlignment = Alignment.CenterVertically) {
        Text(value, Modifier.weight(1f, fill = false), color = color, style = MaterialTheme.typography.bodyMedium,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp),
            tint = color)
    }
}
