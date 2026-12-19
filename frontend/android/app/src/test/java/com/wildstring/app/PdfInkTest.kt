package com.wildstring.app

import com.wildstring.app.data.PdfInk
import com.wildstring.app.data.PdfStroke
import com.wildstring.app.ui.PdfInkState
import com.wildstring.app.ui.markerHeight
import com.wildstring.app.ui.PdfGestures
import com.wildstring.app.ui.PageTurn
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PdfInkTest {
    private val stroke = PdfStroke("pen", listOf(listOf(.3f, .4f)))

    @Test fun flushBatchesEditsAndWaitsForTheLastRevisionBeforeTurning() = runBlocking {
        val calls = mutableListOf<PdfInk>()
        val first = CompletableDeferred<Unit>()
        val state = PdfInkState(this) {
            calls += it
            first.await()
            it.version + 1
        }
        state.edit(listOf(stroke))
        state.edit(listOf(stroke, stroke))
        state.flush()
        yield()
        state.undo()
        var turned = false
        state.flush { turned = true }
        assertFalse(turned)
        assertEquals(listOf(PdfInk(0, listOf(stroke, stroke))), calls)
        first.complete(Unit)
        yield()
        assertEquals(PdfInk(1, listOf(stroke)), calls.last())
        assertEquals(2, calls.size)
        assertTrue(turned)
        assertFalse(state.dirty)
    }

    @Test fun saveFailureKeepsInkAndCancelsNavigation() = runBlocking {
        var online = false
        val state = PdfInkState(this) {
            if (!online) throw IOException()
            it.version + 1
        }
        var turned = false
        state.edit(listOf(stroke))
        state.flush { turned = true }
        yield()
        assertTrue(state.dirty)
        assertEquals(listOf(stroke), state.strokes)
        assertEquals(R.string.pdf_unsaved, state.error)
        online = true
        state.retry()
        yield()
        assertFalse(state.dirty)
        assertFalse(turned)
    }

    @Test fun highlighterKeepsItsHeightOnScansAndAcrossColumns() {
        val lines = listOf(listOf(.1f, .3f, .4f, .34f), listOf(.6f, .3f, .9f, .34f))
        assertEquals(.31f, markerHeight(.1f, .4f, .31f, emptyList(), .8f), .0001f)
        assertEquals(.31f, markerHeight(.1f, .9f, .31f, lines, .8f), .0001f)
        assertEquals(.32f, markerHeight(.4f, .1f, .31f, lines, .8f), .0001f)
    }

    @Test fun gestureRangesKeepPanningAndCenterTapsOutOfPageTurns() {
        val both = PdfGestures()
        assertEquals(0, both.tap(.25f))
        assertEquals(-1, both.copy(edgePercent = 30).tap(.25f))
        assertNull(both.copy(turn = PageTurn.Swipe).tap(.9f))
        assertNull(both.swipe(-80f, 5f, canPan = true))
        assertNull(both.swipe(-80f, 90f, canPan = false))
        assertNull(both.swipe(-45f, 10f, canPan = false))
        assertEquals(1, both.copy(swipeDp = 40).swipe(-45f, 10f, canPan = false))
        assertNull(both.copy(turn = PageTurn.Tap).swipe(-80f, 5f, canPan = false))
        assertEquals(2f, both.snap(1.9f, 2f))
        assertEquals(2f, both.snap(2.1f, 2f))
        assertEquals(1f, both.snap(1.04f, 2f))
        assertNull(both.snap(2.11f, 2f))
        assertNull(both.copy(zoomPercent = 0).snap(1.01f, 2f))
    }
}
