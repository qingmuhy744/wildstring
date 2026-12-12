package com.wildstring.app.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

private data class PlayerTransition(val scope: SharedTransitionScope, val expanded: Boolean)
private val LocalPlayerTransition = compositionLocalOf<PlayerTransition?> { null }

@Composable
internal fun PlayerTransitionLayout(expanded: Boolean, motion: Boolean, content: @Composable () -> Unit) {
    // Keep the same host even when motion is disabled or a gesture reverses direction.
    SharedTransitionLayout(Modifier.fillMaxSize()) {
        val transition = if (motion) PlayerTransition(this, expanded) else null
        CompositionLocalProvider(LocalPlayerTransition provides transition) {
            Box(Modifier.fillMaxSize()) { content() }
        }
    }
}

@Composable
internal fun Modifier.playerElement(key: String, full: Boolean): Modifier {
    val transition = LocalPlayerTransition.current ?: return this
    return with(transition.scope) {
        this@playerElement.sharedElementWithCallerManagedVisibility(
            rememberSharedContentState(key),
            visible = full == transition.expanded,
            boundsTransform = { _, _ -> spring(
                dampingRatio = 1f, stiffness = 2_000f,
                visibilityThreshold = androidx.compose.ui.geometry.Rect(.5f, .5f, .5f, .5f),
            ) },
        )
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
        if (motion || visible.targetState) content()
    }
}
