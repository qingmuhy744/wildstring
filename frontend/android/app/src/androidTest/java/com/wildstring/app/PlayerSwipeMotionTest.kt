package com.wildstring.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PlayerSwipeMotionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun coverFollowsTheFingerAndCommitsOrSpringsBack() = trackMotion(full = true)
    @Test fun miniMetadataSlidesFromReleaseWithoutRebounding() = trackMotion(full = false)

    private fun trackMotion(full: Boolean) {
        var item by mutableIntStateOf(0)
        var motion by mutableStateOf(true)
        compose.setContent {
            val swipe = rememberTrackSwipe(item, motion)
            Box(Modifier.size(240.dp, 120.dp).testTag("slot")
                .trackSwipeGestures(true, { item-- }, { item++ }, swipe::onDragOffset)) {
                TrackSwipeContent(item, swipe, Modifier.fillMaxSize(), full) {
                    Box(Modifier.fillMaxSize().testTag("item-$it"))
                }
            }
        }
        val slot = compose.onNodeWithTag("slot")
        val bounds = slot.fetchSemanticsNode().boundsInRoot
        val clock = compose.mainClock
        fun x(index: Int) = compose.onAllNodesWithTag("item-$index").fetchSemanticsNodes().singleOrNull()
            ?.let { it.positionInRoot.x - bounds.left }
        fun pull(dp: Int): Float {
            val distance = with(compose.density) { dp.dp.toPx() }
            slot.performTouchInput { down(center); moveBy(Offset(-distance, 0f), 140) }
            clock.advanceTimeByFrame()
            val pulled = checkNotNull(x(0))
            assertEquals(-distance * if (full) .6f else .5f, pulled, 1f)
            slot.performTouchInput { up() }
            return pulled
        }
        clock.autoAdvance = false
        try {
            val rebound = listOf(pull(38)) + List(36) { clock.advanceTimeByFrame(); checkNotNull(x(0)) }
            val issues = MotionAssertions.continuousCurve("cancelled swipe", rebound) +
                MotionAssertions.staysPut("settled item", rebound.takeLast(5))
            assertTrue("$issues $rebound", issues.isEmpty())
            assertEquals(0f, rebound.last(), 1f)

            val leaving = mutableListOf(pull(86))
            val entering = mutableListOf<Float>()
            repeat(22) {
                clock.advanceTimeByFrame()
                assertEquals(bounds, slot.fetchSemanticsNode().boundsInRoot)
                x(0)?.let { leaving += it }
                x(1)?.let { entering += it }
            }
            val problems = MotionAssertions.continuousCurve("outgoing item", leaving) +
                MotionAssertions.continuousCurve("incoming item", entering) +
                MotionAssertions.staysPut("settled item", entering.takeLast(4))
            assertTrue("$problems $leaving $entering", problems.isEmpty())
            assertTrue("Rebound or missing exit $leaving", leaving.last() < leaving.first() - MotionAssertions.MIN_TRAVEL_PX &&
                leaving.zipWithNext().all { (a, b) -> b <= a + 1f })
            assertTrue("Missing entry $entering", entering.first() > MotionAssertions.MIN_TRAVEL_PX)
            assertEquals(0f, entering.last(), 1f)
            assertNull(x(0))

            motion = false
            clock.advanceTimeByFrame()
            slot.performTouchInput { down(center); moveBy(Offset(86.dp.toPx(), 0f), 140) }
            clock.advanceTimeByFrame()
            assertEquals(0f, checkNotNull(x(1)), 1f)
            slot.performTouchInput { up() }
            clock.advanceTimeByFrame()
            assertEquals(0f, checkNotNull(x(0)), 1f)
            assertNull(x(1))
        } finally { clock.autoAdvance = true }
    }

    @Test fun miniFlicksChooseOneAxisAndExpandEvenWithoutAnotherChapter() {
        var tracks by mutableStateOf(true)
        val actions = mutableListOf<String>()
        val feedback = mutableListOf<TactileKind>()
        compose.setContent {
            CompositionLocalProvider(LocalTactileFeedback provides { feedback += it }) {
                Box(Modifier.size(240.dp, 52.dp).testTag("mini")
                    .trackSwipeGestures(tracks, { actions += "previous" }, { actions += "next" },
                        { _, _ -> }, onExpand = tactile { actions += "expand" })
                    .clickable { actions += "click" })
            }
        }
        fun flick(dx: Int, dy: Int, delay: Long = 5) {
            compose.onNodeWithTag("mini").performTouchInput {
                down(center)
                repeat(4) { moveBy(Offset(dx.dp.toPx(), dy.dp.toPx()), delay) }
                up()
            }
        }
        flick(-8, -2, 60)
        flick(0, -8, 60)
        flick(0, 8)
        assertTrue(actions.toString(), actions.isEmpty())
        flick(-8, -2)
        flick(8, 0)
        flick(2, -8)
        tracks = false
        flick(0, -8)
        compose.runOnIdle {
            assertEquals(listOf("next", "previous", "expand", "expand"), actions)
            assertEquals(listOf(TactileKind.Tap, TactileKind.Tap), feedback)
        }
    }

    @Test fun lyricsFadeInPlaceAndReducedMotionReplacesInOneFrame() {
        var lyrics by mutableStateOf(false)
        var motion by mutableStateOf(true)
        compose.setContent {
            Box(Modifier.size(220.dp).testTag("stage").background(Color.Black)) {
                LyricsStage(lyrics, motion) {
                    Box(Modifier.fillMaxSize().background(if (it) Color.Blue else Color.Red))
                }
            }
        }
        val stage = compose.onNodeWithTag("stage")
        val bounds = stage.fetchSemanticsNode().boundsInRoot
        val clock = compose.mainClock
        fun frame(): Int {
            clock.advanceTimeByFrame()
            assertEquals(bounds, stage.fetchSemanticsNode().boundsInRoot)
            val image = stage.captureToImage().asAndroidBitmap()
            return image.getPixel(image.width / 2, image.height / 2)
        }
        clock.autoAdvance = false
        try {
            lyrics = true
            val frames = List(22) { frame() }
            val blue = frames.map { android.graphics.Color.blue(it).toFloat() }
            val issues = MotionAssertions.continuousCurve("incoming lyrics", blue) +
                MotionAssertions.staysPut("settled lyrics", blue.takeLast(4))
            assertTrue("$issues $blue", issues.isEmpty())
            assertTrue(frames.any { android.graphics.Color.red(it) > 0 && android.graphics.Color.blue(it) > 0 })
            assertEquals(android.graphics.Color.BLUE, frames.last())
            motion = false
            lyrics = false
            assertEquals(android.graphics.Color.RED, frame())
            lyrics = true
            assertEquals(android.graphics.Color.BLUE, frame())
        } finally { clock.autoAdvance = true }
    }
}
