package com.wildstring.app

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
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

    private class Reader(activity: MainActivity, animate: Boolean) {
        val strip = PdfPageStrip(activity)
        val ink = List(2) { PdfInkState(activity.lifecycleScope, {}, InkCodec::pointCount) { it.version + 1 } }
        val pages = mutableListOf<PdfPageView>()
        val turns = mutableListOf<Int>()
        val settled = mutableListOf<Int>()
        private var current = 0
        private var time = SystemClock.uptimeMillis()
        private var downTime = time

        init {
            val pens = PdfPens(activity.getSharedPreferences("continuous-test", 0))
            pens.update(pens.gestures.copy(doubleTap = false))
            strip.enabledScroll = true
            strip.onPage = { current = it }
            strip.onSettled = { settled.add(current) }
            strip.update(0, setOf(0, 1), create = { index ->
                val bitmap = Bitmap.createBitmap(400, if (index == 0) 600 else 800, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(if (index == 0) Color.WHITE else Color.YELLOW)
                PdfPageView(activity, bitmap, pens, {}, { turns.add(it) }, {}, {}, ink[index], false).also(pages::add)
            }) { _, child ->
                child.animate = animate
                child.show(emptyList(), true, 0, 0f, emptyList(), null)
            }
            activity.addContentView(strip, FrameLayout.LayoutParams(400, 400))
            val spec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            strip.measure(spec, spec)
            strip.layout(0, 0, 400, 400)
        }

        fun event(action: Int, y: Float, pen: Boolean = false, x: Float = 200f) {
            time += 12
            if (action == MotionEvent.ACTION_DOWN) downTime = time
            val prop = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = if (pen) MotionEvent.TOOL_TYPE_STYLUS else MotionEvent.TOOL_TYPE_FINGER
            }
            val pos = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = .5f }
            val ev = MotionEvent.obtain(downTime, time, action, 1, arrayOf(prop), arrayOf(pos), 0, 0,
                1f, 1f, 0, 0, if (pen) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, 0)
            strip.dispatchTouchEvent(ev)
            ev.recycle()
        }

        fun drag(from: Float, to: Float) {
            event(MotionEvent.ACTION_DOWN, from)
            for (i in 1..6) event(MotionEvent.ACTION_MOVE, from + (to - from) * i / 6)
            event(MotionEvent.ACTION_UP, to)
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
                event(MotionEvent.ACTION_DOWN, y, pen = true)
                event(MotionEvent.ACTION_MOVE, y, pen = true, x = 245f)
                event(MotionEvent.ACTION_UP, y, pen = true, x = 285f)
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
