package com.wildstring.app.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.Track
import kotlinx.coroutines.launch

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

    val credits = listOf(
        Triple(R.string.vocalists, "vocalist", track.vocalists),
        Triple(R.string.lyricists, "lyricist", track.lyricists),
        Triple(R.string.composers, "composer", track.composers),
        Triple(R.string.arrangers, "arranger", track.arrangers),
    )
    val release = listOf(
        R.string.track_info_release_date to track.releaseDate.orEmpty(),
        R.string.track_info_original_date to track.originalDate.orEmpty(),
        R.string.track_info_catalog_number to track.catalogNumber,
    ).filter { it.second.isNotBlank() }
    val hasDetails = release.isNotEmpty() || track.label.isNotBlank() || track.description.isNotBlank() ||
        track.tags.isNotEmpty() || track.genres.isNotEmpty() || credits.any { it.third.isNotEmpty() } ||
        track.albumArtistCredit.isNotBlank() || track.artistCredit.ifBlank { track.artist } != track.artist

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
        dragHandle = {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.track_info), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                IconButton({ follow {} }) { Icon(Icons.Default.Close, stringResource(R.string.close)) }
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().testTag("track-info-scroll").verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(vm, track.coverId, track.title, Modifier.size(72.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(track.title, style = MaterialTheme.typography.headlineSmall)
                    Text(track.artistCredit.ifBlank { track.artist }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    track.album?.takeIf(String::isNotBlank)?.let { album ->
                        if (track.albumId.isNullOrBlank()) {
                            Text(album, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        } else {
                            AssistChip({ follow(onAlbum) }, { Text(album) }, Modifier.heightIn(min = 48.dp))
                        }
                    }
                }
            }
            MetadataChips(R.string.artists, track.artists) { follow { onArtist(it, "artist") } }
            if (track.albumArtistCredit.isNotBlank()) {
                MetadataValue(R.string.album_artists, track.albumArtistCredit)
            }
            if (release.isNotEmpty() || track.label.isNotBlank()) {
                HorizontalDivider()
                val fields = release + listOfNotNull(
                    track.label.takeIf(String::isNotBlank)?.let { R.string.track_info_label to it }
                )
                fields.chunked(2).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { (label, value) ->
                            Box(Modifier.weight(1f)) {
                                if (label == R.string.track_info_label) {
                                    MetadataChips(label, listOf(value), canNavigate = {
                                        supportsRichMetadataFilters && it.codePointCount(0, it.length) <= 256
                                    }) { follow { onLabel(it) } }
                                } else MetadataValue(label, value)
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            val categories = listOf(
                Triple(R.string.track_info_tags, track.tags, onTag),
                Triple(R.string.track_info_genres, track.genres, onGenre),
            ).filter { it.second.isNotEmpty() }
            if (categories.isNotEmpty()) {
                FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = 2, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    categories.forEach { (label, values, navigate) ->
                        MetadataChips(label, values, Modifier.weight(1f), canNavigate = {
                            supportsRichMetadataFilters && it.codePointCount(0, it.length) <= 128
                        }) { follow { navigate(it) } }
                    }
                }
            }
            val populatedCredits = credits.filter { it.third.isNotEmpty() }
            if (populatedCredits.isNotEmpty()) {
                FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = 2,
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    populatedCredits.forEach { (label, role, names) ->
                        MetadataChips(label, names, Modifier.weight(1f)) { follow { onArtist(it, role) } }
                    }
                }
            }
            if (track.description.isNotBlank()) {
                Text(track.description, style = MaterialTheme.typography.bodyMedium)
            }
            if (!hasDetails) {
                Text(stringResource(R.string.track_info_empty), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun MetadataValue(@StringRes label: Int, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(label), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
    }
}

@Composable
private fun MetadataChips(
    @StringRes label: Int,
    values: List<String>,
    modifier: Modifier = Modifier,
    canNavigate: (String) -> Boolean = { true },
    onClick: (String) -> Unit,
) {
    if (values.isEmpty()) return
    Column(modifier.testTag("metadata-${stringResource(label)}")) {
        Text(stringResource(label), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            values.forEach { value ->
                if (canNavigate(value)) {
                    AssistChip({ onClick(value) }, { Text(value) }, Modifier.heightIn(min = 48.dp))
                } else {
                    Text(value, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
