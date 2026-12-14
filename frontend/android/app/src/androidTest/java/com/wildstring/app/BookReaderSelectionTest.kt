package com.wildstring.app

import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.MusicViewModel
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class BookReaderSelectionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val line = "River light crossed the old bridge"
    private val body = compose.onNode(hasText(line) and SemanticsMatcher.keyIsDefined(SemanticsActions.SetSelection))
    private val toolbar = compose.onNodeWithTag("book-selection-toolbar")

    private fun range() = body.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

    private fun selectWord() {
        body.performTouchInput { longClick(Offset(16f, centerY)) }
        compose.waitUntil(5_000) { toolbar.isDisplayed() }
        assertEquals(TextRange(0, 5), range())
    }

    // Handles are in separate Android windows. Send the gesture to the actual
    // handle, including ACTION_OUTSIDE on the adjacent selection toolbar.
    private fun dragEndHandle() {
        val result = mutableListOf<TextLayoutResult>()
        body.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
        val layout = result.single()
        val bounds = body.fetchSemanticsNode().boundsInWindow
        val density = compose.activity.resources.displayMetrics.density
        val startX = bounds.left + layout.getBoundingBox(4).right + 8f * density
        val y = bounds.top + layout.getLineBottom(0) + 10f * density
        val distance = layout.getBoundingBox(10).right - layout.getBoundingBox(4).right
        val down = SystemClock.uptimeMillis()
        fun pointer(action: Int, x: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            InstrumentationRegistry.getInstrumentation().sendPointerSync(event)
            event.recycle()
        }
        pointer(MotionEvent.ACTION_DOWN, startX)
        for (step in 1..8) {
            SystemClock.sleep(16)
            pointer(MotionEvent.ACTION_MOVE, startX + distance * step / 8)
        }
        pointer(MotionEvent.ACTION_UP, startX + distance)
        compose.waitUntil(5_000) { range().max > 5 && toolbar.isDisplayed() }
    }

    @Test fun groupingSelectionBackAndPagerUseTheSameReader() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        MockWebServer().use { server ->
            server.dispatcher = fixture()
            server.start()
            val appearance = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
            try {
                val login = compose.runOnIdle {
                    vm.repository.session.invalidate()
                    vm.connect(server.url("/").toString(), "reader", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                // Logging in binds a new account's appearance preferences.
                compose.runOnIdle { vm.settings.appearance(appearance) }
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("appearance-$appearance").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("nav-books").performClick()
                val book = compose.onNodeWithTag("book-card-river")
                compose.waitUntil(10_000) { compose.onNodeWithTag("book-card-paired").isDisplayed() }
                compose.onNodeWithText(uiString(R.string.books_read_to, "第一章 旧桥"), useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.books_listened_to, "第二章 · 12:36"), useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithTag("book-card-resume-paired").assertTextEquals(uiString(R.string.books_continue_listening_action))
                    .assertHeightIsAtLeast(48.dp)
                compose.onNodeWithTag("book-card-resume-paired-secondary").assertTextEquals(uiString(R.string.books_continue_reading_action))
                    .assertHeightIsAtLeast(48.dp)
                auditShot("bookshelf")
                compose.onNodeWithTag("books-grid").performScrollToIndex(2)
                compose.onNodeWithTag("books-upload-button").assertIsDisplayed()
                compose.onNodeWithTag("series-card-resume-河畔故事").assertIsDisplayed()
                    .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                val status = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(uiString(R.string.books_status_in_progress), useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(status) }
                assertEquals(1, status.single().lineCount)
                assertTrue(!status.single().isLineEllipsized(0))
                compose.onNodeWithTag("books-group-series-toggle").performScrollTo().assertIsDisplayed()
                val statusChipBounds = compose.onNodeWithText(uiString(R.string.books_all_statuses)).getBoundsInRoot()
                val seriesChipBounds = compose.onNodeWithTag("books-series-filter").getBoundsInRoot()
                val groupChipBounds = compose.onNodeWithTag("books-group-series-toggle").getBoundsInRoot()
                val statusChipHeight = (statusChipBounds.bottom - statusChipBounds.top).value
                val seriesChipHeight = (seriesChipBounds.bottom - seriesChipBounds.top).value
                val groupChipHeight = (groupChipBounds.bottom - groupChipBounds.top).value
                assertTrue(statusChipHeight >= 48f)
                assertTrue(seriesChipHeight >= 48f)
                assertTrue(groupChipHeight >= 48f)
                assertEquals(statusChipHeight, seriesChipHeight, 1f)
                assertEquals(statusChipHeight, groupChipHeight, 1f)
                assertEquals(statusChipBounds.top.value, seriesChipBounds.top.value, 1f)
                assertEquals(statusChipBounds.top.value, groupChipBounds.top.value, 1f)
                assertEquals(statusChipBounds.bottom.value, seriesChipBounds.bottom.value, 1f)
                assertEquals(statusChipBounds.bottom.value, groupChipBounds.bottom.value, 1f)
                fun chipFontSize(labelRes: Int): Float {
                    val result = mutableListOf<TextLayoutResult>()
                    compose.onNodeWithText(uiString(labelRes), useUnmergedTree = true)
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
                    return result.single().layoutInput.style.fontSize.value
                }
                val expectedChipFontSize = chipFontSize(R.string.books_all_statuses)
                assertEquals(expectedChipFontSize, chipFontSize(R.string.books_all_series), 0.1f)
                assertEquals(expectedChipFontSize, chipFontSize(R.string.books_group_series_toggle), 0.1f)
                auditShot("bookshelf-filters")
                compose.onNodeWithTag("books-grid").performScrollToIndex(1)
                book.performClick()
                val failure = compose.onNodeWithText(uiString(R.string.books_contents_failed))
                compose.waitUntil(10_000) { failure.isDisplayed() }
                compose.onNodeWithText(uiString(R.string.books_empty)).assertDoesNotExist()
                auditShot("contents-error")
                compose.onNodeWithText(uiString(R.string.books_retry)).performClick()
                val volume = compose.onNodeWithText("第一卷")
                compose.waitUntil(10_000) { compose.onAllNodesWithText("第一卷").fetchSemanticsNodes().isNotEmpty() }
                volume.performScrollTo().performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                fun checkInset() {
                    val heading = compose.onNode(hasText("第一章 旧桥") and SemanticsMatcher.keyIsDefined(SemanticsActions.SetSelection))
                    val top = compose.onNodeWithTag("book-reader-top-bar").getBoundsInRoot().top
                    assertEquals(72f, (heading.getBoundsInRoot().top - top).value, 1f)
                }
                checkInset()
                val footer = compose.onNodeWithTag("book-reader-chapter-footer")
                val center = compose.onNodeWithTag("book-reader-chapter-indicator")
                assertEquals(footer.fetchSemanticsNode().boundsInRoot.center.x, center.fetchSemanticsNode().boundsInRoot.center.x, 1f)
                center.assertTextEquals("2 / 3")
                auditShot("reader")
                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                compose.onNodeWithText(uiString(R.string.books_notes)).performClick()
                compose.onNodeWithText(uiString(R.string.books_notes_failed)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.books_no_notes)).assertDoesNotExist()
                auditShot("notes-error")
                compose.onNodeWithText(uiString(R.string.books_retry)).performClick()
                compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.books_no_notes)).isDisplayed() }
                auditShot("notes-empty")
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.waitUntil(5_000) { !compose.onNodeWithTag("book-reader-panel").isDisplayed() }
                compose.onNodeWithText(uiString(R.string.books_prev_chapter)).performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Before the river").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.books_next_chapter)).performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                compose.onNodeWithText(uiString(R.string.books_contents)).performClick()
                compose.onNodeWithText("第一季").assertIsDisplayed()
                auditShot("reader-contents")
                compose.onNodeWithText("第二卷 渡口").performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onNodeWithText("After the river").isDisplayed() }
                compose.onNodeWithText(uiString(R.string.books_jump_destination, "第二卷 渡口")).assertIsDisplayed()
                auditShot("reader-jump-back")
                compose.onNodeWithText(uiString(R.string.books_jump_return)).performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                compose.onNodeWithTag("book-reader-jump-notice").assertDoesNotExist()
                center.assertTextEquals("2 / 3")
                compose.onNodeWithText(uiString(R.string.books_contents)).performClick()
                compose.onNodeWithText("第一季").performClick()
                compose.waitUntil(5_000) { !compose.onNodeWithTag("book-reader-panel").isDisplayed() }
                compose.onNodeWithTag("book-reader-jump-close").performClick()
                selectWord()
                dragEndHandle()
                auditShot("reader-selection")
                val extended = range()
                body.performSemanticsAction(SemanticsActions.SetSelection) { it(5, 6, false) }
                assertEquals("A space crossed during a drag must not clear the range", extended, range())
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                toolbar.assertDoesNotExist()
                assertTrue(range().collapsed)
                compose.onNodeWithTag("book-reader-top-bar").assertIsDisplayed()

                val layouts = mutableListOf<TextLayoutResult>()
                body.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val lastLetter = layouts.single().getBoundingBox(line.lastIndex).center
                body.performTouchInput { longClick(lastLetter) }
                compose.waitUntil(5_000) { toolbar.isDisplayed() && range().max == line.length }
                auditShot("reader-selection-end")
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                toolbar.assertDoesNotExist()
                checkInset()

                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                compose.onNodeWithText(uiString(R.string.books_scroll)).performClick()
                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                val pager = compose.onNodeWithTag("book-reader-pager")
                pager.assertIsDisplayed()
                checkInset()
                selectWord()
                pager.performTouchInput { swipeLeft() }
                assertTrue(!range().collapsed)
                toolbar.assertIsDisplayed()
                pager.performTouchInput { click(Offset(centerX, bottom - 16f)) }
                toolbar.assertDoesNotExist()
                assertTrue(range().collapsed)
                compose.onNodeWithTag("book-reader-top-bar").assertIsDisplayed()
                pager.performTouchInput { swipeLeft() }
                compose.waitUntil(10_000) { compose.onAllNodesWithText("After the river").fetchSemanticsNodes().isNotEmpty() }
            } finally {
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    private fun fixture() = object : Dispatcher() {
        val firstContents = java.util.concurrent.atomic.AtomicBoolean(true)
        val firstNotes = java.util.concurrent.atomic.AtomicBoolean(true)
        val paired = """{"id":"paired","title":"河岸来信","library_id":"fiction","authors":["林川"],"has_ebook":true,"has_audiobook":true,
            "progress_status":"in_progress","resume_kind":"listening",
            "reading_progress":{"spine_index":3,"chapter_title":"第一章 旧桥","overall_ratio":0.24,"updated_at":100},
            "listening_progress":{"chapter_index":4,"chapter_title":"第二章","chapter_position_ms":756000,"overall_ratio":0.56,"updated_at":200}}"""
        val book = """{"id":"river","title":"沿河而行","library_id":"fiction","authors":["林川"],"has_ebook":true}"""
        val series = """{"id":"dawn","title":"河畔故事 · 清晨","series_name":"河畔故事","library_id":"fiction","authors":["江月"],"has_ebook":true,"progress_status":"in_progress","resume_kind":"reading"}"""
        val audio = """{"id":"night","title":"河畔故事 · 夜","series_name":"河畔故事","library_id":"fiction","authors":["江月"],"has_audiobook":true}"""
        override fun dispatch(request: RecordedRequest): MockResponse {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            val path = request.requestUrl!!.encodedPath
            return when {
                path.endsWith("/auth/status") -> json("""{"configured":true,"authenticated":${request.getHeader("Cookie") != null},"user":{"id":"reader","username":"reader","profile":"owner"}}""")
                path.endsWith("/auth/login") -> json("{}").setHeader("Set-Cookie", "wildstring_session=reader; Path=/; Max-Age=3600")
                path.endsWith("/favorites/ids") -> json("""{"ids":[]}""")
                path.endsWith("/books") -> json("""{"items":[$paired,$book,$series,$audio],"total":4}""")
                path.endsWith("/books/river") -> json(book)
                path.endsWith("/book-libraries") -> json("""{"items":[{"id":"fiction","name":"文集","storage_mode":"copy"}]}""")
                path.endsWith("/ebook/manifest") && firstContents.getAndSet(false) -> json("{}").setResponseCode(503)
                path.endsWith("/annotations") && firstNotes.getAndSet(false) -> json("{}").setResponseCode(503)
                path.endsWith("/ebook/manifest") -> json("""{"sha256":"river","content_revision":"r1","last_readable_spine_index":4,"chapters":[
                    {"spine_index":0,"title":"序言","level":0},
                    {"spine_index":1,"title":"第一季","level":1,"is_group":true,"target_spine_index":3},
                    {"spine_index":2,"title":"第一卷","level":2,"is_group":true,"target_spine_index":3},
                    {"spine_index":3,"title":"第一章 旧桥","level":3},
                    {"spine_index":4,"title":"第二卷 渡口","level":2},
                    {"spine_index":5,"title":"第三季","level":1},
                    {"spine_index":6,"title":"第三卷","level":2}]}""")
                path.endsWith("/chapters/3") -> json("""{"title":"第一章 旧桥","blocks":[
                    {"block_index":0,"tag":"h1","text":"第一章 旧桥"},
                    {"block_index":1,"tag":"p","text":"渡口的灯刚熄，第一班船沿着旧桥缓缓驶来。"},
                    {"block_index":2,"tag":"p","text":"$line"}]}""")
                path.endsWith("/chapters/0") -> json("""{"title":"序言","blocks":[{"block_index":0,"tag":"p","text":"Before the river"}]}""")
                path.endsWith("/chapters/4") -> json("""{"title":"第二卷","blocks":[{"block_index":0,"tag":"p","text":"After the river"}]}""")
                path.endsWith("/reading-progress") -> json("""{"version":0}""")
                else -> json("""{"items":[],"total":0,"offset":0,"limit":50}""")
            }
        }
    }
}
