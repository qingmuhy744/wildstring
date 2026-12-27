package com.wildstring.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.LocalDarkAppearance
import com.wildstring.app.ui.PlaybackQualitySheet
import com.wildstring.app.ui.lightColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PlaybackQualitySheetTest {
    @get:Rule val compose = createComposeRule()

    @Test fun bitrateSelectionKeepsOptionsReachableAndInPlace() {
        var selected by mutableIntStateOf(128)
        compose.setContent {
            CompositionLocalProvider(LocalDarkAppearance provides false) {
                MaterialTheme(colorScheme = lightColors) {
                    PlaybackQualitySheet("FLAC", selected, { selected = it }, {})
                }
            }
        }
        val options = listOf(128, 192, 256, 320).map { compose.onNodeWithContentDescription(uiString(R.string.quality_aac, it)) }
        val bounds = options.map {
            it.assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).getBoundsInRoot()
        }
        assertTrue(bounds.zipWithNext().all { (a, b) -> a.right <= b.left || a.bottom <= b.top })
        val config = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration
        if (config.fontScale >= 2f && config.screenWidthDp <= 360) {
            assertTrue("Leave space for the check mark at large sizes", bounds[2].top >= bounds[0].bottom)
        }
        options.last().performTouchInput { click() }
        options.last().assertIsSelected()
        assertEquals(bounds, options.map { it.getBoundsInRoot() })
        auditShot("large-quality")
    }
}
