package com.wildstring.app

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.data.text
import com.wildstring.app.ui.MusicViewModel
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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
    private val sample by lazy {
        InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
    }
    @Volatile private var secondVisible = true
    @Volatile private var allHidden = false
    @Volatile private var familyVisible = true
    @Volatile private var familyRole = "manager"
    @Volatile private var bookRole = "contributor"
    @Volatile private var scanStatus = 200
    private val scans = LinkedBlockingQueue<RecordedRequest>()
    private val releaseMusicScan = CountDownLatch(1)
    @Volatile private var missing = true
    private val noteScopes = LinkedBlockingQueue<String>()
    private val searches = LinkedBlockingQueue<String>()
    private val removals = LinkedBlockingQueue<String>()
    private val favorites = """{"id":"favorites-alice","name":"我喜欢","kind":"favorites","version":1,"track_count":0}"""
    private fun playlist() = """{"id":"road","name":"在路上","kind":"manual","version":${if ("road" in removals) 2 else 1},"track_count":0}"""
    private val book = """{"id":"river","title":"沿河而行","authors":["林川"],"library_id":"fiction",
        "has_ebook":true,"role":"contributor","tags":["旅行"]}"""
    private val books get() = """{"kind":"book","id":"fiction","name":"家庭文集","storage_mode":"copy","storage_backend":"local","role":"$bookRole","displayed":true,"require_confirmation":true}"""
    private val otherBook = """{"id":"island","title":"岛屿随笔","authors":["周遥"],"library_id":"essays","has_ebook":true}"""
    private val otherShelf = """{"kind":"book","id":"essays","name":"旅行随笔","role":"viewer","displayed":true}"""
    private val familyTrack = """{"id":"home","title":"归途","artists":["林川"],"album":"漫游","library_id":"family","duration_ms":91000}"""
    private val jazzTrack = """{"id":"night","title":"夜色","artists":["周遥"],"album":"晚风","library_id":"jazz","duration_ms":88000}"""
    private fun libraries() = """[
        {"kind":"music","id":"family","name":"家庭音乐","storage_mode":"copy","storage_backend":"local","enabled":true,"role":"$familyRole","displayed":$familyVisible,"require_confirmation":true},
        {"kind":"music","id":"jazz","name":"爵士收藏 · 现场录音与历年精选合辑","storage_mode":"copy","storage_backend":"local","enabled":true,"role":"viewer","displayed":$secondVisible,"require_confirmation":false}
    ]"""
    private val show = """{"id":"radio","title":"夜航电台","author":"江月","feed_url":"https://example.invalid/radio",
        "followed":true,"libraries":[{"id":"directory","name":"家庭电台","role":"contributor"}],"description":"沿河的声音","total_episodes":0}"""
    private fun submission() = """{"id":"novel","kind":"${if (audio) "music" else "book"}","title":"长河 · 河畔的四季与一场久别重逢",
        "submitter":"reader01","version":$version,"status":"pending","can_review":true,"library_name":"家人的收藏",
        "preview_url":"/api/v1/sharing/submissions/novel/preview","mine":true,
        "preview_type":"$contentType"}"""

    private val dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            val path = request.requestUrl!!.encodedPath.removePrefix("/api/v1/")
            if (request.method in listOf("PUT", "POST") && (path.startsWith("sharing/") || path.startsWith("missing-tracks/"))) {
                writes.add(path to JsonParser.parseString(request.body.readUtf8()).asJsonObject)
            }
            if (path.startsWith("books/") && path.contains("/progress")) writes.add(path to JsonObject())
            return when (path) {
                "manage/library/scan", "book-libraries/fiction/scan" -> {
                    scans += request
                    val music = path == "manage/library/scan"
                    if (music) check(releaseMusicScan.await(30, TimeUnit.SECONDS))
                    when (scanStatus) {
                        403 -> {
                            if (music) familyRole = "viewer" else bookRole = "viewer"
                            json("""{"detail":"permission_denied"}""").setResponseCode(403)
                        }
                        409 -> json("""{"detail":"scan_busy"}""").setResponseCode(409)
                        else -> json("""{"status":"completed","added_books":2,"updated_books":1,"errors":0}""")
                    }
                }
                "auth/status" -> json("""{"configured":true,"authenticated":${request.getHeader("Cookie") != null},"user":{"id":"alice","username":"alice","profile":"user"}}""")
                "auth/login" -> json("{}").setHeader("Set-Cookie", "wildstring_session=alice; Path=/; Max-Age=3600")
                "agent/notifications" -> json("""{"items":[{"id":"notice","title":"有新的投稿待审核","severity":"info","summary":"请先查看原件和本版资料",
                    "actions":[{"target":"sharing","params":{"submission_id":"novel"}}]}],"total":1,"unread_count":1}""")
                "sharing" -> if (allHidden) json("""{"spaces":${libraries()}}""")
                    else json("""{"spaces":[${libraries().trim().removePrefix("[").removeSuffix("]")},$books,$otherShelf,
                    {"kind":"podcast","id":"directory","name":"家庭电台","role":"contributor","displayed":true,"require_confirmation":true},
                    {"kind":"podcast","id":"other","name":"科学广播","role":"viewer","displayed":true}],
                    "submissions":[${submission()}]}""")
                "sharing/music/family/display" -> {
                    familyVisible = writes.last().second["displayed"].asBoolean
                    json("""{"ok":true}""")
                }
                "sharing/music/jazz/display" -> {
                    secondVisible = writes.last().second["displayed"].asBoolean
                    json("""{"ok":true}""")
                }
                "sharing/music/family/members" -> json("""{"members":[
                    {"id":"kid","username":"琪琪","role":"viewer"},{"id":"editor","username":"于舟","role":"editor"}]}""")
                "sharing/music/family/members/kid" -> json("""{"ok":true}""")
                "sharing/submissions/novel" -> json(submission())
                "sharing/submissions/novel/preview" -> {
                    if (request.getHeader("Cookie") == null || request.getHeader("X-Wildstring-Client") != "android") return json("{}").setResponseCode(403)
                    val count = previews.incrementAndGet()
                    original?.let { return MockResponse().setBody(Buffer().write(it)).setHeader("Content-Type", contentType) }
                    if (audio) {
                        MockResponse().setBody(Buffer().write(sample)).setHeader("Content-Type", "audio/mpeg")
                    } else if (count == 1) json("{}").setResponseCode(503)
                    else MockResponse().setBody("第 $version 版原文。桥下，河水从山间流过。").setHeader("Content-Type", "text/plain")
                }
                "sharing/submissions/novel/approve" -> if (audio) json("""{"ok":true}""") else {
                    version++
                    json("""{"detail":"submission_version_conflict"}""").setResponseCode(409)
                }
                "sharing/submissions/novel/return" -> json("""{"ok":true}""")
                "book-libraries" -> if (allHidden) json("""{"items":[]}""") else json("""{"items":[$books,$otherShelf]}""")
                "books" -> if (allHidden) json("""{"items":[]}""") else json("""{"items":[$book,$otherBook]}""")
                "books/notes/search" -> {
                    noteScopes += request.requestUrl!!.queryParameter("library_id") ?: "union"
                    json("""{"items":[],"total":0}""")
                }
                "recommendations/home" -> json("""{"books":[${if (allHidden) "" else book}],"albums":[],"episodes":[]}""")
                "recommendations/daily" -> if (familyVisible) json("""{"items":[{"track":$familyTrack,"reason":"","source_ids":[]}]}""")
                    else json("""{"items":[]}""")
                "books/river" -> json(book)
                "podcasts" -> json("""[$show,{"id":"shared","title":"社区广播","author":"社区","libraries":[{"id":"other","name":"科学广播","role":"viewer"}],"followed":false}]""")
                "podcasts/radio" -> json("""{"podcast":$show,"episodes":[]}""")
                "favorites/ids" -> json("""{"ids":[]}""")
                "albums" -> json("""{"items":[],"total":0,"offset":0,"limit":50}""")
                "tracks" -> {
                    val query = request.requestUrl!!.queryParameter("q").orEmpty()
                    if (query.isNotBlank()) searches += query
                    if (query == "小河") json(
                        """{"items":[{"id":"new","title":"小河","artists":["林川"],"album":"风声","library_id":"family","duration_ms":91000}],"total":1,"offset":0,"limit":50}""")
                    else if (query.isNotBlank()) json("""{"items":[],"total":0,"offset":0,"limit":50}""")
                    else {
                        val scope = request.getHeader("X-Wildstring-Library")
                        val items = buildList {
                            if (familyVisible && scope != "jazz") add(familyTrack)
                            if (secondVisible && scope != "family") add(jazzTrack)
                        }
                        json("""{"items":$items,"total":${items.size},"offset":0,"limit":50}""")
                    }
                }
                "tracks/night" -> json(jazzTrack)
                "tracks/night/lyrics" -> json("{}")
                "tracks/night/stream" -> audioStreamFixture(request, sample, "audio/mpeg", "\"jazz-fixture\"")
                "missing-tracks" -> if (missing && request.requestUrl!!.queryParameter("playlist_id") !in removals) json("""{"items":[{"id":"lost","title":"小河","artists":["林川"],"album":"旧专辑",
                    "duration_ms":90000,"loved":true,"play_count":15,"listened_ms":280000}],"total":1,"offset":0,"limit":50}""")
                    else json("""{"items":[],"total":0,"offset":0,"limit":50}""")
                "missing-tracks/lost" -> {
                    if (!missing) return MockResponse().setResponseCode(404)
                    val playlistId = request.requestUrl!!.queryParameter("playlist_id")
                    if (request.method == "DELETE") removals += playlistId ?: "all"
                    if (playlistId == null) missing = false
                    MockResponse().setResponseCode(204)
                }
                "playlists" -> json("""{"items":[$favorites,${playlist()},
                    {"id":"home","name":"回家","kind":"manual","version":1,"track_count":0}],"total":3,"offset":0,"limit":50}""")
                "playlists/road" -> json(playlist())
                "playlists/favorites-alice" -> json(favorites)
                "playlists/road/tracks","playlists/favorites-alice/tracks","agent/connections" -> json("""{"items":[],"total":0,"offset":0,"limit":50}""")
                "libraries" -> json(libraries())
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
                if (!allHidden) {
                    compose.onNodeWithTag("nav-books").performClick()
                    await("book-card-river")
                }
                block(vm)
            } finally {
                releaseMusicScan.countDown()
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

    private fun openShelfAction(tag: String) {
        if (tag == "open-notifications" && compose.onNodeWithTag("books-more").isDisplayed()) await("books-more").performClick()
        await(tag).performClick()
    }

    private fun openReview() {
        openShelfAction("open-notifications")
        await("notice-submission-novel").performClick()
    }

    @Test fun managerMayConfirmOwnSubmissionWithoutPreviewAndMustReloadAfterConflict() = connected {
        openReview()
        val retry = compose.onNodeWithText(uiString(R.string.retry))
        await("submission-approve").assertIsEnabled().performClick()
        assertEquals(0, previews.get())
        compose.waitUntil(10_000) { retry.isDisplayed() }
        compose.onNodeWithTag("submission-approve").assertDoesNotExist()
        retry.performClick()
        await("submission-preview").performClick()
        compose.waitUntil(10_000) { retry.isDisplayed() }
        await("submission-return").assertIsEnabled()
        capture("review-error")
        retry.performClick()
        compose.waitUntil(10_000) { previews.get() == 2 || compose.onNodeWithTag("submission-preview").isDisplayed() }
        if (compose.onNodeWithTag("submission-preview").isDisplayed()) await("submission-preview").performClick()
        await("submission-text").assertTextContains("第 2 版", substring = true)
        capture("review-book")
        await("submission-return").performClick()
        await("submission-confirm").assertIsNotEnabled()
        await("submission-input").performTextInput("请核对署名")
        assertEquals(1, writes.size)
        capture("review-return")
        await("submission-confirm").performClick()
        compose.waitUntil(10_000) { !compose.onNodeWithTag("submission-dialog").isDisplayed() }
        assertEquals(2, previews.get())
        assertEquals(listOf("approve", "return"), writes.map { it.first.substringAfterLast('/') })
        assertEquals(listOf(setOf("version"), setOf("version", "reason")), writes.map { it.second.keySet() })
        assertEquals(listOf(1, 2), writes.map { it.second["version"].asInt })
        assertEquals("请核对署名", writes.last().second.text("reason"))
        await("notice-submission-novel")
    }

    @Test fun audioReviewUsesAuthenticatedSampleWithoutAddingItToPlayback() {
        contentType = "audio/mpeg"
        connected { vm ->
            openReview()
            await("submission-approve").assertIsEnabled()
            await("submission-listen").performClick()
            compose.waitUntil(15_000) { previews.get() > 0 }
            capture("review-audio")
            await("submission-approve").performClick()
            compose.waitUntil(10_000) { !compose.onNodeWithTag("submission-dialog").isDisplayed() }
            assertTrue(previews.get() > 0)
            assertEquals(setOf("version"), writes.single().second.keySet())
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
            await("submission-preview").performClick()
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
            await("submission-preview").performClick()
            fun page(number: Int) = compose.onNodeWithContentDescription(uiString(R.string.sharing_page, number))
            compose.waitUntil(10_000) { page(1).isDisplayed() }
            compose.onNodeWithContentDescription(uiString(R.string.sharing_next)).performClick()
            compose.waitUntil(10_000) { page(2).isDisplayed() }
            await("submission-approve").assertIsEnabled()
            capture("review-pdf")
            assertTrue(writes.isEmpty())
        }
    }

    private fun SemanticsNodeInteraction.tapScanControl() {
        // Material draws a 40 dp icon button inside its larger interactive bounds.
        val touch = assertIsDisplayed().assertIsEnabled().assertHasClickAction().fetchSemanticsNode().touchBoundsInRoot
        val minimum = with(compose.density) { 48.dp.roundToPx() }
        assertTrue("Scan touch area $touch, expected at least ${minimum}px per edge",
            touch.width >= minimum && touch.height >= minimum)
        performTouchInput { click() }
    }

    @Test fun musicScanUsesOnlyTheSelectedManagerLibrary() = connected { vm ->
        await("nav-library").performClick()
        await("catalog-tracks").performClick()
        fun select(id: String) {
            await("music-library-filter").performClick()
            await("music-library-$id").performClick()
            compose.waitUntil(10_000) { vm.state.value.selectedLibraryId == id && !vm.state.value.loading }
        }
        await("music-library-filter")
        val more = compose.onNodeWithTag("music-more")
        more.assertDoesNotExist()
        select("family")
        await("music-more").tapScanControl()
        val scan = await("music-library-scan").assertTextEquals(uiString(R.string.library_scan_music, "家庭音乐"))
        capture("music-scan")
        scan.tapScanControl()
        compose.waitUntil(10_000) { scans.isNotEmpty() }
        more.tapScanControl()
        await("music-library-scan").assertIsNotEnabled().assertTextEquals(uiString(R.string.library_scanning, "家庭音乐"))
        androidx.test.espresso.Espresso.pressBack()
        select("jazz")
        more.assertDoesNotExist()
        releaseMusicScan.countDown()
        compose.waitUntil(10_000) { vm.runningScans.isEmpty() }
        compose.onNodeWithText(uiString(R.string.library_scan_done, "家庭音乐")).assertDoesNotExist()
        assertEquals("jazz", vm.state.value.selectedLibraryId)
        assertEquals("family", scans.single().getHeader("X-Wildstring-Library"))

        select("family")
        scanStatus = 403
        await("music-more").tapScanControl()
        await("music-library-scan").tapScanControl()
        compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.library_scan_denied, "家庭音乐")).isDisplayed() }
        more.assertDoesNotExist()
        assertEquals(2, scans.size)
    }

    @Test fun shelfScanUsesOnlyTheSelectedLocalManagerLibrary() {
        bookRole = "manager"
        connected { vm ->
            val phone = compose.onNodeWithTag("books-open-filters").isDisplayed()
            fun select(name: String) {
                if (phone) await("books-open-filters").performClick()
                await("books-library-filter").performClick()
                compose.onNodeWithText(name).performClick()
                if (phone) await("books-apply-filters").performClick()
            }
            fun expectNoScan() {
                if (phone) {
                    await("books-more").tapScanControl()
                    await("books-settings")
                    compose.onNodeWithTag("books-library-scan").assertDoesNotExist()
                    androidx.test.espresso.Espresso.pressBack()
                } else compose.onNodeWithTag("books-more").assertDoesNotExist()
            }
            await("book-card-island")
            expectNoScan()
            select("旅行随笔")
            compose.onNodeWithTag("book-card-river").assertDoesNotExist()
            expectNoScan()
            select("家庭文集")
            await("book-card-river")
            scanStatus = 409
            await("books-more").tapScanControl()
            val scan = await("books-library-scan").assertTextEquals(uiString(R.string.library_scan_books, "家庭文集"))
            capture("books-scan")
            scan.tapScanControl()
            compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.library_scan_busy, "家庭文集")).isDisplayed() }
            assertEquals("/api/v1/book-libraries/fiction/scan", scans.single().path)
            val revision = vm.state.value.shelfRevision
            scanStatus = 200
            await("books-more").tapScanControl()
            await("books-library-scan").tapScanControl()
            compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.library_scan_summary, "家庭文集", 2, 1, 0)).isDisplayed() }
            assertEquals(revision + 1, vm.state.value.shelfRevision)
            scanStatus = 403
            await("books-more").tapScanControl()
            await("books-library-scan").tapScanControl()
            compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.library_scan_denied, "家庭文集")).isDisplayed() }
            await("book-card-river")
            expectNoScan()
            assertEquals(3, scans.size)
        }
    }

    @Test fun explicitDestinationAndTemporaryMusicScopeKeepDisplayPreferencesIndependent() = connected { vm ->
        openShelfAction("books-upload-button")
        compose.onNodeWithText(uiString(R.string.select_file)).assertIsNotEnabled()
        await("target-fiction").performClick()
        compose.onNodeWithText(uiString(R.string.confirm_upload, "家庭文集")).assertIsDisplayed()
        capture("book-target")
        androidx.test.espresso.Espresso.pressBack()
        await("nav-search").performClick()
        await("discovery-page")
        compose.onNodeWithTag("library-covers").assertDoesNotExist()
        await("nav-library").performClick()
        await("music-upload").performClick()
        await("target-family").performClick()
        compose.onNodeWithText(uiString(R.string.direct_upload, "家庭音乐")).assertIsDisplayed()
        compose.onNodeWithTag("target-jazz").assertDoesNotExist()
        androidx.test.espresso.Espresso.pressBack()
        await("catalog-tracks").performClick()
        fun expectTracks(library: String?, vararg ids: String) {
            compose.waitUntil(10_000) {
                val current = vm.state.value
                current.kind == "tracks" && current.selectedLibraryId == library && !current.loading &&
                    current.tracks.map { it.id } == ids.toList()
            }
        }
        expectTracks(null, "home", "night")
        compose.waitUntil(10_000) { vm.controller != null }
        compose.runOnIdle { vm.play(vm.state.value.tracks, index = 1, autoplay = false) }
        compose.waitUntil(10_000) { vm.state.value.current?.id == "night" }
        val queue = vm.state.value.queue
        assertEquals(listOf("home", "night"), queue.map { it.trackId })
        await("music-library-filter").performClick()
        await("music-library-all").assertIsSelected()
        capture("music-filter")
        await("music-library-family").performClick()
        expectTracks("family", "home")
        await("music-clear-library").assertTextContains("家庭音乐")
        capture("music-filtered")
        androidx.test.espresso.Espresso.pressBack()
        expectTracks(null, "home", "night")
        await("music-library-filter").performClick()
        await("music-library-jazz").performClick()
        expectTracks("jazz", "night")
        await("catalog-sort").assertIsEnabled()
        await("catalog-play-all").assertIsEnabled()
        capture("music-filter-long")
        await("music-clear-library").performClick()
        expectTracks(null, "home", "night")
        assertTrue(writes.isEmpty())
        assertEquals(queue, vm.state.value.queue)
        await("music-library-filter").performClick()
        await("music-library-jazz").performClick()
        expectTracks("jazz", "night")
        await("nav-search").performClick()
        await("home-daily-home")
        assertEquals(null, vm.state.value.selectedLibraryId)
        await("nav-library").performClick()
        expectTracks(null, "home", "night")
        await("music-library-filter").performClick()
        await("music-library-family").performClick()
        expectTracks("family", "home")
        if (compose.onNodeWithTag("rail-settings").isDisplayed()) await("rail-settings").performClick()
        else {
            await("music-more").performClick()
            await("music-settings").performClick()
        }
        await("setting-category-content").performClick()
        await("display-music-jazz").assertIsOn().performClick()
        compose.waitUntil(10_000) { !secondVisible && vm.state.value.sharing.data?.spaces?.any { it.id == "jazz" && !it.displayed } == true }
        await("display-music-jazz").assertIsOff()
        capture("content-display")
        await("space-options-family").performClick()
        compose.onNodeWithText(uiString(R.string.add_permission)).performClick()
        await("member-kid").assertIsOff()
        capture("space-members")
        await("member-kid").performClick()
        compose.onNodeWithTag("member-editor").assertDoesNotExist()
        compose.waitUntil(10_000) { writes.size == 2 }
        assertEquals(listOf("sharing/music/jazz/display", "sharing/music/family/members/kid"), writes.map { it.first })
        assertEquals(JsonParser.parseString("""{"role":"contributor"}"""), writes.last().second)
        androidx.test.espresso.Espresso.pressBack()
        await("settings-back").performClick()
        if (compose.onNodeWithTag("settings-page").isDisplayed()) await("settings-back").performClick()
        expectTracks(null, "home")
        compose.onNodeWithTag("music-library-filter").assertDoesNotExist()
        assertEquals(queue, vm.state.value.queue)
        assertEquals("night", vm.state.value.current?.id)
    }

    @Test fun temporaryShelfScopeAndNotesRestoreDisplayedLibraries() = connected { vm ->
        val phone = compose.onNodeWithTag("books-open-filters").isDisplayed()
        await("book-card-island")
        fun selectLibrary(captureMenu: Boolean) {
            if (phone) await("books-open-filters").performClick()
            await("books-library-filter").performClick()
            compose.onNodeWithText("家庭文集").assertIsDisplayed()
            if (captureMenu) capture("shelf-filter")
            compose.onNodeWithText("家庭文集").performClick()
            if (phone) await("books-apply-filters").performClick()
            await("book-card-river")
            compose.onNodeWithTag("book-card-island").assertDoesNotExist()
        }
        selectLibrary(captureMenu = true)
        capture("shelf-filtered")
        if (phone) {
            openShelfAction("nav-profile")
            await("personal-shortcuts")
            compose.onNodeWithTag("nav-profile").assertDoesNotExist()
            capture("shelf-personal")
            androidx.test.espresso.Espresso.pressBack()
            await("book-card-river")
            compose.onNodeWithTag("book-card-island").assertDoesNotExist()
        }
        androidx.test.espresso.Espresso.pressBack()
        assertEquals("books", vm.state.value.kind)
        await("book-card-island")
        selectLibrary(captureMenu = false)
        await("books-search-mode-notes").performClick()
        if (phone) await("books-open-search").performClick()
        await("books-search").performTextReplacement("风")
        compose.waitUntil(10_000) { noteScopes.lastOrNull() == "fiction" }
        if (phone) await("books-close-search").performClick() else await("books-search").performTextClearance()
        await("books-search-mode-books").performClick()
        await("book-card-river")
        compose.activityRule.scenario.onActivity { activity ->
            WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false }
        }
        androidx.test.espresso.Espresso.pressBack()
        assertEquals("books", vm.state.value.kind)
        await("book-card-island")
        selectLibrary(captureMenu = false)
        await("nav-library").performClick()
        await("catalog-tracks")
        await("nav-books").performClick()
        await("book-card-island")
        assertTrue(writes.isEmpty())
    }

    @Test fun hidingAllLibrariesKeepsAnEntryPointForReenablingTheMusicCatalog() {
        allHidden = true
        familyVisible = false
        secondVisible = false
        connected { vm ->
            await("nav-search").performClick()
            await("open-content-display")
            capture("display-empty")
            await("open-content-display").performClick()
            await("display-music-family").assertIsOff().performClick()
            compose.waitUntil(10_000) { familyVisible && vm.state.value.sharing.data?.spaces?.any { it.displayed } == true }
            await("settings-back").performClick()
            if (compose.onNodeWithTag("settings-page").isDisplayed()) await("settings-back").performClick()
            await("home-daily-home")
            compose.onNodeWithTag("open-content-display").assertDoesNotExist()
            compose.onNodeWithTag("library-covers").assertDoesNotExist()
            assertEquals("sharing/music/family/display", writes.single().first)
        }
    }

    @Test fun replacingMissingTrackRequiresAnExplicitChoiceAndConfirmation() = connected {
        await("nav-library").performClick()
        await("catalog-playlists").performClick()
        await("missing-tracks").performClick()
        await("missing-lost")
        capture("missing-track")
        await("missing-lost").performClick()
        await("replacement-new")
        val query = await("replacement-query").assertTextContains("小河")
        capture("replacement-search")
        query.performTextReplacement("别的版本")
        compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.no_replacements)).isDisplayed() }
        compose.onNodeWithTag("replacement-new").assertDoesNotExist()
        query.performTextReplacement("小河")
        await("replacement-new").performClick()
        assertEquals(listOf("小河", "别的版本", "小河"), searches.toList())
        assertTrue(writes.isEmpty())
        capture("confirm-replacement")
        await("confirm-replacement").performClick()
        compose.waitUntil(10_000) { !missing && compose.onNodeWithText(uiString(R.string.missing_none)).isDisplayed() }
        assertEquals("missing-tracks/lost", writes.single().first)
        assertEquals(JsonParser.parseString("""{"track_id":"new"}"""), writes.single().second)
    }

    @Test fun removingMissingTracksRespectsTheOpenPlaylistAndRefreshesItsVersion() = connected { vm ->
        await("nav-library").performClick()
        await("catalog-playlists").performClick()
        fun remove(scope: String, prompt: String) {
            compose.waitUntil(10_000) { !vm.state.value.loading && (vm.state.value.activePlaylist?.id ?: "all") == scope }
            await("missing-tracks").performSemanticsAction(SemanticsActions.OnClick) { it() }
            await("remove-missing-lost").performClick()
            compose.onNodeWithText(prompt).assertIsDisplayed()
            capture("remove-$scope")
            if (scope == "all") {
                compose.onNodeWithText(uiString(R.string.cancel)).performClick()
                await("remove-missing-lost").performClick()
                assertTrue("all" !in removals)
            }
            await("confirm-missing-removal").performClick()
            compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.missing_none)).isDisplayed() }
            assertEquals(scope, removals.last())
            compose.onNodeWithText(uiString(R.string.close)).performClick()
            compose.onNodeWithTag("missing-tracks").assertDoesNotExist()
        }

        await("catalog-item-1").performClick()
        remove("road", uiString(R.string.missing_remove_playlist, "小河", "在路上"))
        assertEquals(2, vm.state.value.activePlaylist?.version)
        compose.runOnIdle { vm.back() }
        await("catalog-item-0").performClick()
        remove("favorites-alice", uiString(R.string.missing_remove_favorites, "小河"))
        compose.runOnIdle { vm.back() }
        remove("all", uiString(R.string.missing_remove_all, "小河"))
        assertEquals(listOf("road", "favorites-alice", "all"), removals.toList())
    }

    @Test fun removingAlreadyRestoredEntryRefreshesTheStaleList() = connected {
        await("nav-library").performClick()
        await("catalog-playlists").performClick()
        await("missing-tracks").performClick()
        await("remove-missing-lost").performClick()
        missing = false
        await("confirm-missing-removal").performClick()
        compose.waitUntil(10_000) { compose.onNodeWithText(uiString(R.string.missing_none)).isDisplayed() }
        compose.onNodeWithText(uiString(R.string.missing_unavailable)).assertIsDisplayed()
        capture("missing-stale")
    }

    @Test fun podcastLibraryFilterIsIndependentOfPersonalFollows() = connected {
        compose.onNodeWithTag("nav-podcast").performClick()
        await("podcast-library").performClick()
        await("library-show-shared")
        await("library-show-radio")
        await("podcast-library-picker").performClick()
        compose.onNodeWithText("科学广播").performClick()
        await("library-show-shared").assertIsDisplayed()
        compose.onNodeWithTag("library-show-radio").assertDoesNotExist()
        capture("podcast-library")
        compose.onNodeWithText(uiString(R.string.close)).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(uiString(R.string.podcast_library)).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("夜航电台").assertIsDisplayed()
        compose.onNodeWithText("社区广播").assertDoesNotExist()
        assertTrue(writes.isEmpty())
    }
}
