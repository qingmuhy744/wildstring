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

    @Test fun googleInkStorageRoundTripsCoordinatesAndPressure() {
        val original = listOf(
            InkSample(0.25f, 0.30f, 0L, 0.25f),
            InkSample(0.45f, 0.50f, 16L, 0.85f),
            InkSample(0.70f, 0.65f, 32L, 0.50f),
        )
        val stroke = InkCodec.strokeFromSamples("pen", "pressure_pen", 0x2455AB, 3.0f, 1.0f, original, 1.4f)
        val decoded = InkCodec.samples(stroke, 1.4f)
        assertEquals(3, decoded.size)
        original.zip(decoded).forEach { (expected, actual) ->
            assertEquals(expected.x, actual.x, 0.002f)
            assertEquals(expected.y, actual.y, 0.002f)
            assertEquals(expected.pressure, actual.pressure, 0.01f)
        }
    }

    @Test fun handwritingIndexPreservesManualOverrideAndRejectsStaleVersion() = kotlinx.coroutines.runBlocking {
        val directory = java.io.File(compose.activity.noBackupFilesDir, "sample-index-test")
        directory.deleteRecursively()
        try {
            val index = NoteIndex(directory)
            index.putRecognized(1, 3, "zh-Hans", "赵阳初稿", listOf(listOf(0.1f, 0.2f, 0.4f, 0.25f)))
            index.putManual(1, 3, "zh-Hans", "赵阳在水一方")
            // Re-recognition at same or newer version must not overwrite manual correction.
            index.putRecognized(1, 4, "zh-Hans", "新识别文本", null)
            val saved = checkNotNull(index.readPageSync(1))
            assertEquals("新识别文本", saved.recognizedText)
            assertEquals("赵阳在水一方", saved.manualText)
            assertEquals("赵阳在水一方", saved.effectiveText)
            // Stale version update is ignored.
            index.putRecognized(1, 2, "zh-Hans", "旧版本", null)
            assertEquals(4, checkNotNull(index.readPageSync(1)).inkVersion)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun dragCropsInkWithoutThePageBackground() {
        val stroke = InkCodec.strokeFromSamples(
            "pen", "marker", 0x2455AB, 4f, 1f,
            listOf(InkSample(.2f, .2f, 0L), InkSample(.3f, .3f, 16L)),
            2f,
        )
        val crop = inkBitmap(listOf(stroke), 2f, 320)
        assertTrue(crop.height > crop.width * 1.5f)
        assertEquals(0, Color.alpha(crop.getPixel(3, crop.height - 4)))
        assertEquals(255, Color.alpha(crop.getPixel(crop.width / 2, crop.height / 2)))
    }

    @Test fun unifiedJetInkHandoffScratchEraseAndZoomStayContinuous() {
        compose.activityRule.scenario.onActivity { activity ->
            val store = activity.getSharedPreferences("frame-pens", 0)
            store.edit().clear().apply()
            val pens = PdfPens(store)
            val ink = PdfInkState(activity.lifecycleScope, {}, InkCodec::pointCount) { it.version + 1 }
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
            event(MotionEvent.ACTION_UP, 380f, 200f)
            assertEquals(1, ink.strokes.size)
            assertEquals("highlighter", ink.strokes.first().family)
            event(MotionEvent.ACTION_DOWN, 230f, 210f)
            event(MotionEvent.ACTION_CANCEL, 380f, 210f)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                event(MotionEvent.ACTION_DOWN, 230f, 220f)
                event(MotionEvent.ACTION_UP, 380f, 220f, flags = MotionEvent.FLAG_CANCELED)
            }
            assertEquals(1, ink.strokes.size)
            pens.choose(0)
            pens.update(pens.gestures.copy(scratch = true))
            event(MotionEvent.ACTION_DOWN, 300f, 193f)
            event(MotionEvent.ACTION_UP, 300f, 207f)
            val before = ink.strokes
            event(MotionEvent.ACTION_DOWN, 274f, 199f)
            event(MotionEvent.ACTION_MOVE, 326f, 199f)
            event(MotionEvent.ACTION_MOVE, 274f, 201f)
            event(MotionEvent.ACTION_MOVE, 326f, 198f)
            event(MotionEvent.ACTION_UP, 274f, 201f)
            assertEquals("Scribble removes only the short pen stroke", before.take(1), ink.strokes)
            ink.undo()
            assertEquals(before, ink.strokes)
            ink.undo()
            page.show(ink.strokes, true, 0, 1f, emptyList(), null)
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

    @Test fun realStylusNegativeOrientationVaryingTiltAndDuplicatePointsDoNotCrash() {
        compose.activityRule.scenario.onActivity { activity ->
            val store = activity.getSharedPreferences("stylus-edge-pens", 0)
            store.edit().clear().apply()
            val pens = PdfPens(store)
            val ink = PdfInkState(activity.lifecycleScope, {}, InkCodec::pointCount) { it.version + 1 }
            val source = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            val page = PdfPageView(activity, source, pens, {}, {}, {}, {}, ink, false)
            val host = FrameLayout(activity)
            host.addView(page)
            activity.addContentView(host, FrameLayout.LayoutParams(600, 400))
            page.layout(0, 0, 600, 400)
            page.show(ink.strokes, true, 0, 1f, emptyList(), null)

            var down = SystemClock.uptimeMillis()
            fun stylusEvent(action: Int, time: Long, x: Float, y: Float, tilt: Float, orientation: Float, pressure: Float = 0.5f) {
                val prop = MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_STYLUS
                }
                val coords = MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    this.pressure = pressure
                    setAxisValue(MotionEvent.AXIS_TILT, tilt)
                    setAxisValue(MotionEvent.AXIS_ORIENTATION, orientation)
                }
                val e = MotionEvent.obtain(down, time, action, 1, arrayOf(prop), arrayOf(coords), 0, 0, 1f, 1f,
                    0, 0, InputDevice.SOURCE_STYLUS, 0)
                page.onTouchEvent(e)
                e.recycle()
            }

            // Stroke 1: starts tilted with negative orientation, drops tilt to 0f, exceeds pi/2, ends on duplicate point+time.
            stylusEvent(MotionEvent.ACTION_DOWN, down, 220f, 150f, tilt = 0.4f, orientation = -1.2f)
            stylusEvent(MotionEvent.ACTION_MOVE, down + 8L, 260f, 160f, tilt = 0f, orientation = (-Math.PI).toFloat())
            stylusEvent(MotionEvent.ACTION_MOVE, down + 8L, 260f, 160f, tilt = 0f, orientation = (-Math.PI).toFloat())
            stylusEvent(MotionEvent.ACTION_MOVE, down + 16L, 320f, 175f, tilt = 1.8f, orientation = 0f)
            stylusEvent(MotionEvent.ACTION_MOVE, down + 24L, 360f, 185f, tilt = 0.2f, orientation = 2.5f)
            stylusEvent(MotionEvent.ACTION_UP, down + 24L, 360f, 185f, tilt = 0.2f, orientation = 2.5f)

            // Stroke 2: starts with tilt == 0f, then rises to 0.5f with negative orientation.
            down += 100L
            stylusEvent(MotionEvent.ACTION_DOWN, down, 220f, 220f, tilt = 0f, orientation = 0f)
            stylusEvent(MotionEvent.ACTION_MOVE, down + 10L, 280f, 230f, tilt = 0.5f, orientation = -2.1f)
            stylusEvent(MotionEvent.ACTION_UP, down + 10L, 280f, 230f, tilt = 0.5f, orientation = -2.1f)

            assertEquals(2, ink.strokes.size)
            ink.strokes.forEach { stroke ->
                val decoded = InkCodec.samples(stroke, 1.5f)
                assertTrue(decoded.size >= 2)
                assertTrue(decoded.all { it.x.isFinite() && it.y.isFinite() && it.pressure.isFinite() })
            }
            host.removeView(page)
        }
    }
}
