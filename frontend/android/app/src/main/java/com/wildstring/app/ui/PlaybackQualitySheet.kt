package com.wildstring.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wildstring.app.R
import com.wildstring.app.data.PlaybackRequest

private val bitrateSize = 16.sp

@Composable
internal fun PlaybackQualitySheet(format: String, bitrate: Int, onSelect: (Int) -> Unit, onDismiss: () -> Unit) {
    MusicInfoSheet(R.string.settings_quality, "playback-quality", onDismiss) {
        CatalogSheetEscape(onDismiss)
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        val caption = MaterialTheme.typography.bodyMedium
        if (format.isNotBlank()) {
            // M4A can contain either AAC or ALAC. The container alone does not tell us which.
            val source = if (format == "MP3" || format == "AAC") R.string.quality_source_original else R.string.current_source
            Text(stringResource(source, format), Modifier.padding(bottom = 16.dp), color = muted, style = caption)
        }
        Column(Modifier.fillMaxWidth().selectableGroup().padding(bottom = 8.dp)) {
            QualityOption(0, bitrate == 0, onSelect, Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.quality_lossless_aac), Modifier.weight(1f).alignByBaseline(), color = muted, style = caption)
                Text("kbps", Modifier.alignByBaseline(), color = muted, style = caption)
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // Keep three digits centred, with equal space on either side for the selection mark.
                val optionWidth = with(LocalDensity.current) { bitrateSize.toDp() * 2 } + 32.dp
                val columns = if (maxWidth >= optionWidth * 4 + 24.dp) 4 else 2
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlaybackRequest.bitrates.filter { it != 0 }.chunked(columns).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { rate -> QualityOption(rate, bitrate == rate, onSelect, Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QualityOption(rate: Int, selected: Boolean, onSelect: (Int) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val tint = if (selected) colors.onPrimaryContainer else colors.onSurface
    val weight = if (selected) FontWeight.SemiBold else FontWeight.Medium
    Box(
        modifier.heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
            .background(if (selected) colors.primaryContainer else colors.surfaceContainerHighest)
            .selectable(selected, role = Role.RadioButton, onClick = tactile { onSelect(rate) })
            .padding(horizontal = if (rate == 0) 16.dp else 2.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (rate == 0) {
            Text(stringResource(R.string.quality_original), Modifier.fillMaxWidth().padding(end = 24.dp),
                color = tint, fontWeight = weight)
        } else {
            val label = stringResource(R.string.quality_aac, rate)
            Text(rate.toString(), Modifier.clearAndSetSemantics { contentDescription = label },
                color = tint, fontFamily = FontFamily.Monospace, fontWeight = weight, fontSize = bitrateSize)
        }
        if (selected) Icon(Icons.Default.Check, null,
            Modifier.align(Alignment.CenterEnd).size(if (rate == 0) 16.dp else 12.dp), tint = colors.primary)
    }
}
