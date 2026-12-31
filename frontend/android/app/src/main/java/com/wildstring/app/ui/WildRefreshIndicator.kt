package com.wildstring.app.ui

import com.wildstring.app.R
import androidx.compose.animation.core.*
import com.wildstring.app.ui.designsystem.WildStringMotion
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.sin
import kotlinx.coroutines.flow.drop

/** Three strings respond to the pull, then gently oscillate while the real request runs. */
@Composable internal fun WildRefreshIndicator(
    refreshing: Boolean, state: PullToRefreshState, modifier: Modifier = Modifier, topPadding: Dp = 12.dp,
) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val feedback = LocalTactileFeedback.current
    val isRefreshing by rememberUpdatedState(refreshing)
    LaunchedEffect(state, feedback) {
        // Material refreshes on release strictly beyond the threshold. Ignore restored and animated positions.
        snapshotFlow { state.distanceFraction > 1f }.drop(1).collect { beyond ->
            if (beyond && !isRefreshing && !state.isAnimating) feedback(TactileKind.ScrollTick)
        }
    }
    val pull = state.distanceFraction.coerceIn(0f, 1f)
    if (!refreshing && pull <= 0f) return
    val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
    val phase = if (refreshing && motionAllowed) rememberWildStringPhase() else null
    Surface(modifier.padding(top = topPadding).size(48.dp).graphicsLayer {
        alpha = if (refreshing) 1f else pull
        scaleX = .75f + .25f * pull; scaleY = scaleX
    }.testTag("wildstring-refresh").semantics { contentDescription = if (refreshing) resources.getString(R.string.refreshing) else resources.getString(R.string.release_to_refresh) },
        shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        WildStrings(Modifier.fillMaxSize().padding(10.dp)) { if (refreshing) phase?.value ?: 0f else pull * 3 }
    }
}

@Composable internal fun rememberWildStringPhase(): State<Float> {
    val transition = rememberInfiniteTransition(label = "wildstring-refresh")
    return transition.animateFloat(0f, (Math.PI * 2).toFloat(),
        infiniteRepeatable(WildStringMotion.refreshCycle), label = "string-phase")
}

@Composable internal fun WildStrings(modifier: Modifier = Modifier, phase: () -> Float) {
    val accent = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val phaseValue = phase()
        for (row in 0..2) {
            val path = Path()
            for (step in 0..32) {
                val x = size.width * step / 32
                val y = size.height * (.28f + row * .22f) +
                    sin(step / 32f * Math.PI * 2 + phaseValue).toFloat() * size.height * .08f
                if (step == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, accent, style = Stroke(width = 2.3.dp.toPx(), cap = StrokeCap.Round))
        }
    }
}
