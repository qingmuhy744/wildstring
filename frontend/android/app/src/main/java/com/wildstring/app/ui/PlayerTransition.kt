package com.wildstring.app.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import com.wildstring.app.ui.designsystem.WildStringMotion
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Let the content scroll first. Only a downward pull past its top moves the player. */
@Composable
internal fun rememberPlayerDismissScroll(
    enabled: Boolean, onDismiss: () -> Unit, onDragOffset: (Float, Boolean) -> Unit,
    onThresholdCrossed: () -> Unit,
): NestedScrollConnection {
    val threshold = with(LocalDensity.current) { 52.dp.toPx() }
    val flingDistance = with(LocalDensity.current) { 16.dp.toPx() }
    val flingVelocity = with(LocalDensity.current) { PlayerFlingVelocity.toPx() }
    val dismiss by rememberUpdatedState(onDismiss)
    val dragOffset by rememberUpdatedState(onDragOffset)
    val thresholdCrossed by rememberUpdatedState(onThresholdCrossed)
    return remember(enabled, threshold, flingDistance, flingVelocity) {
        object : NestedScrollConnection {
            private var distance = 0f
            private var crossed = false

            private fun drag(amount: Float): Offset {
                val previous = distance
                distance = (distance + amount).coerceAtLeast(0f)
                dragOffset(distance, distance > 0f)
                if (distance >= threshold && !crossed) {
                    crossed = true
                    thresholdCrossed()
                }
                return Offset(0f, distance - previous)
            }

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (enabled && source == NestedScrollSource.UserInput && distance > 0f) drag(available.y) else Offset.Zero

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                if (enabled && source == NestedScrollSource.UserInput && available.y > 0f) drag(available.y) else Offset.Zero

            override suspend fun onPreFling(available: Velocity): Velocity {
                val active = distance > 0f
                val shouldDismiss = distance >= threshold || (distance >= flingDistance && available.y >= flingVelocity)
                distance = 0f
                crossed = false
                if (shouldDismiss) dismiss() else if (active) dragOffset(0f, false)
                return if (active) Velocity(0f, available.y) else Velocity.Zero
            }
        }
    }
}

private val LocalPhonePlayerDrag = compositionLocalOf<State<Float>?> { null }
private val LocalMiniActionsAlpha = compositionLocalOf<State<Float>?> { null }

internal data class PlayerTransition(
    val scope: SharedTransitionScope,
    val expanded: Boolean,
    val overlay: AnimatedVisibilityScope? = null,
)
internal val LocalPlayerTransition = compositionLocalOf<PlayerTransition?> { null }

@Composable
internal fun PlayerTransitionLayout(
    expanded: Boolean,
    motion: Boolean,
    drag: State<Float>,
    music: Boolean = true,
    content: @Composable (baseModifier: Modifier) -> Unit,
) {
    // Move the player and the shared overlay together. Keep the catalog and the mini
    // player's target in screen coordinates, including during the exit transition.
    SharedTransitionLayout(Modifier.fillMaxSize().drawWithContent {
        translate(top = drag.value.roundToInt().toFloat()) { this@drawWithContent.drawContent() }
    }) {
        val slide = music && LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
        val transition = if (motion && !slide) PlayerTransition(this, expanded) else null
        // Fading overlays can expose both action rows at once. The opaque phone page
        // covers the mini controls until they should be visible, even mid-drag.
        val actionsAlpha = if (motion && !slide) animateFloatAsState(
            if (expanded) 0f else 1f,
            if (expanded) snap() else WildStringMotion.restoreMiniActions,
            label = "mini-actions",
        ) else null
        CompositionLocalProvider(
            LocalPlayerTransition provides transition,
            LocalMiniActionsAlpha provides actionsAlpha,
            LocalPhonePlayerDrag provides if (slide) drag else null,
        ) {
            Box(Modifier.fillMaxSize()) {
                content(Modifier.offset { IntOffset(0, -drag.value.roundToInt()) })
            }
        }
    }
}

@Composable
internal fun Modifier.playerElement(key: String): Modifier {
    val transition = LocalPlayerTransition.current ?: return this
    return with(transition.scope) {
        val state = rememberSharedContentState(key)
        // Remounting the artwork after lyrics must not replay the overlay entrance.
        if (transition.overlay != null) {
            this@playerElement.sharedElement(state, transition.overlay, boundsTransform = WildStringMotion.playerBounds)
        } else {
            this@playerElement.sharedElementWithCallerManagedVisibility(
                state, visible = !transition.expanded, boundsTransform = WildStringMotion.playerBounds,
            )
        }
    }
}

@Composable
internal fun PlayerOverlay(visible: MutableTransitionState<Boolean>, motion: Boolean, content: @Composable () -> Unit) {
    val drag = LocalPhonePlayerDrag.current
    AnimatedVisibility(
        visibleState = visible,
        modifier = Modifier.fillMaxSize(),
        enter = when {
            !motion -> EnterTransition.None
            drag != null -> slideInVertically(WildStringMotion.pageEnter) { it }
            else -> fadeIn(WildStringMotion.overlayEnter)
        },
        exit = when {
            !motion -> ExitTransition.None
            // PlayerTransitionLayout still draws the user's pull until disposal.
            drag != null -> slideOutVertically(WildStringMotion.pageExit) { (it - drag.value.roundToInt()).coerceAtLeast(0) }
            else -> fadeOut(WildStringMotion.overlayExit)
        },
        label = "player-overlay",
    ) {
        // Even ExitTransition.None retains outgoing content for one disposal frame.
        if (motion || visible.targetState) {
            val transition = LocalPlayerTransition.current?.copy(overlay = this)
            CompositionLocalProvider(LocalPlayerTransition provides transition, content = content)
        }
    }
}

@Composable
internal fun Modifier.miniPlayerActions(): Modifier {
    val opacity = LocalMiniActionsAlpha.current ?: return this
    return graphicsLayer { alpha = opacity.value }
}
