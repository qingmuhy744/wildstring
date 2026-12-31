package com.wildstring.app.ui

import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView

internal enum class TactileKind { Tap, Select, ToggleOn, ToggleOff, Confirm, Reject, Favorite, DragStart, DragEnd, ScrollTick, TextHandleMove }

internal fun favoriteFeedback(loved: Boolean) = if (loved) TactileKind.Tap else TactileKind.Favorite

/** One gate per app view, so adjacent controls cannot produce a burst of feedback. */
internal class TactileFeedbackGate(
    private val enabled: () -> Boolean,
    private val now: () -> Long,
    private val perform: (TactileKind) -> Unit,
) {
    private var lastFeedback: Long? = null

    // Detents are independent of button feedback, including the tap on seek release.
    private var lastScrollTick: Long? = null

    fun emit(kind: TactileKind) {
        if (!enabled()) return
        val time = now()
        if (kind == TactileKind.ScrollTick) {
            if (lastScrollTick?.let { time - it < 24L } == true) return
            lastScrollTick = time
        } else {
            if (lastFeedback?.let { time - it < 60L } == true) return
            lastFeedback = time
        }
        // A vendor feedback failure must never swallow the associated playback action.
        try { perform(kind) } catch (_: RuntimeException) { }
    }
}

internal val LocalTactileFeedback = staticCompositionLocalOf<(TactileKind) -> Unit> { {} }

/** Keep the beats separate so switching off feedback during the pause cancels the second one. */
@RequiresApi(29)
@Suppress("DEPRECATION")
private fun View.favoriteBeat(heavy: Boolean): Boolean {
    if (!isAttachedToWindow || !isHapticFeedbackEnabled) return false
    return try {
        val vibrator = context.getSystemService(Vibrator::class.java) ?: return false
        if (!vibrator.hasVibrator() || !vibrator.hasAmplitudeControl()) return false
        val effect = if (Build.VERSION.SDK_INT >= 30 && vibrator.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_TICK, VibrationEffect.Composition.PRIMITIVE_CLICK,
            )) {
            VibrationEffect.startComposition().addPrimitive(
                if (heavy) VibrationEffect.Composition.PRIMITIVE_CLICK else VibrationEffect.Composition.PRIMITIVE_TICK,
            ).compose()
        } else {
            VibrationEffect.createPredefined(if (heavy) VibrationEffect.EFFECT_HEAVY_CLICK else VibrationEffect.EFFECT_TICK)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
        } else {
            if (Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) return false
            vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        }
        true
    } catch (_: RuntimeException) {
        // Fall back to the original tap if the first beat failed. Never retry a delayed beat.
        false
    }
}

@Composable internal fun rememberTactileFeedback(enabled: () -> Boolean): (TactileKind) -> Unit {
    val view = LocalView.current
    val phone by rememberUpdatedState(currentAndroidLayoutMode() == AndroidLayoutMode.Phone)
    val currentEnabled by rememberUpdatedState(enabled)
    val gate = remember(view) {
        TactileFeedbackGate({ currentEnabled() }, SystemClock::uptimeMillis) { kind ->
            if (kind == TactileKind.Favorite && phone && Build.VERSION.SDK_INT >= 29 && view.favoriteBeat(heavy = false)) {
                view.postDelayed({
                    if (phone && currentEnabled()) view.favoriteBeat(heavy = true)
                }, 65L)
                return@TactileFeedbackGate
            }
            val effect = when (kind) {
                TactileKind.ScrollTick, TactileKind.TextHandleMove -> when {
                    kind == TactileKind.ScrollTick && Build.VERSION.SDK_INT >= 34 -> HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
                    Build.VERSION.SDK_INT >= 27 -> HapticFeedbackConstants.TEXT_HANDLE_MOVE
                    else -> HapticFeedbackConstants.CLOCK_TICK
                }
                TactileKind.Tap, TactileKind.Favorite -> HapticFeedbackConstants.CLOCK_TICK
                TactileKind.Select -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK
                TactileKind.ToggleOn -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.CLOCK_TICK
                TactileKind.ToggleOff -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.TOGGLE_OFF else HapticFeedbackConstants.CLOCK_TICK
                TactileKind.Confirm -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK
                TactileKind.Reject -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.CLOCK_TICK
                TactileKind.DragStart -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.GESTURE_START else HapticFeedbackConstants.LONG_PRESS
                TactileKind.DragEnd -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.GESTURE_END else HapticFeedbackConstants.CLOCK_TICK
            }
            view.performHapticFeedback(effect)
        }
    }
    return remember(gate) { gate::emit }
}

@Composable internal fun tactile(action: () -> Unit): () -> Unit = tactile(TactileKind.Tap, action)

@Composable internal fun tactile(kind: TactileKind, action: () -> Unit): () -> Unit {
    val feedback = LocalTactileFeedback.current
    val currentKind by rememberUpdatedState(kind)
    val currentAction by rememberUpdatedState(action)
    return remember(feedback) { { feedback(currentKind); currentAction() } }
}
