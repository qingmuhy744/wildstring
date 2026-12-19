package com.wildstring.app

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.catalogEntry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CatalogMotionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun albumAndArtistEnterAndReturnWithoutMovingChrome() {
        var depth by mutableIntStateOf(0)
        var enabled by mutableStateOf(true)
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                Column {
                    Row {
                        Box(Modifier.size(32.dp).testTag("rail"))
                        Box(Modifier.size(160.dp).catalogEntry("library", depth, depth != 0, enabled)) {
                            Box(Modifier.size(32.dp).testTag("cover"))
                        }
                    }
                    Box(Modifier.size(48.dp).testTag("transport"))
                }
            }
        }
        compose.waitForIdle()
        val clock = compose.mainClock
        clock.autoAdvance = false
        fun x(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.x
        val start = x("cover")
        try {
            for (next in listOf(1, 2, 1, 0)) {
                val direction = if (next > depth) 1 else -1
                depth = next
                val edge = mutableListOf<Float>()
                val rail = mutableListOf<Float>()
                val button = mutableListOf<Float>()
                repeat(22) {
                    clock.advanceTimeByFrame()
                    edge += x("cover")
                    rail += x("rail")
                    button += x("transport")
                }
                assertTrue("Expected directed movement: $edge", (edge.first() - start) * direction > 8f)
                val issues = MotionAssertions.continuousCurve("content", edge) +
                    MotionAssertions.staysPut("rail", rail) + MotionAssertions.staysPut("play button", button) +
                    MotionAssertions.staysPut("settled", edge.takeLast(5))
                assertTrue("$edge $issues", issues.isEmpty())
                assertEquals(start, edge.last(), 1f)
            }
            enabled = false
            depth = 1
            clock.advanceTimeByFrame()
            assertEquals(start, x("cover"), .1f)
        } finally { clock.autoAdvance = true }
    }
}
