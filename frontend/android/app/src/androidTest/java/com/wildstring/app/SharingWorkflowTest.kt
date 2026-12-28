package com.wildstring.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.data.text
import com.wildstring.app.ui.MusicViewModel
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SharingWorkflowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val writes = LinkedBlockingQueue<Pair<String, JsonObject>>()
    private val previews = AtomicInteger()
    private var version = 1
    private var contentType = "text/plain"
    private var original: ByteArray? = null
    private val audio get() = contentType == "audio/mpeg"
    private val book = """{"id":"river","title":"沿河而行","authors":["林川"],"library_id":"mine","personal":true,
        "has_ebook":true,"can_share":true,"can_delete":true,"can_manage":true,"can_edit":true,"tags":["旅行"]}"""
    private val show = """{"id":"radio","title":"夜航电台","author":"江月","feed_url":"https://example.invalid/radio",
        "followed":true,"can_share":true,"description":"沿河的声音","total_episodes":0}"""
    private fun submission() = """{"id":"novel","kind":"${if (audio) "music" else "book"}","title":"长河 · 河畔的四季与一场久别重逢",
        "submitter":"reader01","version":$version,"status":"pending","can_review":true,"library_name":"家人的收藏",
        "preview_url":"/api/v1/sharing/submissions/novel/preview","preview_token":"sample-$version",
        "preview_type":"$contentType"}"""

    private val dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            val path = request.requestUrl!!.encodedPath.removePrefix("/api/v1/")
            if (request.method == "POST" && (path.startsWith("sharing/") || path.endsWith("/share"))) {
                writes.add(path to JsonParser.parseString(request.body.readUtf8()).asJsonObject)
            }
            if (path.startsWith("books/") && path.contains("/progress")) writes.add(path to JsonObject())
            return when (path) {
                "auth/status" -> json("""{"configured":true,"authenticated":${request.getHeader("Cookie") != null},"user":{"id":"alice","username":"alice","profile":"listener"}}""")
                "auth/login" -> json("{}").setHeader("Set-Cookie", "wildstring_session=alice; Path=/; Max-Age=3600")
                "agent/notifications" -> json("""{"items":[{"id":"notice","title":"有新的投稿待审核","severity":"info","summary":"请先查看原件和本版资料",
                    "actions":[{"target":"sharing","params":{"submission_id":"novel"}}]}],"total":1,"unread_count":1}""")
                "sharing" -> json("""{"spaces":[{"kind":"podcast","id":"family","name":"共享目录","mode":"family","can_add":true}],
                    "submissions":[${submission()}],"podcasts":[{"id":"shared","title":"社区广播","followed":false}]}""")
                "sharing/submissions/novel" -> json(submission())
                "sharing/submissions/novel/preview" -> {
                    if (request.getHeader("Cookie") == null || request.getHeader("X-Wildstring-Client") != "android") return json("{}").setResponseCode(403)
                    val count = previews.incrementAndGet()
                    original?.let { return MockResponse().setBody(Buffer().write(it)).setHeader("Content-Type", contentType) }
                    if (audio) {
                        val sample = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
                        MockResponse().setBody(Buffer().write(sample)).setHeader("Content-Type", "audio/mpeg")
                    } else if (count == 1) json("{}").setResponseCode(503)
                    else MockResponse().setBody("第 $version 版原文。桥下，河水从山间流过。").setHeader("Content-Type", "text/plain")
                }
                "sharing/submissions/novel/approve" -> if (audio) json("""{"ok":true}""") else {
                    version++
                    json("""{"detail":"submission_version_conflict"}""").setResponseCode(409)
                }
                "sharing/submissions/novel/return" -> json("""{"ok":true}""")
                "book-libraries" -> json("""{"items":[{"id":"mine","name":"我的书架","personal":true,"can_add_ebook":true},
                    {"id":"fiction","name":"家庭文集","mode":"collaboration","can_add_ebook":true},{"id":"restricted","name":"其他"}]}""")
                "books" -> json("""{"items":[$book]}""")
                "books/river" -> json(book)
                "books/river/share" -> json("""{"status":"pending","submission_id":"new"}""").setResponseCode(202)
                "podcasts" -> json("[$show]")
                "podcasts/radio" -> json("""{"podcast":$show,"episodes":[]}""")
                "podcasts/radio/share" -> json("""{"id":"radio"}""").setResponseCode(201)
                "podcasts/catalog-settings" -> json("""{"can_add":false}""")
                "favorites/ids" -> json("""{"ids":[]}""")
                "albums", "tracks", "agent/connections" -> json("""{"items":[],"total":0}""")
                "libraries" -> json("[]")
                else -> json("{}").setResponseCode(404)
            }
        }
    }

    private fun connected(block: (MusicViewModel) -> Unit) {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        MockWebServer().use { server ->
            server.dispatcher = dispatcher
            server.start()
            try {
                val login = compose.runOnIdle { vm.connect(server.url("/").toString(), "alice", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.onNodeWithTag("nav-books").performClick()
                await("book-card-river")
                block(vm)
            } finally {
                compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() }
            }
        }
    }

    private fun await(tag: String): SemanticsNodeInteraction {
        val node = compose.onNodeWithTag(tag)
        compose.waitUntil(10_000) { node.isDisplayed() }
        return node
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("auditTheme") == null) return
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 2_000)
        // With software graphics, the compositor can still be showing the previous frame.
        android.os.SystemClock.sleep(650)
        auditShot(name)
    }

    private fun openReview() {
        if (compose.onNodeWithTag("bottom-navigation").isDisplayed()) await("books-more").performClick()
        await("open-notifications").performClick()
        await("notice-submission-novel").performClick()
    }

    @Test fun stalePreviewCannotApproveAndReturnRequiresTheLatestOriginalAndAReason() = connected {
        openReview()
        val retry = compose.onNodeWithText(uiString(R.string.retry))
        compose.waitUntil(10_000) { retry.isDisplayed() }
        await("submission-approve").assertIsNotEnabled()
        await("submission-return").assertIsNotEnabled()
        capture("review-error")
        retry.performClick()
        await("submission-text").assertTextContains("第 1 版", substring = true)
        capture("review-book")
        await("submission-approve").assertIsEnabled().performClick()
        compose.waitUntil(10_000) { retry.isDisplayed() }
        compose.onNodeWithTag("submission-approve").assertDoesNotExist()
        retry.performClick()
        await("submission-text").assertTextContains("第 2 版", substring = true)
        await("submission-return").performClick()
        await("submission-confirm").assertIsNotEnabled()
        await("submission-input").performTextInput("请核对署名")
        assertEquals(1, writes.size)
        capture("review-return")
        await("submission-confirm").performClick()
        compose.waitUntil(10_000) { !compose.onNodeWithTag("submission-dialog").isDisplayed() }
        assertEquals(3, previews.get())
        assertEquals(listOf("approve", "return"), writes.map { it.first.substringAfterLast('/') })
        assertEquals(listOf("sample-1", "sample-2"), writes.map { it.second.text("preview_token") })
        assertEquals(listOf(1, 2), writes.map { it.second["version"].asInt })
        assertEquals("请核对署名", writes.last().second.text("reason"))
        await("notice-submission-novel")
    }

    @Test fun audioReviewUsesAuthenticatedSampleWithoutAddingItToPlayback() {
        contentType = "audio/mpeg"
        connected { vm ->
            openReview()
            await("submission-approve").assertIsNotEnabled()
            await("submission-listen").performClick()
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("submission-approve") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            capture("review-audio")
            await("submission-approve").performClick()
            compose.waitUntil(10_000) { !compose.onNodeWithTag("submission-dialog").isDisplayed() }
            assertTrue(previews.get() > 0)
            assertEquals("sample-1", writes.single().second.text("preview_token"))
            assertEquals(null, vm.state.value.current)
        }
    }

    @Test fun epubPreviewFollowsSpineOrderAndKeepsReviewerProgressPrivate() {
        contentType = "application/epub+zip"
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>""")
            entry("OPS/book.opf", """<package><manifest><item id="b" href="b.xhtml"/><item id="a" href="a.xhtml"/></manifest>
                <spine><itemref idref="a"/><itemref idref="b"/></spine></package>""")
            entry("OPS/b.xhtml", "<html><body><p>第二章 河口</p></body></html>")
            entry("OPS/a.xhtml", "<html><body><p>第一章 灯塔</p></body></html>")
        }
        original = data.toByteArray()
        connected {
            openReview()
            await("submission-text").assertTextEquals("第一章 灯塔")
            compose.onNodeWithContentDescription(uiString(R.string.sharing_next)).performClick()
            await("submission-text").assertTextEquals("第二章 河口")
            capture("review-epub")
            assertTrue(writes.isEmpty())
        }
    }

    @Test fun pdfPreviewReadsTheNextPageWithoutAReaderSession() {
        contentType = "application/pdf"
        val data = ByteArrayOutputStream()
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            for (number in 1..2) {
                val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(400, 200, number).create())
                page.canvas.drawText("Original page $number", 32f, 76f, android.graphics.Paint().apply { textSize = 24f })
                pdf.finishPage(page)
            }
            pdf.writeTo(data)
        } finally {
            pdf.close()
        }
        original = data.toByteArray()
        connected {
            openReview()
            fun page(number: Int) = compose.onNodeWithContentDescription(uiString(R.string.sharing_page, number))
            compose.waitUntil(10_000) { page(1).isDisplayed() }
            compose.onNodeWithContentDescription(uiString(R.string.sharing_next)).performClick()
            compose.waitUntil(10_000) { page(2).isDisplayed() }
            await("submission-approve").assertIsEnabled()
            capture("review-pdf")
            assertTrue(writes.isEmpty())
        }
    }

    @Test fun personalBookSharesOnlyChosenFieldsWithAnExplicitLibrary() = connected {
        await("book-card-river").performClick()
        await("book-progress-actions").performClick()
        await("book-share").performClick()
        await("book-target-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("book-target-mine").assertDoesNotExist()
        compose.onNodeWithTag("book-target-restricted").assertDoesNotExist()
        await("book-target-fiction").performClick()
        compose.onNodeWithTag("book-share-authors").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag("book-share-tags").assertIsOff()
        capture("book-share")
        await("book-target-confirm").performClick()
        compose.waitUntil(10_000) { !compose.onNodeWithTag("book-target-confirm").isDisplayed() }
        assertEquals("books/river/share", writes.single().first)
        assertEquals(JsonParser.parseString("""{"library_id":"fiction","fields":["authors"]}"""), writes.single().second)
    }

    @Test fun directoryIsIndependentOfNewSubscriptionsAndSharingRequiresConfirmation() = connected { vm ->
        compose.onNodeWithTag("nav-podcast").performClick()
        await("podcast-directory").performClick()
        await("directory-shared")
        capture("podcast-directory")
        androidx.test.espresso.Espresso.pressBack()
        compose.runOnIdle { vm.openPodcast("radio") }
        compose.waitUntil(10_000) { vm.podcastBrowser.state.value.details.containsKey("radio") }
        await("podcast-more-actions").performClick()
        await("podcast-share").performClick()
        await("podcast-share-confirm").assertIsNotEnabled()
        await("public-feed").performClick()
        capture("podcast-share")
        await("podcast-share-confirm").performClick()
        compose.waitUntil(10_000) { !compose.onNodeWithTag("podcast-share-confirm").isDisplayed() }
        assertEquals("podcasts/radio/share", writes.single().first)
        assertTrue(vm.podcastBrowser.state.value.details.getValue("radio").podcast.followed)
    }
}
