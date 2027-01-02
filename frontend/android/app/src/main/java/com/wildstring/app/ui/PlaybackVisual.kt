package com.wildstring.app.ui

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wildstring.app.R
import com.wildstring.app.data.Track
import com.wildstring.app.ui.designsystem.WildStringMotion
import com.wildstring.app.ui.designsystem.WildStringMotion.lyricsChange
import com.wildstring.app.ui.designsystem.WildStringMotion.trackChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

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

@Composable
internal fun LyricsStage(lyrics: Boolean, motion: Boolean, content: @Composable (Boolean) -> Unit) {
    if (!motion) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content(lyrics) }
        return
    }
    AnimatedContent(
        targetState = lyrics, modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center,
        transitionSpec = { lyricsChange() }, label = "player-lyrics",
    ) { showingLyrics ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content(showingLyrics) }
    }
}

internal class TrackSwipe(
    val motion: Boolean, private val scope: CoroutineScope, private val returnSpec: AnimationSpec<Float>,
) {
    var offset by mutableFloatStateOf(0f)
        private set
    var direction = 0
        private set
    private var returning: Job? = null
    private var origin = 0f

    // On release only a committed swipe carries its final displacement.
    fun onDragOffset(distance: Float, active: Boolean) {
        if (!motion) return
        if (active) {
            if (returning != null) {
                returning?.cancel()
                returning = null
                origin = offset
            }
            offset = origin + distance
            direction = 0
        } else {
            direction = -distance.compareTo(0f)
            // A new item disposes this scope, leaving the outgoing content at its
            // dragged position. At a queue boundary the same item springs home.
            returning = scope.launch {
                animate(offset, 0f, animationSpec = returnSpec) { value, _ -> offset = value }
                direction = 0
            }
        }
    }
}

@Composable
internal fun rememberTrackSwipe(item: Any?, motion: Boolean): TrackSwipe = key(item, motion) {
    val scope = rememberCoroutineScope()
    val returnSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    remember { TrackSwipe(motion, scope, returnSpec) }
}

@Composable
internal fun <T> TrackSwipeContent(
    item: T, swipe: TrackSwipe, modifier: Modifier, fullCover: Boolean = false, direction: Int = 0,
    content: @Composable (T) -> Unit,
) {
    if (!swipe.motion) {
        Box(modifier) { content(item) }
        return
    }
    AnimatedContent(
        targetState = item to swipe, contentKey = { it.second },
        modifier = modifier.clipToBounds(),
        transitionSpec = {
            val slide = initialState.second.direction.takeIf { it != 0 } ?: direction
            if (slide == 0) WildStringMotion.instantPage() else trackChange(slide, fullCover)
        },
        label = "player-track",
    ) { (value, drag) ->
        Box(Modifier.graphicsLayer {
            translationX = drag.offset * if (fullCover) .6f else .5f
            if (fullCover) alpha = 1f - .18f * (abs(translationX) / size.width).coerceAtMost(1f)
        }) { content(value) }
    }
}

@Composable
internal fun PlaybackVisual(
    vm: MusicViewModel, track: Track, modifier: Modifier, swipe: TrackSwipe, onArtwork: () -> Unit,
    onClick: () -> Unit, clickLabel: String = stringResource(R.string.pb_vis_view_lyrics),
) {
    TrackSwipeContent(
        track, swipe, fullCover = true,
        modifier = modifier.testTag("playback-visual-cover").playerElement("cover")
            .combinedClickable(
                interactionSource = null, indication = null,
                onClickLabel = clickLabel,
                onLongClickLabel = stringResource(R.string.pb_vis_view_artwork),
                onLongClick = onArtwork,
                hapticFeedbackEnabled = false,
                onClick = onClick,
            ),
    ) { current ->
        Cover(vm, current, current.title, Modifier.fillMaxSize(), keepPrevious = true)
    }
}
