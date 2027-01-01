package com.wildstring.app.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun WildSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    // Keep the same drag state across value updates, as in Material's value-based Slider.
    val state = remember(steps, valueRange) { SliderState(value, steps, valueRange) }
    state.value = value
    val interactions = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    val colors = SliderDefaults.colors(activeTrackColor = scheme.tertiary, inactiveTrackColor = scheme.outlineVariant)
    Slider(
        state = state,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = modifier,
        enabled = enabled,
        interactionSource = interactions,
        thumb = {
            Box(
                Modifier.heightIn(min = WildStringSizes.touchTarget)
                    .wrapContentHeight()
                    .size(WildStringSizes.sliderThumb)
                    .hoverable(interactions, enabled)
                    .indication(interactions, ripple(bounded = false, radius = WildStringSizes.sliderThumb, color = scheme.primary))
                    .background(if (enabled) scheme.onPrimary else scheme.surface, WildStringShapes.pill)
                    .border(WildStringSpacing.optical, if (enabled) scheme.primary else scheme.onSurfaceVariant, WildStringShapes.pill),
            )
        },
        track = {
            SliderDefaults.Track(
                sliderState = it,
                modifier = Modifier.height(WildStringSizes.sliderTrack),
                enabled = enabled,
                colors = colors,
                drawStopIndicator = null,
                drawTick = { _, _ -> },
                thumbTrackGapSize = 0.dp,
            )
        },
    )
}
