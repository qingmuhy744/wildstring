package com.wildstring.app

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.wildstring.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PdfToolboxMotionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun resetsAreScopedAndCustomPensSurvive() {
        val store = compose.activity.getSharedPreferences("reset-test", 0)
        store.edit().clear().apply()
        val pens = PdfPens(store)
        assertFalse(pens.gestures.hover)
        pens.update(pens.gestures.copy(hover = true))
        assertTrue(PdfPens(store).gestures.hover)
        val custom = PdfBrush.create(Nib.Fountain).copy(name = "Personal", width = 6f, custom = true)
        pens.add(custom)
        pens.resetBrush()
        assertEquals(4f, pens.current.width)
        pens.undoReset!!()
        assertEquals(custom, pens.current)
        pens.resetBox()
        assertEquals(custom.copy(pinned = false), PdfPens(store).brushes.last())
        pens.undoReset!!()
        assertEquals(custom, pens.current)
        pens.update(pens.gestures.copy(edgePercent = 34))
        pens.x = .9f
        pens.resetReader()
        assertEquals(0f, pens.x)
        assertEquals(PdfGestures(), pens.gestures)
        pens.undoReset!!()
        assertEquals(34, PdfPens(store).gestures.edgePercent)
        assertTrue(PdfPens(store).gestures.hover)
        assertEquals(.9f, PdfPens(store).x)
        assertEquals(custom, PdfPens(store).current)
    }

    @Test fun foldingKeepsTheHandleAnchoredAndCanReverse() {
        val pens = PdfPens(compose.activity.getSharedPreferences("fixture-pens", 0))
        var animate by mutableStateOf(true)
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val scope = rememberCoroutineScope()
                val ink = remember { PdfInkState(scope, {}) { it.version + 1 } }
                CompositionLocalProvider(LocalWaveformMotion provides animate) { PdfToolbox(pens, ink) }
            }
        }
        compose.waitForIdle()
        val clock = compose.mainClock
        val handle = compose.onNodeWithTag("pdf-handle")
        val rail = compose.onNodeWithTag("pdf-tools")
        fun height() = rail.fetchSemanticsNode().boundsInRoot.height
        fun anchor() = handle.fetchSemanticsNode().boundsInRoot.center.y
        val full = height()
        clock.autoAdvance = false
        try {
            val heights = mutableListOf(full)
            val centers = mutableListOf(anchor())
            handle.performClick()
            repeat(32) {
                clock.advanceTimeByFrame()
                heights += height()
                centers += anchor()
            }
            val issues = MotionAssertions.continuousCurve("pen rail", heights) +
                MotionAssertions.staysPut("handle", centers) +
                MotionAssertions.staysPut("settled rail", heights.takeLast(6))
            assertTrue(issues.toString(), issues.isEmpty())
            val small = height()
            assertTrue(small < full)
            for (frames in listOf(4, 9)) {
                handle.performClick()
                repeat(frames) { clock.advanceTimeByFrame() }
                val mid = height()
                assertTrue(mid > small && mid < full)
                handle.performClick()
                clock.advanceTimeByFrame()
                assertTrue(kotlin.math.abs(height() - mid) < (full - small) * .35f)
                clock.advanceTimeBy(500)
                assertEquals(small, height(), 1f)
            }
            repeat(5) { handle.performClick(); clock.advanceTimeBy(80) }
            clock.advanceTimeBy(500)
            assertEquals(full, height(), 1f)
            compose.runOnIdle { animate = false }
            clock.advanceTimeByFrame()
            handle.performClick()
            clock.advanceTimeByFrame()
            assertEquals(small, height(), 1f)
        } finally { clock.autoAdvance = true }
    }
}
