package com.wildstring.app

import android.app.Application
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.wildstring.app.ui.*
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVibrator
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class TactileFeedbackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun favoriteUsesTouchEffectsWithoutPrimitivesAndStopsIfDisabledBetweenBeats() {
        var enabled = true
        lateinit var feedback: (TactileKind) -> Unit
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            feedback = rememberTactileFeedback { enabled }
        }
        compose.waitForIdle()
        val vibrator = shadowOf(view.context.getSystemService(Vibrator::class.java)!!)
        vibrator.setSupportedPrimitives(emptyList())
        val looper = shadowOf(Looper.getMainLooper())
        // Android 12+ records predefined effects as a single segment in Robolectric.
        fun lastEffect(): Int {
            val segments = ReflectionHelpers.getStaticField<List<Any>>(ShadowVibrator::class.java, "vibrationEffectSegments")
            return ReflectionHelpers.callInstanceMethod(segments.single(), "getEffectId")
        }
        feedback(TactileKind.Favorite)
        val attributes = vibrator.vibrationAttributesFromLastVibration as VibrationAttributes
        assertEquals(VibrationAttributes.USAGE_TOUCH, attributes.usage)
        assertEquals(VibrationEffect.EFFECT_TICK, lastEffect())
        looper.idleFor(64, TimeUnit.MILLISECONDS)
        assertEquals(VibrationEffect.EFFECT_TICK, lastEffect())
        looper.idleFor(1, TimeUnit.MILLISECONDS)
        assertEquals(VibrationEffect.EFFECT_HEAVY_CLICK, lastEffect())
        feedback(TactileKind.Favorite)
        enabled = false
        looper.idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(VibrationEffect.EFFECT_TICK, lastEffect())
        enabled = true
        vibrator.setHasVibrator(false)
        feedback(TactileKind.Favorite)
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, shadowOf(view).lastHapticFeedbackPerformed())
    }

    @Test fun draggingAcrossDetentsTicksOncePerMoveAndCancellationDoesNotCommit() {
        val effects = mutableListOf<TactileKind>()
        compose.setContent {
            CompositionLocalProvider(LocalTactileFeedback provides { effects += it }) {
                PlaybackSlider(0f, 0f..100_000f, true, modifier = Modifier.testTag("slider"),
                    onValueChange = {}, onValueChangeFinished = { fail("Cancelled drag committed") })
            }
        }
        compose.onNodeWithTag("slider").performTouchInput {
            down(center)
            moveTo(center.copy(x = width * .71f))
            moveTo(center.copy(x = width * .72f))
            moveTo(center.copy(x = width * .76f))
            cancel()
        }
        assertEquals(listOf(TactileKind.ScrollTick, TactileKind.ScrollTick), effects)
    }
}
