package com.wildstring.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.wildstring.app.data.formatTime
import com.wildstring.app.ui.PlaybackSlider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

internal fun SemanticsNodeInteraction.assertPlaybackProgress(positionMs: Long, durationMs: Long) = assert(
    SemanticsMatcher.expectValue(
        SemanticsProperties.ProgressBarRangeInfo,
        ProgressBarRangeInfo(positionMs.toFloat(), 0f..durationMs.toFloat()),
    ) and SemanticsMatcher.expectValue(
        SemanticsProperties.StateDescription,
        uiString(R.string.playback_progress_time, formatTime(positionMs), formatTime(durationMs)),
    ),
)

internal fun SemanticsNodeInteraction.seekPlaybackTo(positionMs: Long) =
    assertIsEnabled().performSemanticsAction(SemanticsActions.SetProgress) { action ->
        assertTrue("Seek must accept the new position", action(positionMs.toFloat()))
    }

class PlaybackSliderTest {
    @get:Rule val compose = createComposeRule()

    @Test fun focusedArrowsSeekOnceAndCancelledDragRestoresPlayback() {
        val seeks = mutableListOf<Float>()
        var position by mutableStateOf(2_000f)
        var preview by mutableStateOf<Float?>(null)
        compose.setContent {
            MaterialTheme {
                PlaybackSlider(
                    value = preview ?: position,
                    valueRange = 0f..10_000f,
                    enabled = true,
                    onValueChange = { preview = it },
                    onValueChangeFinished = {
                        position = checkNotNull(preview)
                        seeks += position
                        preview = null
                    },
                )
            }
        }
        val slider = compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label))
        slider.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        for (key in listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionLeft)) {
            slider.performKeyInput { pressKey(key) }
        }
        slider.assertPlaybackProgress(5_000L, 10_000L)
        slider.performTouchInput { down(center); moveTo(centerRight) }
        compose.runOnIdle { assertTrue(checkNotNull(preview) > position) }
        val chip = compose.onNodeWithTag("seek-preview-time", useUnmergedTree = true)
        chip.assertIsDisplayed()
        slider.performTouchInput { cancel() }
        chip.assertDoesNotExist()
        repeat(4) {
            slider.performTouchInput { down(center); moveTo(centerLeft) }
            chip.assertIsDisplayed()
            slider.performTouchInput { cancel() }
            chip.assertDoesNotExist()
        }
        slider.assertPlaybackProgress(5_000L, 10_000L)
        compose.runOnIdle { assertEquals(listOf(7_000f, 10_000f, 5_000f), seeks) }
    }

    @Test fun disabledSliderAnnouncesItsRangeButCannotSeek() {
        var commits = 0
        compose.setContent {
            MaterialTheme {
                PlaybackSlider(
                    value = 0f,
                    valueRange = 0f..0f,
                    enabled = false,
                    onValueChange = { commits++ },
                    onValueChangeFinished = { commits++ },
                )
            }
        }
        compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label))
            .assertPlaybackProgress(0L, 0L)
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetProgress))
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(0, commits) }
    }
}
