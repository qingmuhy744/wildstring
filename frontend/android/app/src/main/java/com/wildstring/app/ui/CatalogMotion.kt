package com.wildstring.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** One layer keeps the catalog, scroll state and playback overlay in their existing slots. */
@Composable
internal fun Modifier.catalogEntry(tab: String, depth: Int, detail: Boolean, motion: Boolean): Modifier {
    var previousDepth by remember(tab) { mutableIntStateOf(depth) }
    var previousDetail by remember(tab) { mutableStateOf(detail) }
    val progress = remember(tab, depth, detail, motion) {
        val direction = when {
            !motion || (tab != "library" && tab != "search") -> 0f
            depth > previousDepth && detail -> 1f
            depth < previousDepth && previousDetail -> -1f
            else -> 0f
        }
        Animatable(direction)
    }
    SideEffect {
        previousDepth = depth
        previousDetail = detail
    }
    LaunchedEffect(progress) {
        if (progress.value != 0f) {
            progress.animateTo(0f, tween(if (progress.value > 0f) 200 else 160, easing = LinearOutSlowInEasing))
        }
    }
    val offset = if (androidx.compose.ui.platform.LocalLayoutDirection.current == LayoutDirection.Ltr) 20.dp else (-20).dp
    return graphicsLayer {
        translationX = offset.toPx() * progress.value
        alpha = 1f - .35f * abs(progress.value)
    }
}
