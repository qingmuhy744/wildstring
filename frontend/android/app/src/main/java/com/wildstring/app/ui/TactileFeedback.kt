package com.wildstring.app.ui

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView

internal enum class TactileKind { Tap, Select, ToggleOn, ToggleOff, Confirm, DragStart, DragEnd, ScrollTick, TextHandleMove }

/** One gate per app view, so adjacent controls cannot produce a burst of feedback. */
internal class TactileFeedbackGate(
    private val enabled: () -> Boolean,
    private val now: () -> Long,
    private val perform: (TactileKind) -> Unit,
) {
    private var lastFeedback: Long? = null

    // Letter detents have their own 22 ms interval, independent of the 60 ms button gate.
    private var lastScrollTick: Long? = null

    fun emit(kind: TactileKind) {
        if (!enabled()) return
        val time = now()
        if (kind == TactileKind.ScrollTick) {
            if (lastScrollTick?.let { time - it < 22L } == true) return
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

/** Use Android's semantic effects, without bypassing system settings or requesting VIBRATE. */
@Composable internal fun rememberTactileFeedback(enabled: () -> Boolean): (TactileKind) -> Unit {
    val view = LocalView.current
    val currentEnabled by rememberUpdatedState(enabled)
    val gate = remember(view) {
        TactileFeedbackGate({ currentEnabled() }, SystemClock::uptimeMillis) { kind ->
            val effect = when (kind) {
                TactileKind.ScrollTick, TactileKind.TextHandleMove -> when {
                    kind == TactileKind.ScrollTick && Build.VERSION.SDK_INT >= 34 -> HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
                    Build.VERSION.SDK_INT >= 27 -> HapticFeedbackConstants.TEXT_HANDLE_MOVE
                    else -> HapticFeedbackConstants.CLOCK_TICK
                }
                TactileKind.Tap -> HapticFeedbackConstants.CLOCK_TICK
                TactileKind.Select -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK
                TactileKind.ToggleOn -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.CLOCK_TICK
                TactileKind.ToggleOff -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.TOGGLE_OFF else HapticFeedbackConstants.CLOCK_TICK
                TactileKind.Confirm -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK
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
    val currentAction by rememberUpdatedState(action)
    return remember(feedback, kind) { { feedback(kind); currentAction() } }
}
