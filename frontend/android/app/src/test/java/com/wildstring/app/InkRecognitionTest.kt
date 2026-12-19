package com.wildstring.app

import androidx.compose.ui.geometry.Offset
import com.wildstring.app.data.InkPageSummary
import com.wildstring.app.data.PdfStroke
import com.wildstring.app.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class InkRecognitionTest {
    private val highlight = "marker" to listOf(InkSample(.1f, .1f), InkSample(.9f, .8f))
    private val dummyStroke = PdfStroke("marker", "highlighter", 0xFFB400, 16f, 0.05f, 0.42f, "dummy")

    @Test fun draftsOverrideTheRemoteIndexIncludingClearedPages() {
        val pages = notePages(
            listOf(InkPageSummary(2, 3, 5), InkPageSummary(4, 5, 2), InkPageSummary(6, 7, 1)),
            mapOf(0 to listOf(dummyStroke), 2 to emptyList(), 4 to listOf(dummyStroke)),
        )
        assertEquals(listOf(0, 4, 6), pages.map { it.page })
        assertEquals(listOf(null, null, 7), pages.map { it.version })
        assertEquals(listOf(1, 1, 1), pages.map { it.count })
    }

    @Test fun lensKeepsTheCorrectAspectEvenAtTheBottomCornerOfAWidePage() {
        val lens = WritingWindow(.25f)
        lens.viewport = 1.5f
        lens.center = Offset(1f, 1f)
        val box = lens.bounds
        assertEquals(1f, box.bottom, .0001f)
        assertEquals(1f, box.right, .0001f)
        assertEquals(lens.viewport, box.height * .25f / box.width, .0001f)
    }

    @Test fun highlightsAloneNeedNoModel() = runBlocking {
        InkRecognition().use {
            val (text, boxes) = it.recognizeSamples(listOf(highlight), 1.5f)
            assertEquals("", text)
            assertEquals(emptyList<List<Float>>(), boxes)
        }
    }

    @Test fun horizontalCharactersStayTogetherWithoutMergingDistantUnderlines() {
        val strokes = listOf(.1f, .11f, .12f, .17f).map { y ->
            val end = if (y == .17f) .9f else .24f
            "pen" to listOf(InkSample(.2f, y), InkSample(end, y))
        }
        assertEquals(listOf(3, 1), recognitionLines(strokes, 1.5f).map { it.strokes.size })
    }

    @Test fun linesReadFromTopButKeepWritingOrderAndPageProportions() {
        val lower = "pen" to listOf(InkSample(.1f, .24f, 0L), InkSample(.1f, .27f, 8L))
        val dot = "pen" to listOf(InkSample(.4f, .19f, 16L))
        val upper = "pen" to listOf(InkSample(.3f, .20f, 24L), InkSample(.3f, .23f, 32L))
        val crossbar = "pen" to listOf(InkSample(.2f, .26f, 40L), InkSample(.4f, .26f, 48L))
        val lines = recognitionLines(listOf(lower, dot, highlight, upper, crossbar), 1.5f)
        val points = lines.map { row -> row.strokes.map { it.pointsInGlobalCoordinates.first() } }
        assertEquals(listOf(listOf(.4f, .3f), listOf(.1f, .2f)), points.map { row -> row.map { it.x } })
        assertEquals(.30f, points.first().last().y, .0001f)
    }
}
