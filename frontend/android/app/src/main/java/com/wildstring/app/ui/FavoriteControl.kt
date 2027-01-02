package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

@Composable internal fun FavoriteControl(
    loved: Boolean,
    pending: Boolean,
    modifier: Modifier = Modifier,
    unlovedTint: Color = MaterialTheme.colorScheme.onSurface,
    click: () -> Unit,
) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
    val targetColor = if (loved) MaterialTheme.colorScheme.primary else unlovedTint
    val animatedColor by animateColorAsState(
        targetValue = targetColor,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "favorite-color",
    )
    val color = if (motionAllowed) animatedColor else targetColor
    val scale = remember { Animatable(1f) }
    var previousLoved by remember { mutableStateOf(loved) }
    val pulseSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    LaunchedEffect(loved, motionAllowed) {
        val newlyLoved = loved && !previousLoved
        previousLoved = loved
        if (!motionAllowed || !loved) {
            scale.snapTo(1f)
        } else if (newlyLoved) {
            scale.snapTo(1f)
            scale.animateTo(1.18f, pulseSpec)
            scale.animateTo(.95f, pulseSpec)
            scale.animateTo(1f, pulseSpec)
        }
    }
    Box(contentAlignment = Alignment.Center) {
        IconButton(tactile(favoriteFeedback(loved), click), enabled = !pending, modifier = modifier.semantics {
            stateDescription = resources.getString(when {
                pending -> R.string.favorite_saving
                loved -> R.string.favorite_saved
                else -> R.string.favorite_not_saved
            })
        }) {
            Icon(if (loved) Icons.Default.Favorite else Icons.Default.FavoriteBorder, if (loved) stringResource(R.string.favorite_remove) else stringResource(R.string.favorite_add),
                Modifier.graphicsLayer { scaleX = scale.value; scaleY = scale.value }, tint = color)
        }
        if (pending) WildSpinner(SpinnerSize.Xl48, color = color.copy(alpha = .4f))
    }
}
