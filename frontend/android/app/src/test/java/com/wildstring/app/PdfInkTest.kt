package com.wildstring.app

import androidx.compose.ui.geometry.Offset
import com.wildstring.app.data.BookChapter
import com.wildstring.app.data.BookManifest
import com.wildstring.app.data.PdfInk
import com.wildstring.app.data.PdfStroke
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.ui.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PdfInkTest {
    private val stroke = PdfStroke("pen", "marker", 0x2455AB, 2.5f, 0.05f, 1f, "stub-1")

    @Test fun freeSelectionHitsCrossingLinesAndKeepsTheGroupOnPaper() {
        val dot = listOf(InkSample(.3f, .4f))
        val line = listOf(InkSample(.1f, .4f), InkSample(.9f, .4f))
        val outside = listOf(InkSample(.72f, .7f))
        val groups = listOf(dot, line, outside)
        val triangle = listOf(Offset(.2f, .2f), Offset(.8f, .2f), Offset(.2f, .8f))
        val selected = checkNotNull(selectInk(groups, triangle))
        assertEquals(setOf(0, 1), selected.indices)
        val moved = selected.translateSamples(groups, Offset(.6f, -.7f))
        assertEquals(.4f, moved.getValue(0).single().x, .0001f)
        assertEquals(1f, moved.getValue(1).last().x, .0001f)
        assertEquals(0f, moved.getValue(1).last().y, .0001f)
        assertFalse(2 in moved)
        assertNull(selectInk(groups, listOf(Offset.Zero, Offset.Zero, Offset.Zero)))
    }

    @Test fun writingWindowReversesImmediatelyFromRightEdgeAndNewlineReturnsToStartX() {
        val lens = WritingWindow(1.4f)
        lens.viewport = 0.35f
        lens.zoom = 3
        lens.moveTo(Offset(0.28f, 0.25f), recordLineStart = true)
        val startX = lens.lineStartX
        // Push hard against the right edge.
        lens.dragBy(Offset(0.95f, 0f), recordLineStart = false)
        val atEdge = lens.bounds.center.x
        assertEquals(1f, lens.bounds.right, .0001f)
        // Very first tiny leftward drag must move immediately with zero deadzone.
        lens.dragBy(Offset(-0.02f, 0f), recordLineStart = false)
        assertEquals(atEdge - 0.02f, lens.bounds.center.x, .0001f)
        // Newline returns horizontally to lineStartX and advances vertically.
        val beforeY = lens.bounds.center.y
        lens.nextLine()
        assertEquals(startX, lens.bounds.center.x, .0001f)
        assertTrue(lens.bounds.center.y > beforeY)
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
        // A neighbouring sheet is already visible. Never step back against the requested direction.
        assertNull(prefs.screenTop(1, -1250f, 2100f, 1000f))
        assertNull(prefs.screenTop(-1, 150f, 2100f, 1000f))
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
        val saved = mutableListOf<PdfInk>()
        var pending: PdfInk? = null
        val state = PdfInkState(this, { disk.await(); pending = it }) {
            calls += it
            network.await()
            it.version + 1
        }
        state.onSaved = { saved += it }
        state.edit(listOf(stroke))
        state.edit(listOf(stroke, stroke))
        var turned = false
        state.flush { turned = true }
        yield()
        assertFalse(turned)
        disk.complete(Unit)
        repeat(4) { yield() }
        assertTrue(turned)
        assertTrue(saved.isEmpty())
        assertEquals(PdfInk(0, listOf(stroke, stroke)), pending)
        assertEquals(listOf(pending), calls)
        state.undo()
        network.complete(Unit)
        repeat(8) { yield() }
        assertEquals(listOf(PdfInk(0, listOf(stroke, stroke)), PdfInk(1, listOf(stroke))), calls)
        assertEquals(listOf(PdfInk(2, listOf(stroke))), saved)
        assertFalse(state.dirty)
        assertNull(pending)
    }

    @Test fun idleRecognitionKeepsOtherPagesAndReplacesOnlyTheSamePage() = runBlocking {
        val recognized = mutableListOf<String>()
        coroutineScope {
            val idle = IdleInkPages(this, idleMillis = 0)
            fun save(book: String, page: Int, version: Int, enabled: Boolean = true) {
                val ink = PdfInk(version, listOf(stroke))
                idle.schedule(File(book), page, ink, enabled) { recognized += "$book/$page/$version" }
            }
            save("previous-account", 0, 1)
            idle.cancelAll()
            save("book-a", 1, 1)
            save("book-a", 2, 1)
            save("book-b", 1, 1)
            save("book-a", 1, 2)
            save("book-a", 3, 1, enabled = false)
        }
        assertEquals(listOf("book-a/1/2", "book-a/2/1", "book-b/1/1"), recognized.sorted())
    }

    @Test fun restoreUnsyncedPageAfterFailure() = runBlocking {
        var draft: PdfInk? = null
        val state = PdfInkState(this, { draft = it }) { throw IOException() }
        state.onSaved = { fail("An unsynced draft has no server version to recognize") }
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
        val original = listOf(InkSample(0f, .5f, 0L, .1f), InkSample(1f, .5f, 16L, .9f))
        val (left, right) = original.cut(50f, 50f, 10f, 100f, 100f)
        assertEquals(.4f, left.last().x, .0001f)
        assertEquals(.6f, right.first().x, .0001f)
        assertTrue(left.last().pressure < right.first().pressure)
        assertTrue(listOf(InkSample(.3f, .4f)).cut(30f, 40f, 2f, 100f, 100f).isEmpty())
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
        val zones = ReaderTapZones(18, 36)
        assertEquals(0, both.tap(.25f, zones, canPan = false))
        assertEquals(-1, both.tap(.15f, zones, canPan = false))
        assertEquals(1, both.tap(.65f, zones, canPan = false))
        assertNull(both.tap(.9f, zones, canPan = true))
        assertEquals(0, both.tap(.5f, zones, canPan = true))
        assertNull(both.copy(turn = PageTurn.Swipe).tap(.9f, zones, canPan = false))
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

    @Test fun pdfZoomMemorySeparatesBooksAndOrientationsAndCleansDefaults() {
        val memory = PdfZoomMemory()
        assertEquals(PDF_ZOOM_DEFAULT, memory.get("s1", "a", landscape = true), 0f)
        assertTrue(memory.set("s1", "a", landscape = true, scale = PDF_ZOOM_FIT_WIDTH))
        assertTrue(memory.set("s1", "a", landscape = false, scale = PDF_ZOOM_ACTUAL))
        assertTrue(memory.set("s1", "b", landscape = true, scale = 2.35f))
        assertTrue(memory.set("s2", "a", landscape = true, scale = 1.75f))

        val reloaded = PdfZoomMemory(memory.encode())
        assertEquals(PDF_ZOOM_FIT_WIDTH, reloaded.get("s1", "a", landscape = true), 0f)
        assertEquals(PDF_ZOOM_ACTUAL, reloaded.get("s1", "a", landscape = false), 0f)
        assertEquals(2.35f, reloaded.get("s1", "b", landscape = true), .0001f)
        assertEquals(1.75f, reloaded.get("s2", "a", landscape = true), .0001f)
        assertEquals(PDF_ZOOM_DEFAULT, reloaded.get("s1", "b", landscape = false), 0f)

        assertTrue(reloaded.set("s1", "a", landscape = true, scale = 1.002f))
        assertEquals(PDF_ZOOM_DEFAULT, reloaded.get("s1", "a", landscape = true), 0f)
        assertFalse(reloaded.set("s1", "a", landscape = true, scale = PDF_ZOOM_DEFAULT))
        assertTrue(reloaded.set("s1", "a", landscape = false, scale = PDF_ZOOM_DEFAULT))
        assertTrue(reloaded.set("s1", "b", landscape = true, scale = PDF_ZOOM_DEFAULT))
        assertTrue(reloaded.set("s2", "a", landscape = true, scale = PDF_ZOOM_DEFAULT))
        assertTrue(reloaded.isEmpty)

        assertEquals(PDF_ZOOM_DEFAULT, normalizePdfZoom(Float.NaN), 0f)
        assertEquals(PDF_ZOOM_DEFAULT, normalizePdfZoom(Float.POSITIVE_INFINITY), 0f)
        assertEquals(PDF_ZOOM_DEFAULT, normalizePdfZoom(-2f), 0f)
        assertEquals(PDF_ZOOM_DEFAULT, normalizePdfZoom(0.4f), 0f)
        assertEquals(0f, normalizePdfZoom(-0.0f), 0f)
        assertEquals(10f, normalizePdfZoom(15f), 0f)
        assertTrue(PdfZoomMemory("not-json").isEmpty)

        val lru = PdfZoomMemory(maxEntries = 2)
        lru.set("s1", "first", landscape = true, scale = 1.5f)
        lru.set("s1", "second", landscape = true, scale = 2.0f)
        // Re-setting an older entry moves it to MRU so the untouched entry is evicted next.
        assertTrue(lru.set("s1", "first", landscape = true, scale = 1.5f))
        lru.set("s1", "third", landscape = true, scale = 2.5f)
        assertEquals(1.5f, lru.get("s1", "first", landscape = true), .0001f)
        assertEquals(PDF_ZOOM_DEFAULT, lru.get("s1", "second", landscape = true), 0f)
        assertEquals(2.5f, lru.get("s1", "third", landscape = true), .0001f)
    }
}
