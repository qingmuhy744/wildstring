package com.wildstring.app

import com.wildstring.app.data.PdfStroke
import com.wildstring.app.ui.scratchErase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScratchEraseTest {
    private fun path(vararg points: Pair<Float, Float>) = points.map { listOf(it.first, it.second) }

    private val scratch = path(.44f to .49f, .56f to .49f, .44f to .50f, .56f to .51f, .44f to .51f)
    private val vertical = PdfStroke("pen", path(.50f to .48f, .50f to .52f))

    @Test fun erasesCrossedHandwritingButKeepsMarkersLongLinesAndInkBetweenPasses() {
        val marker = vertical.copy(tool = "marker")
        val longLine = PdfStroke("pen", path(.445f to .49f, .555f to .49f))
        val gap = PdfStroke("pen", path(.49f to .50f, .51f to .50f))
        val dot = PdfStroke("pen", path(.52f to .49f))
        val keep = listOf(marker, longLine, gap)
        val strokes = listOf(vertical, marker, dot, longLine, gap)
        assertEquals(keep, scratchErase(strokes, scratch, 1.4f))
        assertEquals(keep, scratchErase(strokes, scratch.reversed(), 1.4f))
        assertNull(scratchErase(keep, scratch, 1.4f))
    }

    @Test fun measuresHorizontalAndVerticalTravelInTheSamePageUnits() {
        val widerTurns = path(.44f to .48f, .56f to .49f, .44f to .50f, .56f to .51f, .44f to .52f)
        assertEquals(emptyList<PdfStroke>(), scratchErase(listOf(vertical), widerTurns, 1f))
        assertNull(scratchErase(listOf(vertical), widerTurns, 2f))
    }

    @Test fun ordinaryMarksAcrossExistingInkStayFreehand() {
        val marks = mapOf(
            "line" to path(.44f to .50f, .47f to .50f, .50f to .50f, .53f to .50f, .56f to .50f),
            "jitter" to path(.44f to .50f, .50f to .50f, .49f to .50f, .51f to .50f, .50f to .50f, .56f to .50f),
            "wave" to path(.44f to .49f, .47f to .51f, .50f to .49f, .53f to .51f, .56f to .49f),
            "loop" to path(.45f to .50f, .50f to .48f, .55f to .50f, .50f to .52f, .45f to .50f),
            "arrow" to path(.44f to .50f, .56f to .50f, .53f to .49f, .56f to .50f, .53f to .51f),
            "handwriting" to path(.48f to .48f, .52f to .48f, .48f to .50f, .52f to .50f, .48f to .52f),
            "small hook" to path(.49f to .50f, .51f to .50f, .49f to .50f, .51f to .50f, .49f to .50f),
            "three passes" to scratch.dropLast(1),
        )
        for ((name, mark) in marks) assertNull(name, scratchErase(listOf(vertical), mark, 1f))
    }
}
