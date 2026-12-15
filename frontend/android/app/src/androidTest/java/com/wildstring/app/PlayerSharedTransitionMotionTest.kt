package com.wildstring.app

import androidx.compose.animation.core.MutableTransitionState
import com.wildstring.app.ui.PlayerOverlay
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.PlayerTransitionLayout
import com.wildstring.app.ui.playerElement
import com.wildstring.app.ui.miniPlayerActions
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PlayerSharedTransitionMotionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun bothEdgesTravelAndSettleAndReducedMotionSnaps() {
        var expanded by mutableStateOf(false)
        val drag = mutableFloatStateOf(0f)
        var lyrics by mutableStateOf(false)
        var motion by mutableStateOf(true)
        compose.setContent {
            Box(Modifier.size(240.dp, 360.dp).background(Color.Black).testTag("stage")) {
                PlayerTransitionLayout(expanded, motion, drag) { base ->
                    @Composable fun Markers(full: Boolean) {
                        val controls = if (full) Modifier else Modifier.miniPlayerActions()
                        Box(controls.offset(x = 200.dp, y = if (full) 228.dp else 300.dp)
                            .size(32.dp).background(if (full) Color.Blue else Color.Red))
                        Column(Modifier.offset(x = 12.dp, y = if (full) 20.dp else 285.dp)) {
                            if (full && lyrics) Spacer(Modifier.size(180.dp))
                            else Box(Modifier.playerElement("cover").size(if (full) 180.dp else 44.dp).background(Color.Red))
                            Box(Modifier.playerElement("title").size(if (full) 180.dp else 110.dp, 12.dp).background(Color.Green))
                        }
                    }
                    Box(base.fillMaxSize()) { Markers(false) }
                    val visible = remember { MutableTransitionState(false) }
                    visible.targetState = expanded
                    PlayerOverlay(visible, motion) {
                        Box(Modifier.fillMaxSize().background(Color.Black)) { Markers(true) }
                    }
                }
            }
        }
        val clock = compose.mainClock
        val stage = compose.onNodeWithTag("stage")
        compose.waitForIdle()
        clock.autoAdvance = false
        try {
            var previous: android.graphics.Bitmap? = null
            val changed = mutableListOf<Int>()
            fun frame(): Pair<Float, Float> {
                clock.advanceTimeByFrame()
                val image = stage.captureToImage().asAndroidBitmap()
                changed += if (previous?.sameAs(image) == true) 0 else 1
                previous = image
                // At a 72dp pull the two action rows have the same screen position.
                if (drag.floatValue > 0f) {
                    val pixel = image.getPixel(image.width * 9 / 10, image.height * 7 / 8)
                    assertFalse("Both mini and fullscreen actions are visible: ${pixel.toUInt().toString(16)}",
                        android.graphics.Color.red(pixel) > 4 && android.graphics.Color.blue(pixel) > 4)
                }
                val line = IntArray(image.height)
                image.getPixels(line, 0, 1, image.width / 10, 0, 1, image.height)
                val cover = line.indexOfFirst { android.graphics.Color.red(it) > 100 }
                val title = line.indexOfFirst { android.graphics.Color.green(it) > 100 }
                assertTrue("Missing marker $cover / $title", cover >= 0 && title >= 0)
                return cover.toFloat() to title.toFloat()
            }
            val mini = frame()
            fun assertMiniActions() {
                val image = checkNotNull(previous)
                val pixel = image.getPixel(image.width * 9 / 10, image.height * 7 / 8)
                assertTrue("Mini actions must return after collapse", android.graphics.Color.red(pixel) > 250)
            }
            assertMiniActions()
            fun measure(open: Boolean, start: Pair<Float, Float>? = null): Pair<Float, Float> {
                expanded = open
                val frames = listOfNotNull(start) + List(38) { frame() }
                fun verify(name: String, edge: List<Float>) {
                    assertTrue(edge.max() - edge.min() > MotionAssertions.MIN_TRAVEL_PX)
                    val problems = MotionAssertions.continuousCurve(name, edge) +
                        MotionAssertions.landsAndStays(name, edge.indices.map { it * 16 }, edge, changed.takeLast(edge.size), 320)
                    assertTrue("$problems $edge", problems.isEmpty())
                    if (start != null) assertTrue("$name jumped back on release: $edge", edge.min() >= edge.first() - 1f)
                }
                verify("cover", frames.map { it.first })
                verify("title", frames.map { it.second })
                return frames.last()
            }
            val full = measure(true)

            // Returning from lyrics remounts artwork inside an already visible player.
            lyrics = true
            repeat(24) { clock.advanceTimeByFrame() }
            lyrics = false
            val returned = listOf(full) + List(24) { frame() }
            val movement = MotionAssertions.staysPut("cover on return", returned.map { it.first }) +
                MotionAssertions.staysPut("title on return", returned.map { it.second })
            assertTrue("$movement $returned", movement.isEmpty())
            assertTrue("Artwork changed after returning from lyrics", changed.takeLast(returned.size - 1).all { it == 0 })

            assertEquals(mini, measure(false))
            assertEquals(full, measure(true))
            drag.floatValue = with(compose.density) { 72.dp.toPx() }
            val pulled = frame()
            assertEquals(full.first + drag.floatValue, pulled.first, 1f)
            assertEquals(full.second + drag.floatValue, pulled.second, 1f)
            assertEquals(mini, measure(false, pulled))
            assertMiniActions()
            drag.floatValue = 0f
            expanded = true
            repeat(5) { frame() }
            expanded = false
            repeat(30) { frame() }
            assertEquals(mini, frame())
            motion = false
            expanded = true
            assertEquals(full, frame())
            lyrics = true
            clock.advanceTimeByFrame()
            lyrics = false
            assertEquals(full, frame())
            drag.floatValue = with(compose.density) { 72.dp.toPx() }
            assertEquals(pulled, frame())
            expanded = false
            assertEquals(mini, frame())
            assertMiniActions()
        } finally {
            clock.autoAdvance = true
        }
    }
}
