package com.wildstring.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Keep the source in its original slot. Only the assistant and its own playback bar travel. */
@Composable
internal fun AssistantStack(
    open: Boolean,
    foreground: Boolean,
    motion: Boolean,
    dismiss: () -> Unit,
    page: @Composable (assistant: Boolean) -> Unit,
) {
    val progress = remember { Animatable(if (open) 1f else 0f) }
    val scope = rememberCoroutineScope()
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    val transitioning by remember { derivedStateOf { progress.value > 0f } }
    val covered = open || (motion && transitioning)
    LaunchedEffect(open, motion) {
        val end = if (open) 1f else 0f
        if (motion) progress.animateTo(end, tween(if (open) 240 else 200, easing = FastOutSlowInEasing))
        else progress.snapTo(end)
    }

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize()
                .then(if (covered) Modifier.clearAndSetSemantics {}.focusProperties { canFocus = false } else Modifier)
                .layout { measurable, constraints ->
                    val source = measurable.measure(constraints)
                    layout(source.width, source.height) {
                        if (!open || (motion && progress.value < 1f)) source.place(0, 0)
                    }
                },
        ) {
            // The source and foreground bars must not both claim the player's shared artwork.
            CompositionLocalProvider(LocalPlayerTransition provides if (covered) null else LocalPlayerTransition.current) {
                page(false)
            }
        }
        if (covered) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) {}) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = .12f * progress.value }.background(Color.Black))
                Box(Modifier.fillMaxSize().graphicsLayer {
                    translationX = if (motion) direction * size.width * (1f - progress.value) else 0f
                }) {
                    page(true)
                }
            }
        }
    }
    PredictiveBackHandler(enabled = foreground && covered) { events ->
        val start = progress.value
        try {
            events.collect { event ->
                if (motion && open) progress.snapTo(start * (1f - event.progress))
            }
            if (open) dismiss()
        } catch (cancelled: CancellationException) {
            if (motion && open) scope.launch { progress.animateTo(1f, tween(200, easing = FastOutSlowInEasing)) }
            throw cancelled
        }
    }
}
