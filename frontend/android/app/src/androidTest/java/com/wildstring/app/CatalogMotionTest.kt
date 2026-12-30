package com.wildstring.app

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.LibraryNavDisplay
import com.wildstring.app.ui.LibraryNavigation
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CatalogMotionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun albumAndArtistEnterAndReturnWithoutMovingChrome() {
        val navigation = LibraryNavigation().apply { select("library") }
        var enabled by mutableStateOf(true)
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                Column {
                    Row {
                        Box(Modifier.size(32.dp).testTag("rail"))
                        Box(Modifier.size(160.dp)) {
                            LibraryNavDisplay(navigation, enabled, navigation::pop,
                                podcastPage = { Box(Modifier.fillMaxSize().testTag("podcast")) },
                                shelf = { Box(Modifier.fillMaxSize().testTag("shelf")) },
                            ) { page ->
                                Box(Modifier.size(32.dp).testTag("cover-${page.id}"))
                            }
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
        val start = x("cover-${navigation.page.id}")
        try {
            for (next in listOf("artists", "albums", null, null)) {
                val source = navigation.page
                if (next == null) navigation.pop()
                else navigation.open(source.query.copy(collection = next))
                val target = navigation.page
                val moving = if (next != null) target else source
                val edge = mutableListOf<Float>()
                val destination = mutableListOf<Float>()
                val rail = mutableListOf(x("rail"))
                val button = mutableListOf(x("transport"))
                repeat(40) { frame ->
                    clock.advanceTimeByFrame()
                    compose.onAllNodesWithTag("cover-${moving.id}").fetchSemanticsNodes()
                        .singleOrNull()?.let { edge += it.positionInRoot.x }
                    // A popped child leaves composition at the edge of the viewport.
                    // The final five frames belong to the visible destination.
                    if (frame >= 35) destination += x("cover-${target.id}")
                    rail += x("rail")
                    button += x("transport")
                }
                val travel = (edge.first() - edge.last()) * if (next != null) 1 else -1
                assertTrue("Expected directed movement: $edge", travel > MotionAssertions.MIN_TRAVEL_PX)
                val issues = MotionAssertions.continuousCurve("content", edge) +
                    MotionAssertions.staysPut("rail", rail, 0f) + MotionAssertions.staysPut("play button", button, 0f) +
                    MotionAssertions.staysPut("settled destination", destination, 0f)
                assertTrue("$edge $issues", issues.isEmpty())
                assertEquals(start, x("cover-${target.id}"), 0f)
                compose.onNodeWithTag("cover-${source.id}").assertDoesNotExist()
            }
            val root = "cover-${navigation.page.id}"
            val railX = x("rail")
            val playerX = x("transport")
            var previous = root
            for ((tab, tag) in listOf("podcast" to "podcast", "books" to "shelf", "library" to root)) {
                compose.runOnIdle {
                    navigation.select(tab)
                    Snapshot.sendApplyNotifications()
                }
                clock.advanceTimeByFrame()
                compose.onNodeWithTag(previous).assertDoesNotExist()
                compose.onNodeWithTag(tag).assertIsDisplayed()
                assertEquals(railX, x("rail"), 0f)
                assertEquals(playerX, x("transport"), 0f)
                previous = tag
            }
            enabled = false
            val source = navigation.page
            navigation.open(source.query.copy(collection = "artists"))
            clock.advanceTimeByFrame()
            assertEquals(start, x("cover-${navigation.page.id}"), 0f)
            compose.onNodeWithTag("cover-${source.id}").assertDoesNotExist()
            navigation.pop()
            clock.advanceTimeByFrame()
            assertEquals(start, x("cover-${source.id}"), 0f)
        } finally { clock.autoAdvance = true }
    }
}
