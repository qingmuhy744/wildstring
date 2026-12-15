package com.wildstring.app.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt

private data class PlayerTransition(
    val scope: SharedTransitionScope,
    val expanded: Boolean,
    val overlay: AnimatedVisibilityScope? = null,
)
private val LocalPlayerTransition = compositionLocalOf<PlayerTransition?> { null }

@Composable
internal fun PlayerTransitionLayout(
    expanded: Boolean,
    motion: Boolean,
    drag: State<Float>,
    content: @Composable (baseModifier: Modifier) -> Unit,
) {
    // Move the player and the shared overlay together. Keep the catalog and the mini
    // player's target in screen coordinates, including during the exit transition.
    SharedTransitionLayout(Modifier.fillMaxSize().drawWithContent {
        translate(top = drag.value.roundToInt().toFloat()) { this@drawWithContent.drawContent() }
    }) {
        val transition = if (motion) PlayerTransition(this, expanded) else null
        CompositionLocalProvider(LocalPlayerTransition provides transition) {
            Box(Modifier.fillMaxSize()) {
                content(Modifier.offset { IntOffset(0, -drag.value.roundToInt()) })
            }
        }
    }
}

private val playerBounds = BoundsTransform { _, _ ->
    spring(
        dampingRatio = 1f, stiffness = 2_000f,
        visibilityThreshold = androidx.compose.ui.geometry.Rect(.5f, .5f, .5f, .5f),
    )
}

@Composable
internal fun Modifier.playerElement(key: String): Modifier {
    val transition = LocalPlayerTransition.current ?: return this
    return with(transition.scope) {
        val state = rememberSharedContentState(key)
        // Remounting the artwork after lyrics must not replay the overlay entrance.
        if (transition.overlay != null) {
            this@playerElement.sharedElement(state, transition.overlay, boundsTransform = playerBounds)
        } else {
            this@playerElement.sharedElementWithCallerManagedVisibility(
                state, visible = !transition.expanded, boundsTransform = playerBounds,
            )
        }
    }
}

@Composable
internal fun PlayerOverlay(visible: MutableTransitionState<Boolean>, motion: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visibleState = visible,
        modifier = Modifier.fillMaxSize(),
        enter = if (motion) fadeIn(tween(200)) else EnterTransition.None,
        exit = if (motion) fadeOut(tween(160)) else ExitTransition.None,
        label = "player-overlay",
    ) {
        // Even ExitTransition.None retains outgoing content for one disposal frame.
        if (motion || visible.targetState) {
            val transition = LocalPlayerTransition.current?.copy(overlay = this)
            CompositionLocalProvider(LocalPlayerTransition provides transition, content = content)
        }
    }
}
