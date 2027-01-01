package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.wildstring.app.R
import kotlin.math.roundToInt
import com.wildstring.app.ui.designsystem.ReaderColors
import com.wildstring.app.ui.designsystem.WildSlider

// Keep colour outside ReaderTypography so changing paper never invalidates pagination.
internal data class ReaderPaper(val color: Color, val custom: Boolean = false) {
    private val luminance = color.luminance()
    val dark = luminance < 0.179f
    // Mid-tone paper needs a stronger foreground than the normal theme tokens.
    val ink = when {
        luminance < 0.15f -> darkColors.onBackground
        dark -> Color.White
        luminance < 0.25f -> Color.Black
        else -> lightColors.onBackground
    }

    fun save(prefs: SharedPreferences) {
        prefs.edit {
            putBoolean("dark", dark)
            putInt(if (dark) "paper_dark" else "paper_light", color.toArgb())
            if (custom) putInt("paper_custom", color.toArgb())
        }
    }

    companion object {
        private val white = lightColors.background
        val presets = mapOf(
            R.string.reader_paper_white to white,
            R.string.reader_paper_warm to ReaderColors.warm,
            R.string.reader_paper_sage to ReaderColors.sage,
            R.string.reader_paper_night to ReaderColors.night,
        )

        fun load(prefs: SharedPreferences, dark: Boolean): ReaderPaper {
            val color = Color(if (dark) prefs.getInt("paper_dark", ReaderColors.night.toArgb()) else prefs.getInt("paper_light", white.toArgb()))
            return ReaderPaper(color, custom = color !in presets.values)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderPaperPicker(paper: ReaderPaper, prefs: SharedPreferences, change: (ReaderPaper) -> Unit) {
    var sample by remember(paper) {
        mutableStateOf(if (paper.custom) paper.color else Color(prefs.getInt("paper_custom", ReaderColors.customPaperDefault.toArgb())))
    }
    val colors = MaterialTheme.colorScheme
    FlowRow(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((label, color) in ReaderPaper.presets + (R.string.reader_paper_custom to sample)) {
            val custom = label == R.string.reader_paper_custom
            val active = if (custom) paper.custom else !paper.custom && paper.color == color
            Column(
                Modifier.widthIn(min = 48.dp)
                    .selectable(active, role = Role.RadioButton) { change(ReaderPaper(color, custom)) }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(40.dp)
                        .then(if (active) Modifier.border(2.dp, colors.primary, CircleShape) else Modifier)
                        .padding(4.dp).background(color, CircleShape)
                        .border(1.dp, colors.outlineVariant, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (active || custom) {
                        Icon(if (active) Icons.Default.Check else Icons.Default.Palette, null,
                            Modifier.size(18.dp), tint = ReaderPaper(color).ink)
                    }
                }
                Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    if (paper.custom) {
        val channels = listOf(R.string.reader_paper_red, R.string.reader_paper_green, R.string.reader_paper_blue)
        channels.forEachIndexed { index, resource ->
            val label = stringResource(resource)
            val shift = (2 - index) * 8
            val value = (sample.toArgb() shr shift) and 255
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.widthIn(min = 48.dp), style = MaterialTheme.typography.bodySmall)
                WildSlider(
                    value = value.toFloat(),
                    valueRange = 0f..255f,
                    onValueChange = {
                        val rgb = (sample.toArgb() and (255 shl shift).inv()) or (it.roundToInt() shl shift)
                        sample = Color(rgb)
                    },
                    onValueChangeFinished = { change(ReaderPaper(sample, custom = true)) },
                    modifier = Modifier.weight(1f).semantics {
                        contentDescription = label
                        stateDescription = value.toString()
                    },
                )
                Text(value.toString(), Modifier.padding(start = 8.dp).widthIn(min = 28.dp),
                    style = WildStringType.numeric(MaterialTheme.typography.labelMedium))
            }
        }
    }
}
