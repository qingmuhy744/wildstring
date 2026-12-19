package com.wildstring.app

import com.wildstring.app.data.BookChapter
import com.wildstring.app.data.BookManifest
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.ui.BookDirectories
import com.wildstring.app.data.PdfInk
import com.wildstring.app.data.PdfStroke
import com.wildstring.app.ui.PdfInkState
import com.wildstring.app.ui.PdfTrace
import com.wildstring.app.ui.tidyStroke
import com.wildstring.app.ui.selectInk
import androidx.compose.ui.geometry.Offset
import com.wildstring.app.ui.cut
import com.wildstring.app.ui.PdfBrush
import com.wildstring.app.ui.Nib
import com.wildstring.app.ui.trimPdfCache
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

    @Test fun freeSelectionHitsCrossingLinesAndKeepsTheGroupOnPaper() {
        val line = PdfStroke("marker", listOf(listOf(.1f,.4f), listOf(.9f,.4f)))
        val outsideTriangle = stroke.copy(points = listOf(listOf(.72f,.7f)))
        val strokes = listOf(stroke, line, outsideTriangle)
        val triangle = listOf(Offset(.2f,.2f), Offset(.8f,.2f), Offset(.2f,.8f))
        val selected = checkNotNull(selectInk(strokes, triangle))
        assertEquals(setOf(0, 1), selected.indices)
        val moved = selected.translated(strokes, Offset(.6f, -.7f))
        assertEquals(.4f, moved[0].points.single()[0], .0001f)
        assertEquals(1f, moved[1].points.last()[0])
        assertEquals(0f, moved[1].points.last()[1])
        assertSame(outsideTriangle, moved[2])
        assertNull(selectInk(strokes, listOf(Offset.Zero, Offset.Zero, Offset.Zero)))
    }

    @Test fun reopeningContentsReusesAnEmptyOutlineAndValidatesNewEditions() = runBlocking {
        val recent = BookDirectories()
        val owner = RequestOwner("first")
        val selection = recent.select(owner, "a")
        val original = BookManifest(listOf(BookChapter(0, "First")), "original")
        selection.load { original }
        selection.bookmarks { emptyList() }
        assertSame(original, selection.load { error("already verified for this visit") })
        assertEquals(emptyList<BookChapter>(), selection.bookmarks { error("empty is a valid outline") })
        val again = recent.select(owner, "a")
        assertNotNull(again.outline)
        again.load { original.copy(sha256 = "new") }
        assertNull(again.outline)
        try {
            again.bookmarks { throw IOException() }
            fail("failed fetch must remain retryable")
        } catch (_: IOException) { assertNull(again.outline) }
        val chapters = again.bookmarks { assertEquals("new", it); original.chapters }
        assertSame(chapters, again.bookmarks { error("same document") })
        assertNull(recent.select(owner, "b").outline)
        assertNull(recent.select(RequestOwner("second"), "a").outline)
        recent.clear()
        assertNull(recent.select(owner, "a").outline)
    }

    @Test fun screenTapsOverlapAndStopAtBothEndsBeforeTurning() {
        val prefs = PdfGestures()
        assertEquals(-850f, prefs.screenTop(1, 0f, 2100f, 1000f))
        assertEquals(-1100f, prefs.screenTop(1, -850f, 2100f, 1000f))
        assertNull(prefs.screenTop(1, -1100f, 2100f, 1000f))
        assertEquals(-250f, prefs.screenTop(-1, -1100f, 2100f, 1000f))
        assertNull(prefs.screenTop(-1, 0f, 2100f, 1000f))
        assertNull(prefs.copy(screens = false).screenTop(1, 0f, 2100f, 1000f))
    }

    @Test fun shapeAssistKeepsAmbiguousWritingAndNormalizesHeldShapes() {
        fun shape(vararg points: Pair<Float, Float>) = tidyStroke(points.map { listOf(it.first, it.second) }, 1f)
        assertEquals(listOf(.8f, .2f), shape(.1f to .2f, .8f to .23f)?.last())
        assertEquals(5, shape(.1f to .2f, .8f to .2f, .8f to .6f, .1f to .6f, .1f to .2f)?.size)
        assertEquals(5, shape(.1f to .2f, .8f to .2f, .65f to .1f, .8f to .2f, .65f to .3f)?.size)
        assertNull(shape(.1f to .2f, .7f to .3f, .4f to .6f, .6f to .6f))
        val oval = List(17) { n ->
            val angle = Math.PI * n / 8
            listOf(.5f + .4f * kotlin.math.cos(angle).toFloat(), .5f + .2f * kotlin.math.sin(angle).toFloat())
        }
        assertEquals(65, tidyStroke(oval, 1f)?.size)
    }

    @Test fun texturedPensRetainValidWidthsOnSparseStylusEvents() {
        for (nib in listOf(Nib.Dashed, Nib.Pencil)) {
            val brush = PdfBrush.create(nib)
            val trace = PdfTrace(1.4f)
            trace.add(brush, 0f, 0f, .3f, false, 1000f)
            trace.add(brush, .7f, .4f, .3f, true, 1000f)
            assertEquals(trace.points.size, trace.widths.size)
            assertTrue(trace.widths.all { it in .1f..40f })
            assertTrue(trace.widths.min() < trace.widths.max())
            assertEquals(listOf(.7f, .4f), trace.points.last())
        }
    }

    @Test fun turnWaitsForDiskButNotForNetworkAndLaterEditsUseNextVersion() = runBlocking {
        val disk = CompletableDeferred<Unit>()
        val network = CompletableDeferred<Unit>()
        val calls = mutableListOf<PdfInk>()
        var pending: PdfInk? = null
        val state = PdfInkState(this, { disk.await(); pending = it }) {
            calls += it
            network.await()
            it.version + 1
        }
        state.edit(listOf(stroke))
        state.edit(listOf(stroke, stroke))
        var turned = false
        state.flush { turned = true }
        yield()
        assertFalse(turned)
        disk.complete(Unit)
        repeat(4) { yield() }
        assertTrue(turned)
        assertEquals(PdfInk(0, listOf(stroke, stroke)), pending)
        assertEquals(listOf(pending), calls)
        state.undo()
        network.complete(Unit)
        repeat(8) { yield() }
        assertEquals(listOf(PdfInk(0, listOf(stroke, stroke)), PdfInk(1, listOf(stroke))), calls)
        assertFalse(state.dirty)
        assertNull(pending)
    }

    @Test fun restoreUnsyncedPageAfterFailure() = runBlocking {
        var draft: PdfInk? = null
        val state = PdfInkState(this, { draft = it }) { throw IOException() }
        state.edit(listOf(stroke))
        state.flush()
        repeat(4) { yield() }
        assertTrue(state.dirty)
        assertEquals(R.string.pdf_pending, state.error)
        val resumed = PdfInkState(this, { draft = it }) { it.version + 1 }
        resumed.recover(checkNotNull(draft))
        repeat(4) { yield() }
        assertEquals(listOf(stroke), resumed.strokes)
        assertFalse(resumed.dirty)
        assertNull(draft)
    }

    @Test fun failedDiskWriteDoesNotAbandonEdits() = runBlocking {
        var turned = false
        val state = PdfInkState(this, { throw IOException() }) { error("not yet durable") }
        state.edit(listOf(stroke))
        state.flush { turned = true }
        yield()
        assertFalse(turned)
        assertTrue(state.dirty)
        assertEquals(R.string.pdf_draft_failed, state.error)
        state.discard()
    }

    @Test fun partialEraserCutsThroughLongSegmentsWithPressure() {
        val pen = PdfBrush.create(Nib.Fountain)
        val light = pen.pointWidth(.1f)
        val heavy = pen.pointWidth(.9f)
        assertTrue(pen.pressure && light < heavy)
        val original = PdfStroke("pen", listOf(listOf(0f,.5f),listOf(1f,.5f)), widths = listOf(light,heavy))
        val (left, right) = original.cut(50f,50f,10f,100f,100f)
        assertEquals(.4f, left.points.last()[0], .0001f)
        assertEquals(.6f, right.points.first()[0], .0001f)
        assertTrue(left.widths!!.last() < right.widths!!.first())
        assertEquals(left.points.size, left.widths!!.size)
        assertTrue(stroke.cut(30f,40f,2f,100f,100f).isEmpty())
    }

    @Test fun cacheEvictsOldOriginalsOnly() {
        val dir = java.nio.file.Files.createTempDirectory("pdf-cache").toFile()
        try {
            val old = dir.resolve("old.pdf").apply { writeBytes(ByteArray(600000)); setLastModified(1000) }
            val recent = dir.resolve("new.pdf").apply { writeBytes(ByteArray(600000)) }
            val draft = dir.resolve("ink.json").apply { writeText("pending") }
            trimPdfCache(dir, 1)
            assertFalse(old.exists())
            assertTrue(recent.exists())
            trimPdfCache(dir, 0)
            assertFalse(recent.exists())
            assertTrue(draft.exists())
        } finally { dir.deleteRecursively() }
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
