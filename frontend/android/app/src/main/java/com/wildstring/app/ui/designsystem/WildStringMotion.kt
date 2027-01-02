package com.wildstring.app.ui.designsystem

import androidx.compose.animation.*
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset

/** Use the theme's spatial/effects springs unless several surfaces have to land on a shared clock. */
internal object WildStringMotion {
    val standard = MotionScheme.standard()
    val reduced = object : MotionScheme {
        override fun <T> defaultSpatialSpec() = snap<T>()
        override fun <T> fastSpatialSpec() = snap<T>()
        override fun <T> slowSpatialSpec() = snap<T>()
        override fun <T> defaultEffectsSpec() = snap<T>()
        override fun <T> fastEffectsSpec() = snap<T>()
        override fun <T> slowEffectsSpec() = snap<T>()
    }

    private const val StageMs = 240
    private const val OverlayExitMs = 160

    // Coil does not consume Compose animation specs.
    val artworkFadeMillis: Int
        @Composable get() = if (MaterialTheme.motionScheme === reduced) 0 else 180

    // Only a solid foreground may keep its source behind it. Pop reveals a
    // stationary parent, and peer destinations replace each other immediately.
    fun instantPage() = EnterTransition.None togetherWith ExitTransition.None
    fun pageIn(direction: Int) = slideInHorizontally(pageEnter) { direction * it }
    fun pageOut(direction: Int) = slideOutHorizontally(pageExit) { direction * it }
    fun AnimatedContentTransitionScope<*>.pushPage(direction: Int) =
        pageIn(direction) togetherWith ExitTransition.KeepUntilTransitionsFinished
    fun popPage(direction: Int) = EnterTransition.None togetherWith pageOut(direction)

    val pageEnter = tween<IntOffset>(StageMs, easing = FastOutSlowInEasing)
    val pageExit = tween<IntOffset>(200, easing = FastOutSlowInEasing)
    val seekPress = tween<Float>(150, easing = FastOutSlowInEasing)
    val transport = tween<Float>(160, easing = FastOutSlowInEasing)
    val stage = tween<Float>(StageMs, easing = FastOutSlowInEasing)
    val readerChrome = tween<Float>(StageMs, easing = EaseInOut)
    val readerPageTurn = tween<Float>(220, easing = FastOutSlowInEasing)
    val readingPaneEnter = tween<Float>(StageMs, delayMillis = StageMs / 4, easing = FastOutSlowInEasing)
    val overlayEnter = tween<Float>(200)
    val overlayExit = tween<Float>(OverlayExitMs)
    // Keep the two rows of transport controls from showing through each other on collapse.
    val restoreMiniActions = tween<Float>(StageMs - OverlayExitMs, delayMillis = OverlayExitMs)

    // Critical damping keeps bounds inside their slots. Stop within half a physical pixel.
    val playerBounds = BoundsTransform { _, _ ->
        spring(dampingRatio = 1f, stiffness = 2_000f, visibilityThreshold = Rect(.5f, .5f, .5f, .5f))
    }
    // The pen rail maps a unit interval to several hundred pixels.
    val foldingRail = spring(dampingRatio = 1f, stiffness = 560f, visibilityThreshold = .001f)
    val lyricFollow = tween<Float>(StageMs * 2, easing = FastOutSlowInEasing)
    val refreshCycle = tween<Float>(1_100, easing = LinearEasing)

    fun AnimatedContentTransitionScope<*>.glyphChange(): ContentTransform =
        ((fadeIn(transport) + scaleIn(transport, initialScale = .88f)) togetherWith fadeOut(transport)).using(null)

    fun AnimatedContentTransitionScope<*>.lyricsChange(): ContentTransform =
        ((fadeIn(stage) + scaleIn(stage, initialScale = .96f)) togetherWith fadeOut(overlayExit)).using(null)

    fun AnimatedContentTransitionScope<*>.trackChange(direction: Int, fullCover: Boolean): ContentTransform {
        val enter = slideInHorizontally(pageEnter) { direction * if (fullCover) it else it / 4 }
        val exit = slideOutHorizontally(pageEnter) { -direction * if (fullCover) it else it / 4 }
        return ((fadeIn(stage) + enter) togetherWith (fadeOut(stage) + exit)).using(null)
    }
}
