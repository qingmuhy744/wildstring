package com.wildstring.app.ui

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wildstring.app.R
import com.wildstring.app.data.Track

// Share one system observer across the app, including queue rows. A standalone screen
// can also be hosted without the app shell.
internal val LocalSystemMotion = compositionLocalOf<Boolean?> { null }

@Composable internal fun playbackMotionAllowed(): Boolean {
    LocalSystemMotion.current?.let { return it }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var foreground by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var enabled by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, _ ->
            foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            enabled = ValueAnimator.areAnimatorsEnabled()
        }
        val settings = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                // The settings notification can arrive before ValueAnimator updates its cached scale.
                enabled = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
            }
        }
        lifecycle.addObserver(observer)
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, settings)
        onDispose { lifecycle.removeObserver(observer); context.contentResolver.unregisterContentObserver(settings) }
    }
    return foreground && enabled
}

/** Match the surrounding surface while Coil loads the image or when the album has no art. */
@Composable
internal fun rememberMissingArtwork(): Painter {
    // Coil can retain the error painter across theme changes even when the image URL is unchanged.
    val surface by rememberUpdatedState(MaterialTheme.colorScheme.surfaceContainerHighest)
    val foreground = MaterialTheme.colorScheme.onSurfaceVariant
    val tint by rememberUpdatedState(remember(foreground) { ColorFilter.tint(foreground) })
    val note = rememberVectorPainter(Icons.Default.MusicNote)
    return remember(note) {
        object : Painter() {
            override val intrinsicSize = Size.Unspecified
            override fun DrawScope.onDraw() {
                drawRect(surface)
                inset(size.minDimension * .32f) {
                    with(note) { draw(size, colorFilter = tint) }
                }
            }
        }
    }
}

@Composable
internal fun PlaybackVisual(
    vm: MusicViewModel, track: Track, modifier: Modifier, onArtwork: () -> Unit,
    onClick: () -> Unit, clickLabel: String = stringResource(R.string.pb_vis_view_lyrics),
) {
    Cover(
        vm, track.coverId, track.title,
        modifier.testTag("playback-visual-cover").playerElement("cover")
            .combinedClickable(
                interactionSource = null, indication = null,
                onClickLabel = clickLabel,
                onLongClickLabel = stringResource(R.string.pb_vis_view_artwork),
                onLongClick = onArtwork,
                hapticFeedbackEnabled = false,
                onClick = onClick,
            ),
        keepPrevious = true,
    )
}
