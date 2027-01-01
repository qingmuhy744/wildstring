package com.wildstring.app

import android.content.ComponentName
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.wildstring.app.data.PdfInk
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.data.formatTime
import com.wildstring.app.playback.BookPlaybackService
import com.wildstring.app.ui.InkCodec
import com.wildstring.app.ui.InkSample
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.PdfPages
import com.wildstring.app.ui.PdfPens
import com.wildstring.app.ui.pdfCache
import com.wildstring.app.ui.pdfFile
import com.wildstring.app.ui.darkColors
import com.wildstring.app.ui.lightColors
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class BookshelfRealBackendTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun waitForTheme(theme: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("appearance-$theme").fetchSemanticsNodes().isNotEmpty() }
        // System UI renders the status icons separately from the app surface.
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 5_000)
    }

    private fun capture(name: String, frameReady: (Bitmap) -> Boolean = { true }) {
        compose.waitForIdle()
        val run = InstrumentationRegistry.getInstrumentation()
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: run.targetContext.getExternalFilesDir(null)!!
        output.mkdirs()
        var frame: Bitmap? = null
        compose.waitUntil(5_000) {
            val image = checkNotNull(run.uiAutomation.takeScreenshot())
            if (frameReady(image)) {
                frame = image
                true
            } else {
                image.recycle()
                false
            }
        }
        val image = checkNotNull(frame)
        File(output, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    private fun openBookshelf() {
        compose.onNodeWithTag("nav-books").performClick()
    }

    private fun openBookInfo() {
        compose.onNodeWithTag("book-progress-actions").performClick()
        compose.onNodeWithText(uiString(R.string.books_info)).performClick()
        compose.onNodeWithText(uiString(R.string.books_close)).assertIsDisplayed()
    }

    private fun leaveBookDetail() {
        val back = uiString(R.string.books_back)
        compose.onNode(hasText(back) or hasContentDescription(back)).performClick()
    }

    private fun tapReader() {
        // These are independent taps. A double tap on the text selects a word.
        compose.onNodeWithTag("book-reader-stage").performTouchInput {
            advanceEventTime(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
            click(center)
        }
    }

    private fun setReaderDarkMode(dark: Boolean) {
        val day = compose.onNodeWithText(uiString(R.string.books_day))
        val night = compose.onNodeWithText(uiString(R.string.books_night))
        (if (dark) night else day).performClick().assertIsSelected()
        (if (dark) day else night).assertIsNotSelected()
    }

    @Test fun opensLibraryAndReadsInBothModes() {
        val endpoint = InstrumentationRegistry.getArguments().getString("realBackend")
        assumeTrue("Disposable synthetic realBackend is required", endpoint != null)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        try {
        val connecting = compose.runOnIdle {
            vm.repository.session.invalidate(); vm.sharing.mode("off")
            vm.connect(endpoint!!, "admin", "disposable-browser-test-password", true)
        }
        compose.waitUntil(20_000) { connecting.isCompleted && vm.state.value.connected && !vm.state.value.loading }
        compose.runOnIdle { vm.settings.appearance("light") }
        compose.waitUntil(5_000) { compose.onNodeWithTag("appearance-light").isDisplayed() }
        openBookshelf()
        val phone = compose.onAllNodesWithTag("bottom-navigation").fetchSemanticsNodes().isNotEmpty()
        if (phone) {
            val navOrder = listOf("nav-search", "nav-library", "nav-podcast", "nav-books")
                .map { compose.onNode(hasTestTag(it) and hasAnyAncestor(hasTestTag("bottom-navigation"))).fetchSemanticsNode().boundsInRoot.left }
            assertTrue("Content destinations must retain their order: $navOrder", navOrder.zipWithNext().all { (a, b) -> a < b })
            compose.onNode(hasTestTag("nav-profile") and hasAnyAncestor(hasTestTag("bottom-navigation"))).assertDoesNotExist()
            compose.onNodeWithTag("nav-profile").assertIsDisplayed()
        }
        val book = hasText("Portable Pages", substring = true) and hasClickAction()
        compose.waitUntil(20_000) { compose.onAllNodes(book).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("books-resume-cta").assertDoesNotExist()
        val search = compose.onNodeWithTag("books-search")
        val upload = compose.onNodeWithTag("books-upload-button")
        if (phone) {
            search.assertDoesNotExist()
            upload.assertIsDisplayed().assertIsEnabled().assertContentDescriptionEquals(uiString(R.string.books_upload))
            compose.onNodeWithTag("books-open-search").assertIsDisplayed()
        } else {
            val searchBounds = search.getBoundsInRoot()
            val uploadBounds = upload.getBoundsInRoot()
            assertTrue(searchBounds.top == uploadBounds.top && searchBounds.bottom == uploadBounds.bottom)
        }
        capture("bookshelf-light.png")
        compose.runOnIdle { vm.settings.appearance("dark") }
        compose.waitForIdle()
        capture("bookshelf-dark.png")
        if (phone) {
            val grid = compose.onNodeWithTag("books-grid")
            val header = compose.onNodeWithTag("books-filters").getBoundsInRoot()
            val tracks = runBlocking { vm.repository.tracks(limit = 1).items }
            compose.waitUntil(10_000) { vm.controller != null }
            compose.runOnIdle { vm.play(tracks, autoplay = false) }
            val mini = compose.onNodeWithTag("mini-player")
            compose.waitUntil(10_000) { mini.isDisplayed() }
            assertEquals(header.bottom, grid.getBoundsInRoot().top)
            assertTrue(grid.getBoundsInRoot().bottom > mini.getBoundsInRoot().bottom)
            grid.performScrollToNode(book)
            compose.onNode(book).performScrollTo()
            assertTrue(compose.onNode(book).getBoundsInRoot().bottom <= mini.getBoundsInRoot().top)
            val miniBounds = mini.getBoundsInRoot()
            compose.onNodeWithTag("books-open-search").performClick()
            compose.onNodeWithTag("books-close-search").performClick()
            compose.waitUntil(5_000) { mini.getBoundsInRoot() == miniBounds }
            assertEquals(header, compose.onNodeWithTag("books-filters").getBoundsInRoot())
            compose.waitUntil(5_000) { compose.onNodeWithTag("appearance-dark").isDisplayed() }
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 3_000)
            capture("bookshelf-mini-dark.png")
        }
        compose.runOnIdle { vm.settings.appearance("light") }
        compose.waitForIdle()
        val bookId = runBlocking {
            val api = vm.repository.api()
            val owner = RequestOwner(vm.repository.session.cacheScope())
            val id = api.books().items.first { it.title == "Portable Pages" }.id
            val checkpoint = api.bookProgress(id, "reading", owner)
            api.saveBookProgress(id, "reading", JsonObject().apply {
                addProperty("session_id", UUID.randomUUID().toString())
                addProperty("device_id", "android-bookshelf-fixture")
                addProperty("base_version", checkpoint.version)
                addProperty("sequence", 1)
                addProperty("spine_index", 0)
                addProperty("block_index", 0)
                addProperty("char_offset", 0)
                addProperty("reading_mode", "scroll")
            }, owner)
            id
        }
        compose.onAllNodes(book).onFirst().performClick()
        val readAction = hasText(uiString(R.string.books_continue_reading_action)) or hasText(uiString(R.string.books_read))
        compose.waitUntil(15_000) {
            compose.onAllNodes(readAction).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Chapter 1 — A Window").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Chapter 1 — A Window").assertIsDisplayed()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Chapter 1 — A Window") and hasText(uiString(R.string.chapter_opened))).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Chapter 2 — The Door").assertIsDisplayed()
        capture("book-detail-light.png")
        compose.runOnIdle { vm.settings.appearance("dark") }
        waitForTheme("dark")
        capture("book-detail-dark.png")
        compose.runOnIdle { vm.settings.appearance("light") }
        compose.waitForIdle()
        openBookInfo()
        compose.onNodeWithText("EPUB", substring = true).assertIsDisplayed()
        compose.waitForIdle()
        Thread.sleep(700)
        capture("book-detail-expanded-light.png")
        compose.onNodeWithText(uiString(R.string.books_close)).performClick()
        compose.onNodeWithTag("book-progress-actions").apply { if (!isDisplayed()) performScrollTo() }.performClick()
        compose.onNodeWithTag("books-edit-open").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("books-edit-panel").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("books-source-chip-itunes").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(uiString(R.string.books_field_publisher)).assertDoesNotExist()
        compose.onNodeWithText(uiString(R.string.books_more_fields)).performScrollTo().performClick()
        compose.onNodeWithText(uiString(R.string.books_field_publisher)).assertExists()
        compose.onNodeWithText(uiString(R.string.books_more_fields)).performClick()
        compose.onNodeWithTag("books-source-chip-openlibrary").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("books-field-title").performScrollTo()
        compose.onNodeWithTag("books-edit-save").assertIsNotEnabled()
        compose.onNodeWithTag("books-source-chip-google_books").assertDoesNotExist()
        compose.onNodeWithTag("books-cover-picker").assertIsDisplayed().assertHasClickAction()
        capture("book-detail-edit-light.png")
        compose.runOnIdle { vm.settings.appearance("dark") }
        compose.waitForIdle()
        capture("book-detail-edit-dark.png") { frame ->
            android.graphics.Color.red(frame.getPixel(frame.width / 2, frame.height / 14)) < 64
        }
        compose.runOnIdle { vm.settings.appearance("light") }
        compose.waitForIdle()
        compose.onNodeWithTag("books-field-title").performScrollTo().performTextReplacement("Unsaved title")
        compose.onNodeWithTag("books-edit-close").performClick()
        compose.onNodeWithText(uiString(R.string.books_keep_editing)).performClick()
        compose.onNodeWithTag("books-field-title").assertTextContains("Unsaved title")
        compose.onNodeWithTag("books-edit-close").performClick()
        compose.onNodeWithTag("books-edit-discard").performClick()
        compose.onNodeWithTag("books-edit-panel").assertDoesNotExist()
        compose.onNodeWithTag("book-progress-actions").apply { if (!isDisplayed()) performScrollTo() }.performClick()
        compose.onNodeWithTag("books-edit-open").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("books-field-title").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("books-field-title").assertTextContains("Portable Pages")
        compose.onNodeWithTag("books-field-description").performScrollTo().performTextReplacement("A short field guide")
        // The first edit covered touch. The description IME can still be moving this row.
        compose.onNodeWithText(uiString(R.string.books_more_fields))
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
            .assertIsSelected()
        compose.onNodeWithTag("books-field-tags").performScrollTo().performTextReplacement("旅行、散文")
        capture("book-shared-tags.png")
        compose.onNodeWithTag("books-edit-save").assertIsEnabled().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("books-edit-panel").fetchSemanticsNodes().isEmpty() }
        val updated = runBlocking { vm.repository.api().book(bookId) }
        assertEquals("A short field guide", updated.description)
        assertEquals(listOf("旅行", "散文"), updated.tags)
        assertEquals(updated.tags, runBlocking { vm.repository.api().books().items.first { it.id == bookId }.tags })
        if (compose.onAllNodesWithTag("bottom-navigation").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("nav-assistant").assertDoesNotExist()
            compose.onNodeWithTag("book-progress-actions").performClick()
            compose.onNodeWithText(uiString(R.string.ask_assistant)).performClick()
            for (theme in listOf("light", "dark")) {
                val input = compose.onNodeWithTag("agent-chat-input")
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.waitUntil(15_000) {
                    input.isDisplayed() &&
                        compose.onNodeWithTag("appearance-$theme").isDisplayed() &&
                        compose.onAllNodesWithTag("bottom-navigation").fetchSemanticsNodes().isEmpty()
                }
                // The compositor can still return a bookshelf frame after semantics has switched.
                val background = (if (theme == "dark") darkColors else lightColors).surfaceVariant.toArgb()
                capture("assistant-phone-$theme.png") { image ->
                    val bounds = input.fetchSemanticsNode().boundsInWindow
                    image.getPixel((bounds.left + bounds.width * 0.7f).toInt(), bounds.center.y.toInt()) == background
                }
            }
            compose.runOnIdle { vm.settings.appearance("light") }
            compose.waitForIdle()
            compose.onNodeWithTag("assistant-back").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(readAction).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("bottom-navigation").fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.onNode(readAction).performClick()
        val chapter = hasText("Chapter 1 — A Window", substring = false) and
            hasAnyAncestor(hasTestTag("book-reader-stage"))
        val chapter2 = hasText("Chapter 2 — The Door", substring = false) and
            hasAnyAncestor(hasTestTag("book-reader-stage"))
        compose.waitUntil(15_000) { compose.onAllNodes(chapter).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("bottom-navigation").assertDoesNotExist()
        compose.onNodeWithTag("book-mini-player").assertDoesNotExist()
        compose.onNodeWithTag("book-reader-top-bar").assertIsDisplayed()
        compose.onNodeWithTag("book-reader-bottom-bar").assertDoesNotExist()
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        setReaderDarkMode(false)
        val paginated = compose.onNodeWithText(uiString(R.string.books_pages))
        val scroll = compose.onNodeWithText(uiString(R.string.books_scroll))
        scroll.performClick().assertIsSelected()
        paginated.assertIsNotSelected()
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        capture("reader-scroll.png")
        val stage = compose.onNodeWithTag("book-reader-stage").getBoundsInRoot()
        tapReader()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("book-reader-top-bar").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(compose.onNodeWithTag("book-reader-stage").getBoundsInRoot() == stage)
        assertEquals(72f, (compose.onNode(chapter).getBoundsInRoot().top - stage.top).value, 1f)
        capture("reader-immersive.png")
        tapReader()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("book-reader-top-bar").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(compose.onNodeWithTag("book-reader-stage").getBoundsInRoot() == stage)
        val contents = compose.onNodeWithContentDescription(uiString(R.string.books_contents))
        contents.performClick()
        compose.onNodeWithText("Chapter 2 — The Door").assertIsDisplayed()
        assertTrue(compose.onNodeWithTag("book-reader-stage").getBoundsInRoot() == stage)
        capture("reader-contents.png")
        compose.onNodeWithText("Chapter 2 — The Door").performClick()
        compose.waitUntil(15_000) { compose.onAllNodes(chapter2).fetchSemanticsNodes().isNotEmpty() }
        contents.performClick()
        compose.onNodeWithText("Chapter 1 — A Window").performClick()
        compose.waitUntil(15_000) { compose.onAllNodes(chapter).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("book-reader-jump-notice").assertDoesNotExist()
        val first = compose.onNode(chapter)
        first.performTouchInput { longClick(Offset(20f, centerY)) }
        val toolbar = compose.onNodeWithTag("book-selection-toolbar")
        compose.waitUntil(5_000) { toolbar.isDisplayed() }
        capture("reader-selection-toolbar.png")
        // The non-focusable popup and the reader have different window origins on tablets.
        val menu = toolbar.fetchSemanticsNode()
        val line = first.fetchSemanticsNode()
        val menuY = menu.positionOnScreen.y + menu.boundsInRoot.height / 2
        val lineY = line.positionOnScreen.y + line.boundsInRoot.height / 2
        assertTrue("Toolbar stays near the first line ($menuY vs $lineY)",
            kotlin.math.abs(menuY - lineY) < 2 * menu.boundsInRoot.height)
        compose.onNodeWithTag("book-ask-selection").performClick()
        compose.onNodeWithTag("reading-send").assertIsNotEnabled()
        compose.onNodeWithTag("reading-input").performTextInput("Who opened the window?")
        if (compose.onNodeWithTag("reading-drag").isDisplayed()) {
            val panel = compose.onNodeWithTag("book-reader-panel")
            val before = panel.fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag("reading-drag").performTouchInput { swipe(center, center - Offset(120f, 0f), 280) }
            assertTrue(panel.fetchSemanticsNode().boundsInRoot.left < before.left - 30f)
            first.performTouchInput { click(Offset(20f, centerY)) }
            compose.onNodeWithTag("reading-input").assertIsNotFocused().assertTextContains("Who opened the window?")
            compose.onNodeWithTag("book-reader-top-bar").assertIsDisplayed()
            capture("reader-floating.png")
        }
        compose.onNodeWithTag("reading-send").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("reading-answer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("reading-answer").performScrollTo().assertTextContains("Chapter", substring = true)
        compose.onNodeWithTag("reading-answer").assert(!hasText("Window", substring = true))
        capture("reader-recap.png")
        compose.onNodeWithText(uiString(R.string.books_close)).performClick()
        first.performTouchInput { longClick(Offset(20f, centerY)) }
        compose.waitUntil(5_000) { toolbar.isDisplayed() }
        compose.onNodeWithContentDescription(uiString(R.string.books_sage)).performClick()
        toolbar.assertDoesNotExist()
        compose.waitUntil(10_000) {
            runBlocking { vm.repository.api().bookAnnotations(bookId).items }.any {
                it.selectedText == "Chapter" && it.color == "sage" && it.note == null
            }
        }
        first.performTouchInput { longClick(Offset(20f, centerY)) }
        compose.onNodeWithContentDescription(uiString(R.string.books_write_annotation)).performClick()
        toolbar.assertDoesNotExist()
        val colors = listOf(R.string.books_amber, R.string.books_terracotta, R.string.books_sage, R.string.books_stone)
            .map { compose.onNodeWithContentDescription(uiString(it)).assertIsDisplayed().getBoundsInRoot() }
        assertTrue(colors.zipWithNext().all { (a, b) -> a.top == b.top && a.right <= b.left })
        compose.onAllNodesWithText(uiString(R.string.books_close), substring = false).assertCountEquals(1)
        capture("reader-annotation-dialog.png")
        compose.onNodeWithTag("book-annotation-note-input").performTextReplacement("窗边批注")
        compose.activityRule.scenario.onActivity { activity ->
            WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        compose.onNodeWithContentDescription(uiString(R.string.books_amber)).performClick()
        compose.onNodeWithTag("book-annotation-save").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) {
            runBlocking { vm.repository.api().bookAnnotations(bookId).items }.any {
                it.startBlock == 0 && it.startOffset == 0 && it.selectedText == "Chapter" && it.color == "amber" && it.note == "窗边批注"
            }
        }
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        paginated.performClick().assertIsSelected()
        scroll.assertIsNotSelected()
        compose.onNodeWithTag("book-reader-tools-backdrop").performTouchInput {
            click(Offset(4f, centerY))
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("book-reader-tools").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("book-reader-page-indicator").assertIsDisplayed()
        capture("reader-pages.png")
        val mark = "Offset fixture ${UUID.randomUUID().toString().take(8)}"
        val offset = 1900
        val baseline = runBlocking {
            vm.repository.api().addBookBookmark(bookId, JsonObject().apply {
                addProperty("kind", "ebook")
                addProperty("spine_index", 0)
                addProperty("block_index", 1)
                addProperty("char_offset", offset)
                addProperty("excerpt", mark)
            }, RequestOwner(vm.repository.session.cacheScope()))
            vm.repository.api().bookBookmarks(bookId).items.size
        }
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        compose.onNodeWithText(uiString(R.string.books_marks)).performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithText(mark).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(mark).performClick()
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        scroll.performClick().assertIsSelected()
        paginated.assertIsNotSelected()
        capture("reader-tools.png")
        compose.onNodeWithText(uiString(R.string.books_typography)).performClick()
        compose.onNodeWithContentDescription(uiString(R.string.books_increase, uiString(R.string.books_size))).performClick()
        capture("reader-typography.png")
        compose.onNodeWithText(uiString(R.string.books_close)).performClick()
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        compose.onNodeWithText(uiString(R.string.books_add_mark)).performClick()
        compose.waitUntil(10_000) {
            val items = runBlocking { vm.repository.api().bookBookmarks(bookId).items }
            items.size > baseline && items.last().get("char_offset").asInt == offset &&
                items.last().get("block_index").asInt == 1
        }
        compose.runOnIdle { vm.settings.appearance("dark") }
        setReaderDarkMode(true)
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        contents.performClick()
        compose.onNodeWithText("Chapter 2 — The Door").assertIsDisplayed()
        capture("reader-contents-dark.png")
        compose.onNode(hasText("Chapter 1 — A Window", substring = false) and hasClickAction()).performClick()
        compose.waitUntil(15_000) { first.isDisplayed() }
        first.performTouchInput { longClick(Offset(20f, centerY)) }
        toolbar.assertIsDisplayed()
        capture("reader-selection-toolbar-dark.png")
        compose.onNodeWithContentDescription(uiString(R.string.books_write_annotation)).performClick()
        compose.onAllNodesWithText(uiString(R.string.books_close), substring = false).assertCountEquals(1)
        fun captureAnnotation(name: String, title: Int) {
            val pane = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, uiString(title)))
            // Sample the dialog's top padding, clear of the excerpt and colour controls at every density.
            val inset = with(compose.density) { 8.dp.roundToPx() }
            capture(name) { frame ->
                val bounds = pane.fetchSemanticsNode().boundsInWindow
                frame.getPixel(bounds.center.x.toInt(), bounds.top.toInt() + inset) == darkColors.surfaceContainerLow.toArgb()
            }
        }
        captureAnnotation("reader-annotation-dialog-dark.png", R.string.books_annotate)
        compose.onNodeWithText(uiString(R.string.books_close)).performClick()
        compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
        compose.onNodeWithText(uiString(R.string.books_annotations), substring = false).performClick()
        compose.onAllNodesWithContentDescription(uiString(R.string.books_edit_note)).onFirst().performClick()
        if (phone) compose.onNodeWithTag("book-reader-panel").assertDoesNotExist()
        compose.onNodeWithTag("book-annotation-edit-save").assertIsDisplayed().assertHasClickAction()
        val editDialog = hasAnyAncestor(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, uiString(R.string.books_edit_note)))
        val editClose = hasText(uiString(R.string.books_close), substring = false) and editDialog
        compose.onAllNodes(editClose).assertCountEquals(1)
        val editColors = listOf(R.string.books_amber, R.string.books_terracotta, R.string.books_sage, R.string.books_stone)
            .map { compose.onNode(hasContentDescription(uiString(it)) and editDialog).assertIsDisplayed().getBoundsInRoot() }
        assertTrue(editColors.zipWithNext().all { (a, b) -> a.top == b.top && a.right <= b.left })
        captureAnnotation("reader-annotation-edit-dark.png", R.string.books_edit_note)
        compose.onNode(editClose).performClick()
        compose.onNodeWithTag("book-reader-panel").assertIsDisplayed()
        compose.onNodeWithText(uiString(R.string.books_close), substring = false).performClick()
        first.performTouchInput { longClick(Offset(20f, centerY)) }
        compose.onNodeWithContentDescription(uiString(R.string.books_copy_selection)).performClick()
        toolbar.assertDoesNotExist()
        compose.onNodeWithContentDescription(uiString(R.string.books_back)).performClick()
        leaveBookDetail()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("book-card-resume-$bookId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("books-resume-cta").assertDoesNotExist()
        compose.runOnIdle { vm.settings.appearance("light") }
        waitForTheme("light")
        capture("bookshelf-in-progress-light.png")
        compose.onAllNodes(book).onFirst().performClick()
        compose.onNodeWithTag("book-progress-actions").apply { if (!isDisplayed()) performScrollTo() }.performClick()
        capture("book-progress-actions.png")
        compose.onNodeWithText(uiString(R.string.books_mark_complete)).performClick()
        compose.waitUntil(10_000) {
            runBlocking { vm.repository.api().book(bookId).progressStatus } == "finished" &&
                compose.onAllNodesWithText(uiString(R.string.books_status_finished), substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("book-progress-actions").performClick()
        compose.onNodeWithText(uiString(R.string.books_clear_progress)).performClick()
        compose.waitUntil(10_000) {
            runBlocking { vm.repository.api().book(bookId).progressStatus } == "unread"
        }

        } finally {
            compose.runOnIdle {
                runCatching {
                    compose.activity.getSystemService(android.content.ClipboardManager::class.java)?.clearPrimaryClip()
                }
                vm.repository.session.invalidate()
                vm.settings.appearance("system")
            }
        }
    }

    @Test fun pdfStylusInkSurvivesPageChanges() {
        val endpoint = InstrumentationRegistry.getArguments().getString("realBackend")
        assumeTrue("Disposable synthetic realBackend is required", endpoint != null)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val connecting = compose.runOnIdle {
            vm.repository.session.invalidate()
            vm.sharing.mode("off")
            vm.connect(endpoint!!, "admin", "disposable-browser-test-password", true)
        }
        compose.waitUntil(20_000) { connecting.isCompleted }
        val owner = RequestOwner(vm.repository.session.cacheScope())
        val api = vm.repository.api()
        val title = "Field notes " + System.currentTimeMillis()
        val data = java.io.ByteArrayOutputStream()
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            for (i in 1..2) {
                val sheet = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(420, 560, i).create())
                val paint = android.graphics.Paint().apply { textSize = 25f }
                sheet.canvas.drawText("Field notes   /   $i", 32f, 70f, paint)
                paint.textSize = 14f
                sheet.canvas.drawText("Latitude and longitude", 32f, 110f, paint)
                paint.textSize = 20f
                sheet.canvas.drawText("Spring field observations", 94f, 281f, paint)
                paint.textSize = 7f
                for (row in 1..9) {
                    sheet.canvas.drawText("Small type $row    North / East    1234    1.25 mm", 94f, 285f + row * 10, paint)
                }
                pdf.finishPage(sheet)
            }
            pdf.writeTo(data)
        } finally { pdf.close() }
        val part = okhttp3.MultipartBody.Part.createFormData("file", "$title.pdf", data.toByteArray().toRequestBody())
        val id = runBlocking {
            val library = api.books().items.first { it.title == "Portable Pages" }.libraryId
            api.uploadEbook(library.toRequestBody(), part, owner).get("id").asString
        }
        try {
            compose.activity.applicationContext.getSharedPreferences("pdf-tools", 0).edit().clear().commit()
            openBookshelf()
            val entry = hasText(title, substring = true) and hasClickAction()
            compose.waitUntil(15_000) { compose.onAllNodes(entry).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(entry).onFirst().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.books_read)).fetchSemanticsNodes().isNotEmpty() }
            val tablet = compose.activity.resources.configuration.smallestScreenWidthDp >= 600
            if (tablet) {
                compose.waitUntil(10000) { compose.onAllNodesWithTag("pdf-previews").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("pdf-inline-contents").assertIsDisplayed()
                compose.onNodeWithTag("pdf-previews").performClick()
                compose.onNodeWithTag("pdf-inline-contents").assertIsDisplayed()
                compose.waitUntil(10000) { compose.onAllNodesWithTag("pdf-thumb-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                SystemClock.sleep(250)
                val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
                val config = compose.activity.resources.configuration
                if (config.screenWidthDp > config.screenHeightDp) {
                    val original = compose.activity.window.decorView.display.rotation
                    try {
                        automation.setRotation((original + 1) % 4)
                        compose.waitUntil(8000) { compose.activity.resources.configuration.screenWidthDp < compose.activity.resources.configuration.screenHeightDp }
                        compose.onNodeWithTag("pdf-thumb-0", useUnmergedTree = true).assertExists()
                        automation.waitForIdle(500, 5_000)
                        capture("pdf-rotated.png")
                    } finally {
                        automation.setRotation(original)
                        compose.waitUntil(8000) { compose.activity.resources.configuration.screenWidthDp > compose.activity.resources.configuration.screenHeightDp }
                        automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
                    }
                    compose.onNodeWithTag("pdf-thumb-0", useUnmergedTree = true).assertExists()
                    automation.waitForIdle(500, 5_000)
                }
                capture("pdf-inline.png")
            } else {
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("pdf-thumb-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("pdf-inline-contents").assertIsDisplayed()
                capture("pdf-inline-phone.png")
            }
            compose.onNodeWithText(uiString(R.string.books_read)).performClick()
            fun surface(): SemanticsNodeInteraction {
                compose.waitUntil(15_000) { compose.onAllNodesWithTag("pdf-surface").fetchSemanticsNodes().isNotEmpty() }
                return compose.onNodeWithTag("pdf-surface")
            }
            fun tool(tag: String) {
                if (!tablet) compose.onNodeWithTag("pdf-more").performClick()
                compose.onNodeWithTag(tag).performClick()
            }
            fun snapshot(name: String) {
                compose.waitForIdle()
                SystemClock.sleep(400)
                capture("pdf-$name.png")
            }
            fun shown(tag: String, count: Int = 1) {
                compose.waitUntil(12_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == count }
            }
            surface()
            compose.runOnIdle { vm.settings.appearance("light") }
            shown("pdf-ask")
            val firstPage = surface().fetchSemanticsNode().boundsInWindow
            capture("pdf-toolbar.png") { frame ->
                frame.getPixel(firstPage.center.x.toInt(), (firstPage.top + firstPage.height * .38f).toInt()) == android.graphics.Color.WHITE
            }
            compose.onNodeWithTag("pdf-ask").performClick()
            snapshot("ask-tools")
            surface().performTouchInput { swipe(Offset(width * .17f, height * .43f), Offset(width * .81f, height * .54f), 300) }
            shown("pdf-text-preview")
            compose.onNodeWithTag("pdf-text-preview").assertTextContains("Spring", substring = true)
                .assert(!hasText("Latitude", substring = true))
            snapshot("ask-text")
            compose.onNodeWithText(uiString(R.string.pdf_appreciate)).performScrollTo().performClick()
            shown("reading-answer")
            compose.onNodeWithTag("reading-answer").assertTextContains("Spring", substring = true)
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("reading-input") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("reading-input").performTextInput("Explain in detail")
            compose.onNodeWithTag("reading-send").performClick()
            shown("reading-answer", 2)
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("pdf-reselect") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("pdf-reselect").performScrollTo().performClick()
            compose.onNodeWithTag("pdf-box-image").performClick()
            surface().performTouchInput { swipe(Offset(width * .65f, height * .63f), Offset(width * .34f, height * .41f), 300) }
            shown("pdf-image-preview")
            compose.onNodeWithTag("reading-ephemeral-toggle").performClick()
            compose.runOnIdle { vm.settings.appearance("dark") }
            compose.onNodeWithTag("pdf-image-preview").performScrollTo()
            snapshot("ask-image")
            compose.onNodeWithText(uiString(R.string.pdf_describe)).performScrollTo().performClick()
            shown("reading-answer")
            compose.onNodeWithTag("reading-answer").assertTextContains("PDF image received")
            compose.onNodeWithText(uiString(R.string.books_close)).performClick()
            compose.onNodeWithTag("pdf-ask").performClick()
            compose.onNodeWithTag("pdf-ask-page").performClick()
            shown("pdf-text-preview")
            compose.onNodeWithTag("pdf-text-preview").assertTextContains("Latitude", substring = true)
            compose.onNodeWithTag("reading-ephemeral-toggle").performClick()
            compose.onNodeWithTag("reading-answer").assertDoesNotExist()
            compose.onNodeWithTag("pdf-reselect").performScrollTo().performClick()
            // A region without a text layer should offer an image preview without sending it.
            surface().performTouchInput { swipe(Offset(width * .4f, height * .73f), Offset(width * .6f, height * .8f), 260) }
            shown("pdf-image-preview")
            compose.onNodeWithText(uiString(R.string.books_close)).performClick()

            tool("pdf-add-sticky")
            surface().performTouchInput { click(Offset(width * .42f, height * .35f)) }
            shown("sticky-text")
            compose.onNodeWithTag("sticky-ink").performClick().assertIsSelected()
            compose.onNodeWithTag("sticky-type").performClick().assertIsSelected()
            compose.onNodeWithTag("sticky-text").performTextInput("Red chamber")
            snapshot("sticky-text")
            compose.onNodeWithTag("sticky-save").performClick()
            shown("pdf-sticky-marker")
            compose.onNodeWithTag("pdf-sticky-marker").performClick()
            shown("sticky-text")
            compose.onNodeWithTag("sticky-text").assertTextContains("Red chamber")
            compose.onNodeWithTag("sticky-close").performClick()
            tool("pdf-add-sticky")
            val paper = surface().fetchSemanticsNode().boundsInWindow
            val pinX = (paper.left + paper.width * .57f).toInt()
            val pinY = (paper.top + paper.height * .67f).toInt()
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input stylus tap $pinX $pinY").use {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
            }
            shown("sticky-pad")
            compose.onNodeWithTag("sticky-ink").assertIsSelected()
            val blankBounds = compose.onNodeWithTag("sticky-pad").fetchSemanticsNode().boundsInWindow
            snapshot("sticky-new")
            compose.onNodeWithTag("sticky-pad").performTouchInput {
                swipe(Offset(width * .25f, height * .3f), Offset(width * .7f, height * .3f), 180)
                swipe(Offset(centerX, height * .12f), Offset(centerX, height * .85f), 180)
            }
            assertEquals(blankBounds, compose.onNodeWithTag("sticky-pad").fetchSemanticsNode().boundsInWindow)
            snapshot("sticky-ink")
            compose.onNodeWithTag("sticky-pad").performTouchInput {
                down(0, Offset(width * .4f, centerY))
                down(1, Offset(width * .6f, centerY))
                updatePointerTo(0, Offset(width * .3f, centerY))
                updatePointerTo(1, Offset(width * .7f, centerY))
                move()
                up(1)
                up(0)
            }
            compose.onNodeWithTag("sticky-fit").assertTextEquals("200%")
            fun shortcut(code: Int, modifiers: Int = 0) {
                compose.waitForKeyWindow(if (code == KeyEvent.KEYCODE_F) surface() else compose.onNodeWithTag("sticky-pad"))
                val now = SystemClock.uptimeMillis()
                for (event in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    InstrumentationRegistry.getInstrumentation().sendKeySync(
                        KeyEvent(now, SystemClock.uptimeMillis(), event, code, 0, modifiers)
                    )
                }
                compose.waitForIdle()
            }
            val compactWidth = compose.onNodeWithTag("sticky-pad").fetchSemanticsNode().size.width
            val canSplit = tablet && compose.activity.resources.configuration.let { it.screenWidthDp >= 840 && it.screenWidthDp > it.screenHeightDp }
            if (canSplit) {
                compose.onNodeWithTag("sticky-split").performClick()
                shown("sticky-pane")
                val original = surface().fetchSemanticsNode().boundsInRoot
                val pane = compose.onNodeWithTag("sticky-pane").fetchSemanticsNode().boundsInRoot
                assertTrue(original.right <= pane.left && original.width > 0)
                snapshot("sticky-split")
            }
            compose.onNodeWithTag("sticky-fullscreen").performClick()
            shown("sticky-expanded")
            assertTrue(compose.onNodeWithTag("sticky-pad").fetchSemanticsNode().size.width > compactWidth)
            compose.onNodeWithTag("sticky-fit").assertTextEquals("200%").performClick()
            if (canSplit) {
                val tools = compose.onNodeWithTag("sticky-tools").fetchSemanticsNode().boundsInRoot
                val save = compose.onNodeWithTag("sticky-save").fetchSemanticsNode().boundsInRoot
                assertTrue(tools.right <= save.left && kotlin.math.abs(tools.center.y - save.center.y) < 2f)
            }
            snapshot("sticky-full")
            compose.runOnIdle { vm.settings.appearance("light") }
            snapshot("sticky-full-light")
            compose.onNodeWithTag("sticky-redo").assertIsNotEnabled()
            shortcut(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
            compose.onNodeWithTag("sticky-redo").assertIsEnabled()
            snapshot("sticky-expanded")
            shortcut(KeyEvent.KEYCODE_ESCAPE)
            shown(if (canSplit) "sticky-pane" else "sticky-window")
            compose.onNodeWithTag("sticky-redo").assertIsEnabled().performClick()
            compose.onNodeWithTag("sticky-undo").assertIsEnabled()
            if (canSplit) snapshot("sticky-split-light")
            if (canSplit) {
                compose.onNodeWithTag("sticky-split").performClick()
                shown("sticky-window")
            }
            snapshot("sticky-ink-light")
            compose.runOnIdle { vm.settings.appearance("dark") }
            compose.onNodeWithTag("sticky-eraser").performClick()
            compose.onNodeWithTag("sticky-pad").performTouchInput { click(Offset(centerX, height * .7f)) }
            compose.onNodeWithTag("sticky-undo").performClick()
            compose.onNodeWithTag("sticky-redo").assertIsEnabled()
            compose.onNodeWithTag("sticky-close").performClick()
            compose.onNodeWithText(uiString(R.string.sticky_keep)).performClick()
            shown("pdf-sticky-marker", 2)
            compose.onAllNodesWithTag("pdf-sticky-marker")[1].performClick()
            shown("sticky-recognize")
            compose.onNodeWithTag("sticky-recognize").performClick()
            compose.onNodeWithText(uiString(R.string.sticky_keywords)).performTextInput("Ink index")
            compose.onAllNodesWithText(uiString(R.string.save)).onLast().performClick()
            shown("sticky-pad")
            compose.waitUntil(5_000) { compose.onAllNodesWithText(uiString(R.string.sticky_keywords)).fetchSemanticsNodes().isEmpty() }
            shortcut(KeyEvent.KEYCODE_S, KeyEvent.META_CTRL_ON)
            shown("pdf-sticky-marker", 2)
            val pdfPath = "api/v1/books/$id/ebook/pdf/${runBlocking { api.bookManifest(id).sha256 }}"
            compose.waitUntil(8_000) { compose.onAllNodesWithTag("sticky-pad").fetchSemanticsNodes().isEmpty() }
            val writtenId = runBlocking {
                val written = api.pdfPins("$pdfPath/stickies", owner).single { it.text.isEmpty() }
                assertEquals(2, api.pdfSticky("$pdfPath/0/stickies/${written.id}", owner).strokes.size)
                written.id
            }
            snapshot("markers")
            compose.onNodeWithTag("pdf-reader-contents").performClick()
            compose.onNodeWithTag("pdf-notebook-pages").performTouchInput { swipeLeft() }
            shown("sticky-row", 2)
            compose.onNodeWithText("Ink index").assertIsDisplayed()
            snapshot("notebook")
            compose.onAllNodesWithTag("sticky-row")[1].performClick()
            shown("sticky-pad")
            compose.onNodeWithTag("sticky-undo").assertIsEnabled()
            snapshot("sticky-restored")
            compose.onNodeWithTag("sticky-close").performClick()
            // Key events go to the dialog until Android returns window focus to the reader.
            compose.waitUntil(5_000) { compose.runOnIdle { compose.activity.hasWindowFocus() && compose.activity.onBookFind != null } }
            shortcut(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
            shown("pdf-search-input")
            compose.onNodeWithTag("pdf-search-input").assertIsFocused()
            compose.onNodeWithTag("pdf-search-input").performTextInput("Ink index")
            compose.onNodeWithTag("pdf-search-submit").performClick()
            shown("pdf-search-hit-sticky-$writtenId")
            compose.onNodeWithTag("pdf-search-hit-sticky-$writtenId").performClick()
            shown("sticky-pad")
            compose.onNodeWithTag("sticky-more").performClick()
            compose.onNodeWithText(uiString(R.string.delete)).performClick()
            compose.onNodeWithText(uiString(R.string.delete)).performClick()
            shown("pdf-sticky-marker")
            compose.runOnIdle { vm.settings.appearance("light") }
            compose.onNodeWithTag("pdf-reader-contents").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.pdf_no_outline)).fetchSemanticsNodes().isNotEmpty() }
            snapshot("empty-contents")
            compose.onNodeWithTag("pdf-contents-close").performClick()
            tool("pdf-gestures")
            compose.onNodeWithTag("pdf-turn-Tap").performClick().assertIsSelected()
            compose.onNodeWithTag("pdf-swipe-range").assertDoesNotExist()
            compose.onNodeWithTag("pdf-turn-Swipe").performClick().assertIsSelected()
            compose.onNodeWithTag("edit-tap-zones").assertDoesNotExist()
            compose.onNodeWithTag("pdf-swipe-range").assertExists()
            capture("pdf-swipe.png")
            compose.onNodeWithTag("pdf-turn-Both").performClick().assertIsSelected()
            compose.onNodeWithTag("edit-tap-zones").assertExists()
            capture("pdf-gestures.png")
            compose.onNodeWithTag("pdf-settings-Zoom").performClick()
            capture("pdf-settings-zoom.png")
            if (tablet) {
                compose.onNodeWithTag("pdf-settings-Pen").performClick()
                val hover = compose.onNodeWithText(uiString(R.string.pen_hover))
                hover.assertIsOff()
                capture("pdf-settings-pen.png")
                hover.performClick().assertIsOn().performClick().assertIsOff()
            } else compose.onNodeWithTag("pdf-settings-Pen").assertDoesNotExist()
            compose.onNodeWithTag("pdf-settings-Cache").performClick()
            capture("pdf-settings-cache.png")
            compose.onNodeWithText(uiString(R.string.close)).performClick()
            // Center tap toggles overlay chrome without hiding system bars or shifting PDF layout.
            val beforeToggleBounds = surface().fetchSemanticsNode().boundsInRoot
            surface().performTouchInput { click(center) }
            compose.waitUntil(2000) { compose.onAllNodesWithTag("pdf-page-number").fetchSemanticsNodes().isEmpty() }
            assertEquals(beforeToggleBounds, surface().fetchSemanticsNode().boundsInRoot)
            if (compose.activity.resources.configuration.smallestScreenWidthDp >= 600) {
                compose.onNodeWithTag("pdf-marker").assertIsDisplayed()
            }
            surface().performTouchInput { click(center) }
            compose.waitUntil(2000) { compose.onAllNodesWithTag("pdf-page-number").fetchSemanticsNodes().isNotEmpty() }
            // Explicit fullscreen button hides system bars.
            tool("pdf-fullscreen")
            compose.waitUntil(5_000) {
                compose.runOnUiThread {
                    val insets = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                    insets?.isVisible(WindowInsetsCompat.Type.statusBars()) == false
                }
            }
            capture("pdf-immersive.png")
            surface().performTouchInput { click(center) }
            compose.waitUntil(2000) { compose.onAllNodesWithTag("pdf-page-number").fetchSemanticsNodes().isNotEmpty() }
            tool("pdf-fullscreen")
            compose.waitUntil(5_000) {
                compose.runOnUiThread {
                    val insets = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                    insets?.isVisible(WindowInsetsCompat.Type.statusBars()) != false
                }
            }
            compose.onNodeWithTag("pdf-page-number").assertIsDisplayed()
            compose.waitForIdle()
            val bounds = surface().fetchSemanticsNode().boundsInRoot
            val pad = compose.activity.resources.configuration.smallestScreenWidthDp >= 600
            val edition = runBlocking { api.bookManifest(id) }
            val path = "api/v1/books/$id/ebook/pdf/${edition.sha256}/0/ink"
            val app = compose.activity.applicationContext
            val file = pdfFile(pdfCache(app, checkNotNull(vm.repository.session.storageScope())), id, edition.sha256)
            compose.waitUntil(10_000) { file.isFile }
            assertTrue(file.readBytes().contentEquals(data.toByteArray()))
            runBlocking {
                val pages = PdfPages(app, vm.repository, owner, id, edition.sha256, 2)
                pages.prepare(PdfPens(app.getSharedPreferences("pdf-tools", 0)))
                assertTrue(pages.local)
                pages.page(0)
                pages.prefetch(0, 1)
                val next = checkNotNull(pages.cached(1))
                assertTrue("prefetch should be reusable", pages.page(1) === next)
                assertTrue("prefetch must not mark the next page read", api.bookProgress(id, "reading", owner).spine == 0)
            }
            val instrument = InstrumentationRegistry.getInstrumentation()
            fun draw(source: String, at: Offset = bounds.center) {
                val x = at.x.toInt()
                val y = at.y.toInt()
                instrument.uiAutomation.executeShellCommand("input $source swipe ${x-60} $y ${x+60} $y 160").use {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
                }
                compose.waitForIdle()
            }
            draw("touchscreen")
            assertTrue(runBlocking { api.pdfInk(path, owner).strokes.isEmpty() })
            draw("stylus")
            if (pad) {
                compose.onNodeWithTag("pdf-marker").assertIsDisplayed()
                compose.waitUntil(8_000) { runBlocking { api.pdfInk(path, owner).strokes.size == 1 } }
                compose.onNodeWithContentDescription(uiString(R.string.pdf_undo)).performClick()
                compose.waitUntil(8_000) { runBlocking { api.pdfInk(path, owner).strokes.isEmpty() } }
                compose.onNodeWithContentDescription(uiString(R.string.pdf_redo)).performClick()
                compose.waitUntil(8_000) { runBlocking { api.pdfInk(path, owner).strokes.size == 1 } }
                compose.onNodeWithTag("pdf-eraser").performClick().assertIsSelected()
                compose.waitForIdle()
                draw("stylus")
                capture("pdf-erased.png")
                compose.waitUntil(8_000) { runBlocking { api.pdfInk(path, owner).strokes.isEmpty() } }
                compose.onNodeWithContentDescription(uiString(R.string.pdf_undo)).performClick()
                compose.waitUntil(8_000) { runBlocking { api.pdfInk(path, owner).strokes.size == 1 } }

                val handle = compose.onNodeWithTag("pdf-handle")
                val before = handle.fetchSemanticsNode().boundsInRoot
                handle.performTouchInput { swipe(center, center + Offset(290f, 76f), 320) }
                assertTrue(handle.fetchSemanticsNode().boundsInRoot.left > before.left + 120f)
                handle.performClick()
                compose.onNodeWithTag("pdf-marker").assertDoesNotExist()
                capture("pdf-collapsed.png")
                handle.performClick()
                compose.onNodeWithTag("pdf-marker").performClick()
                compose.onNodeWithTag("pdf-case").performScrollTo().performClick()
                compose.onNodeWithTag("pdf-add-pen").assertIsDisplayed()
                SystemClock.sleep(300)
                capture("pdf-case.png")
                compose.onNodeWithTag("pdf-add-pen").performClick()
                compose.onAllNodesWithText(uiString(R.string.pdf_fountain)).onLast().performClick()
                compose.onNodeWithText(uiString(R.string.pdf_pressure)).assertExists()
                compose.onNodeWithText(uiString(R.string.pen_ink)).performScrollTo().performClick().assertIsSelected()
                capture("pdf-fountain.png")
                compose.onNodeWithTag("pdf-close-options").performScrollTo()
                compose.onNodeWithTag("pdf-close-options").performClick()
                var start = SystemClock.uptimeMillis()
                val stylus = MotionEvent.PointerProperties().apply { this.id = 0; toolType = MotionEvent.TOOL_TYPE_STYLUS }
                fun sample(action: Int, dx: Float, dy: Float, force: Float = 1f) {
                    val point = MotionEvent.PointerCoords().apply {
                        x = bounds.center.x + dx
                        y = bounds.center.y + dy
                        pressure = force
                    }
                    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 1, arrayOf(stylus),
                        arrayOf(point), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
                    try { assertTrue(instrument.uiAutomation.injectInputEvent(event, true)) }
                    finally { event.recycle() }
                }
                sample(MotionEvent.ACTION_DOWN, -120f, -90f, .1f)
                sample(MotionEvent.ACTION_MOVE, -20f, -80f, .9f)
                sample(MotionEvent.ACTION_UP, 90f, -95f, .4f)
                compose.waitUntil(8000) { runBlocking { api.pdfInk(path, owner).strokes.lastOrNull()?.family == "pressure_pen" } }
                val variable = runBlocking { api.pdfInk(path, owner).strokes.last() }
                val varSamples = com.wildstring.app.ui.InkCodec.samples(variable, 560f / 420f)
                assertTrue(varSamples.size >= 2 && varSamples.maxOf { it.pressure } > varSamples.minOf { it.pressure })
                capture("pdf-pressure.png")
                val original = runBlocking { api.pdfInk(path, owner).strokes }
                fun gesture(vararg points: Pair<Float, Float>) {
                    start = SystemClock.uptimeMillis()
                    points.forEachIndexed { index, (x, y) ->
                        sample(when (index) {
                            0 -> MotionEvent.ACTION_DOWN
                            points.lastIndex -> MotionEvent.ACTION_UP
                            else -> MotionEvent.ACTION_MOVE
                        }, x, y)
                    }
                    compose.waitForIdle()
                }
                fun saved(check: (List<com.wildstring.app.data.PdfStroke>) -> Boolean) {
                    compose.waitUntil(8_000) { runBlocking { check(api.pdfInk(path, owner).strokes) } }
                }
                compose.onNodeWithTag("pdf-select").performClick()
                compose.onNodeWithTag("pdf-rectangle").performClick()
                gesture(-160f to -125f, 20f to 10f, 140f to 50f)
                compose.onNodeWithTag("pdf-selection-actions").assertIsDisplayed()
                capture("pdf-selection.png")
                compose.onNodeWithTag("pdf-to-text").performClick()
                compose.waitUntil(3_000) {
                    compose.onAllNodesWithTag("pdf-recognize-go-settings").fetchSemanticsNodes().isNotEmpty() ||
                        compose.onAllNodesWithTag("pdf-recognize").fetchSemanticsNodes().isNotEmpty()
                }
                SystemClock.sleep(300)
                capture("pdf-recognize.png")
                // Missing-model path goes to Settings and returns preserving the selection.
                val hasGoSettings = compose.onAllNodesWithTag("pdf-recognize-go-settings").fetchSemanticsNodes().isNotEmpty()
                if (hasGoSettings) {
                    compose.onNodeWithTag("pdf-recognize-go-settings").performClick()
                    compose.waitUntil(5_000) { compose.onAllNodesWithTag("ink-model-row-zh-Hans").fetchSemanticsNodes().isNotEmpty() }
                    SystemClock.sleep(300)
                    capture("pdf-settings-models.png")
                    compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                    compose.onNodeWithTag("pdf-selection-actions").assertIsDisplayed()
                    compose.onNodeWithTag("pdf-to-text").performClick()
                }
                if (InstrumentationRegistry.getArguments().getString("tryInkModel") == "yes" && !hasGoSettings) {
                    compose.onNodeWithTag("pdf-recognize").performClick()
                    compose.waitUntil(60_000) { compose.onNodeWithTag("pdf-recognized-text").isDisplayed() }
                    compose.onNodeWithTag("pdf-recognized-text").assertIsDisplayed()
                    capture("pdf-model.png")
                    compose.onNodeWithTag("pdf-recognize-done").performClick()
                } else {
                    compose.onNodeWithText(uiString(R.string.cancel)).performClick()
                }
                compose.onNodeWithTag("pdf-recognize").assertDoesNotExist()
                instrument.uiAutomation.waitForIdle(350, 5000)
                gesture(0f to -50f, 18f to -12f, 36f to 10f)
                saved { list -> list.size == original.size && list.indices.all { list[it].inputs != original[it].inputs } }
                compose.onNodeWithContentDescription(uiString(R.string.pdf_undo)).performClick()
                saved { it == original }
                compose.onNodeWithTag("pdf-select").performClick()
                compose.onNodeWithTag("pdf-lasso").performClick()
                gesture(-150f to -130f, 120f to -130f, 150f to -50f, -130f to -45f, -150f to -130f)
                compose.onNodeWithTag("pdf-copy").performClick()
                saved { it.size == original.size + 1 && it.last().family == variable.family }
                compose.onNodeWithTag("pdf-delete").performClick()
                saved { it == original }
                compose.onNodeWithTag("pdf-marker").performClick()
                compose.onNodeWithTag("pdf-marker").performClick()
                compose.onNodeWithTag("pdf-color-7").performClick()
                compose.onNodeWithTag("pdf-width-1").performClick()
                val trial = compose.onNodeWithTag("pen-sample")
                trial.performTouchInput {
                    swipe(Offset(width * .1f, height * .25f), Offset(width * .8f, height * .25f), 200)
                    swipe(Offset(width * .1f, height * .75f), Offset(width * .8f, height * .75f), 200)
                }
                snapshot("palette")
                val sample = trial.captureToImage().toPixelMap()
                for (y in listOf(sample.height / 4, sample.height * 3 / 4)) {
                    val color = sample[sample.width / 2, y]
                    assertTrue("Both green test strokes must survive until clear", color.green > color.red + .08f)
                }
                compose.onNodeWithContentDescription(uiString(R.string.pdf_sample_clear)).performClick()
                compose.onNodeWithText(uiString(R.string.pdf_try)).assertIsDisplayed()
                compose.onNodeWithTag("pdf-close-options").performClick()
                compose.waitForIdle()

                // Move slightly off horizontal, hold still at the end, and turn the page immediately.
                start = SystemClock.uptimeMillis()
                sample(MotionEvent.ACTION_DOWN, -100f, 0f)
                sample(MotionEvent.ACTION_MOVE, 0f, 6f)
                sample(MotionEvent.ACTION_MOVE, 100f, 12f)
                SystemClock.sleep(500)
                sample(MotionEvent.ACTION_UP, 100f, 12f)
            } else {
                compose.onNodeWithTag("pdf-marker").assertDoesNotExist()
                assertTrue(runBlocking { api.pdfInk(path, owner).strokes.isEmpty() })
            }
            if (!pad) {
                // A phone can index ink written on a tablet without enabling stylus input.
                val stroke = InkCodec.strokeFromSamples(
                    "pen", "pressure_pen", 0x2455AB, 3f, 1f,
                    listOf(InkSample(.2f, .2f, 0L), InkSample(.3f, .3f, 16L)), 560f / 420f,
                )
                runBlocking { api.savePdfInk(path, PdfInk(0, listOf(stroke)), owner) }
                compose.onNodeWithTag("pdf-reader-contents").performClick()
                compose.onNodeWithTag("pdf-notes").performClick()
                compose.waitUntil(8000) { compose.onNodeWithTag("pdf-note-0").isDisplayed() }
                compose.onNode(hasTestTag("pdf-notes-go-settings") or hasTestTag("pdf-recognize")).assertIsDisplayed()
                snapshot("notes")
                compose.onNodeWithTag("pdf-contents-close").performClick()
            }
            if (pad) compose.onNodeWithTag("pdf-marker").performClick()
            surface().performTouchInput { click(Offset(width * .92f, centerY)) }
            compose.waitUntil(8_000) { runBlocking { api.bookProgress(id, "reading", owner).spine == 1 } }
            surface()
            if (pad) {
                compose.onNodeWithTag("pdf-options").assertIsDisplayed()
                compose.onNodeWithTag("pdf-close-options").performClick()
            }
            if (pad) {
                compose.waitUntil(8000) { runBlocking { api.pdfInk(path, owner).strokes.lastOrNull()?.tool == "marker" } }
                val mark = runBlocking { api.pdfInk(path, owner).strokes.last() }
                val markSamples = com.wildstring.app.ui.InkCodec.samples(mark, 560f / 420f)
                assertTrue("styled marker", mark.tool == "marker" && mark.color == 0x33C697 && mark.size == 10f)
                assertTrue("hold should straighten", markSamples.size == 2 && markSamples[0].y == markSamples[1].y)
                assertTrue("snap to text above the starting point", markSamples[0].y in .47f.. .4999f)
                compose.onNodeWithTag("pdf-zoom").performClick()
                capture("pdf-zoom.png")
                compose.onNodeWithTag("pdf-fit-width").performClick()
            }
            surface().performTouchInput { swipeRight() }
            compose.waitUntil(10_000) { runBlocking { api.bookProgress(id, "reading", owner).spine == 0 } }
            surface()
            if (pad) {
                compose.waitUntil(10_000) {
                    val frame = instrument.uiAutomation.takeScreenshot()
                    val wide = frame.getPixel(15, frame.height / 2) == android.graphics.Color.WHITE
                    frame.recycle()
                    wide
                }
                capture("pdf-width.png")
                if (bounds.width > bounds.height) {
                    // Stop with the bottom of page one and the heading of page two both visible.
                    val beforeScroll = runBlocking { api.pdfInk(path, owner).strokes }
                    val travel = bounds.width * 560f / 420f - bounds.height * .30f
                    val drags = kotlin.math.ceil(travel / (bounds.height * .60f)).toInt()
                    fun scrollToPage(index: Int) {
                        repeat(drags) {
                            surface().performTouchInput {
                                down(Offset(width * .76f, height * if (index == 1) .83f else .17f))
                                moveBy(Offset(0f, travel / drags * if (index == 1) -1f else 1f), delayMillis = 120)
                                move(delayMillis = 180)
                                up()
                            }
                        }
                        compose.waitUntil(8_000) { runBlocking { api.bookProgress(id, "reading", owner).spine == index } }
                        compose.onNodeWithTag("pdf-page-number").assertContentDescriptionEquals(uiString(R.string.pdf_page, index + 1, 2))
                    }
                    scrollToPage(1)
                    val header = compose.onNodeWithTag("pdf-page-number").fetchSemanticsNode().boundsInRoot
                    val frame = instrument.uiAutomation.takeScreenshot()
                    val top = frame.getPixel(frame.width / 2, header.center.y.toInt())
                    frame.recycle()
                    assertTrue("Overlay top bar covers scrolled PDF", top != android.graphics.Color.WHITE)
                    capture("pdf-pan.png") { image ->
                        val x = (bounds.left + bounds.width * .82f).toInt()
                        val above = (bounds.top + .22f * bounds.height).toInt()
                        val below = (bounds.top + .40f * bounds.height).toInt()
                        image.getPixel(x, above) == android.graphics.Color.WHITE &&
                            image.getPixel(x, below) == android.graphics.Color.WHITE &&
                            (above..below).any { image.getPixel(x, it) != android.graphics.Color.WHITE }
                    }
                    scrollToPage(0)
                    assertEquals(beforeScroll, runBlocking { api.pdfInk(path, owner).strokes })
                }
                // Center tap toggles overlay chrome without shifting PDF viewport.
                val beforeBounds = surface().fetchSemanticsNode().boundsInRoot
                surface().performTouchInput { click(center) }
                compose.waitUntil(2_000) { compose.onAllNodesWithTag("pdf-top-bar").fetchSemanticsNodes().isEmpty() }
                assertEquals(beforeBounds, surface().fetchSemanticsNode().boundsInRoot)
                surface().performTouchInput { click(center) }
                compose.waitUntil(2_000) { compose.onAllNodesWithTag("pdf-top-bar").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("pdf-top-bar").assertIsDisplayed()

                compose.onNodeWithTag("pdf-zoom").performClick()
                compose.onNodeWithTag("pdf-scale-1.0").performClick()
                surface().performTouchInput { click(Offset(width * .92f, centerY)) }
                compose.waitUntil(8000) { runBlocking { api.bookProgress(id, "reading", owner).spine == 1 } }
                compose.onNodeWithTag("pdf-reader-contents").performClick()
                compose.onNodeWithTag("pdf-notes").performClick()
                compose.waitUntil(8000) { compose.onAllNodesWithTag("pdf-note-0").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("pdf-note-search").performTextInput("2")
                compose.onNodeWithTag("pdf-note-0").assertDoesNotExist()
                compose.onNodeWithTag("pdf-note-search").performTextClearance()
                compose.waitUntil(8000) { compose.onAllNodesWithTag("pdf-note-image-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                snapshot("notes")
                compose.onNodeWithTag("pdf-note-0").performClick()
                compose.onNodeWithTag("pdf-notebook").assertDoesNotExist()
                compose.waitUntil(8000) { runBlocking { api.bookProgress(id, "reading", owner).spine == 0 } }
                surface()

                // Verify unified search panel opens alongside the PDF page.
                compose.onNodeWithTag("pdf-search").performClick()
                compose.onNodeWithTag("pdf-search-pane").assertIsDisplayed()
                compose.onNodeWithTag("pdf-search-input").performTextInput("Spring")
                snapshot("search")
                compose.onNodeWithContentDescription(uiString(R.string.clear_search)).performClick()
                compose.onNodeWithTag("pdf-search-pane").assertIsDisplayed()
                compose.onNodeWithTag("pdf-search-close").performClick()

                compose.onNodeWithTag("pdf-pen").performClick()
                val before = runBlocking { api.pdfInk(path, owner).strokes }
                compose.onNodeWithTag("pdf-magnify").performClick()
                val window = compose.onNodeWithTag("pdf-writing")
                surface().performTouchInput { click(Offset(centerX, height * .32f)) }
                compose.waitForIdle()
                draw("stylus", window.fetchSemanticsNode().boundsInRoot.center)
                compose.waitUntil(8000) { runBlocking { api.pdfInk(path, owner).strokes.size == before.size + 1 } }
                val stroke = runBlocking { api.pdfInk(path, owner).strokes.last() }
                val strokeSamples = com.wildstring.app.ui.InkCodec.samples(stroke, 560f / 420f)
                assertTrue("The lens maps writing into the indicated page band", strokeSamples.all { it.y in .29f.. .35f })
                capture("pdf-writing.png")
                compose.onNodeWithTag("pdf-lens-newline").performClick()
                compose.onNodeWithTag("pdf-lens-close").performClick()
                compose.onNodeWithContentDescription(uiString(R.string.pdf_undo)).performClick()
                compose.waitUntil(8000) { runBlocking { api.pdfInk(path, owner).strokes == before } }
            }
            capture("pdf-page.png") { frame ->
                // Wait for AndroidView to draw the white fixture, not just for the Compose node.
                frame.getPixel(frame.width / 2, frame.height * 2 / 5) == android.graphics.Color.WHITE
            }
        } finally {
            runBlocking { api.clearBookProgress(id, owner) }
            compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() }
        }
    }

    @Test fun audiobookSessionSurvivesLeavingTheBookshelf() {
        val endpoint = InstrumentationRegistry.getArguments().getString("realBackend")
        assumeTrue("Disposable synthetic realBackend is required", endpoint != null)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        var controller: MediaController? = null
        var audioSeriesPatched = false
        var guideSeriesPatched = false
        var duration = 0L
        var audioBookId = ""
        var guideBookId = ""
        try {
        val connecting = compose.runOnIdle {
            vm.repository.session.invalidate(); vm.sharing.mode("off")
            vm.connect(endpoint!!, "admin", "disposable-browser-test-password", true)
        }
        compose.waitUntil(20_000) { connecting.isCompleted && vm.state.value.connected && !vm.state.value.loading }
        runBlocking {
            val api = vm.repository.api()
            val owner = RequestOwner(vm.repository.session.cacheScope())
            val books = api.books().items
            val audioSummary = books.first { it.title == "雨夜电台故事集" }
            val guideSummary = books.first { it.title == "撒野漫游指南" }
            audioBookId = audioSummary.id
            duration = checkNotNull(audioSummary.audiobookSummary).totalDurationMs
            guideBookId = guideSummary.id
            // This fixture checks the volume label before the first listening checkpoint.
            api.clearBookProgress(audioBookId, owner)
            api.updateBookMetadata(audioBookId, JsonObject().apply {
                addProperty("series_name", "雨夜系列")
                addProperty("series_index", 1)
                addProperty("description", "沿着雨夜长街展开的有声故事集，包含多章节连载与精选收录。")
            }, owner)
            audioSeriesPatched = true
            api.updateBookMetadata(guideBookId, JsonObject().apply {
                addProperty("series_name", "雨夜系列")
                addProperty("series_index", 2)
            }, owner)
            guideSeriesPatched = true
        }
        openBookshelf()
        val seriesCard = hasTestTag("series-card-雨夜系列") and hasClickAction()
        compose.waitUntil(20_000) { compose.onAllNodes(seriesCard).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(seriesCard).assertIsDisplayed()
        val compact = compose.onNodeWithTag("bottom-navigation").isDisplayed()
        fun toggleGrouping() {
            if (compact) compose.onNodeWithTag("books-open-filters").performClick()
            compose.onNodeWithTag("books-group-series-toggle").performScrollTo().assertIsDisplayed().performClick()
            if (compact) compose.onNodeWithTag("books-apply-filters").performClick()
        }
        compose.onAllNodesWithText("雨夜电台故事集").assertCountEquals(0)
        compose.waitForIdle()
        Thread.sleep(4000)
        compose.waitForIdle()
        capture("bookshelf-series-collapsed-light.png")
        compose.runOnIdle { vm.settings.appearance("dark") }
        compose.waitForIdle()
        Thread.sleep(400)
        capture("bookshelf-series-collapsed-dark.png") { frame ->
            android.graphics.Color.red(frame.getPixel(frame.width / 2, frame.height / 14)) < 64
        }
        compose.runOnIdle { vm.settings.appearance("light") }
        compose.waitForIdle()
        Thread.sleep(300)

        toggleGrouping()
        val audio = hasText("雨夜电台故事集", substring = true) and hasClickAction()
        compose.waitUntil(10_000) { compose.onAllNodes(audio).fetchSemanticsNodes().isNotEmpty() }
        toggleGrouping()
        compose.waitUntil(10_000) { compose.onAllNodes(seriesCard).fetchSemanticsNodes().isNotEmpty() }

        compose.onNode(seriesCard).performScrollTo()
        if (compact) {
            val navTop = compose.onNodeWithTag("bottom-navigation").getBoundsInRoot().top
            if (compose.onNode(seriesCard).getBoundsInRoot().bottom > navTop) {
                compose.onNodeWithTag("books-grid").performTouchInput {
                    swipeUp(startY = bottom * 0.6f, endY = top + 40f)
                }
                compose.waitForIdle()
            }
        }
        compose.onNode(seriesCard).assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("books-series-back").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(uiString(R.string.books_series_book_count, 2)).assertIsDisplayed()
        compose.onAllNodes(hasText(uiString(R.string.books_series_volume, "1"), substring = true)).onFirst().assertIsDisplayed()
        compose.onAllNodes(hasText(uiString(R.string.books_series_volume, "2"), substring = true)).onFirst().assertIsDisplayed()
        compose.onNode(audio).assertIsDisplayed()
        compose.onAllNodes(hasText("撒野漫游指南", substring = true) and hasClickAction()).onFirst().assertIsDisplayed()
        if (compact) compose.onNodeWithTag("books-clear-active-filters").assertDoesNotExist()
        capture("bookshelf-series-expanded-light.png")
        compose.onAllNodes(audio).onFirst().performClick()
        val listen = (hasText(uiString(R.string.books_listen), substring = false) or hasText(uiString(R.string.books_continue_listening_action), substring = false)) and hasClickAction()
        compose.waitUntil(15_000) { compose.onAllNodes(listen).fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("第一话：雨夜来信").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        Thread.sleep(3800)
        capture("book-grouped-overview-light.png")
        compose.runOnIdle { vm.settings.appearance("dark") }
        compose.waitForIdle()
        capture("book-grouped-overview-dark.png") { frame ->
            android.graphics.Color.red(frame.getPixel(frame.width / 2, frame.height / 14)) < 64
        }
        compose.runOnIdle { vm.settings.appearance("light") }
        compose.waitForIdle()
        compose.onNodeWithText(formatTime(duration), substring = true).assertIsDisplayed()
        compose.onNodeWithText(uiString(R.string.books_field_description)).assertDoesNotExist()
        openBookInfo()
        compose.onNodeWithText(uiString(R.string.books_field_description)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("雨夜系列 · " + uiString(R.string.books_series_volume, "1")).performScrollTo().assertIsDisplayed()
        capture("book-info-series-expanded-light.png")
        compose.onNodeWithText(uiString(R.string.books_close)).performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasScrollAction()).onFirst().performTouchInput {
            val fromY = if (height > width) height * 0.90f else height * 0.72f
            val toY = if (height > width) height * 0.12f else height * 0.36f
            swipe(Offset(centerX, fromY), Offset(centerX, toY), durationMillis = 800L)
        }
        compose.waitForIdle()
        Thread.sleep(500)
        capture("book-grouped-detail-light.png")
        compose.runOnIdle { vm.settings.appearance("dark") }
        compose.waitForIdle()
        capture("book-grouped-detail-dark.png") { frame ->
            android.graphics.Color.red(frame.getPixel(frame.width / 2, frame.height / 14)) < 64
        }
        compose.runOnIdle { vm.settings.appearance("light") }
        compose.waitForIdle()
        val search = compose.onNode(hasSetTextAction())
        search.assertDoesNotExist()
        compose.onNodeWithContentDescription(uiString(R.string.books_search_chapters)).performScrollTo().performClick()
        search.performScrollTo().performTextInput("长街回声")
        compose.onNodeWithText("第二话：长街回声").assertDoesNotExist()
        compose.onNodeWithText(uiString(R.string.books_show_hidden_chapters, 2)).performScrollTo().performClick()
        compose.onNodeWithText("第二话：长街回声").assertExists()
        capture("book-detail-search.png")
        compose.onNodeWithContentDescription(uiString(R.string.books_close_search)).performScrollTo().performClick()
        search.assertDoesNotExist()
        compose.onNodeWithText("晨间").performClick()
        compose.onNodeWithText("第一话：雨夜来信").assertDoesNotExist()
        compose.onNodeWithText(uiString(R.string.books_all_chapter_sections)).performClick()
        compose.onNodeWithText(uiString(R.string.books_hide_hidden_chapters, 2)).performScrollTo()
        val token = SessionToken(compose.activity, ComponentName(compose.activity, BookPlaybackService::class.java))
        val connection = MediaController.Builder(compose.activity, token).buildAsync()
        controller = connection.get(10, TimeUnit.SECONDS)
        val activeController = checkNotNull(controller)
        run {
            compose.onNode(listen).performScrollTo().performClick()
            try {
                compose.waitUntil(12_000) { compose.runOnIdle { activeController.isPlaying } }
            } catch (cause: ComposeTimeoutException) {
                val state = compose.runOnIdle {
                    "items=${activeController.mediaItemCount}, state=${activeController.playbackState}, " +
                        "playWhenReady=${activeController.playWhenReady}, error=${activeController.playerError?.errorCodeName}"
                }
                throw AssertionError("Audiobook failed to start ($state)", cause)
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("book-mini-player").fetchSemanticsNodes().isNotEmpty()
            }
            capture("book-mini-player-light.png")
            compose.onNodeWithTag("book-mini-player-open").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("book-audio-player").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(uiString(R.string.pod_player_rewind_15)).assertHasClickAction()
            compose.onNodeWithContentDescription(uiString(R.string.pod_player_forward_30)).assertHasClickAction()
            compose.onNodeWithTag("book-audio-stop").assertDoesNotExist()
            compose.onNodeWithTag("book-audio-more").performClick()
            compose.onNodeWithTag("book-audio-stop").performClick()
            compose.onNodeWithText(uiString(R.string.books_stop_listening_confirm)).assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.cancel)).performClick()
            compose.onNodeWithTag("book-audio-player").assertIsDisplayed()
            compose.onNodeWithTag("book-series-autoplay-toggle").performScrollTo().assertIsDisplayed().assertIsSelected()
            compose.onNodeWithTag("book-series-autoplay-toggle").performClick()
            compose.waitUntil(5_000) {
                runCatching { compose.onNodeWithTag("book-series-autoplay-toggle").assertIsNotSelected(); true }.getOrDefault(false)
            }
            compose.onNodeWithTag("book-series-autoplay-toggle").performClick()
            compose.waitUntil(5_000) {
                runCatching { compose.onNodeWithTag("book-series-autoplay-toggle").assertIsSelected(); true }.getOrDefault(false)
            }
            capture("book-audio-player-light.png")
            compose.runOnIdle { vm.settings.appearance("dark") }
            compose.waitForIdle()
            Thread.sleep(500)
            capture("book-audio-player-dark.png") { frame ->
                // The center of the header now contains the transcript tab label.
                android.graphics.Color.red(frame.getPixel(frame.width / 40, frame.height / 14)) < 64
            }
            compose.runOnIdle { vm.settings.appearance("light") }
            compose.waitForIdle()
            compose.runOnIdle { activeController.pause() }
            compose.waitUntil(10_000) { compose.runOnIdle { !activeController.isPlaying } }
            val progress = compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label))
            progress.seekPlaybackTo(4500L)
            compose.waitUntil(10_000) { compose.runOnIdle { activeController.currentPosition == 4500L } }
            progress.assertPlaybackProgress(4500L, compose.runOnIdle { activeController.duration })
            val mode = compose.onNodeWithTag("book-seek-mode")
            mode.performScrollTo().performClick()
            val firstDuration = vm.bookPlayback.state.value.chapters.first().resolvedDurationMs
            progress.seekPlaybackTo(firstDuration + 2_000)
            compose.waitUntil(10_000) { compose.runOnIdle { activeController.currentMediaItemIndex == 2 } }
            progress.seekPlaybackTo(4_500)
            compose.waitUntil(10_000) { compose.runOnIdle { activeController.currentMediaItemIndex == 0 && activeController.currentPosition == 4500L } }
            mode.performClick()
            val phone = compose.onAllNodesWithTag("book-player-chapters-open").fetchSemanticsNodes().isNotEmpty()
            if (phone) {
                compose.onNodeWithTag("book-player-cover").performTouchInput { swipeLeft() }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("transcript-lines").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("book-player-cover").assertDoesNotExist()
                compose.onNodeWithTag("book-audio-play-toggle").assertIsDisplayed()
                compose.onNodeWithTag("transcript-lines").performTouchInput { swipeRight(startX = width * .2f, endX = width * .85f) }
                compose.onNodeWithTag("book-player-cover").assertIsDisplayed()
            }
            compose.onNodeWithTag("book-tab-2").performClick()
            compose.onNodeWithTag("book-recap-load").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("book-recap-sources").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("recap-line-0").assertDoesNotExist()
            capture("listening-recap.png")
            compose.runOnIdle { vm.settings.appearance("dark") }
            capture("listening-recap-dark.png") { frame ->
                android.graphics.Color.red(frame.getPixel(frame.width / 40, frame.height / 14)) < 64
            }
            compose.onNodeWithTag("book-recap-sources").performScrollTo().performClick()
            compose.onNodeWithTag("recap-line-1").assertDoesNotExist()
            compose.onNodeWithTag("recap-line-0").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("transcript-line-1").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("讲述人").assertDoesNotExist()
            capture("listening-transcript-dark.png")
            compose.runOnIdle { vm.settings.appearance("light") }
            capture("listening-transcript.png") { frame ->
                android.graphics.Color.red(frame.getPixel(frame.width / 40, frame.height / 14)) > 160
            }
            if (phone) androidx.test.espresso.Espresso.pressBack()
            else compose.onNodeWithTag("book-tab-0").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("recap-line-0").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("book-playback-return").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { activeController.currentPosition == 4500L && !activeController.isPlaying } }
            compose.runOnIdle { activeController.play() }
            compose.waitUntil(10_000) { compose.runOnIdle { activeController.isPlaying } }
            compose.onNodeWithContentDescription(uiString(R.string.books_next_chapter)).performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { activeController.currentMediaItemIndex == 2 } }
            compose.runOnIdle { activeController.seekTo(0, 11_800L) }
            compose.waitUntil(10_000) { compose.runOnIdle { activeController.currentMediaItemIndex == 2 } }
            val playerList = hasTestTag("book-player-chapter-list")
            val listContents = hasAnyAncestor(playerList)
            if (compose.onAllNodes(playerList).fetchSemanticsNodes().isEmpty()) {
                compose.onNodeWithTag("book-player-chapters-open").performScrollTo().performClick()
            }
            compose.waitUntil(10_000) {
                compose.onAllNodes(listContents and hasText(uiString(R.string.chapter_unheard))).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(listContents and hasText(uiString(R.string.books_locate_chapter))).performClick()
            capture("book-grouped-player-light.png")
            compose.runOnIdle { vm.settings.appearance("dark") }
            waitForTheme("dark")
            capture("book-grouped-player-dark.png") { frame ->
                // Wait for the sheet itself, not just the underlying player, to draw its dark surface.
                android.graphics.Color.red(frame.getPixel(frame.width * 3 / 4, frame.height / 2)) < 96
            }
            compose.runOnIdle { vm.settings.appearance("light") }
            compose.onNode(listContents and hasText(uiString(R.string.books_show_hidden_chapters, 2))).performClick()
            compose.onNode(listContents and hasText(uiString(R.string.books_hide_hidden_chapters, 2))).assertExists()
            val playerSearch = compose.onNode(listContents and hasSetTextAction())
            playerSearch.assertDoesNotExist()
            compose.onNode(hasContentDescription(uiString(R.string.books_search_chapters)) and hasAnyAncestor(hasTestTag("book-player-chapter-tools"))).performClick()
            playerSearch.assertIsFocused().performTextReplacement("长街回声")
            playerSearch.performImeAction()
            val hiddenChapter = listContents and hasText("第二话：长街回声")
            compose.waitUntil(5_000) { compose.onAllNodes(hiddenChapter).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hiddenChapter).performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { activeController.currentMediaItemIndex == 1 && activeController.isPlaying } }
            compose.onNodeWithTag("book-audio-collapse").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("book-audio-player").fetchSemanticsNodes().isEmpty()
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(uiString(R.string.books_continue_listening_action)).fetchSemanticsNodes().isNotEmpty()
            }
            leaveBookDetail()
            compose.onNodeWithTag("nav-search").performClick()
            compose.onNodeWithTag("book-mini-player").assertIsDisplayed()
            assertTrue(compose.runOnIdle { activeController.isPlaying })
            assertTrue(compose.runOnIdle { activeController.currentMediaItem?.mediaId?.startsWith("book:") == true })
            compose.onNodeWithTag("book-mini-player-open").performClick()
            compose.onNodeWithTag("book-player-open-detail").performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(listen).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(10_000) { vm.state.value.tab == "search" }


            // Clear series metadata before pairing Portable Pages so pairing does not pull Portable Pages into 雨夜系列.
            compose.runOnIdle { vm.bookPlayback.stopAndClose() }
            val (portableId, audioId, audioTitle) = runBlocking {
                val api = vm.repository.api()
                val owner = RequestOwner(vm.repository.session.cacheScope())
                if (audioSeriesPatched && audioBookId.isNotEmpty()) {
                    api.updateBookMetadata(audioBookId, JsonObject().apply {
                        add("series_name", com.google.gson.JsonNull.INSTANCE)
                        add("series_index", com.google.gson.JsonNull.INSTANCE)
                        add("description", com.google.gson.JsonNull.INSTANCE)
                    }, owner)
                    audioSeriesPatched = false
                }
                if (guideSeriesPatched && guideBookId.isNotEmpty()) {
                    api.updateBookMetadata(guideBookId, JsonObject().apply {
                        add("series_name", com.google.gson.JsonNull.INSTANCE)
                        add("series_index", com.google.gson.JsonNull.INSTANCE)
                    }, owner)
                    guideSeriesPatched = false
                }
                val items = api.books().items
                val portable = items.first { it.title == "Portable Pages" }
                val audioBook = items.first { it.hasAudiobook && !it.hasEbook }
                api.pairBook(portable.id, JsonObject().apply { addProperty("other_book_id", audioBook.id) }, owner)
                Triple(portable.id, audioBook.id, audioBook.title)
            }
            try {
                openBookshelf()
                compose.waitForIdle()
                if (compose.onAllNodesWithTag("books-series-back").fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithTag("books-series-back").performClick()
                    compose.waitUntil(10_000) {
                        compose.onAllNodesWithTag("books-series-back").fetchSemanticsNodes().isEmpty()
                    }
                }
                val readCard = hasText("Portable Pages", substring = true) and hasClickAction()
                compose.waitUntil(15_000) { compose.onAllNodes(readCard).fetchSemanticsNodes().isNotEmpty() }
                compose.onAllNodes(readCard).onFirst().performClick()
                val openRead = hasText(uiString(R.string.books_continue_reading_action)) or hasText(uiString(R.string.books_read))
                compose.waitUntil(10_000) { compose.onAllNodes(openRead).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(openRead).performClick()
                val tools = hasContentDescription(uiString(R.string.books_tools)) and isEnabled()
                compose.waitUntil(15_000) { compose.onAllNodes(tools).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("book-reader-audio-toggle").assertIsDisplayed()
                compose.onNode(tools).performClick()
                setReaderDarkMode(false)
                compose.onNode(tools).performClick()
                val stage = compose.onNodeWithTag("book-reader-stage").getBoundsInRoot()
                compose.onNodeWithTag("book-reader-audio-toggle").performClick()
                compose.waitUntil(12_000) {
                    compose.onAllNodesWithTag("book-reader-audio-bar").fetchSemanticsNodes().isNotEmpty() &&
                        compose.runOnIdle { activeController.isPlaying }
                }
                assertTrue(compose.onNodeWithTag("book-reader-stage").getBoundsInRoot() == stage)
                val rewind = compose.onNodeWithContentDescription(uiString(R.string.pod_player_rewind_15))
                val forward = compose.onNodeWithContentDescription(uiString(R.string.pod_player_forward_30))
                val tablet = compose.activity.resources.configuration.run { minOf(screenWidthDp, screenHeightDp) >= 600 }
                capture("reader-companion-audio-light.png")
                if (tablet) {
                    rewind.assertDoesNotExist()
                    forward.assertDoesNotExist()
                    val capsule = compose.onNodeWithTag("book-reader-audio-bar").fetchSemanticsNode().boundsInRoot
                    val bottomBar = compose.onNodeWithTag("book-reader-bottom-bar").fetchSemanticsNode().boundsInRoot
                    assertTrue(capsule.width < bottomBar.width)
                    assertEquals(bottomBar.center.x, capsule.center.x, 1f)
                    val play = compose.onNodeWithTag("book-reader-audio-play")
                    play.performClick()
                    compose.waitUntil(5_000) { compose.runOnIdle { !activeController.isPlaying } }
                    compose.onNodeWithTag("book-reader-audio-open").performClick()
                    compose.waitUntil(5_000) { compose.onNodeWithTag("book-audio-player").isDisplayed() }
                    rewind.assertHasClickAction()
                    forward.assertHasClickAction()
                    compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label)).assertIsEnabled()
                    compose.onNodeWithTag("book-audio-collapse").performClick()
                    compose.waitUntil(5_000) { !compose.onNodeWithTag("book-audio-player").isDisplayed() }
                    assertTrue(compose.onNodeWithTag("book-reader-stage").getBoundsInRoot() == stage)
                    play.performClick()
                    compose.waitUntil(10_000) { compose.runOnIdle { activeController.isPlaying } }
                } else {
                    rewind.assertHasClickAction()
                    forward.assertHasClickAction()
                }
                if (compose.onAllNodesWithTag("book-reader-pager").fetchSemanticsNodes().isEmpty()) {
                    compose.onNodeWithContentDescription(uiString(R.string.books_tools)).performClick()
                    compose.onNodeWithText(uiString(R.string.books_pages)).performClick().assertIsSelected()
                    compose.onNodeWithTag("book-reader-tools-backdrop").performTouchInput {
                        click(Offset(4f, centerY))
                    }
                    compose.waitUntil(5_000) {
                        compose.onAllNodesWithTag("book-reader-pager").fetchSemanticsNodes().isNotEmpty() &&
                            compose.onAllNodesWithTag("book-reader-tools").fetchSemanticsNodes().isEmpty()
                    }
                }
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("book-reader-audio-bar").fetchSemanticsNodes().isNotEmpty()
                }
                val pagerBounds = compose.onNodeWithTag("book-reader-pager").getBoundsInRoot()
                val audioBounds = compose.onNodeWithTag("book-reader-audio-bar").getBoundsInRoot()
                assertTrue(
                    "Paged text ($pagerBounds) must not be covered by companion audio bar ($audioBounds)",
                    pagerBounds.bottom <= audioBounds.top,
                )
                capture("reader-pages-companion-audio-light.png")
                tapReader()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("book-reader-top-bar").fetchSemanticsNodes().isEmpty() &&
                        compose.onAllNodesWithTag("book-reader-bottom-bar").fetchSemanticsNodes().isEmpty()
                }
                assertTrue(compose.runOnIdle { activeController.isPlaying })
                assertTrue(compose.onNodeWithTag("book-reader-stage").getBoundsInRoot() == stage)
                tapReader()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("book-reader-audio-bar").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("book-reader-audio-hide").performClick()
                compose.onNodeWithTag("book-reader-bottom-bar").assertDoesNotExist()
                assertTrue(compose.runOnIdle { activeController.isPlaying })
            } finally {
                compose.runOnIdle { vm.bookPlayback.stopAndClose() }
                runBlocking {
                    val api = vm.repository.api()
                    val owner = RequestOwner(vm.repository.session.cacheScope())
                    val current = api.books().items.firstOrNull { it.id == portableId }
                    if (current != null && current.hasAudiobook) {
                        val splitRes = api.splitBook(portableId, JsonObject().apply { addProperty("carrier", "audiobook") }, owner)
                        val splitId = splitRes.get("id")?.asString
                        if (splitId != null && audioTitle != current.title) {
                            api.updateBookMetadata(splitId, JsonObject().apply { addProperty("title", audioTitle) }, owner)
                        }
                    }
                    check(api.books().items.any { it.id == portableId || it.hasEbook } && api.books().items.any { it.hasAudiobook && !it.hasEbook }) {
                        "Split recovery failed after audioId=$audioId"
                    }
                }
            }
        }
        } finally {
            runBlocking {
                runCatching {
                    val api = vm.repository.api()
                    val owner = RequestOwner(vm.repository.session.cacheScope())
                    if (audioSeriesPatched && audioBookId.isNotEmpty()) {
                        api.updateBookMetadata(audioBookId, JsonObject().apply {
                            add("series_name", com.google.gson.JsonNull.INSTANCE)
                            add("series_index", com.google.gson.JsonNull.INSTANCE)
                            add("description", com.google.gson.JsonNull.INSTANCE)
                        }, owner)
                    }
                    if (guideSeriesPatched && guideBookId.isNotEmpty()) {
                        api.updateBookMetadata(guideBookId, JsonObject().apply {
                            add("series_name", com.google.gson.JsonNull.INSTANCE)
                            add("series_index", com.google.gson.JsonNull.INSTANCE)
                        }, owner)
                    }
                }
            }
            compose.runOnIdle {
                vm.bookPlayback.stopAndClose()
                controller?.pause()
                controller?.release()
                vm.settings.appearance("system")
                vm.repository.session.invalidate()
            }
        }
    }

}
