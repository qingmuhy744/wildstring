package com.wildstring.app

import android.content.ClipboardManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.ui.MusicViewModel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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

    private val line = "River light crossed the old bridge and fell upon the water."
    private val saved = LinkedBlockingQueue<JsonObject>()
    private val firstChapterReads = java.util.concurrent.atomic.AtomicInteger()
    private val body = compose.onNodeWithText(line)
    private val next = "旧桥的另一边，灯火映在水面上。"
    private val following = compose.onNodeWithText(next)
    private val toolbar = compose.onNodeWithTag("book-selection-toolbar")

    private fun SemanticsNodeInteraction.layout(): TextLayoutResult {
        val result = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
        return result.single()
    }

    private fun selectWord() {
        val start = body.layout().getBoundingBox(2).center
        body.performTouchInput { longClick(start) }
        compose.waitUntil(5_000) { toolbar.isDisplayed() }
    }

    private fun copySelection(): String {
        compose.onNodeWithContentDescription(uiString(R.string.books_copy_selection)).performClick()
        return compose.runOnIdle {
            compose.activity.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        }
    }

    // Handles are in separate Android windows. Send the gesture to the actual
    // handle, including ACTION_OUTSIDE on the adjacent selection toolbar.
    private fun dragEndHandle(across: Boolean) {
        val layout = body.layout()
        val bounds = body.fetchSemanticsNode().boundsInWindow
        val density = compose.activity.resources.displayMetrics.density
        val from = Offset(bounds.left + layout.getBoundingBox(4).right + 8f * density,
            bounds.top + layout.getLineBottom(0) + 10f * density)
        val target = if (across) following else body
        val box = target.layout().getBoundingBox(if (across) 6 else 10)
        val dest = target.fetchSemanticsNode().boundsInWindow.topLeft + Offset(box.right + 8f * density, box.bottom + 10f * density)
        val down = SystemClock.uptimeMillis()
        fun pointer(action: Int, point: Offset) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            InstrumentationRegistry.getInstrumentation().sendPointerSync(event)
            event.recycle()
        }
        pointer(MotionEvent.ACTION_DOWN, from)
        for (step in 1..12) {
            SystemClock.sleep(16)
            pointer(MotionEvent.ACTION_MOVE, from + (dest - from) * (step / 12f))
        }
        pointer(MotionEvent.ACTION_UP, dest)
        compose.waitUntil(5_000) { toolbar.isDisplayed() }
    }

    @Test fun bookQuestionsUseTheDetailMenuAndKeepTheBookContext() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        MockWebServer().use { server ->
            server.dispatcher = fixture(withProgress = true)
            server.start()
            try {
                val login = compose.runOnIdle { vm.connect(server.url("/").toString(), "reader", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                compose.onNodeWithTag("nav-books").performClick()
                val resume = compose.onNodeWithTag("book-card-resume-paired-secondary")
                val more = compose.onNodeWithTag("book-progress-actions")
                val search = compose.onNodeWithTag("books-search")
                compose.waitUntil(10_000) { resume.isDisplayed() }
                search.performTextReplacement("林川")
                resume.performTouchInput { click() }
                compose.waitUntil(10_000) { body.isDisplayed() }
                compose.onNodeWithTag("book-reader-audio-toggle").assertIsDisplayed()
                // The search IME can still own system back while its exit animation finishes.
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
                    }
                }
                InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 3_000)
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(5_000) { !body.isDisplayed() && resume.isDisplayed() }
                search.assertTextContains("林川")
                more.assertDoesNotExist()

                val card = compose.onNodeWithTag("book-card-river")
                compose.waitUntil(10_000) { card.isDisplayed() }
                card.performClick()
                val read = compose.onNodeWithText(uiString(R.string.books_continue_reading_action))
                compose.waitUntil(10_000) { read.isDisplayed() }
                read.performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                // A physical Back can reach the focus tree before Activity.onKeyDown. A
                // predictive system back bypasses this path, so pressBack alone cannot test it.
                val consumedByView = compose.runOnIdle {
                    val window = compose.activity.window
                    val consumed = window.superDispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
                    window.superDispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
                    consumed
                }
                assertTrue("The focused reader consumed Back before it reached the activity", !consumedByView)
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(10_000) { !body.isDisplayed() && more.isDisplayed() }
                compose.onNodeWithTag("books-grid").assertDoesNotExist()
                val ask = compose.onNodeWithText(uiString(R.string.ask_assistant))
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    compose.waitUntil(5_000) { compose.onAllNodesWithTag("appearance-$theme").fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(uiString(R.string.books_continue_reading_action)).assertIsDisplayed()
                    compose.onAllNodesWithText(uiString(R.string.chapter_unread)).assertCountEquals(0)
                    compose.waitForIdle()
                    InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 3_000)
                    auditShot("book-actions-$theme")
                    ask.assertDoesNotExist()
                    more.performClick()
                    ask.assertIsDisplayed()
                    compose.onNodeWithTag("books-edit-open").assertDoesNotExist()
                    compose.onNodeWithText(uiString(R.string.sharing_book_trash)).assertDoesNotExist()
                    compose.onNodeWithText(uiString(R.string.books_mark_complete)).assertIsDisplayed()
                    auditShot("book-actions-menu-$theme")
                    if (theme == "light") androidx.test.espresso.Espresso.pressBack()
                }
                ask.performClick()
                val topic = compose.onNodeWithTag("assistant-context")
                compose.waitUntil(10_000) { topic.isDisplayed() }
                topic.assertTextContains("沿河而行", substring = true)
                compose.onNodeWithText(uiString(R.string.ask_outline)).assertIsDisplayed()
            } finally {
                compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() }
            }
        }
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
                compose.onNodeWithTag("books-grid").performScrollToNode(hasTestTag("series-card-resume-河畔故事"))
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
                compose.onNodeWithTag("books-grid").performScrollToNode(hasTestTag("book-card-river"))
                book.performClick()
                val failure = compose.onNodeWithText(uiString(R.string.books_contents_failed))
                compose.waitUntil(10_000) { failure.isDisplayed() }
                compose.onNodeWithText(uiString(R.string.books_empty)).assertDoesNotExist()
                auditShot("contents-error")
                compose.onNodeWithText(uiString(R.string.books_retry)).performScrollTo().performClick()
                val volume = compose.onNodeWithText("第一卷")
                compose.waitUntil(10_000) { compose.onAllNodesWithText("第一卷").fetchSemanticsNodes().isNotEmpty() }
                // On compact screens bring the nested table of contents into the outer viewport first.
                compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("第一卷"))).performScrollTo()
                volume.performScrollTo().assertIsDisplayed().performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                fun checkInset() {
                    val heading = compose.onNode(hasText("第一章 旧桥") and hasAnyAncestor(hasTestTag("book-reader-stage")))
                    val top = compose.onNodeWithTag("book-reader-top-bar").getBoundsInRoot().top
                    assertEquals(72f, (heading.getBoundsInRoot().top - top).value, 1f)
                }
                checkInset()
                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                compose.onNodeWithText(uiString(R.string.books_typography)).performClick()
                compose.onNodeWithText(uiString(R.string.books_indent_value, 2)).assertIsDisplayed()
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("book-reader-tools").fetchSemanticsNodes().isEmpty() }
                auditShot("reader-settings")
                val decreaseIndent = uiString(R.string.books_decrease, uiString(R.string.books_indent))
                compose.onNodeWithContentDescription(decreaseIndent).performClick()
                compose.onNodeWithText(uiString(R.string.books_indent_value, 1)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.books_type_reset)).performScrollTo().performClick()
                compose.onNodeWithText(uiString(R.string.books_close)).performClick()
                compose.waitForIdle()
                val footer = compose.onNodeWithTag("book-reader-chapter-footer")
                val center = compose.onNodeWithTag("book-reader-chapter-indicator")
                assertEquals(footer.fetchSemanticsNode().boundsInRoot.center.x, center.fetchSemanticsNode().boundsInRoot.center.x, 1f)
                center.assertTextEquals("2 / 3")
                val instrument = InstrumentationRegistry.getInstrumentation()
                instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_UP)
                compose.waitUntil(5_000) { compose.onNodeWithText("Before the river").isDisplayed() }
                instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                compose.waitUntil(5_000) { body.isDisplayed() }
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
                compose.onNodeWithText(uiString(R.string.books_prev_chapter)).performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Before the river").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.books_next_chapter)).performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                compose.onNodeWithText(uiString(R.string.books_contents)).performClick()
                compose.onNodeWithText("第一季").assertIsDisplayed()
                auditShot("reader-contents")
                compose.onNodeWithText("第二卷 渡口").performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onNodeWithText("After the river").isDisplayed() }
                compose.onNodeWithTag("book-reader-jump-notice").assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.books_contents)).performClick()
                compose.onNodeWithText("第一季").performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                compose.onNodeWithTag("book-reader-jump-notice").assertDoesNotExist()
                center.assertTextEquals("2 / 3")
                assertEquals(1, firstChapterReads.get())
                compose.onNodeWithText(uiString(R.string.books_contents)).performClick()
                compose.onNodeWithText("第一季").performClick()
                compose.waitUntil(5_000) { !compose.onNodeWithTag("book-reader-panel").isDisplayed() }
                compose.onNodeWithTag("book-reader-jump-notice").assertDoesNotExist()
                selectWord()
                assertEquals("River", copySelection())
                selectWord()
                dragEndHandle(across = false)
                auditShot("reader-selection")
                assertTrue(copySelection().startsWith("River light"))
                selectWord()
                dragEndHandle(across = true)
                auditShot("reader-cross-selection")
                val copied = copySelection()
                assertTrue(copied, copied.startsWith(line + "\n旧桥"))
                compose.onNodeWithTag("book-reader-top-bar").assertIsDisplayed()

                val lastLetter = body.layout().getBoundingBox(line.lastIndex).center
                body.performTouchInput { longClick(lastLetter) }
                compose.waitUntil(5_000) { toolbar.isDisplayed() }
                auditShot("reader-selection-end")
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                toolbar.assertDoesNotExist()
                checkInset()

                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                compose.onNodeWithText(uiString(R.string.books_scroll)).performClick()
                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                val pager = compose.onNodeWithTag("book-reader-pager")
                pager.assertIsDisplayed()
                instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
                compose.waitUntil(5_000) { compose.onNodeWithText("After the river").isDisplayed() }
                instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
                compose.waitUntil(5_000) { body.isDisplayed() }
                checkInset()
                selectWord()
                dragEndHandle(across = true)
                compose.onNodeWithContentDescription(uiString(R.string.books_amber)).performClick()
                val mark = checkNotNull(saved.poll(5, TimeUnit.SECONDS))
                assertEquals(2, mark["start_block_index"].asInt)
                assertEquals(0, mark["start_char_offset"].asInt)
                assertEquals(3, mark["end_block_index"].asInt)
                val end = mark["end_char_offset"].asInt
                assertTrue(end in 2..next.length)
                assertEquals(line + "\n" + next.take(end), mark["selected_text"].asString)
                compose.waitUntil(5_000) {
                    body.layout().layoutInput.text.spanStyles.isNotEmpty() && following.layout().layoutInput.text.spanStyles.isNotEmpty()
                }
                toolbar.assertDoesNotExist()
                auditShot("reader-cross-highlight")
                selectWord()
                instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
                body.assertIsDisplayed()
                pager.performTouchInput { swipeLeft() }
                toolbar.assertIsDisplayed()
                pager.performTouchInput { click(Offset(centerX, bottom - 16f)) }
                toolbar.assertDoesNotExist()
                compose.onNodeWithTag("book-reader-top-bar").assertIsDisplayed()
                pager.performTouchInput {
                    // Keep the page swipe distinct from the tap that dismissed selection.
                    advanceEventTime(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
                    swipeLeft()
                }
                compose.waitUntil(10_000) { compose.onAllNodesWithText("After the river").fetchSemanticsNodes().isNotEmpty() }
            } finally {
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    private fun fixture(withProgress: Boolean = false) = object : Dispatcher() {
        val firstContents = java.util.concurrent.atomic.AtomicBoolean(!withProgress)
        val firstNotes = java.util.concurrent.atomic.AtomicBoolean(true)
        val paired = """{"id":"paired","title":"河岸来信","library_id":"fiction","authors":["林川"],"has_ebook":true,"has_audiobook":true,
            "progress_status":"in_progress","resume_kind":"listening",
            "reading_progress":{"spine_index":3,"chapter_title":"第一章 旧桥","overall_ratio":0.24,"updated_at":100},
            "listening_progress":{"chapter_index":4,"chapter_title":"第二章","chapter_position_ms":756000,"overall_ratio":0.56,"updated_at":200}}"""
        val book = if (withProgress) """{"id":"river","title":"沿河而行","library_id":"fiction","authors":["林川"],"has_ebook":true,
            "progress_status":"in_progress","resume_kind":"reading","reading_progress":{"spine_index":3,"chapter_title":"第一章 旧桥","overall_ratio":0.24,"updated_at":100}}"""
            else """{"id":"river","title":"沿河而行","library_id":"fiction","authors":["林川"],"has_ebook":true}"""
        val series = """{"id":"dawn","title":"河畔故事 · 清晨","series_name":"河畔故事","library_id":"fiction","authors":["江月"],"has_ebook":true,"progress_status":"in_progress","resume_kind":"reading"}"""
        val audio = """{"id":"night","title":"河畔故事 · 夜","series_name":"河畔故事","library_id":"fiction","authors":["江月"],"has_audiobook":true}"""
        override fun dispatch(request: RecordedRequest): MockResponse {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            val path = request.requestUrl!!.encodedPath
            return when {
                path.endsWith("/agent/connections") -> json("""{"items":[{"id":"fixture","enabled":true,"model":"test","name":"Reading"}],"total":1}""")
                path.endsWith("/auth/status") -> json("""{"configured":true,"authenticated":${request.getHeader("Cookie") != null},"user":{"id":"reader","username":"reader","profile":"${if (withProgress) "user" else "owner"}"}}""")
                path.endsWith("/auth/login") -> json("{}").setHeader("Set-Cookie", "wildstring_session=reader; Path=/; Max-Age=3600")
                path.endsWith("/favorites/ids") -> json("""{"ids":[]}""")
                path.endsWith("/books") -> json("""{"items":[$paired,$book,$series,$audio],"total":4}""")
                path.endsWith("/books/river") -> json(book)
                // A generic success response from a server without chapter history must leave the reader usable.
                path.endsWith("/chapter-progress") -> if (withProgress) json("""{"items":[]}""")
                    else json("""{"reading":{},"listening":{},"incomplete":[]}""")
                path.endsWith("/book-libraries") -> json("""{"items":[{"id":"fiction","name":"文集","storage_mode":"copy","role":"${if (withProgress) "viewer" else "manager"}","displayed":true}]}""")
                path.endsWith("/sharing") -> json("""{"spaces":[{"id":"fiction","name":"文集","kind":"book","storage_mode":"copy","role":"${if (withProgress) "viewer" else "manager"}","displayed":true}]}""")
                path.endsWith("/ebook/manifest") && firstContents.getAndSet(false) -> json("{}").setResponseCode(503)
                path.endsWith("/annotations") && request.method == "POST" -> {
                    val mark = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                    mark.addProperty("id", "river-annotation")
                    saved.add(mark)
                    json(mark.toString())
                }
                path.endsWith("/annotations") && firstNotes.getAndSet(false) -> json("{}").setResponseCode(503)
                path.endsWith("/ebook/manifest") -> json("""{"sha256":"river","content_revision":"r1","last_readable_spine_index":4,"chapters":[
                    {"spine_index":0,"title":"序言","level":0},
                    {"spine_index":1,"title":"第一季","level":1,"is_group":true,"target_spine_index":3},
                    {"spine_index":2,"title":"第一卷","level":2,"is_group":true,"target_spine_index":3},
                    {"spine_index":3,"title":"第一章 旧桥","level":3},
                    {"spine_index":4,"title":"第二卷 渡口","level":2},
                    {"spine_index":5,"title":"第三季","level":1},
                    {"spine_index":6,"title":"第三卷","level":2}]}""")
                path.endsWith("/chapters/3") -> {
                    firstChapterReads.incrementAndGet()
                    json("""{"title":"第一章 旧桥","blocks":[
                        {"block_index":0,"tag":"h1","text":"第一章 旧桥"},
                        {"block_index":1,"tag":"p","text":"渡口的灯刚熄，第一班船沿着旧桥缓缓驶来。"},
                        {"block_index":2,"tag":"p","text":"$line"},
                        {"block_index":3,"tag":"p","text":"$next"}]}""")
                }
                path.endsWith("/chapters/0") -> json("""{"title":"序言","blocks":[{"block_index":0,"tag":"p","text":"Before the river"}]}""")
                path.endsWith("/chapters/4") -> json("""{"title":"第二卷","blocks":[{"block_index":0,"tag":"p","text":"After the river"}]}""")
                path.endsWith("/reading-progress") -> if (withProgress) json("""{"version":1,"spine_index":3}""")
                    else json("""{"version":0}""")
                else -> json("""{"items":[],"total":0,"offset":0,"limit":50}""")
            }
        }
    }
}
