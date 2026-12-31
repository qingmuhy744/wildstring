package com.wildstring.app

import android.app.Application
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.wildstring.app.data.BookAudioChapter
import com.wildstring.app.data.BookTimeline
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
    private lateinit var feedback: (TactileKind) -> Unit
    private lateinit var view: View

    private fun installFeedback(enabled: () -> Boolean = { true }): ShadowVibrator {
        compose.setContent {
            view = LocalView.current
            feedback = rememberTactileFeedback(enabled)
        }
        compose.waitForIdle()
        return shadowOf(view.context.getSystemService(Vibrator::class.java)!!)
    }

    @Test fun favoriteUsesTouchEffectsWithoutPrimitivesAndStopsIfDisabledBetweenBeats() {
        var enabled = true
        val vibrator = installFeedback { enabled }
        vibrator.setHasAmplitudeControl(true)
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

    @Test fun supportedFavoritePrimitivesKeepTheLightThenStrongBeat() {
        val vibrator = installFeedback()
        val tick = VibrationEffect.Composition.PRIMITIVE_TICK
        val click = VibrationEffect.Composition.PRIMITIVE_CLICK
        vibrator.setHasAmplitudeControl(true)
        vibrator.setSupportedPrimitives(listOf(tick, click))
        feedback(TactileKind.Favorite)
        assertEquals(tick, vibrator.primitiveSegmentsInPrimitiveEffects.single().id)
        shadowOf(Looper.getMainLooper()).idleFor(65, TimeUnit.MILLISECONDS)
        assertEquals(click, vibrator.primitiveSegmentsInPrimitiveEffects.single().id)
    }

    @Test fun noAmplitudeControlUsesOneClockTick() = assertSingleFavoriteTick(amplitude = false)

    @Test @Config(qualifiers = "w1280dp-h800dp-land-xhdpi")
    fun tabletWithAmplitudeControlStillUsesOneClockTick() = assertSingleFavoriteTick(amplitude = true)

    private fun assertSingleFavoriteTick(amplitude: Boolean) {
        val vibrator = installFeedback()
        vibrator.setHasAmplitudeControl(amplitude)
        vibrator.setSupportedPrimitives(listOf(VibrationEffect.Composition.PRIMITIVE_TICK, VibrationEffect.Composition.PRIMITIVE_CLICK))
        feedback(TactileKind.Favorite)
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, shadowOf(view).lastHapticFeedbackPerformed())
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertNull(vibrator.vibrationAttributesFromLastVibration)
    }

    @Test fun chapterSelectMarkerSnapAndRejectionUseDistinctPlatformEffects() {
        installFeedback()
        for ((kind, effect) in listOf(
            TactileKind.Select to HapticFeedbackConstants.SEGMENT_TICK,
            TactileKind.DragEnd to HapticFeedbackConstants.GESTURE_END,
            TactileKind.Reject to HapticFeedbackConstants.REJECT,
        )) {
            feedback(kind)
            assertEquals(effect, shadowOf(view).lastHapticFeedbackPerformed())
            shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        }
    }

    @Test fun refreshTicksOnlyOnOutwardCrossingsAndIgnoresAnimatedOrRefreshingPositions() {
        val effects = mutableListOf<TactileKind>()
        val pull = object : PullToRefreshState by PullToRefreshState() {
            override var distanceFraction by mutableFloatStateOf(0f)
            override var isAnimating by mutableStateOf(false)
        }
        var refreshing by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalTactileFeedback provides { effects += it }, LocalWaveformMotion provides false) {
                WildRefreshIndicator(refreshing, pull)
            }
        }
        fun moveTo(fraction: Float) {
            compose.runOnIdle { pull.distanceFraction = fraction }
            compose.waitForIdle()
        }
        moveTo(1f)
        assertTrue(effects.isEmpty())
        moveTo(1.01f)
        moveTo(1.5f)
        moveTo(1.1f)
        assertEquals(listOf(TactileKind.ScrollTick), effects)
        moveTo(.9f)
        moveTo(1.2f)
        moveTo(0f)
        pull.isAnimating = true
        moveTo(1.1f)
        moveTo(0f)
        pull.isAnimating = false
        refreshing = true
        moveTo(1.1f)
        refreshing = false
        moveTo(1.3f)
        assertEquals(listOf(TactileKind.ScrollTick, TactileKind.ScrollTick), effects)
    }

    @Test fun draggingAcrossChaptersTicksOnlyAtRealBoundariesAndRejectsTheStartEdge() {
        val effects = mutableListOf<TactileKind>()
        val timeline = BookTimeline(listOf(
            BookAudioChapter(0, 0, 0, 10_000, title = "A"),
            BookAudioChapter(1, 0, 10_000, 20_000, title = "Hidden", hidden = true),
            BookAudioChapter(2, 0, 20_000, 30_000, title = "B"),
        ))
        compose.setContent {
            CompositionLocalProvider(LocalTactileFeedback provides { effects += it }) {
                PlaybackSlider(0f, 0f..timeline.total.toFloat(), true, modifier = Modifier.testTag("book"),
                    segmentAt = { timeline.locate(it).first }, onValueChange = {},
                    onValueChangeFinished = { fail("Cancelled drag or rejected seek committed") })
            }
        }
        val slider = compose.onNodeWithTag("book")
        slider.performTouchInput {
            down(center.copy(x = width * .1f))
            moveTo(center.copy(x = width * .4f))
            moveTo(center.copy(x = width * .55f))
            moveTo(center.copy(x = width * .8f))
            moveTo(center.copy(x = width * .45f))
            cancel()
        }
        slider.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        slider.performKeyInput { pressKey(Key.DirectionLeft) }
        assertEquals(listOf(TactileKind.Select, TactileKind.Select, TactileKind.Reject), effects)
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
