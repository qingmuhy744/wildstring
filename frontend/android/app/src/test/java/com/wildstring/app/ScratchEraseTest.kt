package com.wildstring.app

import com.wildstring.app.ui.InkSample
import com.wildstring.app.ui.scratchEraseIndices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScratchEraseTest {
    private fun path(vararg points: Pair<Float, Float>) = points.map { InkSample(it.first, it.second) }

    private val scratch = path(.44f to .49f, .56f to .49f, .44f to .50f, .56f to .51f, .44f to .51f)
    private val vertical = path(.50f to .48f, .50f to .52f)

    @Test fun erasesCrossedHandwritingButKeepsMarkersLongLinesAndInkBetweenPasses() {
        val longLine = path(.445f to .49f, .555f to .49f)
        val gap = path(.49f to .50f, .51f to .50f)
        val dot = path(.52f to .49f)
        val tools = listOf("pen", "marker", "pen", "pen", "pen")
        val strokes = listOf(vertical, vertical, dot, longLine, gap)
        assertEquals(setOf(0, 2), scratchEraseIndices(tools, strokes, scratch, 1.4f))
        assertEquals(setOf(0, 2), scratchEraseIndices(tools, strokes, scratch.reversed(), 1.4f))
        assertNull(scratchEraseIndices(listOf("marker", "pen", "pen"), listOf(vertical, longLine, gap), scratch, 1.4f))
    }

    @Test fun measuresHorizontalAndVerticalTravelInTheSamePageUnits() {
        val widerTurns = path(.44f to .48f, .56f to .49f, .44f to .50f, .56f to .51f, .44f to .52f)
        assertEquals(setOf(0), scratchEraseIndices(listOf("pen"), listOf(vertical), widerTurns, 1f))
        assertNull(scratchEraseIndices(listOf("pen"), listOf(vertical), widerTurns, 2f))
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
        for ((name, mark) in marks) assertNull(name, scratchEraseIndices(listOf("pen"), listOf(vertical), mark, 1f))
    }
}
