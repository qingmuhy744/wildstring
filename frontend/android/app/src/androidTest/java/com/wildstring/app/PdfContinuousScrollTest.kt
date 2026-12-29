package com.wildstring.app

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.lifecycleScope
import com.wildstring.app.ui.InkCodec
import com.wildstring.app.ui.PdfInkState
import com.wildstring.app.ui.PdfPageStrip
import com.wildstring.app.ui.PdfPageView
import com.wildstring.app.ui.PdfPens
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PdfContinuousScrollTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private class Reader(activity: MainActivity, animate: Boolean, continuous: Boolean = true) {
        val strip = PdfPageStrip(activity)
        val ink = List(2) { PdfInkState(activity.lifecycleScope, {}, InkCodec::pointCount) { it.version + 1 } }
        val pages = mutableListOf<PdfPageView>()
        val turns = mutableListOf<Int>()
        val settled = mutableListOf<Int>()
        var current = 0
            private set
        val scrollFactor = ViewConfiguration.get(activity).scaledVerticalScrollFactor
        private var time = SystemClock.uptimeMillis()
        private var downTime = time

        init {
            val pens = PdfPens(activity.getSharedPreferences("continuous-test", 0))
            pens.update(pens.gestures.copy(doubleTap = false))
            strip.enabledScroll = continuous
            strip.onPage = { current = it }
            strip.onSettled = { settled.add(current) }
            strip.update(0, if (continuous) setOf(0, 1) else setOf(0), create = { index ->
                val bitmap = Bitmap.createBitmap(400, if (index == 0) 600 else 800, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(if (index == 0) Color.WHITE else Color.YELLOW)
                PdfPageView(activity, bitmap, pens, {}, { turns.add(it) }, { turns.add(-1) }, {}, ink[index], false).also(pages::add)
            }) { _, child ->
                child.animate = animate
                child.show(emptyList(), true, 0, 0f, emptyList(), null)
            }
            activity.addContentView(strip, FrameLayout.LayoutParams(400, 400))
            val spec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            strip.measure(spec, spec)
            strip.layout(0, 0, 400, 400)
        }

        fun event(
            action: Int, y: Float, x: Float = 200f, source: Int = InputDevice.SOURCE_TOUCHSCREEN,
            button: Int = 0, scroll: Float = 0f,
        ): Boolean {
            time += 12
            if (action == MotionEvent.ACTION_DOWN) downTime = time
            val prop = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = when (source) {
                    InputDevice.SOURCE_STYLUS -> MotionEvent.TOOL_TYPE_STYLUS
                    InputDevice.SOURCE_MOUSE -> MotionEvent.TOOL_TYPE_MOUSE
                    else -> MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val pos = MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = .5f
                if (action == MotionEvent.ACTION_SCROLL) setAxisValue(MotionEvent.AXIS_VSCROLL, scroll / scrollFactor)
            }
            val ev = MotionEvent.obtain(downTime, time, action, 1, arrayOf(prop), arrayOf(pos), 0, button,
                1f, 1f, 0, 0, source, 0)
            val handled = when (action) {
                MotionEvent.ACTION_SCROLL, MotionEvent.ACTION_HOVER_MOVE -> strip.dispatchGenericMotionEvent(ev)
                else -> strip.dispatchTouchEvent(ev)
            }
            ev.recycle()
            return handled
        }

        fun wheel(pixels: Float, source: Int = InputDevice.SOURCE_MOUSE) {
            assertTrue(event(MotionEvent.ACTION_SCROLL, 360f, source = source, scroll = pixels))
        }

        fun click(button: Int, y: Float = 200f) {
            event(MotionEvent.ACTION_DOWN, y, source = InputDevice.SOURCE_MOUSE, button = button)
            event(MotionEvent.ACTION_UP, y, source = InputDevice.SOURCE_MOUSE)
        }

        fun drag(from: Float, to: Float) {
            event(MotionEvent.ACTION_DOWN, from)
            for (i in 1..6) event(MotionEvent.ACTION_MOVE, from + (to - from) * i / 6)
            event(MotionEvent.ACTION_UP, to)
        }
    }

    @Test fun fractionalPointerScrollCrossesAndReversesAtTheCentreAndStopsAtBothEnds() {
        compose.activityRule.scenario.onActivity { activity ->
            with(Reader(activity, animate = false)) {
                val first = pages[0].paper
                val next = pages[1].paper
                val gap = next.top - first.bottom
                wheel(-.5f, InputDevice.SOURCE_TOUCHPAD)
                assertEquals(-.5f, first.top, .01f)
                wheel(-309.5f)
                assertEquals(0, current)
                assertEquals(-310f, first.top, .01f)
                wheel(-180f, InputDevice.SOURCE_TOUCHPAD)
                assertEquals(1, current)
                assertEquals(gap, next.top - first.bottom, .01f)
                wheel(180f)
                assertEquals(0, current)
                assertEquals(-310f, first.top, .01f)
                wheel(-2000f)
                assertEquals(400f, next.bottom, .01f)
                wheel(2000f)
                assertEquals(0f, first.top, .01f)
                assertTrue(settled.isEmpty())
                assertTrue(turns.isEmpty())
                assertTrue(ink.all { it.strokes.isEmpty() })
            }
        }
    }

    @Test fun mouseClickBrowsesWithoutTargetingTheNeighbourOrPlacingAStickyWithRightClick() {
        compose.activityRule.scenario.onActivity { activity ->
            with(Reader(activity, animate = false)) {
                event(MotionEvent.ACTION_DOWN, 360f, source = InputDevice.SOURCE_MOUSE, button = MotionEvent.BUTTON_PRIMARY)
                event(MotionEvent.ACTION_MOVE, 60f, source = InputDevice.SOURCE_MOUSE, button = MotionEvent.BUTTON_PRIMARY)
                event(MotionEvent.ACTION_UP, 60f, source = InputDevice.SOURCE_MOUSE)
                assertEquals(-300f, pages[0].paper.top, .01f)
                wheel(-10f)
                val y = pages[1].paper.top + 32f
                event(MotionEvent.ACTION_HOVER_MOVE, y, source = InputDevice.SOURCE_MOUSE)
                click(MotionEvent.BUTTON_SECONDARY, y)
                assertEquals(0, current)
                click(MotionEvent.BUTTON_PRIMARY, y)
                assertEquals(0, current)
                assertEquals(listOf(0), turns)
                val pins = mutableListOf<Int>()
                pages.forEachIndexed { index, page ->
                    page.placeSticky = { _, _, _ -> pins.add(index) }
                }
                click(MotionEvent.BUTTON_SECONDARY, y)
                assertTrue(pins.isEmpty())
                assertEquals(0, current)
                click(MotionEvent.BUTTON_PRIMARY, y)
                assertEquals(listOf(1), pins)
                assertTrue(ink.all { it.strokes.isEmpty() })
            }
        }
    }

    @Test fun singlePageScrollPansBeforeItNavigatesAndDoesNotMoveUnderThePen() {
        compose.activityRule.scenario.onActivity { activity ->
            with(Reader(activity, animate = false, continuous = false)) {
                val paper = pages.single().paper
                wheel(-75f)
                assertEquals(-75f, paper.top, .01f)
                event(MotionEvent.ACTION_DOWN, 120f, source = InputDevice.SOURCE_STYLUS)
                event(MotionEvent.ACTION_SCROLL, 120f, source = InputDevice.SOURCE_MOUSE, scroll = -80f)
                assertEquals(-75f, paper.top, .01f)
                event(MotionEvent.ACTION_UP, 150f, source = InputDevice.SOURCE_STYLUS)
                assertEquals(1, ink[0].strokes.size)
                wheel(-300f)
                assertEquals(400f, paper.bottom, .01f)
                wheel(-scrollFactor / 2f, InputDevice.SOURCE_TOUCHPAD)
                assertTrue(turns.isEmpty())
                wheel(-scrollFactor / 2f, InputDevice.SOURCE_TOUCHPAD)
                wheel(300f)
                assertEquals(0f, paper.top, .01f)
                wheel(scrollFactor)
                assertEquals(listOf(1, -1), turns)
            }
        }
    }

    @Test fun reversingWithTheWheelInterruptsFlingAndSettlesOnlyAfterTheLastDelta() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        lateinit var reader: Reader
        compose.activityRule.scenario.onActivity { activity ->
            reader = Reader(activity, animate = true)
            with(reader) {
                drag(340f, 160f)
                wheel(30f)
                wheel(10f, InputDevice.SOURCE_TOUCHPAD)
                assertEquals(-140f, pages[0].paper.top, .01f)
                assertTrue(settled.isEmpty())
            }
        }
        compose.waitUntil(4000) { compose.runOnUiThread { reader.settled.isNotEmpty() } }
        compose.runOnUiThread {
            assertEquals(-140f, reader.pages[0].paper.top, .01f)
            assertEquals(listOf(0), reader.settled)
        }
    }

    @Test fun fitWidthDragRevealsBothSheetsAndPenEditsOnlyTheTouchedPage() {
        compose.activityRule.scenario.onActivity { activity ->
            with(Reader(activity, animate = false)) {
                val first = pages[0].paper
                val next = pages[1].paper
                val gap = next.top - first.bottom
                drag(360f, 50f)
                assertEquals(-310f, first.top, .5f)
                assertEquals(gap, next.top - first.bottom, .5f)
                val frame = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
                strip.draw(Canvas(frame))
                assertEquals(Color.WHITE, frame.getPixel(200, 250))
                assertEquals(Color.YELLOW, frame.getPixel(200, 375))
                assertEquals(listOf(0), settled)
                val y = next.top + 32f
                event(MotionEvent.ACTION_DOWN, y, source = InputDevice.SOURCE_STYLUS)
                event(MotionEvent.ACTION_MOVE, y, source = InputDevice.SOURCE_STYLUS, x = 245f)
                fun checkInkOnSecondPage() {
                    strip.draw(Canvas(frame))
                    assertTrue("The page frame must include the pen stroke",
                        (200..240).any { frame.getPixel(it, y.toInt()) != Color.YELLOW })
                }
                checkInkOnSecondPage()
                event(MotionEvent.ACTION_UP, y, source = InputDevice.SOURCE_STYLUS, x = 285f)
                checkInkOnSecondPage()
                assertTrue(ink[0].strokes.isEmpty())
                val samples = InkCodec.samples(ink[1].strokes.single(), 2f)
                assertEquals(.04f, samples.first().y, .003f)
                assertEquals(1, settled.last())
                repeat(3) { drag(360f, 50f) }
                assertEquals(400f, next.bottom, .5f)
                repeat(4) { drag(50f, 360f) }
                assertEquals(0, settled.last())
                assertEquals(0f, first.top, .5f)
                assertTrue(turns.isEmpty())
            }
        }
    }

    @Test fun flingMovesBothPagesTogetherAndTouchStopsWithoutTriggeringATap() {
        lateinit var reader: Reader
        val firstBottom = mutableListOf<Float>()
        val secondTop = mutableListOf<Float>()
        val stopped = mutableListOf<Float>()
        var movingAtTouch = false
        compose.activityRule.scenario.onActivity { reader = Reader(it, animate = true) }
        compose.waitForIdle()
        compose.runOnUiThread {
            with(reader) {
                drag(340f, 160f)
                if (!ValueAnimator.areAnimatorsEnabled()) {
                    assertEquals(-180f, pages[0].paper.top, .5f)
                    assertEquals(listOf(0), settled)
                }
                pages[0].onPaper = { firstBottom.add(it.bottom) }
                pages[1].onPaper = {
                    secondTop.add(it.top)
                    // Interrupt directly after the fifth moving frame. The test thread can
                    // be blocked in idle synchronization until after the entire fling.
                    if (secondTop.size == 5) strip.post {
                        movingAtTouch = settled.isEmpty()
                        event(MotionEvent.ACTION_DOWN, 150f)
                        stopped.add(pages[0].paper.top)
                        event(MotionEvent.ACTION_UP, 150f)
                        fun sample() {
                            stopped.add(pages[0].paper.top)
                            if (stopped.size < 5) strip.postOnAnimation { sample() }
                        }
                        strip.postOnAnimation { sample() }
                    }
                }
            }
        }
        if (!ValueAnimator.areAnimatorsEnabled()) return
        compose.waitUntil(4000) { compose.runOnUiThread { stopped.size >= 5 } }
        compose.runOnUiThread {
            assertTrue("Fling settled before touch: $firstBottom", movingAtTouch)
            assertTrue(stopped.first() < -180f)
            assertTrue("Stop must not tap: ${reader.turns}", reader.turns.isEmpty())
            assertEquals("Exactly one settlement", 1, reader.settled.size)
            val problems = MotionAssertions.movesTogether("PDF seam", firstBottom, secondTop) +
                MotionAssertions.staysPut("stopped page", stopped)
            assertTrue("$firstBottom $secondTop $stopped $problems", problems.isEmpty())
        }
    }
}
