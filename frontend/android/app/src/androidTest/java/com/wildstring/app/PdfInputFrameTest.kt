package com.wildstring.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.widget.FrameLayout
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.lifecycleScope
import com.wildstring.app.data.PdfInkNote
import com.wildstring.app.ui.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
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
            val notes = mutableMapOf(1 to saved)
            val remote = PdfInkNote(1, "zh-Hans", 3, "旧识别", manualText = "云端校正", effectiveText = "云端校正")
            notes.mergeRemoteNotes(listOf(remote))
            assertEquals(saved, notes[1])
            notes.mergeRemoteNotes(listOf(remote.copy(inkVersion = 4)))
            assertEquals("云端校正", notes[1]?.effectiveText)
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

    @Test fun stickyWaitsForFingerIntentButStartsStylusInkImmediately() {
        compose.activityRule.scenario.onActivity { activity ->
            var saved = 0
            val pad = StickyInkView(activity, StickyViewport()) { saved = it.size; true }
            activity.addContentView(pad, FrameLayout.LayoutParams(600, 300))
            pad.layout(0, 0, 600, 300)
            val frame = Bitmap.createBitmap(600, 300, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(frame)
            fun tap(tool: Int, x: Int) {
                pad.draw(canvas)
                val blank = frame.getPixel(x, 100)
                val down = SystemClock.uptimeMillis()
                val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = tool }
                val point = MotionEvent.PointerCoords().apply { this.x = x.toFloat(); y = 100f; pressure = .5f }
                val stylus = tool == MotionEvent.TOOL_TYPE_STYLUS
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val e = MotionEvent.obtain(down, if (action == MotionEvent.ACTION_DOWN) down else down + 10L, action, 1, arrayOf(pointer), arrayOf(point),
                        0, 0, 1f, 1f, 0, 0, if (stylus) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, 0)
                    pad.onTouchEvent(e)
                    e.recycle()
                    pad.draw(canvas)
                    assertEquals(stylus || action == MotionEvent.ACTION_UP, frame.getPixel(x, 100) != blank)
                }
            }
            tap(MotionEvent.TOOL_TYPE_FINGER, 100)
            assertEquals(1, saved)
            tap(MotionEvent.TOOL_TYPE_STYLUS, 200)
            assertEquals(2, saved)
            frame.recycle()
        }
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
            val forward = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)
            page.dispatchKeyEvent(forward)
            assertTrue(turns.isEmpty())
            page.pageKeysEnabled = true
            page.dispatchKeyEvent(forward)
            page.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals(listOf(1, -1), turns)
            turns.clear()
            event(MotionEvent.ACTION_DOWN, 220f, 200f)
            page.dispatchKeyEvent(forward)
            assertTrue("Never navigate in the middle of a pen stroke", turns.isEmpty())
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

    @Test fun committedJetInkOutlinesPreserveLoopsZoomAndHighlighterOverlap() {
        val aspect = 1.4f
        val loopSamples = buildList {
            var t = 0L
            fun addLine(x0: Float, y0: Float, x1: Float, y1: Float, steps: Int) {
                for (i in 0 until steps) {
                    val f = i.toFloat() / steps
                    add(InkSample(x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, t, 0.5f))
                    t += 8L
                }
            }
            addLine(0.15f, 0.20f, 0.35f, 0.20f, 10)
            addLine(0.35f, 0.20f, 0.35f, 0.40f, 10)
            addLine(0.35f, 0.40f, 0.15f, 0.40f, 10)
            addLine(0.15f, 0.40f, 0.15f, 0.20f, 10)
            add(InkSample(0.15f, 0.20f, t, 0.5f))
        }
        val markerLoop = InkCodec.strokeFromSamples(
            "pen", "marker", 0x2455AB, 4f, 1.0f, loopSamples, aspect,
        )
        val pressureCurve = InkCodec.strokeFromSamples(
            "pen", "pressure_pen", 0x1E2329, 5f, 1.0f,
            (0..24).map { i ->
                val f = i / 24f
                val p = when {
                    f < 0.5f -> 0.2f + (f * 2f) * 0.7f
                    else -> 0.9f - ((f - 0.5f) * 2f) * 0.65f
                }
                InkSample(0.45f + f * 0.40f, 0.22f + kotlin.math.sin(f * Math.PI).toFloat() * 0.14f, i * 10L, p)
            },
            aspect,
        )
        // Self-overlapping cross stroke centered at (0.50, 0.60) to verify SelfOverlap.DISCARD avoids double-darkening.
        val crossSamples = buildList {
            var t = 0L
            for (i in 0..10) {
                val f = i / 10f
                add(InkSample(0.35f + f * 0.30f, 0.60f, t, 0.5f))
                t += 8L
            }
            for (i in 1..10) {
                val f = i / 10f
                add(InkSample(0.65f - f * 0.15f, 0.60f - f * 0.12f, t, 0.5f))
                t += 8L
            }
            for (i in 1..20) {
                val f = i / 20f
                add(InkSample(0.50f, 0.48f + f * 0.24f, t, 0.5f))
                t += 8L
            }
        }
        val highlighterCross = InkCodec.strokeFromSamples(
            "marker", "highlighter", 0xE5B53B, 16f, 0.35f, crossSamples, aspect,
        )
        val dashedLine = InkCodec.strokeFromSamples(
            "pen", "dashed_line", 0xBC5438, 4f, 1.0f,
            (0..35).map { i -> InkSample(0.15f + (i / 35f) * 0.70f, 0.85f, i * 8L, 0.5f) },
            aspect,
        )
        val strokes = listOf(markerLoop, pressureCurve, highlighterCross, dashedLine)

        strokes.forEach { s ->
            val cached = extractJetStrokePaths(InkCodec.toJetStroke(s))
            assertTrue("Expected outline paths for ${s.family}", cached.paths.isNotEmpty())
            cached.paths.forEach { path ->
                assertEquals(Path.FillType.WINDING, path.fillType)
            }
        }

        fun assertPixelInvariants(bmp: Bitmap, pageLeft: Float, pageTop: Float, pageW: Float, pageH: Float, label: String) {
            fun px(nx: Float, ny: Float): Int {
                val x = (pageLeft + nx * pageW).toInt().coerceIn(0, bmp.width - 1)
                val y = (pageTop + ny * pageH).toInt().coerceIn(0, bmp.height - 1)
                return bmp.getPixel(x, y)
            }
            fun isWhite(c: Int): Boolean =
                Color.red(c) > 250 && Color.green(c) > 250 && Color.blue(c) > 250

            assertTrue("$label: closed loop center must stay white", isWhite(px(0.25f, 0.30f)))
            assertFalse("$label: loop top edge must be inked", isWhite(px(0.25f, 0.20f)))
            assertFalse("$label: loop bottom edge must be inked", isWhite(px(0.25f, 0.40f)))
            assertFalse("$label: loop left edge must be inked", isWhite(px(0.15f, 0.30f)))
            assertFalse("$label: loop right edge must be inked", isWhite(px(0.35f, 0.30f)))
            assertTrue("$label: above loop bounds must stay white", isWhite(px(0.25f, 0.14f)))
            assertTrue("$label: below loop bounds must stay white", isWhite(px(0.25f, 0.46f)))

            val singlePass = px(0.41f, 0.60f)
            val overlap = px(0.50f, 0.60f)
            assertFalse("$label: highlighter single-pass must be inked", isWhite(singlePass))
            assertTrue(
                "$label: highlighter self-overlap darkened single=${Integer.toHexString(singlePass)} overlap=${Integer.toHexString(overlap)}",
                abs(Color.red(singlePass) - Color.red(overlap)) <= 4 &&
                    abs(Color.green(singlePass) - Color.green(overlap)) <= 4 &&
                    abs(Color.blue(singlePass) - Color.blue(overlap)) <= 4,
            )

            val dashSamples = (0..120).map { i -> px(0.16f + (i / 120f) * 0.68f, 0.85f) }
            assertTrue("$label: dashed line must have inked pixels", dashSamples.any { !isWhite(it) })
            assertTrue("$label: dashed line must have gap pixels", dashSamples.any { isWhite(it) })
        }

        // Software bitmap verification at 1.0x and 3.74x zoom.
        val source = Bitmap.createBitmap(400, 560, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val viewW = 600
        val viewH = 840
        val swBitmap = Bitmap.createBitmap(viewW, viewH, Bitmap.Config.ARGB_8888)
        val swCanvas = Canvas(swBitmap)
        var attachedHost: FrameLayout? = null
        var attachedPage: PdfPageView? = null
        compose.activityRule.scenario.onActivity { activity ->
            val store = activity.getSharedPreferences("outline-render-pens", 0)
            store.edit().clear().apply()
            val pens = PdfPens(store)
            val ink = PdfInkState(activity.lifecycleScope, {}, InkCodec::pointCount) { it.version + 1 }
            ink.edit(strokes)
            val page = PdfPageView(activity, source, pens, {}, {}, {}, {}, ink, false)
            val host = FrameLayout(activity)
            host.addView(page)
            activity.setContentView(host)
            page.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(viewW, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(viewH, android.view.View.MeasureSpec.EXACTLY),
            )
            page.layout(0, 0, viewW, viewH)
            page.show(strokes, true, 0, 1f, emptyList(), null)
            swBitmap.eraseColor(Color.WHITE)
            page.draw(swCanvas)
            assertPixelInvariants(swBitmap, 0f, 0f, viewW.toFloat(), viewH.toFloat(), "sw-1x")

            // Zoomed to 3.74x (matching 277% phone zoom) centered at page origin (0, 0).
            page.show(strokes, true, 1, 3.74f, emptyList(), null)
            // Verify zoomed marker loop using direct draw helper on cropped region covering x in 0.10..0.40, y in 0.12..0.48.
            val zoomBmp = Bitmap.createBitmap(viewW, viewH, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            val zoomCanvas = Canvas(zoomBmp)
            val zoomW = viewW * 3.74f
            val zoomH = viewH * 3.74f
            val zoomMatrix = android.graphics.Matrix().apply {
                setScale(zoomW / INK_STROKE_SPACE, zoomW / INK_STROKE_SPACE)
                postTranslate(-0.10f * zoomW, -0.12f * zoomH)
            }
            val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
            }
            val scratch = Path()
            drawJetStrokePaths(zoomCanvas, extractJetStrokePaths(InkCodec.toJetStroke(markerLoop)), zoomMatrix, fillPaint, scratch)
            fun zpx(nx: Float, ny: Float): Int = zoomBmp.getPixel(
                ((nx - 0.10f) * zoomW).toInt().coerceIn(0, zoomBmp.width - 1),
                ((ny - 0.12f) * zoomH).toInt().coerceIn(0, zoomBmp.height - 1),
            )
            fun zWhite(c: Int) = Color.red(c) > 250 && Color.green(c) > 250 && Color.blue(c) > 250
            assertTrue("zoom-3.74x: loop center must stay white", zWhite(zpx(0.25f, 0.30f)))
            assertFalse("zoom-3.74x: loop right edge must be inked", zWhite(zpx(0.35f, 0.30f)))
            assertTrue("zoom-3.74x: above loop bounds must stay white", zWhite(zpx(0.25f, 0.14f)))
            assertTrue("zoom-3.74x: below loop bounds must stay white", zWhite(zpx(0.25f, 0.46f)))

            // Reset to 1.0x for hardware-accelerated PixelCopy verification.
            page.show(strokes, true, 2, 1f, emptyList(), null)
            page.invalidate()
            attachedHost = host
            attachedPage = page
        }
        compose.waitForIdle()
        val loc = IntArray(2)
        val dims = IntArray(2)
        var copyTarget: Bitmap? = null
        var copyWindow: android.view.Window? = null
        compose.activityRule.scenario.onActivity { activity ->
            val page = checkNotNull(attachedPage)
            page.getLocationInWindow(loc)
            dims[0] = page.width
            dims[1] = page.height
            copyTarget = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
            copyWindow = activity.window
        }
        val hwImage = checkNotNull(copyTarget)
        val latch = CountDownLatch(1)
        var copyResult = PixelCopy.ERROR_UNKNOWN
        val rect = android.graphics.Rect(loc[0], loc[1], loc[0] + dims[0], loc[1] + dims[1])
        PixelCopy.request(checkNotNull(copyWindow), rect, hwImage, { result ->
            copyResult = result
            latch.countDown()
        }, Handler(Looper.getMainLooper()))
        assertTrue("PixelCopy timed out", latch.await(5, TimeUnit.SECONDS))
        assertEquals("PixelCopy failed", PixelCopy.SUCCESS, copyResult)
        compose.activityRule.scenario.onActivity {
            val page = checkNotNull(attachedPage)
            val pageW = page.width.toFloat()
            val pageH = page.height.toFloat()
            val fitScale = minOf(pageW / source.width, pageH / source.height)
            val drawnW = source.width * fitScale
            val drawnH = source.height * fitScale
            val left = (pageW - drawnW) / 2f
            val top = (pageH - drawnH) / 2f
            assertPixelInvariants(hwImage, left, top, drawnW, drawnH, "hw-1x")
            attachedHost?.removeView(page)
        }
    }
}
