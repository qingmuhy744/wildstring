package com.wildstring.app

import com.wildstring.app.diagnostics.DiagnosticLog

import android.content.ClipboardManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import com.wildstring.app.data.OnDeviceReader
import com.wildstring.app.data.ReaderEngine
import com.wildstring.app.ui.ReadingSession
import com.wildstring.app.data.AccountPreferences
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.Track
import com.wildstring.app.data.readerCacheRoot
import com.wildstring.app.data.readerNativeSupported
import com.wildstring.app.ui.ArchiveAnchor
import com.wildstring.app.ui.openArchiveHit
import com.wildstring.app.ui.ModelPackState
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.NoteIndex
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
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

    private val pairedTitle = "河岸来信：从故乡到入海口的四季行旅"
    private val line = "River light crossed the old bridge and fell upon the water."
    private val saved = LinkedBlockingQueue<JsonObject>()
    private val releaseInkSearch = java.util.concurrent.CountDownLatch(1)
    private val firstChapterReads = java.util.concurrent.atomic.AtomicInteger()
    private val body = compose.onNodeWithText(line)
    private val next = "旧桥的另一边，灯火映在水面上。"
    private val following = compose.onNodeWithText(next)
    private val toolbar = compose.onNodeWithTag("book-selection-toolbar")
    private val stage = compose.onNodeWithTag("book-reader-stage")
    private val topBar = compose.onNodeWithTag("book-reader-top-bar")
    private val pager = compose.onNodeWithTag("book-reader-pager")
    private val indicator = compose.onNodeWithTag("book-reader-page-indicator")
    private val heading = compose.onNode(hasText("第一章 旧桥") and hasAnyAncestor(hasTestTag("book-reader-stage")))

    private fun inset() = (heading.getBoundsInRoot().top - stage.getBoundsInRoot().top).value
    private fun barHeight() = topBar.getBoundsInRoot().let { (it.bottom - it.top).value }

    private fun tapReader(xFraction: Float, target: SemanticsNodeInteraction = stage, yFraction: Float = 0.5f) {
        target.performTouchInput {
            // Independent taps should not start a double-tap selection.
            advanceEventTime(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
            click(Offset(width * xFraction, height * yFraction))
        }
    }

    private fun checkFullscreen(vm: MusicViewModel, mode: String, animate: Boolean = true) {
        compose.runOnIdle { vm.settings.interfaceAnimations(animate) }
        compose.waitForIdle()
        assertEquals(barHeight() + 12f, inset(), 1f)
        val pagerBounds = if (pager.isDisplayed()) pager.fetchSemanticsNode().boundsInRoot else null
        val page = pagerBounds?.let { indicator.fetchSemanticsNode().config[SemanticsProperties.Text].single().text }
        val motion = animate && android.animation.ValueAnimator.areAnimatorsEnabled()
        auditShot("reader-$mode-normal", settle = true)
        compose.mainClock.autoAdvance = false
        try {
            for (fullscreen in listOf(true, false)) {
                val headingY = mutableListOf(heading.fetchSemanticsNode().boundsInRoot.top)
                val bodyY = mutableListOf(body.fetchSemanticsNode().boundsInRoot.top)
                tapReader(0.5f)
                repeat(if (motion) 25 else 1) {
                    compose.mainClock.advanceTimeByFrame()
                    headingY.add(heading.fetchSemanticsNode().boundsInRoot.top)
                    bodyY.add(body.fetchSemanticsNode().boundsInRoot.top)
                    if (page != null) {
                        indicator.assertTextEquals(page)
                        assertEquals(pagerBounds.size, pager.fetchSemanticsNode().boundsInRoot.size)
                    }
                }
                val issues = MotionAssertions.movesTogether("$mode heading and body", headingY, bodyY, tolerancePx = 1f) +
                    if (motion) MotionAssertions.continuousCurve("$mode page origin", headingY) else emptyList()
                assertTrue("$issues heading=$headingY body=$bodyY", issues.isEmpty())
                assertEquals(12f + if (fullscreen) 0f else barHeight(), inset(), 1f)
                if (fullscreen) {
                    topBar.assertDoesNotExist()
                    auditShot("reader-$mode-full", settle = true)
                } else topBar.assertIsDisplayed()
            }
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { vm.settings.interfaceAnimations(true) }
        }
    }

    private fun findInBooks(tag: String, target: SemanticsNodeInteraction) {
        compose.waitForKeyWindow(target)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val now = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            instrumentation.sendKeySync(KeyEvent(now, now, action, KeyEvent.KEYCODE_F, 0, KeyEvent.META_CTRL_ON))
        }
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag(tag) and isFocused()).fetchSemanticsNodes().isNotEmpty() }
    }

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

    @Test fun homeRecommendationsResumeReading() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        MockWebServer().use { server ->
            server.dispatcher = fixture(withProgress = true)
            server.start()
            try {
                val login = compose.runOnIdle { vm.connect(server.url("/").toString(), "reader", "synthetic-password", true) }
                val resume = compose.onNodeWithTag("home-resume-book")
                compose.waitUntil(20_000) { login.isCompleted && resume.isDisplayed() }
                compose.onNodeWithTag("home-open-daily").assertDoesNotExist()
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme) }
                auditShot("home-books-only")
                resume.performClick()
                compose.waitUntil(15_000) { body.isDisplayed() }
                auditShot("home-resumed-reading")
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(10_000) { vm.state.value.kind == "discover" && resume.isDisplayed() }
            } finally { compose.runOnIdle { vm.repository.session.invalidate() } }
        }
    }

    @Test fun recallUsesSelectionAndReturnsToOriginalPosition() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val locations = LinkedBlockingQueue<ArchiveAnchor>()
        val queries = LinkedBlockingQueue<String>()
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
        val origin = ArchiveAnchor(3, 1, 5)
        MockWebServer().use { server ->
            // The archive can resolve an authorized book outside the displayed shelf.
            val library = fixture(withProgress = true, shelf = """{"items":[],"total":0}""")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = checkNotNull(request.requestUrl)
                    val path = url.encodedPath
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    return when {
                        path.endsWith("/river/reading-progress") && request.method == "PUT" -> {
                            val saved = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            locations.add(ArchiveAnchor(saved["spine_index"].asInt, saved["block_index"].asInt, saved["char_offset"].asInt))
                            json(saved.toString())
                        }
                        path.endsWith("/river/ebook/chapters/3") -> json("""{"title":"第一章 旧桥","blocks":[
                            {"block_index":0,"tag":"h1","text":"第一章 旧桥"},
                            {"block_index":1,"tag":"p","text":"They crossed the River again."},
                            {"block_index":2,"tag":"p","text":"$line"},
                            {"block_index":3,"tag":"p","text":"${next.repeat(80)}"}]}""")
                        path.endsWith("/river/ebook/recall") -> {
                            queries.add(url.encodedQuery!!)
                            if (url.queryParameter("q") == "light") {
                                json("""{"query":"light","total_before":0,"first_mention":null,"recent_mentions":[]}""")
                            } else {
                                json("""{"query":"River","total_before":5,
                                    "first_mention":{"spine_index":0,"chapter_title":"序章 · ${"离开故乡的那一天".repeat(9)}",
                                    "block_index":0,"char_offset":11,"match_length":5,"excerpt":"Before the river"},
                                    "recent_mentions":[{"spine_index":3,"chapter_title":"第一章 旧桥",
                                    "block_index":1,"char_offset":17,"match_length":5,"excerpt":"They crossed the River again. ${next.repeat(16)}"}]}""")
                            }
                        }
                        else -> library.dispatch(request)
                    }
                }
            }
            server.start()
            try {
                val login = compose.runOnIdle { vm.connect(server.url("/").toString(), "reader", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("appearance-$theme").fetchSemanticsNodes().isNotEmpty() }
                compose.runOnIdle {
                    vm.openArchiveHit(JsonObject().apply {
                        addProperty("kind", "ebook")
                        addProperty("book_id", "river")
                        addProperty("spine_index", origin.spine)
                        addProperty("block_index", origin.block)
                        addProperty("char_offset", origin.offset)
                    })
                }
                compose.waitUntil(15_000) { body.isDisplayed() }
                assertEquals(origin, locations.poll(5, TimeUnit.SECONDS))
                val originalTop = body.fetchSemanticsNode().boundsInRoot.top
                val recall = compose.onNodeWithTag("book-recall-selection")
                selectWord()
                recall.assertIsDisplayed()
                auditShot("reader-recall-selection", settle = true)
                recall.performClick()
                val panel = compose.onNodeWithTag("book-reader-panel")
                val first = compose.onNodeWithTag("book-recall-first")
                compose.waitUntil(10_000) { first.isDisplayed() }
                assertEquals("q=River&spine_index=3&block_index=2&char_offset=0", queries.poll(5, TimeUnit.SECONDS))
                compose.onNodeWithText(uiString(R.string.book_recall_first)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.book_recall_recent)).assertExists()
                val config = compose.activity.resources.configuration
                val bounds = panel.getBoundsInRoot()
                if (config.screenWidthDp >= 840) {
                    assertTrue(stage.getBoundsInRoot().right <= bounds.left)
                    val width = bounds.right - bounds.left
                    assertTrue(width >= 336.dp && width <= 420.dp)
                } else {
                    val height = (bounds.bottom - bounds.top).value
                    assertTrue("Panel height $height", height / config.screenHeightDp in 0.35f..0.6f)
                }
                auditShot("reader-recall", settle = true)
                first.performClick()
                val back = compose.onNodeWithTag("book-recall-return")
                compose.waitUntil(10_000) { !panel.isDisplayed() && compose.onNodeWithText("Before the river").isDisplayed() }
                assertEquals(ArchiveAnchor(0, 0, 11), locations.poll(5, TimeUnit.SECONDS))
                auditShot("reader-recall-jump", settle = true)
                back.performClick()
                compose.waitUntil(10_000) { body.isDisplayed() && !back.isDisplayed() }
                assertEquals(origin, locations.poll(5, TimeUnit.SECONDS))
                assertEquals(originalTop, body.fetchSemanticsNode().boundsInRoot.top, 1f)
                auditShot("reader-recall-return", settle = true)

                selectWord()
                recall.performClick()
                val recent = compose.onNodeWithTag("book-recall-recent-0")
                compose.waitUntil(10_000) { recent.isDisplayed() || first.isDisplayed() }
                recent.performScrollTo().performClick()
                assertEquals(ArchiveAnchor(3, 1, 17), locations.poll(5, TimeUnit.SECONDS))
                back.performClick()
                assertEquals(origin, locations.poll(5, TimeUnit.SECONDS))
                val word = body.layout().getBoundingBox(8).center
                body.performTouchInput { longClick(word) }
                compose.waitUntil(5_000) { recall.isDisplayed() }
                recall.performClick()
                compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.book_recall_empty)).isDisplayed() }
                assertEquals("q=light&spine_index=3&block_index=2&char_offset=6", queries.last())
                first.assertDoesNotExist()
                recent.assertDoesNotExist()
                auditShot("reader-recall-empty", settle = true)
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(5_000) { !panel.isDisplayed() }
                // Interrupt the next requests before inspecting their results. Closing never changes the reading anchor.
                repeat(3) {
                    selectWord()
                    recall.performClick()
                    compose.waitUntil(5_000) { panel.isDisplayed() }
                    compose.onNodeWithText(uiString(R.string.books_close)).performClick()
                    compose.waitUntil(5_000) { !panel.isDisplayed() }
                }
                back.assertDoesNotExist()
                body.assertIsDisplayed()
            } finally {
                compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun ctrlFindStaysInsideTheBook() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        MockWebServer().use { server ->
            server.dispatcher = fixture(withProgress = true)
            server.start()
            try {
                val login = compose.runOnIdle { vm.connect(server.url("/").toString(), "reader", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.onNodeWithTag("nav-books").performClick()
                val resume = compose.onNodeWithTag("book-card-resume-paired-secondary")
                compose.waitUntil(10_000) { resume.isDisplayed() }
                resume.performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                findInBooks("ebook-search-input", body)
                compose.onNodeWithTag("ebook-search-input").performTextInput("river")
                compose.onNodeWithTag("catalog-search").assertDoesNotExist()
                auditShot("ebook-ctrl-find")
                val submit = compose.onNodeWithTag("ebook-search-submit")
                val search = compose.onNodeWithTag("ebook-search-input")
                val searchMode = compose.onNodeWithTag("book-search-status")
                search.performTextReplacement("bridge")
                submit.performClick()
                compose.waitUntil(5_000) { searchMode.isDisplayed() }
                searchMode.assertTextEquals(uiString(R.string.book_search_body_hybrid))
                search.performTextReplacement("river")
                searchMode.assertDoesNotExist()
                submit.performClick()
                compose.waitUntil(5_000) { compose.onNodeWithText(uiString(R.string.books_search_failed)).isDisplayed() }
                search.assertTextContains("river").assertIsFocused()
                submit.assertIsEnabled().performClick()
                compose.waitUntil(5_000) { compose.onNodeWithText(uiString(R.string.books_read_denied)).isDisplayed() }
                search.assertTextContains("river").assertIsFocused()
                submit.assertIsNotEnabled()
                searchMode.assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.books_search_failed)).assertDoesNotExist()
            } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } }
        }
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
                if (compose.onNodeWithTag("bottom-navigation").isDisplayed()) {
                    compose.onNodeWithTag("books-more").performClick()
                    compose.onNodeWithTag("open-notifications").assertIsDisplayed()
                    compose.onNodeWithTag("books-upload-button").assertDoesNotExist()
                    androidx.test.espresso.Espresso.pressBack()
                    compose.onNodeWithTag("books-open-search").performClick()
                }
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
                DiagnosticLog.enable(true)
                DiagnosticLog.detail(true)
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
                compose.waitForKeyWindow(body)
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_ESCAPE)
                compose.waitUntil(5_000) { !body.isDisplayed() && more.isDisplayed() }
                val log = DiagnosticLog.report()
                assertTrue(log.contains("navigation text_back_down"))
                assertTrue(log.contains("navigation text_escape_down"))
                assertEquals(1, log.lineSequence().count { it.endsWith("reader.back system_exit") })
                compose.onNodeWithTag("books-grid").assertDoesNotExist()
                if (compose.onNodeWithTag("bottom-navigation").isDisplayed()) {
                    compose.onNodeWithTag("nav-assistant").assertDoesNotExist()
                    val title = compose.onNodeWithText(uiString(R.string.books_detail_title)).assertIsDisplayed()
                    val back = compose.onNodeWithContentDescription(uiString(R.string.books_back)).assertIsDisplayed()
                    val middle = title.fetchSemanticsNode().boundsInRoot.center.y
                    assertEquals(middle, back.fetchSemanticsNode().boundsInRoot.center.y, 1f)
                    assertEquals(middle, more.fetchSemanticsNode().boundsInRoot.center.y, 1f)
                }
                val ask = compose.onNodeWithText(uiString(R.string.ask_assistant))
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    compose.waitUntil(5_000) { compose.onAllNodesWithTag("appearance-$theme").fetchSemanticsNodes().isNotEmpty() }
                    read.assertIsDisplayed()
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
                DiagnosticLog.enable(false)
                compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun shelfTagsAndHandwritingSearch() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val appearance = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
        fun capture(name: String) {
            if (InstrumentationRegistry.getArguments().getString("auditTheme") == null) return
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 3_000)
            auditShot(name)
        }
        MockWebServer().use { server ->
            server.dispatcher = fixture(shelf = """{"items":[
                {"id":"essays","title":"沿河而行","authors":["林川"],"library_id":"fiction","has_ebook":true,"tags":["散文","旅行"]},
                {"id":"photos","title":"山川影集","authors":["江月"],"library_id":"fiction","has_ebook":true,"tags":["旅行摄影"],
                    "ebook_summary":{"format":"pdf","chapter_count":12,"total_chars":0}}
            ],"total":2}""")
            server.start()
            var indexDir: java.io.File? = null
            try {
                val login = compose.runOnIdle {
                    // On a cold emulator ML Kit indexes all language packs on first use.
                    // Start that device check during fixture setup, before measuring the search UI.
                    vm.handwritingModels.refresh("zh-Hans")
                    vm.repository.session.invalidate()
                    vm.connect(server.url("/").toString(), "reader", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                compose.runOnIdle { vm.settings.appearance(appearance) }
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("appearance-$appearance").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("nav-books").performClick()
                val photos = compose.onNodeWithTag("book-card-photos")
                val essays = compose.onNodeWithTag("book-card-essays")
                compose.waitUntil(10_000) { photos.isDisplayed() }
                val phone = compose.onNodeWithTag("bottom-navigation").isDisplayed()
                if (phone) compose.onNodeWithTag("books-open-filters").performClick()
                compose.onNodeWithTag("books-tag-filter").performScrollTo().performClick()
                compose.onNodeWithText("散文").assertIsDisplayed()
                compose.onNodeWithText("旅行摄影").assertIsDisplayed()
                capture("shelf-tag-menu")
                compose.onNodeWithText("旅行").performClick()
                if (phone) compose.onNodeWithTag("books-apply-filters").performClick()
                essays.assertIsDisplayed()
                photos.assertDoesNotExist()
                capture("shelf-tag-results")

                compose.onNodeWithTag("books-search-mode-notes").performClick()
                findInBooks("books-search", compose.onNodeWithTag("books-search-mode-notes"))
                compose.onNodeWithText(uiString(R.string.shelf_find_notes), useUnmergedTree = true).assertIsDisplayed()
                capture("shelf-note-search")
                val search = compose.onNodeWithTag("books-search")
                search.performTextReplacement("非常轻柔")
                search.performImeAction()
                val models = compose.onNodeWithTag("books-note-models")
                val noMatch = compose.onNodeWithText(uiString(R.string.search_notes_no_matches))
                compose.waitUntil(5_000) { noMatch.isDisplayed() }
                val mode = compose.onNodeWithTag("book-search-status")
                mode.assertTextEquals(uiString(R.string.book_search_keyword))
                val consent = compose.onNodeWithText(uiString(R.string.book_search_worker_consent))
                compose.waitUntil(5_000) { consent.isDisplayed() }
                consent.assertIsOff().performClick()
                compose.waitUntil(5_000) { compose.onNodeWithText(uiString(R.string.book_search_settings_save_failed)).isDisplayed() }
                consent.assertIsOff().performClick()
                compose.waitUntil(5_000) { compose.onNodeWithText(uiString(R.string.book_search_hybrid)).isDisplayed() }
                consent.assertIsOn()
                val installed = compose.onNodeWithText(uiString(R.string.shelf_ink_check))
                compose.waitUntil(10_000) { models.isDisplayed() || installed.isDisplayed() }
                capture("shelf-note-empty")
                if (vm.handwritingModels.state("zh-Hans") == ModelPackState.Downloaded) {
                    installed.assertIsDisplayed()
                    models.assertDoesNotExist()
                } else {
                    models.assertIsDisplayed().performClick()
                    val language = compose.onNodeWithTag("ink-model-row-zh-Hans")
                    compose.waitUntil(5_000) { language.isDisplayed() }
                    capture("shelf-note-model")
                    compose.onNodeWithTag("settings-back").performClick()
                    compose.onNodeWithTag("settings-page").assertDoesNotExist()
                }

                // The PDF is excluded by the book tag. A new local note should still appear without typing again.
                indexDir = checkNotNull(NoteIndex.directoryFor(compose.activity, vm.repository.session.storageScope(), "photos", "edition"))
                compose.runOnIdle {
                    vm.inkRecognition.saveCorrection("photos", "山川影集", "edition", 2, 1, "zh-Hans", "山间的风非常轻柔")
                }
                val hit = compose.onNodeWithTag("books-local-note-hit-photos-2")
                compose.waitUntil(5_000) { hit.isDisplayed() }
                hit.assertTextContains("山间的风非常轻柔").assertHasClickAction()
                search.assertTextContains("非常轻柔")
                noMatch.assertDoesNotExist()
                capture("shelf-note-hit")

                // A failed server request must leave the local result usable. A retry merges the same page.
                search.performTextReplacement("山间")
                search.performImeAction()
                search.assertIsNotFocused()
                releaseInkSearch.countDown()
                val retry = compose.onNodeWithText(uiString(R.string.books_retry))
                compose.waitUntil(5_000) { retry.isDisplayed() && hit.isDisplayed() }
                mode.assertDoesNotExist()
                search.assertTextContains("山间").assertIsFocused()
                noMatch.assertDoesNotExist()
                retry.performClick()
                val synced = compose.onNodeWithTag("books-note-hit-synced")
                compose.waitUntil(5_000) { synced.isDisplayed() }
                mode.assertTextEquals(uiString(R.string.book_search_keyword))
                hit.assertDoesNotExist()
                search.assertTextContains("山间").assertIsFocused()
                retry.assertDoesNotExist()
                search.performTextReplacement("受限")
                compose.waitUntil(5_000) { compose.onNodeWithText(uiString(R.string.books_read_denied)).isDisplayed() }
                search.assertTextContains("受限").assertIsFocused()
                retry.assertDoesNotExist()
                synced.assertDoesNotExist()
                mode.assertDoesNotExist()
                consent.assertDoesNotExist()

                if (phone) compose.onNodeWithTag("books-close-search").performClick() else search.performTextClearance()
                compose.onNodeWithTag("books-search-mode-books").performClick()
                essays.assertIsDisplayed()
                photos.assertDoesNotExist()
                if (phone) {
                    compose.onNodeWithTag("books-clear-active-filters").performClick()
                    compose.onNodeWithTag("books-open-search").performClick()
                } else {
                    compose.onNodeWithTag("books-tag-filter").performClick()
                    compose.onNodeWithText(uiString(R.string.books_all_tags)).performClick()
                }
                photos.assertIsDisplayed()
                search.performTextReplacement("摄影")
                photos.assertIsDisplayed()
                essays.assertDoesNotExist()
            } finally {
                releaseInkSearch.countDown()
                indexDir?.deleteRecursively()
                compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun textOnlyNarrationAndInlineTranslation() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
        val played = java.util.concurrent.LinkedBlockingQueue<Int>()
        MockWebServer().use { server ->
            val base = fixture(withProgress = true)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    return when {
                        path.endsWith("/tts-preferences") -> json("""{"voice_id":"warm_narrator","speed":1,"target_lang":"zh-CN"}""")
                        path.endsWith("/ebook/tts") -> {
                            played.add(JsonParser.parseString(request.body.readUtf8()).asJsonObject["block_index"].asInt)
                            json("""{"status":"ready","cache_key":"test","format":"wav","source":"cache"}""")
                        }
                        path.endsWith("/tts/audio/test") -> {
                            // Silent mono PCM exercises the real decoder and playback completion callback.
                            val bytes = 8 * 16_000
                            val wav = okio.Buffer().writeUtf8("RIFF").writeIntLe(bytes + 36).writeUtf8("WAVEfmt ")
                                .writeIntLe(16).writeShortLe(1).writeShortLe(1).writeIntLe(8_000).writeIntLe(16_000)
                                .writeShortLe(2).writeShortLe(16).writeUtf8("data").writeIntLe(bytes).write(ByteArray(bytes))
                            MockResponse().setHeader("Content-Type", "audio/wav").setBody(wav)
                        }
                        path.endsWith("/ebook/translate") -> json("""{"status":"ready","translation":"河面上的光越过旧桥，洒在水面上。","source":"cache"}""")
                        path.endsWith("/books/river") -> json("""{"id":"river","title":"沿河而行","library_id":"fiction","authors":["林川"],
                            "has_ebook":true,"has_audiobook":false,"ebook_summary":{"format":"txt"}}""")
                        else -> base.dispatch(request)
                    }
                }
            }
            server.start()
            try {
                val login = compose.runOnIdle { vm.connect(server.url("/").toString(), "reader", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.waitUntil(5_000) { compose.onNodeWithTag("appearance-$theme").isDisplayed() }
                compose.runOnIdle {
                    vm.openArchiveHit(JsonObject().apply {
                        addProperty("kind", "ebook")
                        addProperty("book_id", "river")
                        addProperty("spine_index", 3)
                    })
                }
                compose.waitUntil(15_000) { body.isDisplayed() }
                // Both the old play slot and removing the spoken paragraph's indent reflowed the text.
                val bounds = body.fetchSemanticsNode().boundsInRoot
                val normal = body.layout()
                fun assertSameMeasure() {
                    val current = body.fetchSemanticsNode().boundsInRoot
                    val layout = body.layout()
                    assertEquals("Narration changed the left edge", bounds.left, current.left, 1f)
                    assertEquals("Narration changed the right edge", bounds.right, current.right, 1f)
                    assertEquals(normal.lineCount, layout.lineCount)
                    assertEquals(normal.layoutInput.style, layout.layoutInput.style)
                    for (i in 0 until normal.lineCount) {
                        assertEquals(normal.getLineStart(i), layout.getLineStart(i))
                        assertEquals(normal.getLineLeft(i), layout.getLineLeft(i), 1f)
                    }
                }
                auditShot("reader-before-narration", settle = true)
                compose.onNodeWithTag("book-reader-audio-toggle").assertIsDisplayed().performClick()
                compose.waitUntil(5_000) { played.isNotEmpty() }
                assertEquals(0, played.poll())
                compose.onNodeWithTag("reader-narration").assertIsDisplayed()
                compose.onNodeWithTag("book-reader-audio-toggle").assertDoesNotExist()
                compose.onNodeWithTag("narration-compare").assertDoesNotExist()
                assertSameMeasure()
                heading.assertIsSelected()
                val actions = body.fetchSemanticsNode().config[SemanticsActions.CustomActions]
                assertTrue(actions.any { it.label == uiString(R.string.narration_tap) })
                selectWord()
                compose.onNodeWithContentDescription(uiString(R.string.books_copy_selection)).assertIsDisplayed()
                compose.onNodeWithTag("narrate-selection").assertTextEquals(uiString(R.string.narration_tap)).performClick()
                toolbar.assertDoesNotExist()
                compose.waitUntil(5_000) { played.isNotEmpty() }
                assertEquals(2, played.poll())
                body.assertIsSelected()
                assertSameMeasure()
                auditShot("reader-narrating", settle = true)
                compose.onNodeWithTag("narration-options").performClick()
                compose.onNodeWithTag("reader-sleep-0").performScrollTo().performClick().assertIsSelected()
                compose.onNodeWithTag("reader-target-zh-CN").performScrollTo().assertIsSelected()
                compose.onNodeWithTag("narration-compare").performScrollTo().assertIsOff().performClick().assertIsOn()
                val closeOptions = compose.onNodeWithTag("reader-voice-close")
                closeOptions.performClick()
                compose.onNodeWithText(uiString(R.string.narration_end), substring = true).assertIsDisplayed()
                compose.onNodeWithTag("translate-2").performScrollTo().performClick()
                val translated = compose.onNodeWithText("河面上的光越过旧桥，洒在水面上。")
                compose.waitUntil(5_000) { translated.isDisplayed() }
                auditShot("reader", settle = true)
                compose.onNodeWithTag("translate-2").performClick()
                translated.assertDoesNotExist()
                compose.waitUntil(12_000) {
                    compose.onNode(hasTestTag("narration-play") and hasContentDescription(uiString(R.string.play))).isDisplayed()
                }
                assertTrue("Paragraph timer requested another paragraph", played.isEmpty())
                compose.onNodeWithTag("narration-play").performClick()
                compose.waitUntil(5_000) { played.isNotEmpty() }
                assertEquals(3, played.poll())
                val play = compose.onNodeWithTag("narration-play")
                compose.waitUntil(5_000) {
                    compose.onNode(hasTestTag("narration-play") and hasContentDescription(uiString(R.string.pause))).isDisplayed()
                }
                play.performClick()
                compose.onNodeWithTag("narration-options").performClick()
                val local = compose.onNodeWithTag("reader-engine-local")
                val worker = compose.onNodeWithTag("reader-engine-worker")
                local.performScrollTo().performClick().assertIsSelected()
                auditShot("reader-options", settle = true)
                compose.onNodeWithTag("reader-manage-models").performScrollTo().assertIsDisplayed().performClick()
                local.assertIsSelected()
                compose.onNodeWithTag("reader-model-speech").assertExists()
                auditShot("reader-models", settle = true)
                worker.performScrollTo().performClick().assertIsSelected()
                compose.onNodeWithTag("settings-back").performClick()
                worker.assertIsSelected()
                local.performScrollTo().performClick()
                closeOptions.performClick()

                // Local mode on an unsupported CPU or without downloads must not request worker audio.
                play.performClick()
                val reason = if (readerNativeSupported()) R.string.narration_no_model else R.string.narration_abi
                compose.waitUntil(5_000) { compose.onNodeWithText(uiString(reason)).isDisplayed() }
                compose.onNodeWithTag("narration-error").assert(hasAnyAncestor(hasTestTag("reader-narration")))
                assertTrue("Device-only mode requested worker audio", played.isEmpty())
                auditShot("reader-local-error", settle = true)
                compose.onNodeWithTag("narration-options").performClick()
                worker.performScrollTo().performClick()
                closeOptions.performClick()
                play.performClick()
                compose.waitUntil(5_000) { played.isNotEmpty() }
                assertEquals(3, played.poll())

                val session = vm.repository.session
                val context = compose.activity.applicationContext
                val prefs = AccountPreferences.forAccount(context, "reader", session.activeServerId, session.account?.id, emptySet())
                assertTrue(prefs.contains("voice:river"))
                assertEquals("worker", prefs.getString("engine:river", null))
                val cache = context.readerCacheRoot.resolve(checkNotNull(session.storageScope()))
                cache.mkdirs()
                cache.resolve("synthetic").writeText("private")
                compose.runOnIdle { vm.settings.appearance("system") }
                runBlocking { vm.logout().join() }
                assertTrue(!prefs.contains("voice:river") && !prefs.contains("engine:river"))
                assertTrue(!cache.exists())
            } finally {
                compose.runOnIdle {
                    vm.bookPlayback.stopAndClose()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    private fun withPagedReader(pdf: Boolean = false, check: (MusicViewModel, String) -> Unit) {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
        MockWebServer().use { server ->
            server.dispatcher = fixture(withProgress = true)
            server.start()
            try {
                val login = compose.runOnIdle { vm.connect(server.url("/").toString(), "reader", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.waitUntil(5_000) { compose.onNodeWithTag("appearance-$theme").isDisplayed() }
                compose.runOnIdle {
                    vm.openArchiveHit(JsonObject().apply {
                        addProperty("kind", "ebook")
                        addProperty("book_id", if (pdf) "atlas" else "letters")
                        if (pdf) addProperty("format", "pdf") else addProperty("spine_index", 3)
                    })
                }
                compose.waitUntil(15_000) {
                    if (pdf) compose.onNodeWithTag("pdf-surface").isDisplayed() else pager.isDisplayed() && body.isDisplayed()
                }
                check(vm, theme)
            } finally {
                compose.runOnIdle {
                    vm.bookPlayback.stopAndClose()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    private fun awaitSystemBars(visible: Boolean) {
        compose.waitUntil(5_000) {
            val insets = ViewCompat.getRootWindowInsets(compose.activity.window.decorView) ?: return@waitUntil false
            insets.isVisible(WindowInsetsCompat.Type.statusBars()) == visible &&
                insets.isVisible(WindowInsetsCompat.Type.navigationBars()) == visible
        }
    }

    @Test fun readerOwnsImmersiveBarsAndRestoresThemOnExit() = withPagedReader { _, _ ->
        awaitSystemBars(true)
        tapReader(.5f)
        topBar.assertDoesNotExist()
        awaitSystemBars(false)
        auditShot("reader-paged-full", settle = true)
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(5_000) { !stage.isDisplayed() }
        awaitSystemBars(true)
    }

    @Test fun landscapePlayerKeepsTheBarsHiddenWhenLeavingImmersiveReading() = withPagedReader { vm, _ ->
        tapReader(.5f)
        awaitSystemBars(false)
        compose.runOnIdle { vm.playerLandscape.value = true }
        try {
            compose.waitUntil(10_000) { stage.fetchSemanticsNode().boundsInRoot.let { it.width > it.height } }
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(5_000) { !stage.isDisplayed() }
            awaitSystemBars(false)
        } finally {
            compose.runOnIdle { vm.playerLandscape.value = false }
        }
        awaitSystemBars(true)
    }

    @Test fun scrollViewportAndCustomPaperReachTheSystemBars() = withPagedReader { vm, theme ->
        val tools = compose.onNodeWithContentDescription(uiString(R.string.books_tools))
        tools.performClick()
        compose.onNodeWithText(uiString(R.string.books_scroll)).performClick()
        tools.performClick()
        compose.waitUntil(5_000) { !pager.isDisplayed() }
        checkFullscreen(vm, "scroll")
        tapReader(.5f)
        awaitSystemBars(false)
        stage.performTouchInput { swipeUp(startY = height * .68f, endY = height * .27f, durationMillis = 650) }
        val view = stage.fetchSemanticsNode().boundsInRoot
        val text = compose.onAllNodes(hasText("", substring = true) and hasAnyAncestor(hasTestTag("book-reader-content")))
            .fetchSemanticsNodes().map { it.boundsInRoot }.filter { it.height > 0 }
        assertTrue("Text should scroll into the toolbar area: $text", text.any { it.top < view.top + view.height * .06f })
        auditShot("reader-scroll-midpage", settle = true)
        tapReader(.5f)
        awaitSystemBars(true)
        tools.performClick()
        compose.onNodeWithText(uiString(R.string.books_typography)).performClick()
        compose.onNodeWithText(uiString(R.string.reader_paper_custom)).performClick()
        val rgb = if (theme == "dark") listOf(47, 56, 66) else listOf(238, 225, 202)
        listOf(R.string.reader_paper_red, R.string.reader_paper_green, R.string.reader_paper_blue)
            .zip(rgb).forEach { (channel, value) ->
                compose.onNodeWithContentDescription(uiString(channel)).performSemanticsAction(SemanticsActions.SetProgress) { it(value.toFloat()) }
            }
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(5_000) { topBar.isDisplayed() && !compose.onNodeWithText(uiString(R.string.reader_paper_custom)).isDisplayed() }
        val inset = checkNotNull(ViewCompat.getRootWindowInsets(compose.activity.window.decorView))
            .getInsets(WindowInsetsCompat.Type.statusBars()).top
        val paper = android.graphics.Color.rgb(rgb[0], rgb[1], rgb[2])
        // SystemUI can still be presenting the last frame of the dimmed dialog.
        compose.waitUntil(5_000) {
            val screenshot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            val x = screenshot.width / 2
            val matches = screenshot.getPixel(x, inset + 1) == paper &&
                (inset == 0 || screenshot.getPixel(x, inset - 1) == paper)
            screenshot.recycle()
            matches
        }
        auditShot("reader-custom-paper-bars", settle = true)
    }

    // Exercise the actual reader and a supported device without installing a native model on x86.
    @Test fun missingModelLivesInTheReaderCardAfterScrolling() = withPagedReader { vm, _ ->
        val app = compose.activity.application as WildStringApplication
        val book = compose.runOnIdle { vm.shelf.bookDetails.getValue("letters") }
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(5_000) { !stage.isDisplayed() }
        val device = OnDeviceReader(cache = null, readyDirectory = { null }, supported = { true },
            locked = { false }, voiceBytes = { error("Cannot load a voice without a model") })
        val session = compose.runOnIdle {
            ReadingSession(app, app.narration, vm.repository, book, vm.readerModels,
                vm.repository.session.cacheScope(), device = device)
        }
        runBlocking { session.load(vm.repository.api().bookManifest(book.id)) }
        try {
            compose.runOnIdle {
                session.settings.save(session.settings.value.copy(mode = ReaderEngine.Local))
                session.narration.start(3, 1)
                vm.openArchiveHit(JsonObject().apply {
                    addProperty("kind", "ebook")
                    addProperty("book_id", book.id)
                    addProperty("spine_index", 3)
                })
            }
            val manage = compose.onNodeWithTag("narration-manage-models")
            compose.waitUntil(10_000) { manage.isDisplayed() && body.isDisplayed() }
            val card = compose.onNodeWithTag("reader-narration")
            val inside = hasAnyAncestor(hasTestTag("reader-narration"))
            compose.onNodeWithText(uiString(R.string.narration_no_model)).assert(inside)
            manage.assert(inside).assertIsEnabled()
            compose.onNodeWithTag("narration-play").assertDoesNotExist()
            val bounds = card.getBoundsInRoot()
            val follow = compose.onNodeWithTag("narration-follow")
            follow.assertDoesNotExist()
            auditShot("reader-missing-model", settle = true)
            stage.performTouchInput { swipeUp(startY = height * .58f, endY = height * .18f) }
            compose.waitUntil(5_000) { follow.isDisplayed() && !body.isDisplayed() }
            assertEquals(bounds, card.getBoundsInRoot())
            assertTrue(follow.getBoundsInRoot().bottom <= bounds.top)
            auditShot("reader-missing-model-follow", settle = true)
            follow.performClick()
            compose.waitUntil(5_000) { body.isDisplayed() && !follow.isDisplayed() }
            manage.performClick()
            compose.onNodeWithTag("reader-model-speech").assertExists()
            compose.onNodeWithTag("settings-back").performClick()
            manage.assertIsDisplayed()
        } finally {
            compose.runOnIdle { session.narration.close() }
        }
    }

    @Test fun editZonesOnCurrentPageAndTurnInTheMargins() = withPagedReader { _, theme ->
        val stamp = indicator.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        val editor = compose.onNodeWithTag("tap-zone-editor")
        fun edit() {
            compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
            compose.onNodeWithText(uiString(if (theme == "dark") R.string.books_night else R.string.books_day)).performClick()
            compose.onNodeWithText(uiString(R.string.books_typography)).performClick()
            compose.onNodeWithTag("edit-tap-zones").performClick()
            editor.assertIsDisplayed()
        }
        edit()
        val viewport = stage.fetchSemanticsNode().boundsInRoot
        assertEquals(viewport.width, editor.fetchSemanticsNode().boundsInRoot.width, 1f)
        compose.onNodeWithTag("tap-preset-28").performClick()
        val handle = compose.onNodeWithTag("tap-handle-left")
        handle.assertWidthIsAtLeast(48.dp).performTouchInput {
            swipe(center, center - Offset(viewport.width * .1f, 0f), 450)
        }
        val left = compose.onNodeWithTag("tap-percent-0")
        val right = compose.onNodeWithTag("tap-percent-2")
        right.assertTextEquals("28%")
        left.assert(!hasText("28%"))
        compose.onNodeWithTag("tap-swap").performClick()
        left.assertTextEquals("28%")
        compose.onNodeWithTag("tap-linked").performClick()
        handle.performTouchInput { swipe(center, center + Offset(viewport.width * .3f, 0f), 450) }
        left.assertTextEquals("40%")
        right.assertTextEquals("40%")
        compose.onNodeWithTag("tap-percent-1").assertTextEquals("20%")
        compose.onNodeWithTag("tap-preset-18").performClick()
        left.assertTextEquals("18%")
        right.assertTextEquals("36%")
        compose.onNodeWithTag("tap-percent-1").assertTextEquals("46%")
        compose.onNodeWithTag("tap-linked").assertIsNotSelected()
        auditShot("wave9f-zones", settle = true)
        compose.onNodeWithTag("tap-done").performClick()
        editor.assertDoesNotExist()
        indicator.assertTextEquals(stamp)
        tapReader(.68f)
        indicator.assertTextEquals(stamp.replaceFirst("1 /", "2 /"))
        tapReader(.03f)
        indicator.assertTextEquals(stamp)
        tapReader(.97f)
        indicator.assertTextEquals(stamp.replaceFirst("1 /", "2 /"))
        tapReader(.03f)
        tapReader(.5f)
        edit()
        right.assertTextEquals("36%")
        compose.onNodeWithText(uiString(R.string.tap_reset)).performClick()
        compose.onNodeWithTag("tap-done").performClick()
        selectWord()
        toolbar.assertIsDisplayed()
        tapReader(.97f)
        toolbar.assertDoesNotExist()
        indicator.assertTextEquals(stamp)
    }

    @Test fun padReaderKeepsContentsAndPrivateConversationAcrossRotation() = rotateReadingPanel(pdf = false)

    @Test fun padPdfUsesEditedZonesAndKeepsPrivateConversationAcrossRotation() = rotateReadingPanel(pdf = true)

    private fun rotateReadingPanel(pdf: Boolean) {
        val config = compose.activity.resources.configuration
        org.junit.Assume.assumeTrue(config.screenWidthDp >= 840 && config.screenHeightDp < 840)
        withPagedReader(pdf) { vm, _ ->
            val animations = vm.settings.state.value.interfaceAnimations
            compose.runOnIdle { vm.settings.interfaceAnimations(false) }
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val landscape = compose.activity.window.decorView.display.rotation
            fun rotate(narrow: Boolean) {
                assertTrue(automation.setRotation(if (narrow) (landscape + 1) % 4 else landscape))
                compose.waitUntil(10_000) {
                    (compose.activity.resources.configuration.screenWidthDp < 840) == narrow &&
                        compose.onNodeWithTag("book-reader-panel").isDisplayed()
                }
            }
            try {
                if (pdf) {
                    checkPdfZones()
                    compose.onNodeWithTag("pdf-ask").performClick()
                    compose.onNodeWithTag("pdf-ask-page").performClick()
                    compose.waitUntil(10_000) { compose.onNodeWithTag("reading-input").isDisplayed() }
                } else {
                    compose.onNodeWithContentDescription(uiString(R.string.books_contents)).performClick()
                    val query = compose.onNodeWithTag("book-contents-search")
                    query.performTextReplacement("旧桥")
                    rotate(true)
                    query.assertTextContains("旧桥")
                    rotate(false)
                    query.assertTextContains("旧桥")
                    compose.onNodeWithText(uiString(R.string.books_close)).performClick()
                    compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                    compose.onNodeWithText(uiString(R.string.ask_assistant)).performScrollTo().performClick()
                }
                compose.onNodeWithTag("reading-ephemeral-toggle").performClick()
                val input = compose.onNodeWithTag("reading-input")
                input.performTextReplacement("他们在哪里？")
                compose.onNodeWithTag("reading-send").performClick()
                val answer = compose.onNodeWithTag("reading-answer")
                compose.waitUntil(10_000) { answer.isDisplayed() }
                input.performTextReplacement("哪一座桥？")
                for (narrow in listOf(true, false)) {
                    rotate(narrow)
                    input.assertTextContains("哪一座桥？")
                    answer.assertTextContains("渡口旁。")
                }
            } finally {
                automation.setRotation(landscape)
                automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
                compose.runOnIdle { vm.settings.interfaceAnimations(animations) }
            }
        }
    }

    private fun checkPdfZones() {
        val page = compose.onNodeWithTag("pdf-page-number")
        val surface = compose.onNodeWithTag("pdf-surface")
        fun preset(left: Int) {
            compose.onNodeWithTag("pdf-gestures").performClick()
            compose.onNodeWithTag("edit-tap-zones").performClick()
            compose.onNodeWithTag("tap-preset-$left").performClick()
            compose.onNodeWithTag("tap-done").performClick()
        }
        preset(18)
        tapReader(.68f, surface)
        compose.waitUntil(5_000) { page.isDisplayed() && page.fetchSemanticsNode().config[SemanticsProperties.Text].single().text == "2 / 2" }
        // A double tap in a turn zone must zoom without changing pages. A subsequent edge tap
        // while zoomed must also keep the page, including in fit-width mode.
        surface.performTouchInput { doubleClick(Offset(width * .10f, centerY)) }
        compose.waitUntil(5_000) { compose.onNodeWithText(uiString(R.string.pdf_width)).isDisplayed() }
        tapReader(.1f, surface)
        SystemClock.sleep(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 100)
        page.assertTextEquals("2 / 2")
        compose.onNodeWithTag("pdf-zoom").performClick()
        compose.onNodeWithTag("pdf-scale-1.0").performClick()
        tapReader(.1f, surface)
        compose.waitUntil(5_000) { page.fetchSemanticsNode().config[SemanticsProperties.Text].single().text == "1 / 2" }
        preset(28)
    }

    @Test fun rapidPageTapsAdvanceFromTheTargetAndSnapWithReducedMotion() = withPagedReader { vm, _ ->
        val pages = indicator.fetchSemanticsNode().config[SemanticsProperties.Text].single().text.substringAfter(" / ").toInt()
        assertTrue("Expected a multi-page chapter", pages >= 2)
        val initial = body.fetchSemanticsNode().positionInRoot.x
        val animations = vm.settings.state.value.interfaceAnimations
        val clock = compose.mainClock
        fun tap(x: Float) = pager.performTouchInput { click(Offset(width * x, centerY)) }
        try {
            compose.runOnIdle { vm.settings.interfaceAnimations(true) }
            compose.waitForIdle()
            clock.autoAdvance = false
            tap(.97f)
            repeat(5) { clock.advanceTimeByFrame() }
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                indicator.assertTextEquals("1 / $pages")
                assertTrue("First page must already be moving", body.fetchSemanticsNode().positionInRoot.x < initial)
            }
            // Even a large tablet with only two pages must be able to reverse mid-turn.
            val thirdPage = pages > 2
            tap(if (thirdPage) .97f else .03f)
            clock.advanceTimeBy(320)
            indicator.assertTextEquals("${if (thirdPage) 3 else 1} / $pages")
            clock.autoAdvance = true
            compose.runOnIdle { vm.settings.interfaceAnimations(false) }
            compose.waitForIdle()
            clock.autoAdvance = false
            tap(if (thirdPage) .03f else .97f)
            clock.advanceTimeByFrame()
            indicator.assertTextEquals("2 / $pages")
        } finally {
            clock.autoAdvance = true
            compose.runOnIdle { vm.settings.interfaceAnimations(animations) }
        }
    }

    @Test fun pagedTapsKeepTextStableWithAndWithoutAudio() = withPagedReader { vm, theme ->
        val pages = indicator.fetchSemanticsNode().config[SemanticsProperties.Text].single().text.substringAfter(" / ").toInt()
        assertTrue("Expected a multi-page chapter", pages > 1)
        indicator.assertTextEquals("1 / $pages")
        val initial = pager.fetchSemanticsNode().boundsInRoot
        checkFullscreen(vm, "tap")
        val controls = listOf(
            R.string.books_back, R.string.books_contents,
            R.string.books_companion_audio, R.string.books_tools,
        ).map {
            compose.onNode(hasContentDescription(uiString(it)) and hasAnyAncestor(hasTestTag("book-reader-top-bar")))
                .assertHasClickAction().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).getBoundsInRoot()
        }
        assertTrue(controls.zipWithNext().all { (a, b) -> a.right <= b.left && a.top == b.top })
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        val inTools = hasAnyAncestor(hasTestTag("book-reader-tools"))
        compose.onNode(inTools and hasText(uiString(R.string.books_search))).assertHasClickAction()
        for (label in listOf(R.string.books_listen, R.string.books_companion_audio)) {
            compose.onNode(inTools and (hasText(uiString(label)) or hasContentDescription(uiString(label)))).assertDoesNotExist()
        }
        compose.onNode(inTools and hasText(uiString(R.string.ask_assistant))).assertHasClickAction()
        compose.onNodeWithText(uiString(R.string.books_pages)).assertIsSelected().performClick().assertIsSelected()
        compose.onNodeWithText(uiString(R.string.books_scroll)).assertIsNotSelected()
        compose.onNodeWithText(uiString(if (theme == "dark") R.string.books_night else R.string.books_day))
            .performClick().assertIsSelected()
        auditShot("reader-tools", settle = true)
        compose.onNodeWithTag("book-reader-tools-backdrop").performTouchInput { click(Offset(4f, centerY)) }
        compose.onNodeWithTag("book-reader-tools").assertDoesNotExist()
        topBar.assertIsDisplayed()
        indicator.assertTextEquals("1 / $pages")
        tapReader(0.85f)
        topBar.assertDoesNotExist()
        indicator.assertTextEquals("2 / $pages")
        auditShot("reader-tap-right", settle = true)
        tapReader(0.5f)
        topBar.assertIsDisplayed()
        indicator.assertTextEquals("2 / $pages")
        tapReader(0.15f)
        topBar.assertDoesNotExist()
        indicator.assertTextEquals("1 / $pages")
        auditShot("reader-tap-left", settle = true)
        tapReader(0.5f)
        topBar.assertIsDisplayed()
        indicator.assertTextEquals("1 / $pages")

        // Prepare a paused companion. Showing its controls must not require a media stream.
        compose.runOnIdle { vm.bookPlayback.open(vm.shelf.bookDetails.getValue("letters"), autoplay = false) }
        compose.waitUntil(10_000) { vm.bookPlayback.state.value.activeChapter != null }
        compose.onNodeWithTag("book-reader-audio-toggle").performClick()
        val audio = compose.onNodeWithTag("book-reader-audio-bar")
        compose.waitUntil(5_000) { audio.isDisplayed() }
        val pagerBounds = pager.fetchSemanticsNode().boundsInRoot
        val audioBounds = audio.fetchSemanticsNode().boundsInRoot
        assertTrue("Pager $pagerBounds overlaps audio bar $audioBounds", pagerBounds.bottom <= audioBounds.top)
        assertTrue(pagerBounds.bottom < initial.bottom)
        checkFullscreen(vm, "tap-audio")
        assertEquals(pagerBounds, pager.fetchSemanticsNode().boundsInRoot)
        audio.assertIsDisplayed()
        compose.onNodeWithTag("book-reader-audio-hide").performClick()
        audio.assertDoesNotExist()
        assertEquals(initial, pager.fetchSemanticsNode().boundsInRoot)
        indicator.assertTextEquals("1 / $pages")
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
                val paired = compose.onNodeWithTag("book-card-paired")
                compose.waitUntil(10_000) { paired.isDisplayed() }
                for (label in listOf(
                    uiString(R.string.books_read_to, "第一章 旧桥"),
                    uiString(R.string.books_listened_to, "第二章 · 12:36"),
                )) {
                    val progress = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                    assertTrue("Clipped progress: $label", !progress.layout().didOverflowHeight)
                }
                val phone = compose.onNodeWithTag("bottom-navigation").isDisplayed()
                val listen = compose.onNodeWithTag("book-card-resume-paired")
                val read = compose.onNodeWithTag("book-card-resume-paired-secondary")
                val minimumTouch = with(compose.density) { 48.dp.toPx() } - 1f
                val (left, right) = listOf(read, listen).map { action ->
                    val touch = action.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                        .fetchSemanticsNode().touchBoundsInRoot
                    assertTrue("Resume target $touch", touch.width >= minimumTouch && touch.height >= minimumTouch)
                    touch
                }
                read.assertContentDescriptionEquals(uiString(R.string.books_continue_reading, pairedTitle))
                listen.assertContentDescriptionEquals(uiString(R.string.books_continue_listening, pairedTitle))
                val title = compose.onNodeWithText(pairedTitle, useUnmergedTree = true)
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val artwork = compose.onNodeWithTag("book-card-paired-cover", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertEquals("Portrait cover ratio", artwork.width * 1.5f, artwork.height, 1f)
                assertTrue("Cover $artwork, title $title, read $left, listen $right",
                    artwork.bottom <= title.top && left.top >= artwork.top && left.right <= right.left && right.right <= artwork.right)
                assertEquals(left.center.y, right.center.y, 1f)
                val first = paired.fetchSemanticsNode()
                val pairedHeight = first.size.height
                if (!phone) {
                    val cards = compose.onAllNodes(
                        hasTestTag("book-card-river") or hasText("河边随笔", substring = true),
                    ).fetchSemanticsNodes()
                    assertTrue("Expected a second shelf row", cards.any { it.boundsInRoot.top >= first.boundsInRoot.bottom })
                    // A row at the viewport edge can be partially clipped.
                    cards.forEach { assertEquals("Shelf card ${it.boundsInRoot}", pairedHeight, it.size.height) }
                }
                auditShot("bookshelf")
                compose.onNodeWithTag("books-grid").performScrollToNode(hasTestTag("series-card-resume-河畔故事"))
                val upload = compose.onNodeWithTag("books-upload-button")
                if (phone) {
                    upload.assertIsDisplayed().assertIsEnabled().assertContentDescriptionEquals(uiString(R.string.books_upload))
                    compose.onNodeWithTag("nav-profile").assertIsDisplayed()
                    val more = compose.onNodeWithTag("books-more")
                    compose.waitUntil(5_000) { vm.agent.inbox.value.unread == 3 }
                    more.assert(hasStateDescription(uiString(R.string.settings_unread, 3))).performClick()
                    compose.onNodeWithTag("open-notifications").assertTextContains("3")
                    for (tag in listOf("nav-assistant", "books-settings")) {
                        compose.onNodeWithTag(tag).assertIsDisplayed().assertHasClickAction()
                    }
                    compose.waitForIdle()
                    auditShot("bookshelf-more")
                    androidx.test.espresso.Espresso.pressBack()
                } else {
                    val series = compose.onNodeWithTag("series-card-河畔故事").assertIsDisplayed()
                    assertEquals(pairedHeight, series.fetchSemanticsNode().size.height)
                    upload.assertIsDisplayed()
                    compose.onNodeWithTag("books-more").assertDoesNotExist()
                }
                compose.onNodeWithTag("series-card-resume-河畔故事").assertIsDisplayed()
                    .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                val status = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(uiString(R.string.books_status_in_progress), useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(status) }
                assertEquals(1, status.single().lineCount)
                assertTrue(!status.single().isLineEllipsized(0))
                val controls = if (phone) {
                    listOf("books-search-mode-books", "books-search-mode-notes", "books-open-filters")
                } else {
                    listOf("books-status-filter", "books-series-filter", "books-group-series-toggle")
                }
                val chips = controls.map { tag ->
                    val chip = compose.onNodeWithTag(tag)
                    if (!phone) chip.performScrollTo()
                    val node = chip.assertIsDisplayed().assertHasClickAction().fetchSemanticsNode()
                    val touch = node.touchBoundsInRoot
                    assertTrue("$tag touch $touch", touch.width >= minimumTouch && touch.height >= minimumTouch)
                    if (phone) touch else node.boundsInRoot
                }
                chips.drop(1).forEach {
                    assertEquals(chips.first().top, it.top, 1f)
                    assertEquals(chips.first().bottom, it.bottom, 1f)
                }
                if (phone) {
                    assertTrue("Overlapping shelf controls: $chips", chips.zipWithNext().all { (a, b) -> a.right <= b.left + 1f })
                    val bar = compose.onNodeWithTag("books-filters").assertHeightIsEqualTo(64.dp)
                    val grid = compose.onNodeWithTag("books-grid")
                    val listTop = grid.getBoundsInRoot().top
                    assertEquals(bar.getBoundsInRoot().bottom, listTop)
                    val open = compose.onNodeWithTag("books-open-search")
                    val input = compose.onNodeWithTag("books-search")
                    input.assertDoesNotExist()
                    grid.performScrollToNode(hasTestTag("book-card-extra-6"))
                    val anchor = compose.onNodeWithTag("book-card-extra-6")
                    val origin = anchor.getBoundsInRoot().top
                    open.performClick()
                    input.assertIsFocused().performTextReplacement("沿河")
                    assertEquals(listTop, grid.getBoundsInRoot().top)
                    book.assertIsDisplayed()
                    anchor.assertDoesNotExist()
                    auditShot("bookshelf-search")
                    compose.onNodeWithContentDescription(uiString(R.string.clear_search)).performClick()
                    input.assertTextContains("")
                    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                    input.assertDoesNotExist()
                    assertEquals(origin, anchor.getBoundsInRoot().top)
                    val filters = compose.onNodeWithTag("books-open-filters")
                    filters.assertIsDisplayed().performClick()
                    compose.onNodeWithTag("books-apply-filters").assertIsDisplayed()
                    InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 5_000)
                    auditShot("books-filter-dialog")
                    compose.onNodeWithTag("books-status-filter").performClick()
                    compose.onNodeWithText(uiString(R.string.books_status_finished)).performClick()
                    compose.onNodeWithText(uiString(R.string.cancel)).performClick()
                    compose.onNodeWithTag("books-grid").assertIsDisplayed()
                    filters.performClick()
                    compose.onNodeWithText(uiString(R.string.books_all_statuses)).assertIsDisplayed().performClick()
                    compose.onNodeWithText(uiString(R.string.books_status_finished)).performClick()
                    compose.onNodeWithTag("books-apply-filters").performClick()
                    compose.onNodeWithText(uiString(R.string.books_empty)).assertDoesNotExist()
                    val reset = compose.onNodeWithTag("books-clear-filters")
                    reset.assertIsDisplayed()
                    compose.onNodeWithText(uiString(R.string.books_no_matches)).assertIsDisplayed()
                    auditShot("books-filter-empty")
                    compose.onNodeWithTag("books-search-mode-notes").performClick()
                    filters.assertDoesNotExist()
                    open.performClick()
                    input.assertIsFocused().performTextReplacement("旧桥")
                    compose.waitUntil(5_000) { compose.onNodeWithTag("books-note-hit-river-hit").isDisplayed() }
                    InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 3_000)
                    auditShot("bookshelf-notes")
                    compose.onNodeWithTag("books-close-search").performClick()
                    compose.onNodeWithTag("books-search-mode-notes").assertIsSelected()
                    compose.onNodeWithTag("books-search-mode-books").performClick()
                    filters.assertContentDescriptionEquals(uiString(R.string.books_filters) + " · " + uiString(R.string.books_status_finished))
                    reset.performClick()
                    compose.onNodeWithTag("books-grid").assertIsDisplayed()
                } else {
                    fun chipFontSize(labelRes: Int): Float {
                        val result = mutableListOf<TextLayoutResult>()
                        compose.onNodeWithText(uiString(labelRes), useUnmergedTree = true)
                            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
                        return result.single().layoutInput.style.fontSize.value
                    }
                    val expectedChipFontSize = chipFontSize(R.string.books_all_statuses)
                    assertEquals(expectedChipFontSize, chipFontSize(R.string.books_all_series), 0.1f)
                    assertEquals(expectedChipFontSize, chipFontSize(R.string.books_group_series_toggle), 0.1f)
                }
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
                checkFullscreen(vm, "scroll")
                tapReader(0.5f, body)
                topBar.assertDoesNotExist()
                body.assertIsDisplayed()
                tapReader(0.5f, body)
                topBar.assertIsDisplayed()
                body.assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                compose.onNodeWithText(uiString(R.string.books_typography)).performClick()
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("book-reader-tools").fetchSemanticsNodes().isEmpty() }
                auditShot("reader-settings")
                val custom = compose.onNodeWithText(uiString(R.string.reader_paper_custom))
                custom.performClick().assertIsSelected()
                for (channel in listOf(R.string.reader_paper_red, R.string.reader_paper_green, R.string.reader_paper_blue)) {
                    compose.onNodeWithContentDescription(uiString(channel))
                        .performSemanticsAction(SemanticsActions.SetProgress) { it(64f) }
                }
                auditShot("reader-custom-paper")
                assertTrue(body.layout().layoutInput.style.color.luminance() > .8f)
                val warm = compose.onNodeWithText(uiString(R.string.reader_paper_warm))
                warm.performClick().assertIsSelected()
                assertTrue(body.layout().layoutInput.style.color.luminance() < .1f)
                compose.onNodeWithText(uiString(R.string.books_indent_value, 2)).performScrollTo().assertIsDisplayed()
                val decreaseIndent = uiString(R.string.books_decrease, uiString(R.string.books_indent))
                compose.onNodeWithContentDescription(decreaseIndent).performClick()
                compose.onNodeWithText(uiString(R.string.books_indent_value, 1)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.books_type_reset)).performScrollTo().performClick()
                warm.performScrollTo().assertIsSelected()
                androidx.test.espresso.Espresso.pressBack()
                assertEquals(barHeight() + 12f, inset(), 1f)
                auditShot("reader-warm-paper")
                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                val day = compose.onNodeWithText(uiString(R.string.books_day)).assertIsSelected()
                compose.onNodeWithText(uiString(R.string.books_night)).assertIsNotSelected().performClick().assertIsSelected()
                day.assertIsNotSelected()
                compose.onNodeWithText(uiString(R.string.books_typography)).performClick()
                custom.assertIsSelected()
                compose.onNodeWithText(uiString(if (appearance == "dark") R.string.reader_paper_night else R.string.reader_paper_white)).performClick()
                compose.onNodeWithText(uiString(R.string.books_close)).performClick()
                compose.waitForIdle()
                val footer = compose.onNodeWithTag("book-reader-chapter-footer")
                val center = compose.onNodeWithTag("book-reader-chapter-indicator")
                assertEquals(footer.fetchSemanticsNode().boundsInRoot.center.x, center.fetchSemanticsNode().boundsInRoot.center.x, 1f)
                center.assertTextEquals("2 / 3")
                val instrument = InstrumentationRegistry.getInstrumentation()
                compose.waitForKeyWindow(center)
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
                val contents = compose.onNodeWithContentDescription(uiString(R.string.books_contents))
                contents.performClick()
                compose.onNodeWithText("第一季").assertIsDisplayed()
                auditShot("reader-contents")
                compose.onNodeWithText("第二卷 渡口").performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onNodeWithText("After the river").isDisplayed() }
                compose.onNodeWithTag("book-reader-jump-notice").assertDoesNotExist()
                contents.performClick()
                compose.onNodeWithText("第一季").performClick()
                compose.waitUntil(10_000) { body.isDisplayed() }
                compose.onNodeWithTag("book-reader-jump-notice").assertDoesNotExist()
                center.assertTextEquals("2 / 3")
                assertEquals(1, firstChapterReads.get())
                contents.performClick()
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
                androidx.test.espresso.Espresso.pressBack()
                toolbar.assertDoesNotExist()
                assertEquals(barHeight() + 12f, inset(), 1f)

                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                val scroll = compose.onNodeWithText(uiString(R.string.books_scroll)).assertIsSelected()
                compose.onNodeWithText(uiString(R.string.books_pages)).assertIsNotSelected().performClick().assertIsSelected()
                scroll.assertIsNotSelected()
                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                pager.assertIsDisplayed()
                compose.waitForKeyWindow(pager)
                instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
                compose.waitUntil(5_000) { compose.onNodeWithText("After the river").isDisplayed() }
                instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
                compose.waitUntil(5_000) { body.isDisplayed() }
                checkFullscreen(vm, "pages", animate = false)
                tapReader(0.85f)
                compose.waitUntil(5_000) { compose.onNodeWithText("After the river").isDisplayed() }
                topBar.assertDoesNotExist()
                tapReader(0.85f)
                compose.onNodeWithText("After the river").assertIsDisplayed()
                topBar.assertDoesNotExist()
                tapReader(0.15f)
                compose.waitUntil(5_000) { body.isDisplayed() }
                topBar.assertDoesNotExist()
                tapReader(0.5f)
                topBar.assertIsDisplayed()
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
                tapReader(0.85f)
                toolbar.assertDoesNotExist()
                topBar.assertIsDisplayed()
                body.assertIsDisplayed()
                pager.performTouchInput {
                    // Keep the page swipe distinct from the tap that dismissed selection.
                    advanceEventTime(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
                    swipeLeft()
                }
                compose.waitUntil(10_000) { compose.onAllNodesWithText("After the river").fetchSemanticsNodes().isNotEmpty() }
                DiagnosticLog.enable(true)
                compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                androidx.test.espresso.Espresso.pressBack()
                compose.onNodeWithTag("book-reader-tools").assertDoesNotExist()
                stage.assertIsDisplayed()
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(5_000) { !stage.isDisplayed() && compose.onNodeWithTag("book-progress-actions").isDisplayed() }
                val log = DiagnosticLog.report()
                assertEquals(listOf("reader.back system_tools", "reader.back system_exit", "reader exit"),
                    log.lineSequence().map { it.substringAfter("  ") }.filter { it.startsWith("reader") }.toList())
                assertTrue(!log.contains("After the river"))
            } finally {
                DiagnosticLog.enable(false)
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test fun narrationAndExistingMediaServicesPauseOneAnotherWithoutAReaderPage() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val host = (compose.activity.application as WildStringApplication).narration
        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        val song = Track("song", "合成测试", listOf("林川"), "渡口", 12000, format = "mp3")
        val ebook = BookSummary("river", "沿河而行", null, listOf("林川"), "fiction", true, false)
        MockWebServer().use { server ->
            val base = fixture(withProgress = true)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    return when {
                        path.endsWith("/ebook/tts") -> json("""{"status":"ready","cache_key":"test"}""")
                        path.endsWith("/tts/audio/test") || path.endsWith("/stream") ->
                            audioStreamFixture(request, audio, "audio/mpeg", "\"audio\"")
                        path.endsWith("/tracks/song") -> json(com.google.gson.Gson().toJson(song))
                        path.endsWith("/listening") -> json("{}")
                        else -> base.dispatch(request)
                    }
                }
            }
            server.start()
            try {
                val login = compose.runOnIdle {
                    vm.settings.quality(0)
                    vm.connect(server.url("/").toString(), "reader", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading &&
                    compose.runOnIdle { vm.controller != null } }
                val book = compose.runOnIdle { host.open(vm.repository, ebook, vm.readerModels) }
                runBlocking { book.load(vm.repository.api().bookManifest(ebook.id)) }
                compose.runOnIdle { vm.play(listOf(song)) }
                compose.waitUntil(10_000) { compose.runOnIdle { host.music?.isPlaying == true } }
                compose.runOnIdle { book.narration.start(3, 0) }
                compose.waitUntil(10_000) {
                    !book.narration.loading && book.narration.playing && !book.narration.buffering &&
                        compose.runOnIdle { host.music?.playWhenReady == false }
                }
                compose.runOnIdle { vm.controller!!.play() }
                compose.waitUntil(10_000) { !host.active && compose.runOnIdle { host.music?.isPlaying == true } }
                compose.runOnIdle { book.narration.toggle(3, 0) }
                compose.waitUntil(10_000) { host.active && compose.runOnIdle { host.music?.playWhenReady == false } }
                compose.runOnIdle {
                    vm.bookPlayback.open(ebook.copy(id = "letters", hasAudiobook = true), autoplay = true)
                }
                compose.waitUntil(10_000) { !host.active && compose.runOnIdle { host.audiobook?.isPlaying == true } }
                compose.runOnIdle { book.narration.toggle(3, 0) }
                compose.waitUntil(10_000) { host.active && compose.runOnIdle { host.audiobook?.playWhenReady == false } }
                compose.runOnIdle { vm.repository.session.invalidate() }
                compose.waitUntil(5_000) { host.session == null && !book.narration.active }
            } finally {
                compose.runOnIdle {
                    host.session?.narration?.close()
                    vm.bookPlayback.stopAndClose()
                    vm.controller?.stop()
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test fun narrationReconnectsToForegroundSessionAndGroupedVoices() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val app = compose.activity.application as WildStringApplication
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
        val notifications = app.getSystemService(android.app.NotificationManager::class.java)
        val positions = LinkedBlockingQueue<Int>()
        val allowAudio = java.util.concurrent.CountDownLatch(1)
        val listening = LinkedBlockingQueue<String>()
        fun notification() = notifications.activeNotifications.firstOrNull { it.id == 1003 }?.notification
        fun open() {
            compose.runOnIdle {
                vm.openArchiveHit(JsonObject().apply {
                    addProperty("kind", "ebook")
                    addProperty("book_id", "river")
                    addProperty("spine_index", 3)
                })
            }
            compose.waitUntil(15_000) { stage.isDisplayed() }
        }
        MockWebServer().use { server ->
            val base = fixture(withProgress = true)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    return when {
                        path.endsWith("/tts-preferences") -> json("""{"voice_id":"warm_narrator","speed":1,"target_lang":"en"}""")
                        path.endsWith("/ebook/tts") -> json("""{"status":"ready","cache_key":"test"}""")
                        path.endsWith("/tts/audio/test") -> {
                            allowAudio.await(15, TimeUnit.SECONDS)
                            val bytes = 60 * 16_000
                            val wav = okio.Buffer().writeUtf8("RIFF").writeIntLe(bytes + 36).writeUtf8("WAVEfmt ")
                                .writeIntLe(16).writeShortLe(1).writeShortLe(1).writeIntLe(8_000).writeIntLe(16_000)
                                .writeShortLe(2).writeShortLe(16).writeUtf8("data").writeIntLe(bytes).write(ByteArray(bytes))
                            MockResponse().setHeader("Content-Type", "audio/wav").setBody(wav)
                        }
                        path.endsWith("/books/river") -> json("""{"id":"river","title":"沿河而行","language":"zh-CN","library_id":"fiction",
                            "authors":["林川"],"has_ebook":true,"has_audiobook":false,"ebook_summary":{"format":"txt"}}""")
                        path.endsWith("/ebook/manifest") -> json("""{"sha256":"river","chapters":[
                            {"spine_index":0,"title":"序言"},{"spine_index":1,"title":"卷一"},
                            {"spine_index":2,"title":"第一章"},{"spine_index":3,"title":"第二章 五十年后"}]}""")
                        path.endsWith("/chapters/3") -> {
                            val blocks = List(52) { i ->
                                val text = listOf("渡口的灯刚熄，第一班船沿着旧桥缓缓驶来。", next,
                                    "白鸟忽然一起飞向上游，岸上有人喊起我的名字。", "河面吹来的风掀开了信纸，又轻轻把它放下。")[i % 4]
                                """{"block_index":$i,"tag":"p","text":"$text"}"""
                            }
                            json("""{"title":"第一章 旧桥","blocks":[${blocks.joinToString()}]}""")
                        }
                        path.endsWith("/reading-progress") && request.method == "PUT" -> {
                            positions.add(JsonParser.parseString(request.body.readUtf8()).asJsonObject["block_index"].asInt)
                            json("""{"version":2,"spine_index":3}""")
                        }
                        path.endsWith("/listening-progress") && request.method == "PUT" -> {
                            listening.add(path)
                            json("{}")
                        }
                        else -> base.dispatch(request)
                    }
                }
            }
            server.start()
            try {
                val login = compose.runOnIdle { vm.connect(server.url("/").toString(), "reader", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.waitUntil(5_000) { compose.onNodeWithTag("appearance-$theme").isDisplayed() }
                open()
                compose.waitUntil(10_000) { compose.onNode(hasTestTag("book-reader-audio-toggle") and isEnabled()).isDisplayed() }
                val title = compose.onNode(hasText("第二章 五十年后") and hasAnyAncestor(hasTestTag("book-reader-top-bar")))
                val titleOrigin = title.fetchSemanticsNode().boundsInRoot.topLeft
                assertTrue(!title.layout().hasVisualOverflow)
                compose.onNodeWithTag("book-reader-audio-toggle").performClick()
                compose.waitUntil(10_000) { notification() != null && app.narration.session?.narration?.loading == true }
                assertEquals(titleOrigin, title.fetchSemanticsNode().boundsInRoot.topLeft)
                assertTrue(!title.layout().hasVisualOverflow)
                val session = checkNotNull(app.narration.session)
                val note = checkNotNull(notification())
                assertTrue(note.flags and android.app.Notification.FLAG_FOREGROUND_SERVICE != 0)
                @Suppress("DEPRECATION")
                val token = checkNotNull(note.extras.getParcelable<android.media.session.MediaSession.Token>(android.app.Notification.EXTRA_MEDIA_SESSION))
                val controller = android.media.session.MediaController(app, token)
                val controls = controller.transportControls
                val actions = checkNotNull(controller.playbackState).actions
                assertEquals(0L, actions and (PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND))
                assertEquals("沿河而行", controller.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE))
                allowAudio.countDown()
                compose.waitUntil(5_000) { session.narration.playing }
                controls.skipToNext()
                compose.waitUntil(5_000) { positions.contains(1) }
                controls.skipToPrevious()
                compose.waitUntil(5_000) { session.narration.current?.block?.index == 0 && session.narration.playing }
                controls.pause()
                compose.waitUntil(5_000) { !session.narration.active }
                controls.play()
                compose.waitUntil(5_000) { session.narration.playing }
                val follow = compose.onNodeWithTag("narration-follow")
                stage.performTouchInput { swipeUp(startY = height * .65f, endY = height * .25f) }
                compose.waitUntil(5_000) { follow.isDisplayed() }
                compose.onNodeWithTag("narration-next").assertIsEnabled().performClick()
                compose.waitUntil(5_000) { session.narration.current?.block?.index == 1 && session.narration.playing }
                follow.assertDoesNotExist()
                compose.onNode(isSelected() and hasText(next)).assertIsDisplayed()
                compose.onNodeWithTag("narration-previous").assertIsEnabled().performClick()
                compose.waitUntil(5_000) { session.narration.current?.block?.index == 0 && session.narration.playing }
                // D10A: the side zones still turn pages, and the centre restores the controls.
                val first = compose.onNode(isSelected() and hasText("渡口的灯刚熄，第一班船沿着旧桥缓缓驶来。"))
                first.assertIsDisplayed()
                tapReader(.85f)
                compose.waitUntil(5_000) { !first.isDisplayed() }
                tapReader(.15f)
                compose.waitUntil(5_000) { first.isDisplayed() }
                compose.onNodeWithTag("reader-narration").assertDoesNotExist()
                tapReader(.5f)
                compose.waitUntil(5_000) { compose.onNodeWithTag("reader-narration").isDisplayed() }
                assertEquals(0, session.narration.current?.block?.index)
                compose.onNodeWithTag("narration-settings").performClick()
                compose.onNodeWithTag("reader-voice-picker").assertIsDisplayed()
                auditShot("narration-settings", settle = true)
                compose.onNodeWithTag("reader-voice-picker").performClick()
                compose.onNodeWithTag("reader-voices-zh").assertIsDisplayed()
                compose.onNodeWithTag("reader-voice-zh_male_1").performClick().assertIsSelected()
                auditShot("narration-voices-zh", settle = true)
                for (voice in com.wildstring.app.data.ReaderVoice.entries) {
                    compose.onNodeWithTag("reader-voice-${voice.id}").performScrollTo().assertIsDisplayed()
                }
                auditShot("narration-voices-en", settle = true)
                compose.onNodeWithTag("reader-voice-back").performClick()
                compose.onNodeWithTag("reader-voice-close").performClick()
                compose.waitUntil(5_000) { compose.onNodeWithTag("narration-play").isDisplayed() }
                follow.assertDoesNotExist()
                val card = compose.onNodeWithTag("reader-narration")
                val originalCard = card.fetchSemanticsNode().boundsInRoot
                auditShot("narration-bar", settle = true)
                stage.performTouchInput { swipeUp(startY = height * .65f, endY = height * .25f) }
                compose.waitUntil(5_000) { follow.isDisplayed() }
                assertEquals(originalCard, card.fetchSemanticsNode().boundsInRoot)
                val chip = follow.fetchSemanticsNode().boundsInRoot
                assertTrue(chip.bottom <= originalCard.top)
                assertEquals(originalCard.right, chip.right, 1f)
                auditShot("narration-follow", settle = true)
                follow.performClick()
                follow.assertDoesNotExist()
                compose.waitUntil(5_000) { first.isDisplayed() && session.narration.following }
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(5_000) { !stage.isDisplayed() }
                val scenario = compose.activityRule.scenario
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                val screenOff = InstrumentationRegistry.getArguments().getString("auditScreenOff") == "true"
                val power = app.getSystemService(android.os.PowerManager::class.java)
                fun sendKey(key: String) {
                    val result = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent $key")
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(result).use { it.readBytes() }
                }
                try {
                    if (screenOff) {
                        sendKey("KEYCODE_SLEEP")
                        compose.waitUntil(5_000) { !power.isInteractive }
                    }
                    controls.skipToNext()
                    compose.waitUntil(5_000) { session.narration.current?.block?.index == 1 && session.narration.playing }
                } finally {
                    if (screenOff) {
                        sendKey("KEYCODE_WAKEUP")
                        sendKey("KEYCODE_MENU")
                    }
                    scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                }
                compose.activityRule.scenario.recreate()
                open()
                compose.waitUntil(10_000) { compose.onNodeWithTag("reader-narration").isDisplayed() }
                assertTrue(app.narration.session === session)
                assertTrue(session.narration.playing && session.narration.following)
                assertEquals(1, session.narration.current?.block?.index)
                assertTrue(listening.isEmpty())
                auditShot("narration-rejoined", settle = true)
                compose.onNodeWithTag("narration-close").performClick()
                compose.waitUntil(5_000) { app.narration.session == null && notification() == null }
            } finally {
                allowAudio.countDown()
                compose.runOnIdle {
                    app.narration.session?.narration?.close()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    private fun fixture(withProgress: Boolean = false, shelf: String? = null) = object : Dispatcher() {
        val firstContents = java.util.concurrent.atomic.AtomicBoolean(!withProgress)
        val firstNotes = java.util.concurrent.atomic.AtomicBoolean(true)
        val firstInkSearch = java.util.concurrent.atomic.AtomicBoolean(true)
        val firstEbookSearch = java.util.concurrent.atomic.AtomicBoolean(true)
        val firstConsentWrite = java.util.concurrent.atomic.AtomicBoolean(true)
        val consent = java.util.concurrent.atomic.AtomicBoolean(false)
        val paired = """{"id":"paired","title":"$pairedTitle","library_id":"fiction","authors":["林川"],"has_ebook":true,"has_audiobook":true,
            "progress_status":"in_progress","resume_kind":"listening",
            "reading_progress":{"spine_index":3,"chapter_title":"第一章 旧桥","overall_ratio":0.24,"updated_at":100},
            "listening_progress":{"chapter_index":4,"chapter_title":"第二章","chapter_position_ms":756000,"overall_ratio":0.56,"updated_at":200}}"""
        val book = if (withProgress) """{"id":"river","title":"沿河而行","library_id":"fiction","authors":["林川"],"has_ebook":true,
            "progress_status":"in_progress","resume_kind":"reading","reading_progress":{"spine_index":3,"chapter_title":"第一章 旧桥","overall_ratio":0.24,"updated_at":100}}"""
            else """{"id":"river","title":"沿河而行","library_id":"fiction","authors":["林川"],"has_ebook":true}"""
        val series = """{"id":"dawn","title":"河畔故事 · 清晨","series_name":"河畔故事","library_id":"fiction","authors":["江月"],"has_ebook":true,"progress_status":"in_progress","resume_kind":"reading"}"""
        val audio = """{"id":"night","title":"河畔故事 · 夜","series_name":"河畔故事","library_id":"fiction","authors":["江月"],"has_audiobook":true}"""
        val extraBooks = (1..8).joinToString(",") { i ->
            """{"id":"extra-$i","title":"河边随笔 $i","library_id":"fiction","authors":["江月"],"has_ebook":true}"""
        }
        override fun dispatch(request: RecordedRequest): MockResponse {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            val path = request.requestUrl!!.encodedPath
            return when {
                path.endsWith("/ink-note") && request.method == "PUT" -> json("{}")
                path.endsWith("/agent/reader/ask") -> json("""{"role":"assistant","content":"渡口旁。"}""")
                path.endsWith("/agent/access") -> json("""{"enabled":true}""")
                path.endsWith("/agent/connections") -> json("""{"items":[{"id":"fixture","enabled":true,"model":"test","name":"Reading"}],"total":1}""")
                path.endsWith("/auth/status") -> json("""{"configured":true,"authenticated":${request.getHeader("Cookie") != null},"user":{"id":"reader","username":"reader","profile":"${if (withProgress) "user" else "owner"}"}}""")
                path.endsWith("/auth/login") -> json("{}").setHeader("Set-Cookie", "wildstring_session=reader; Path=/; Max-Age=3600")
                path.endsWith("/favorites/ids") -> json("""{"ids":[]}""")
                path.endsWith("/notifications") -> json("""{"items":[],"total":0,"unread_count":3}""")
                path.endsWith("/recommendations/home") -> json("""{"books":[$book,$paired],"resume_book":${if (withProgress) book else "null"}}""")
                path.endsWith("/books") -> json(shelf ?: """{"items":[$paired,$book,$series,$audio,$extraBooks],"total":12}""")
                path.endsWith("/ebook/search") && request.requestUrl!!.queryParameter("q") == "bridge" ->
                    json("""{"items":[],"semantic_available":true}""")
                path.endsWith("/ebook/search") -> json("{}").setResponseCode(if (firstEbookSearch.getAndSet(false)) 503 else 403)
                path.endsWith("/books/note-settings") -> {
                    if (request.method == "PUT") {
                        if (firstConsentWrite.getAndSet(false)) return json("{}").setResponseCode(503)
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        if (body.get("sync_recognized_notes")?.asBoolean != true) return json("{}").setResponseCode(422)
                        consent.set(body.get("allow_worker_note_processing").asBoolean)
                    }
                    json("""{"sync_recognized_notes":true,"allow_worker_note_processing":${consent.get()}}""")
                }
                path.endsWith("/books/notes/search") && request.requestUrl!!.queryParameter("q") == "非常轻柔" ->
                    json("""{"items":[],"semantic_available":${consent.get()},"total":0}""")
                path.endsWith("/books/notes/search") && request.requestUrl!!.queryParameter("q") == "受限" -> json("{}").setResponseCode(403)
                path.endsWith("/books/notes/search") && request.requestUrl!!.queryParameter("q") == "旧桥" ->
                    json("""{"items":[{"id":"river-hit","book_id":"river","book_title":"沿河而行","kind":"annotation_note",
                        "chapter_title":"第一章","spine_index":3,"excerpt":"旧桥的另一边"}],"total":1}""")
                path.endsWith("/books/notes/search") && request.requestUrl!!.queryParameter("q") == "山间" ->
                    if (firstInkSearch.getAndSet(false)) {
                        releaseInkSearch.await(10, TimeUnit.SECONDS)
                        json("{}").setResponseCode(503)
                    } else json("""{"items":[{"id":"synced","book_id":"photos","book_title":"山川影集","kind":"pdf_ink",
                        "page":2,"sha256":"edition","excerpt":"山间的风非常轻柔"}],"total":1}""")
                path.endsWith("/books/river") -> json(book)
                path.endsWith("/books/atlas") -> json("""{"id":"atlas","title":"渡口地图","library_id":"fiction",
                    "authors":["林川"],"has_ebook":true,"ebook_summary":{"format":"pdf","chapter_count":2,"total_chars":0}}""")
                path.endsWith("/atlas/ebook/manifest") -> json("""{"sha256":"atlas","chapters":[
                    {"spine_index":0,"title":"旧桥"},{"spine_index":1,"title":"渡口"}]}""")
                path.endsWith("/atlas/ebook/download") -> json("{}").setResponseCode(404)
                path.contains("/ebook/pdf/atlas/") -> when (path.substringAfterLast('/')) {
                    "page.jpg", "detail.png" -> {
                        val buffer = okio.Buffer()
                        val page = android.graphics.Bitmap.createBitmap(400, 600, android.graphics.Bitmap.Config.ARGB_8888)
                        page.eraseColor(android.graphics.Color.WHITE)
                        page.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, buffer.outputStream())
                        page.recycle()
                        MockResponse().setHeader("Content-Type", "image/png").setBody(buffer)
                    }
                    "ink" -> json("""{"version":0,"strokes":[]}""")
                    "excerpt" -> MockResponse().setBody("渡口旁的桥")
                    else -> json("[]")
                }
                path.endsWith("/books/letters") -> json("""{"id":"letters","title":"$pairedTitle","library_id":"fiction",
                    "authors":["林川"],"has_ebook":true,"has_audiobook":true}""")
                path.endsWith("/letters/reading-progress") -> json("""{"version":1,"spine_index":3,"reading_mode":"paginated"}""")
                path.endsWith("/letters/listening-progress") -> json("""{"version":0}""")
                path.endsWith("/letters/audiobook") -> json("""{"chapters":[{"chapter_index":0,"file_index":0,
                    "title":"第一章 旧桥","start_file_ms":0,"end_file_ms":756000}]}""")
                path.endsWith("/letters/ebook/chapters/3") -> {
                    val opening = listOf("渡口的灯刚熄，第一班船沿着旧桥缓缓驶来。", line, next)
                    val paragraphs = listOf(
                        "我在岸边的小店里买了两张明信片。店主说，这样的天色，过不了多久就会有一场雨。",
                        "桥下钓鱼的人已经收起了凳子。他把鱼竿斜靠在车后座上，推着车朝我们走来。竹篓里一尾小鱼也没有。",
                        "我问，船还要多久才能靠岸？他指了指河心。那里有一排白鸟，像是谁把一封信拆开了，散在水面上。",
                        "等它们飞起来，船就到了。",
                        "我把这句话写在明信片的背面。雨点打湿了纸角，墨水在最后一个字上晕开。我想起离开那年，母亲也曾在这里等过一班船。",
                        "那时的渡口还没有小店，只有一棵高大的香樟树。每到夏天，树下总有一群孩子，手里捏着冰棍，等对岸的汽笛响。",
                        "白鸟忽然一起飞向上游。靠岸的船上，有人在喊我的名字。",
                    )
                    val blocks = (opening + List(4) { paragraphs }.flatten()).mapIndexed { i, text ->
                        """{"block_index":${i + 1},"tag":"p","text":"$text"}"""
                    }
                    json("""{"title":"第一章 旧桥","blocks":[{"block_index":0,"tag":"h1","text":"第一章 旧桥"},${blocks.joinToString()}]}""")
                }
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
