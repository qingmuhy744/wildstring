package com.wildstring.app.ui.designsystem

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun rememberDelayedLoading(loading: Boolean, delayMs: Long = 250L): Boolean {
    if (!loading) return false
    var visible by remember(delayMs) { mutableStateOf(false) }
    LaunchedEffect(delayMs) {
        delay(delayMs)
        visible = true
    }
    return visible
}

internal enum class ProgressBarSize(val height: Dp) {
    Task(WildStringSizes.taskProgress),
    Inline(WildStringSizes.inlineProgress),
    Episode(WildStringSizes.episodeProgress),
}

@Composable
internal fun WildProgressBar(
    progress: () -> Float,
    modifier: Modifier = Modifier,
    size: ProgressBarSize = ProgressBarSize.Task,
) {
    LinearProgressIndicator(
        progress = progress,
        modifier = modifier.fillMaxWidth().height(size.height),
        color = MaterialTheme.colorScheme.primary,
        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        strokeCap = StrokeCap.Round,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

/** Indeterminate requests disappear with their caller, cancelling the delay on a fast response. */
@Composable
internal fun WildProgressBar(modifier: Modifier = Modifier) {
    if (rememberDelayedLoading(loading = true)) {
        LinearProgressIndicator(
            modifier = modifier.fillMaxWidth().height(WildStringSizes.loadingProgress),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.outlineVariant,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
        )
    }
}

internal enum class SpinnerSize(val diameter: Dp) {
    Sm16(16.dp), Md20(20.dp), Lg28(28.dp), Xl48(48.dp),
}

@Composable
internal fun WildSpinner(
    size: SpinnerSize,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = Color.Transparent,
    progress: (() -> Float)? = null,
    motionAllowed: Boolean = true,
) {
    val ring = modifier.size(size.diameter)
    if (progress == null && motionAllowed) {
        CircularProgressIndicator(
            modifier = ring, color = color, trackColor = trackColor,
            strokeWidth = WildStringSizes.spinnerStroke, strokeCap = StrokeCap.Round,
        )
    } else {
        CircularProgressIndicator(
            progress = progress ?: { .75f },
            modifier = ring, color = color, trackColor = trackColor,
            strokeWidth = WildStringSizes.spinnerStroke, strokeCap = StrokeCap.Round, gapSize = 0.dp,
        )
    }
}
