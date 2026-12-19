package com.wildstring.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.lifecycleScope
import com.wildstring.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PdfInputFrameTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun inkHandoffAndZoomStayContinuousWithoutWaitingForComposition() {
        compose.activityRule.scenario.onActivity { activity ->
            val store = activity.getSharedPreferences("frame-pens", 0)
            store.edit().clear().apply()
            val pens = PdfPens(store)
            val ink = PdfInkState(activity.lifecycleScope, {}) { it.version + 1 }
            val source = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            val frame = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(frame)
            val turns = mutableListOf<Int>()
            val page = PdfPageView(activity, source, pens, {}, { turns.add(it) }, { turns.add(-1) }, {}, ink, false)
            val host = FrameLayout(activity)
            host.addView(page)
            activity.addContentView(host, FrameLayout.LayoutParams(600, 400))
            page.layout(0, 0, 600, 400)
            page.show(ink.strokes, true, 0, 1f, emptyList(), null)
            fun render() {
                frame.eraseColor(Color.TRANSPARENT)
                page.draw(canvas)
            }
            var now = SystemClock.uptimeMillis()
            var down = now
            fun event(action: Int, x: Float, y: Float, finger: Boolean = false, flags: Int = 0) {
                now += 10
                if (action == MotionEvent.ACTION_DOWN) down = now
                val prop = MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = if (finger) MotionEvent.TOOL_TYPE_FINGER else MotionEvent.TOOL_TYPE_STYLUS
                }
                val coords = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = .5f }
                val e = MotionEvent.obtain(down, now, action, 1, arrayOf(prop), arrayOf(coords), 0, 0, 1f, 1f,
                    0, 0, if (finger) InputDevice.SOURCE_TOUCHSCREEN else InputDevice.SOURCE_STYLUS, flags)
                page.onTouchEvent(e)
                e.recycle()
            }
            pens.choose(pens.brushes.indexOfFirst { it.nib == Nib.Marker })
            event(MotionEvent.ACTION_DOWN, 220f, 200f)
            event(MotionEvent.ACTION_MOVE, 380f, 200f)
            render()
            val live = frame.getPixel(300, 200)
            assertNotEquals(Color.WHITE, live)
            event(MotionEvent.ACTION_UP, 380f, 200f)
            render()
            assertEquals("No blank or double-opacity frame on lift", live, frame.getPixel(300, 200))
            event(MotionEvent.ACTION_DOWN, 230f, 210f)
            event(MotionEvent.ACTION_CANCEL, 380f, 210f)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                event(MotionEvent.ACTION_DOWN, 230f, 220f)
                event(MotionEvent.ACTION_UP, 380f, 220f, flags = MotionEvent.FLAG_CANCELED)
            }
            assertEquals(1, ink.strokes.size)
            fun doubleTap() {
                now += 500
                repeat(2) {
                    event(MotionEvent.ACTION_DOWN, 300f, 190f, finger = true)
                    event(MotionEvent.ACTION_UP, 300f, 190f, finger = true)
                }
            }
            fun left(): Float {
                render()
                return (0 until 600).first { frame.getPixel(it, 80) != Color.TRANSPARENT }.toFloat()
            }
            val initial = left()
            doubleTap()
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                val animator = checkNotNull(page.motion)
                val edges = (0..14).map {
                    animator.currentPlayTime = (it * 16L).coerceAtMost(200L)
                    left()
                }
                animator.end()
                assertTrue(edges.first() - edges.last() > 100f)
                val problems = MotionAssertions.continuousCurve("page", edges) +
                    MotionAssertions.staysPut("settled page", edges.takeLast(2) + left())
                assertTrue("$edges $problems", problems.isEmpty())
            }
            assertEquals(0f, left())
            page.animate = false
            doubleTap()
            assertEquals(initial, left())
            assertTrue(turns.isEmpty())
            // At width the page is 900px high in this 400px viewport.
            pens.update(pens.gestures.copy(doubleTap = false))
            page.show(ink.strokes, true, 1, 0f, emptyList(), null)
            fun edge(x: Float) {
                event(MotionEvent.ACTION_DOWN, x, 110f, finger = true)
                event(MotionEvent.ACTION_UP, x, 110f, finger = true)
            }
            edge(580f)
            render()
            assertNotEquals(Color.WHITE, frame.getPixel(300, 110))
            edge(580f)
            assertTrue(turns.isEmpty())
            edge(580f)
            assertEquals(listOf(1), turns)
            edge(20f)
            edge(20f)
            assertEquals(listOf(1), turns)
            edge(20f)
            assertEquals(listOf(1, -1), turns)
            host.removeView(page)
        }
    }
}
