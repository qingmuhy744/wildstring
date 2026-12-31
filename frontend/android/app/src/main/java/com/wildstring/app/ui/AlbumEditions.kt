package com.wildstring.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.Track
import com.wildstring.app.data.TrackSplitGroup
import com.wildstring.app.data.formatTime
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing

internal fun Track.albumNumber(): String {
    val number = trackNumber?.toString()?.padStart(2, '0') ?: return "—"
    return if (partNumber != null && partNumber > 0) "$number.$partNumber" else number
}

@Composable
internal fun TrackEdition(vm: MusicViewModel, primary: Track, active: Track, index: Int, enabled: Boolean) {
    var expanded by remember(primary.id) { mutableStateOf(false) }
    val switchable = enabled && primary.alternates.isNotEmpty()
    val fallback = stringResource(R.string.edition_default)
    val colors = MaterialTheme.colorScheme
    val target = if (switchable) Modifier
        .sizeIn(minWidth = WildStringSizes.touchTarget, minHeight = WildStringSizes.touchTarget)
        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.edition_switch),
            onClick = tactile { expanded = true }) else Modifier
    Box(Modifier.widthIn(max = 120.dp).testTag("track-edition-$index").then(target), contentAlignment = Alignment.Center) {
        Row(
            Modifier.background(colors.primaryContainer, WildStringShapes.pill)
                .padding(horizontal = WildStringSpacing.related, vertical = WildStringSpacing.inline),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(active.version?.takeIf(String::isNotBlank) ?: fallback, Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelMedium, color = colors.onPrimaryContainer,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (switchable) Icon(Icons.Default.ExpandMore, null, Modifier.size(16.dp), tint = colors.onPrimaryContainer)
        }
        if (switchable) DropdownMenu(expanded, { expanded = false }) {
            (listOf(primary) + primary.alternates).forEach { edition ->
                val current = edition.id == active.id
                DropdownMenuItem(
                    text = { Text(edition.version?.takeIf(String::isNotBlank) ?: fallback) },
                    leadingIcon = { Box(Modifier.size(20.dp)) { if (current) Icon(Icons.Default.Check, null) } },
                    trailingIcon = { Text(formatTime(edition.durationMs).padStart(5, '0'), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")) },
                    modifier = Modifier.testTag("edition-option-${edition.id}").semantics { selected = current },
                    onClick = tactile {
                        expanded = false
                        vm.playEdition(primary, edition, index)
                    },
                )
            }
        }
    }
}

@Composable
internal fun SplitGroupMenu(vm: MusicViewModel, state: MusicState, group: TrackSplitGroup, index: Int) {
    val mother = group.motherTrack
    var expanded by remember(mother.id) { mutableStateOf(false) }
    var confirming by remember(mother.id) { mutableStateOf(false) }
    val canManage = state.canSplit(mother)
    Box {
        FilledTonalButton(
            onClick = tactile { expanded = true },
            modifier = Modifier.testTag("split-group-$index"),
            shape = WildStringShapes.pill,
            contentPadding = PaddingValues(horizontal = WildStringSpacing.related),
        ) {
            Text(stringResource(R.string.edition_split_group, group.childIds.size),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
            Icon(Icons.Default.ExpandMore, null, Modifier.size(16.dp))
        }
        DropdownMenu(expanded, { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.edition_play_mother)) },
                leadingIcon = { Icon(Icons.Default.PlayArrow, null) },
                trailingIcon = { Text(formatTime(mother.durationMs).padStart(5, '0'), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")) },
                modifier = Modifier.testTag("play-mother-$index"),
                onClick = tactile { expanded = false; vm.play(listOf(mother)) },
            )
            if (canManage) DropdownMenuItem(
                text = { Text(stringResource(R.string.unsplit_title)) },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Undo, null) },
                modifier = Modifier.testTag("unsplit-$index"),
                onClick = tactile { expanded = false; confirming = true },
            )
        }
    }
    if (confirming && canManage) UnsplitDialog(vm, mother) { confirming = false }
}
