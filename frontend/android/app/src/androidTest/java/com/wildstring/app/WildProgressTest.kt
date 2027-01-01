package com.wildstring.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.designsystem.ProgressBarSize
import com.wildstring.app.ui.designsystem.WildProgressBar
import org.junit.Rule
import org.junit.Test

class WildProgressTest {
    @get:Rule val compose = createComposeRule()

    @Test fun fastLoadsNeverFlashOrShortenTheNextDelay() {
        val loading = mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            Column {
                // Material expands progress semantics vertically. Measure the actual layout slot.
                Box(Modifier.testTag("loading-slot")) {
                    if (loading.value) WildProgressBar(Modifier.testTag("loading"))
                }
                ProgressBarSize.entries.forEach { size ->
                    Box(Modifier.testTag(size.name)) { WildProgressBar({ .65f }, size = size) }
                }
            }
        }
        val line = compose.onNodeWithTag("loading")
        compose.mainClock.advanceTimeBy(200)
        line.assertDoesNotExist()
        loading.value = false
        compose.mainClock.advanceTimeByFrame()
        loading.value = true
        compose.mainClock.advanceTimeBy(220)
        line.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(100)
        line.assertIsDisplayed()
        compose.onNodeWithTag("loading-slot").assertHeightIsEqualTo(2.dp)
        loading.value = false
        compose.mainClock.advanceTimeByFrame()
        line.assertDoesNotExist()
        compose.onNodeWithTag("Task").assertHeightIsEqualTo(6.dp)
        compose.onNodeWithTag("Inline").assertHeightIsEqualTo(4.dp)
        compose.onNodeWithTag("Episode").assertHeightIsEqualTo(3.dp)
    }
}
