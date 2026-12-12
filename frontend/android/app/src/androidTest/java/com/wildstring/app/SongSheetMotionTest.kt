@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.wildstring.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SongSheetMotionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun interruptedThumbKeysAndArtistPageSettleAndSnap() {
        val broken = InstrumentationRegistry.getArguments().getString("injectInstantThumb") == "true"
        var style by mutableStateOf("vinyl")
        var motion by mutableStateOf(true)
        var choosing by mutableStateOf(false)
        val taps = mutableListOf<TactileKind>()
        compose.setContent {
            MaterialTheme(colorScheme = classicLightColors, motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalTactileFeedback provides { taps += it }) {
                    Box(Modifier.size(320.dp, 280.dp).background(classicLightColors.surfaceContainerHigh).testTag("page")) {
                        SongActionPages(choosing, motion, listOf("First", "Second"), { choosing = false }, {}) {
                            Row(Modifier.fillMaxWidth().height(56.dp)) {
                                QuickAction("Like", Icons.Default.Favorite, motion) {}
                            }
                            PlaybackSkinSelector(style, motion && !broken) { style = it }
                            Spacer(Modifier.height(320.dp))
                        }
                    }
                }
            }
        }
        fun bounds(tag: String) = compose.onNodeWithTag(tag, true).fetchSemanticsNode().boundsInRoot
        val clock = compose.mainClock
        val stage = compose.onNodeWithTag("page")
        val key = compose.onNodeWithTag("song-action-Like")
        compose.waitForIdle()
        clock.autoAdvance = false
        try {
            fun sample(name: String, settle: Int, edge: () -> Float, start: () -> Unit): List<Float> {
                val edges = mutableListOf(edge())
                val changed = mutableListOf(-1)
                var last: android.graphics.Bitmap? = null
                start()
                repeat(settle / 16 + 6) { frame ->
                    clock.advanceTimeByFrame()
                    edges += edge()
                    if (frame * 16 >= settle - 32) {
                        val image = stage.captureToImage().asAndroidBitmap()
                        changed += if (last?.sameAs(image) == true) 0 else 1
                        last = image
                    } else changed += -1
                }
                // On reversal the retained velocity takes the thumb past its position at the tap.
                // Measure each leg from its real turning point, not the smaller net displacement.
                val movement = if (name == "retarget") edges.drop(edges.indexOf(edges.min())) else edges
                val errors = MotionAssertions.continuousCurve(name, movement) +
                    MotionAssertions.landsAndStays(name, edges.indices.map { it * 16 }, edges, changed, settle)
                assertTrue("$errors $edges", errors.isEmpty())
                val peak = edges.zipWithNext().maxOf { (a, b) -> kotlin.math.abs(b - a) }
                android.util.Log.i("SongSheetMotion", "$name ${edges.first()} -> ${edges.last()} px, max step $peak px, still at $settle ms")
                return edges
            }
            val original = bounds("song-action-Like")
            val start = bounds("skin-thumb").left
            compose.onNodeWithTag("skin-vinyl").performClick()
            assertTrue(taps.isEmpty())
            val positions = sample("thumb", 560, {
                assertEquals(original, bounds("song-action-Like"))
                bounds("skin-thumb").left
            }) { compose.onNodeWithTag("skin-cover").performClick() }
            assertTrue(positions.last() - start > MotionAssertions.MIN_TRAVEL_PX)
            assertEquals(listOf(TactileKind.Tap), taps)
            style = "vinyl"
            val incoming = listOf(positions.last()) + List(5) { clock.advanceTimeByFrame(); bounds("skin-thumb").left }
            assertTrue(bounds("skin-thumb").left in (start + 1f)..(positions.last() - 1f))
            val reversed = sample("retarget", 560, { bounds("skin-thumb").left }) { style = "cover" }
            val approach = incoming + reversed.take(reversed.indexOf(reversed.min()) + 1)
            // The first leg is interrupted before easing out. Bound every step against the intended travel.
            assertTrue("Discontinuous interruption: $approach",
                approach.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) <= (positions.last() - start) * .35f })
            assertEquals(positions.last(), bounds("skin-thumb").left, 1f)

            key.performTouchInput { down(center) }
            // Clickable in a scroll parent waits for the platform tap timeout before emitting Press.
            clock.advanceTimeBy(android.view.ViewConfiguration.getTapTimeout().toLong(), ignoreFrameDuration = true)
            repeat(18) { clock.advanceTimeByFrame() }
            val pressed = bounds("song-key-Like")
            assertTrue("Inner key should compress $pressed vs $original", pressed.width < original.width)
            val released = sample("key", 480, {
                assertEquals(original, bounds("song-action-Like"))
                bounds("song-key-Like").width
            }) { key.performTouchInput { up() } }
            assertEquals(original.width, released.last(), 1f)
            assertEquals(listOf(TactileKind.Tap, TactileKind.Tap), taps)
            val scroll = compose.onNodeWithTag("song-actions-scroll")
            // A press converted to scrolling must release the key without activating it.
            key.performTouchInput { swipe(center, center.copy(y = center.y - 220.dp.toPx()), durationMillis = 90) }
            clock.advanceTimeBy(800)
            assertEquals(2, taps.size)
            val offset = scroll.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value()
            assertTrue(offset > 0f)
            val picker = sample("picker", 272, {
                compose.onAllNodesWithTag("artist-back").fetchSemanticsNodes().firstOrNull()?.positionOnScreen?.x
                    ?: bounds("page").let { it.left + it.width / 6 + with(compose.density) { 16.dp.toPx() } }
            }) { choosing = true }
            assertTrue(picker.first() - picker.last() > MotionAssertions.MIN_TRAVEL_PX)
            choosing = false
            clock.advanceTimeBy(320)
            assertEquals(offset, scroll.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value(), 1f)
            clock.autoAdvance = true
            key.performScrollTo()
            clock.autoAdvance = false
            motion = false
            style = "vinyl"
            clock.advanceTimeByFrame()
            assertEquals(start, bounds("skin-thumb").left, 1f)
            choosing = true
            clock.advanceTimeByFrame()
            compose.onNodeWithTag("song-actions-scroll").assertDoesNotExist()
            assertEquals(picker.last(), compose.onNodeWithTag("artist-back").fetchSemanticsNode().positionOnScreen.x, 1f)
            choosing = false
            clock.advanceTimeByFrame()
            compose.onNodeWithTag("artist-picker").assertDoesNotExist()
            val beforePress = bounds("song-action-Like")
            val still = stage.captureToImage().asAndroidBitmap()
            key.performTouchInput { down(center) }
            // Clickable in a scroll parent waits for the platform tap timeout before emitting Press.
            clock.advanceTimeBy(android.view.ViewConfiguration.getTapTimeout().toLong(), ignoreFrameDuration = true)
            clock.advanceTimeByFrame()
            assertEquals(beforePress, bounds("song-key-Like"))
            assertFalse("Static press must be visible", still.sameAs(stage.captureToImage().asAndroidBitmap()))
            key.performTouchInput { cancel() }
            clock.advanceTimeByFrame()
            assertEquals(2, taps.size)
            assertTrue("Cancelled press must clear in one frame", still.sameAs(stage.captureToImage().asAndroidBitmap()))
        } finally { clock.autoAdvance = true }
    }
}
