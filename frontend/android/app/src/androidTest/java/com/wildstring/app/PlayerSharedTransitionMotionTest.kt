package com.wildstring.app

import androidx.compose.animation.core.MutableTransitionState
import com.wildstring.app.ui.AndroidLayoutMode
import com.wildstring.app.ui.LocalAndroidLayoutMode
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

    @Test fun phoneMusicMovesAsOneOpaquePageAndRevealsLiveMiniControls() {
        val visible = MutableTransitionState(false)
        val drag = mutableFloatStateOf(0f)
        var motion by mutableStateOf(true)
        compose.setContent {
            Box(Modifier.size(240.dp, 360.dp).testTag("surface")) {
                PlayerTransitionLayout(visible.targetState, motion, drag) { base ->
                    Box(base.fillMaxSize().background(Color.Black)) {
                        Box(Modifier.playerElement("cover").size(20.dp).background(Color.Red))
                        Box(Modifier.miniPlayerActions().offset(10.dp, 300.dp).size(30.dp).background(Color.Red))
                    }
                    PlayerOverlay(visible, motion) {
                        Box(Modifier.fillMaxSize().background(Color.White)) {
                            Box(Modifier.playerElement("cover").offset(60.dp, 20.dp).size(80.dp).background(Color.Blue))
                            Box(Modifier.offset(60.dp, 132.dp).size(80.dp, 12.dp).background(Color.Green))
                        }
                    }
                }
            }
        }
        val clock = compose.mainClock
        val stage = compose.onNodeWithTag("surface")
        compose.waitForIdle()
        clock.autoAdvance = false
        try {
            val height = stage.fetchSemanticsNode().size.height
            val scale = height / 360f
            fun frame(): Float {
                clock.advanceTimeByFrame()
                val image = stage.captureToImage().asAndroidBitmap()
                val column = IntArray(height)
                image.getPixels(column, 0, 1, image.width - 1, 0, 1, height)
                val edge = column.indexOfFirst { it != android.graphics.Color.BLACK }.let { if (it < 0) height else it }
                assertTrue("Catalog shows through the player", (edge until height).all { column[it] == android.graphics.Color.WHITE })
                fun sample(x: Int, y: Int) = image.getPixel((x * scale).toInt(), y)
                val miniY = (315 * scale).toInt()
                if (edge > miniY) assertEquals("Empty mini bar", android.graphics.Color.RED, sample(25, miniY))
                for ((offset, color) in listOf(60 to android.graphics.Color.BLUE, 138 to android.graphics.Color.GREEN)) {
                    val y = edge + (offset * scale).toInt()
                    if (y < height) assertEquals("Player content detached at $edge", color, sample(100, y))
                }
                return edge.toFloat()
            }
            fun travel(open: Boolean, from: Float): List<Float> {
                visible.targetState = open
                val edges = listOf(from) + List(22) { frame() }
                val issues = MotionAssertions.continuousCurve("phone player", edges) +
                    MotionAssertions.staysPut("settled player", edges.takeLast(4), 0f)
                assertTrue("$issues $edges", issues.isEmpty())
                assertTrue("Reversed direction: $edges", edges.zipWithNext().all { (a, b) -> if (open) b <= a else b >= a })
                assertEquals(if (open) 0f else height.toFloat(), edges.last())
                return edges.drop(1)
            }
            val opening = travel(true, frame())
            drag.floatValue = (height / 4).toFloat()
            val pulled = frame()
            assertEquals(drag.floatValue, pulled)
            travel(false, pulled)
            drag.floatValue = 0f
            // A reversal can carry the entering velocity for another frame. Check
            // both legs from the actual turning point, including the handoff.
            visible.targetState = true
            val entering = List(8) { frame() }
            assertTrue(entering.last() > 0f && entering.last() < height)
            visible.targetState = false
            val reversed = entering + List(22) { frame() }
            val turn = reversed.indexOf(reversed.min())
            val up = reversed.take(turn + 1)
            val down = reversed.drop(turn)
            assertTrue("Unexpected second reversal: $reversed", up.zipWithNext().all { (a, b) -> a >= b } &&
                down.zipWithNext().all { (a, b) -> a <= b })
            // The truncated entry may still be accelerating when interrupted. Its
            // frames must match uninterrupted entry, not a complete easing curve.
            assertEquals(opening.take(turn + 1), up)
            val issues = MotionAssertions.continuousCurve("interrupted exit", down)
            assertTrue("$issues $reversed", issues.isEmpty())
            assertTrue(reversed.min() > 0f && reversed.takeLast(4).all { it == height.toFloat() })
            motion = false
            visible.targetState = true
            assertEquals(0f, frame())
            visible.targetState = false
            assertEquals(height.toFloat(), frame())
        } finally {
            clock.autoAdvance = true
        }
    }

    @Test fun spokenAudioCoverTravelsAndSettlesAndReducedMotionSnaps() {
        val visible = MutableTransitionState(false)
        val drag = mutableFloatStateOf(0f)
        var motion by mutableStateOf(true)
        compose.setContent {
            Box(Modifier.size(240.dp, 360.dp).background(Color.Black).testTag("stage")) {
                PlayerTransitionLayout(visible.targetState, motion, drag, music = false) { base ->
                    Box(base.fillMaxSize().padding(start = 12.dp, top = 285.dp)) {
                        Box(Modifier.playerElement("cover").size(44.dp).background(Color.Red))
                    }
                    PlayerOverlay(visible, motion) {
                        Box(Modifier.fillMaxSize().background(Color.Black).padding(start = 12.dp, top = 20.dp)) {
                            Box(Modifier.playerElement("cover").size(180.dp).background(Color.Red))
                        }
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
                val column = IntArray(image.height)
                image.getPixels(column, 0, 1, image.width / 10, 0, 1, image.height)
                val top = column.indexOfFirst { android.graphics.Color.red(it) > 100 }
                val bottom = column.indexOfLast { android.graphics.Color.red(it) > 100 }
                assertTrue("Cover disappeared", top >= 0)
                return top.toFloat() to bottom.toFloat()
            }
            fun travel(open: Boolean, start: Pair<Float, Float>): Pair<Float, Float> {
                visible.targetState = open
                val frames = listOf(start) + List(26) { frame() }
                for ((name, edge) in listOf("top" to frames.map { it.first }, "bottom" to frames.map { it.second })) {
                    assertTrue("$name never moved: $edge", edge.max() - edge.min() > MotionAssertions.MIN_TRAVEL_PX)
                    val issues = MotionAssertions.continuousCurve(name, edge) +
                        MotionAssertions.landsAndStays(name, frames.indices.map { it * 16 }, edge, changed.takeLast(frames.size))
                    assertTrue("$issues $edge", issues.isEmpty())
                }
                val issues = MotionAssertions.resizeTogether("cover", frames.map { it.first }, frames.map { it.second })
                assertTrue("$issues $frames", issues.isEmpty())
                return frames.last()
            }
            val mini = frame()
            val full = travel(true, mini)
            assertEquals(mini, travel(false, full))
            motion = false
            visible.targetState = true
            assertEquals(full, frame())
            visible.targetState = false
            assertEquals(mini, frame())
        } finally {
            clock.autoAdvance = true
        }
    }

    @Test fun bothEdgesTravelAndSettleAndReducedMotionSnaps() {
        var expanded by mutableStateOf(false)
        val drag = mutableFloatStateOf(0f)
        var lyrics by mutableStateOf(false)
        var motion by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalAndroidLayoutMode provides AndroidLayoutMode.Pad) {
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
