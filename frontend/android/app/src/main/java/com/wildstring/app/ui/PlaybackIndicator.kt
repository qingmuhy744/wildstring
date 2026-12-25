package com.wildstring.app.ui

import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

internal val LocalWaveformMotion = compositionLocalOf { true }

// A pending action is locked against another tap. Keep the spinner legible on its surface.
@Composable
internal fun playbackButtonColors() = IconButtonDefaults.filledIconButtonColors(
    containerColor = MaterialTheme.colorScheme.primary,
    contentColor = MaterialTheme.colorScheme.onPrimary,
    disabledContainerColor = MaterialTheme.colorScheme.primary,
    disabledContentColor = MaterialTheme.colorScheme.onPrimary,
)

/** Decorative playback status. Frame state is read only while drawing this small canvas. */
@Composable internal fun PlaybackIndicator(playing: Boolean, buffering: Boolean,
    modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val allowed = LocalWaveformMotion.current && playbackMotionAllowed()
    val moving = playing && !buffering && allowed
    val resources = androidx.compose.ui.platform.LocalResources.current
    val status = if (buffering) resources.getString(R.string.playback_buffering) else if (playing) resources.getString(R.string.playback_playing) else resources.getString(R.string.playback_paused)
    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(moving) {
        if (!moving) return@LaunchedEffect
        var start = 0L
        while (true) withInfiniteAnimationFrameNanos { now ->
            if (start == 0L) start = now
            phase = ((now - start) % 1_200_000_000L) / 1_200_000_000f
        }
    }
    Canvas(modifier.size(18.dp).testTag("playback-indicator").semantics {
        contentDescription = resources.getString(R.string.current_song); stateDescription = status
    }) {
        val bar = size.width / 6f
        val gap = bar * .7f
        val left = (size.width - bar * 3 - gap * 2) / 2
        repeat(3) { index ->
            val level = if (moving) .28f + .72f * ((sin((phase + index * .32f) * 2 * PI) + 1) / 2).toFloat()
                else if (playing && !buffering) listOf(.55f, .95f, .7f)[index] else .35f
            val height = size.height * .9f * level
            drawRoundRect(color, Offset(left + index * (bar + gap), size.height - height),
                Size(bar, height), CornerRadius(bar / 2))
        }
    }
}
