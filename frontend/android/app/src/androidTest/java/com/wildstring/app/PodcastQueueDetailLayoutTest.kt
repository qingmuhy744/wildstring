package com.wildstring.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.wildstring.app.data.PodcastDetail
import com.wildstring.app.data.PodcastEpisode
import com.wildstring.app.data.PodcastPublisher
import com.wildstring.app.data.PodcastSummary
import com.wildstring.app.ui.MusicViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test

/** Show bylines and queue actions in phone and wide tablet layouts. */
class PodcastQueueDetailLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    companion object {
        private fun shell(command: String) {
            ParcelFileDescriptor.AutoCloseInputStream(
                InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
            ).use { it.readBytes() }
        }

        @BeforeClass @JvmStatic fun prepareWindow() {
            shell("wm density 160")
            shell("wm size 390x844")
            val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
            while (true) {
                val configuration = InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration
                if (configuration.densityDpi == 160 && configuration.screenWidthDp == 390) break
                check(android.os.SystemClock.elapsedRealtime() < deadline) { "Phone configuration did not settle" }
                android.os.SystemClock.sleep(50)
            }
        }

        @AfterClass @JvmStatic fun restoreWindow() {
            shell("wm size 1080x1920")
            shell("wm density 420")
        }
    }

    private fun activity() = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
        .filterIsInstance<MainActivity>().single()

    private fun window(width: Int, height: Int) {
        shell("wm size ${width}x$height")
        compose.waitUntil(30_000) { compose.runOnIdle {
            val decor = activity().window.decorView
            decor.width == width && decor.height == height
        } }
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 5_000)
    }

    private fun appearance(vm: MusicViewModel, mode: String) {
        compose.runOnIdle { vm.settings.appearance(mode) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("appearance-$mode").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(1_000, 10_000)
        android.os.SystemClock.sleep(1_000)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        directory.mkdirs()
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private class Fixture(val profile: String = "listener", linked: Boolean = false) : AutoCloseable {
        val server = MockWebServer()
        val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
        private val gson = Gson()
        @Volatile private var queue = """{"version":1,"device_id":"qa","items":[]}"""
        val show = PodcastSummary(
            "show-0", "合成电台", author = "合成主播", feedUrl = "https://example.invalid/feed",
            coverUrl = "", description = "用于待播布局验证的节目简介。", followed = true,
            totalEpisodes = 3, unplayedEpisodes = 3,
            publisher = if (linked) PodcastPublisher("studio", "合成主播") else null,
        )
        // episode-1 is half listened: its progress bar must not squeeze the title.
        val episodes = (0..2).map {
            PodcastEpisode(
                "episode-$it", "show-0", "$it", "合成单集 ${it + 1}：一个足够长的标题用来检查换行与挤压",
                audioUrl = "https://example.invalid/$it.mp3", durationSeconds = 1800,
                pubDate = "2026-11-1${it + 1}T00:00:00Z", positionSeconds = if (it == 1) 900 else 0,
            )
        }
        private val cover = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).let { bitmap ->
            android.graphics.Canvas(bitmap).drawColor(Color.rgb(143, 91, 57))
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
        }

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    requests += "${request.method} $path"
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    return when {
                        path.endsWith("/auth/status") -> json(
                            """{"configured":true,"authenticated":${request.getHeader("Cookie") != null},"user":{"id":"qa-user","username":"qa","profile":"$profile"}}"""
                        )
                        path.endsWith("/auth/login") -> json("{}").setHeader("Set-Cookie", "wildstring_session=qa; Path=/; Max-Age=3600")
                        path == "/api/v1/podcasts/publishers" -> json(gson.toJson(listOfNotNull(show.publisher)))
                        path == "/api/v1/podcasts/publishers/studio" -> json(
                            gson.toJson(mapOf("publisher" to show.publisher, "podcasts" to listOf(show, show.copy(id = "show-1", title = "同出品方新节目"))))
                        )
                        path == "/api/v1/podcasts" -> json(gson.toJson(listOf(show)))
                        path == "/api/v1/podcasts/show-0" -> json("""{"podcast":${gson.toJson(show)},"episodes":${gson.toJson(episodes)}}""")
                        path.startsWith("/api/v1/podcasts/episodes/") -> {
                            val episode = episodes.firstOrNull { it.id == path.substringAfterLast('/') }
                            if (episode == null) MockResponse().setResponseCode(404) else json(gson.toJson(episode))
                        }
                        path == "/api/v1/podcasts/show-0/cover" -> MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(cover))
                        path.endsWith("/podcasts/queue/preferences") -> json(
                            """{"version":1,"default_action":"queue_last","auto_limit":3,"auto_continue":true,"shows":{}}"""
                        )
                        path.endsWith("/podcasts/queue") -> if (request.method == "PUT") {
                            val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items")
                            queue = """{"version":${body.get("version").asInt + 1},"device_id":"qa","items":$items}"""
                            json(queue)
                        } else json(queue)
                        path.endsWith("/catalog-settings") -> json("""{"can_add":false,"version":1}""")
                        path.endsWith("/favorites/ids") -> json("""{"ids":[]}""")
                        path.endsWith("/tracks") -> json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                        path.endsWith("/artists") -> json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                        path.endsWith("/albums") -> json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                        path.endsWith("/playlists") -> json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                        path.startsWith("/api/v1/agent/") -> json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }

        override fun close() = server.close()
    }

    @Test fun phoneShowDetailKeepsQueueControlsInsideTheHeader() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            compose.runOnIdle { vm.settings.appearance("light"); vm.settings.orientation("auto") }
            window(390, 844)
            val address = fixture.server.url("/").toString()
            val login = compose.runOnIdle { vm.connect(address, "qa", "synthetic-password", true) }
            try {
                compose.waitUntil(60_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
            } catch (error: Throwable) {
                throw AssertionError(
                    "login timeout: state=${vm.state.value} completed=${login.isCompleted} requests=${fixture.requests}",
                    error,
                )
            }
            compose.onNodeWithTag("nav-podcast").performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("podcast-show-show-0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(uiString(R.string.podcast_queue_unified_title)).assertIsDisplayed()
            compose.onNodeWithTag("podcast-queue-source").assertDoesNotExist()
            compose.onNodeWithTag("podcast-show-show-0").performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("podcast-episodes").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(30_000) { vm.podcastBrowser.state.value.details["show-0"]?.episodes?.size == 3 }
            compose.onNodeWithText(fixture.show.author).assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.pod_pub_unconfirmed)).assertDoesNotExist()
            compose.onNodeWithTag("podcast-more-actions").performClick()
            compose.onNodeWithText(uiString(R.string.pod_pub_set)).assertDoesNotExist()
            androidx.test.espresso.Espresso.pressBack()
            val partial = fixture.episodes[1]
            // The card sits at the lower edge of the viewport; bring it fully in so clipped bounds don't hide its footer.
            compose.onNodeWithTag("podcast-episodes").performScrollToNode(hasTestTag("podcast-episode-${partial.id}"))
            compose.waitForIdle()
            val card = compose.onNodeWithTag("podcast-episode-${partial.id}").fetchSemanticsNode().boundsInRoot
            val title = compose.onNodeWithText(partial.title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            // The title is checked first so a squeezed title is reported as such on any layout.
            assertTrue("a listened episode keeps a readable title: title=$title card=$card", title.width >= card.width * .5f)
            val progress = compose.onNodeWithTag("podcast-episode-progress-${partial.id}", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("progress sits below the title: progress=$progress title=$title card=$card", progress.top >= title.bottom - 0.5f)
            assertTrue("progress stays inside the card: progress=$progress card=$card", progress.left >= card.left - 0.5f && progress.right <= card.right + 0.5f && progress.bottom <= card.bottom + 0.5f)
            capture("phone-detail-before-queue")

            compose.onAllNodesWithText(uiString(R.string.podcast_queue_add)).onFirst().performClick()
            compose.waitUntil(30_000) { vm.podcastCloud.value.queue.size == 1 }
            compose.waitUntil(30_000) {
                compose.onAllNodesWithText(uiString(R.string.podcast_queue_added)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            capture("phone-detail-after-queue")
            appearance(vm, "dark")
            capture("phone-detail-after-queue-dark")

            // The queue is shared by every show, so its play action lives on the radio home banner, not in a show page.
            assertTrue("show detail must not offer playback of the global queue", compose.onAllNodesWithTag("podcast-detail-play-queue").fetchSemanticsNodes().isEmpty())
            val followMenu = compose.onNodeWithTag("podcast-follow-menu").fetchSemanticsNode().boundsInRoot
            val queuedChip = compose.onAllNodesWithText(uiString(R.string.podcast_queue_added)).onFirst().fetchSemanticsNode().boundsInRoot
            val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
            assertTrue("queued chip must stay inside the phone width", queuedChip.right <= screen.right + 0.5f)
            assertTrue("queued chip keeps a standard action height", queuedChip.height <= 48.5f)

            compose.onAllNodesWithText(uiString(R.string.podcast_queue_added)).onFirst().performClick()
            compose.waitUntil(30_000) { vm.podcastCloud.value.queue.isEmpty() }
            compose.onAllNodesWithText(uiString(R.string.podcast_queue_add)).onFirst().assertIsDisplayed()
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.appearance("system"); vm.settings.orientation("auto") }
        } }
    }

    @Test fun showActionsStayAnchoredToOverflowAcrossWindowSizesAndThemes() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture(profile = "editor", linked = true).use { fixture -> try {
            compose.runOnIdle { vm.settings.appearance("light"); vm.settings.orientation("auto") }
            window(390, 844)
            val address = fixture.server.url("/").toString()
            val login = compose.runOnIdle { vm.connect(address, "qa", "synthetic-password", true) }
            compose.waitUntil(60_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
            compose.onNodeWithTag("nav-podcast").performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("podcast-show-show-0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("podcast-show-show-0").performClick()
            compose.waitUntil(30_000) { vm.podcastBrowser.state.value.details["show-0"]?.episodes?.size == 3 }
            compose.onAllNodesWithText(uiString(R.string.podcast_queue_add)).onFirst().performClick()
            compose.waitUntil(30_000) { vm.podcastCloud.value.queue.size == 1 }

            compose.onNodeWithText(fixture.show.author).assertHasClickAction().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("同出品方新节目").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(uiString(R.string.pod_pub_back_to_list)).performClick()

            for ((width, height) in listOf(390 to 844, 1100 to 900)) {
                window(width, height)
                for (mode in listOf("light", "dark")) {
                    appearance(vm, mode)
                    compose.onNodeWithTag("podcast-episodes").performScrollToIndex(0)
                    val playBounds = compose.onNodeWithTag("podcast-primary-play").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    val followBounds = compose.onNodeWithTag("podcast-follow-menu").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertTrue("primary play and follow pills sit side by side on one row: play=$playBounds follow=$followBounds",
                        kotlin.math.abs(playBounds.center.y - followBounds.center.y) <= 2f && playBounds.right < followBounds.left)
                    val episodesTop = compose.onNodeWithTag("podcast-episodes").fetchSemanticsNode().boundsInRoot.top
                    val overflowBounds = compose.onNodeWithTag("podcast-more-actions").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertTrue("overflow action sits in the top bar above the episode list: overflow=$overflowBounds episodesTop=$episodesTop",
                        overflowBounds.bottom <= episodesTop + 1f)
                    compose.onNode(hasText(fixture.show.author) and hasAnyAncestor(hasTestTag("podcast-episodes")))
                        .assertIsDisplayed().assertHasClickAction()
                    compose.onNodeWithText(uiString(R.string.pod_pub_set)).assertDoesNotExist()
                    capture("show-header-$width-$mode")
                    val anchor = compose.onNodeWithTag("podcast-more-actions")
                    anchor.performClick()
                    val menu = compose.onNodeWithTag("podcast-show-actions-menu").assertIsDisplayed().fetchSemanticsNode()
                    val button = anchor.fetchSemanticsNode()
                    // Popup and Activity have separate roots; compare their screen coordinates.
                    val buttonCentre = button.positionOnScreen.x + button.boundsInRoot.width / 2
                    val menuLeft = menu.positionOnScreen.x
                    val menuTop = menu.positionOnScreen.y
                    assertTrue("show actions must open beside the overflow button, not at the header's left edge",
                        buttonCentre >= menuLeft && buttonCentre <= menuLeft + menu.boundsInRoot.width)
                    assertTrue("show actions must open at the overflow row, not below the whole detail header",
                        menuTop >= button.positionOnScreen.y - 1 && menuTop <= button.positionOnScreen.y + button.boundsInRoot.height + 12)
                    compose.onNodeWithText(uiString(R.string.pod_scr_share_show)).assertIsDisplayed()
                    compose.onNodeWithText(uiString(R.string.pod_scr_unfollow_show)).assertIsDisplayed()
                    compose.onNodeWithText(uiString(R.string.pod_pub_set)).assertIsDisplayed()
                    capture("show-actions-$width-$mode")
                    compose.onNodeWithText(uiString(R.string.pod_pub_set)).performClick()
                    compose.onNodeWithText(uiString(R.string.pod_pub_dialog_title)).assertIsDisplayed()
                    compose.onNodeWithText(uiString(R.string.pod_pub_cancel)).performClick()
                    compose.onNodeWithTag("podcast-show-actions-menu").assertDoesNotExist()
                }
            }
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.appearance("system"); vm.settings.orientation("auto") }
        } }
    }

    @Test fun emptyPhoneQueuePicksRecentEpisodesWithoutStartingPlayback() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            compose.runOnIdle { vm.settings.appearance("light"); vm.settings.orientation("auto") }
            window(390, 844)
            val address = fixture.server.url("/").toString()
            val login = compose.runOnIdle { vm.connect(address, "qa", "synthetic-password", true) }
            compose.waitUntil(60_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
            compose.onNodeWithTag("nav-podcast").performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("podcast-show-show-0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("podcast-queue-banner").performClick()
            val latest = fixture.episodes.last()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(latest.title).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(fixture.episodes[1].title).assertIsDisplayed()
            compose.onNodeWithText(fixture.episodes.first().title).assertDoesNotExist()
            compose.onAllNodesWithText(uiString(R.string.podcast_queue_add)).assertCountEquals(2)
            compose.onNodeWithText(uiString(R.string.podcast_unified_queue_empty)).assertDoesNotExist()
            capture("podcast-queue-empty-light")
            appearance(vm, "dark")
            capture("podcast-queue-empty-dark")
            compose.onNodeWithTag("podcast-queue-rules").performClick()
            compose.onNodeWithText(uiString(R.string.podcast_rules_tab)).assertIsDisplayed()
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithText(latest.title).assertIsDisplayed()

            val other = fixture.show.copy(id = "other", title = "另一档节目")
            compose.runOnIdle { vm.podcastBrowser.remember(PodcastDetail(other)) }
            compose.onNodeWithText(uiString(R.string.podcast_select_show)).performClick()
            compose.onNode(hasText(fixture.show.title) and hasAnyAncestor(isPopup())).performClick()
            compose.onAllNodesWithText(uiString(R.string.podcast_queue_add)).onFirst().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-queue-row-${latest.id}").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(vm.podcastCloud.value.queue.single().episodeId == latest.id)
            assertTrue(!vm.state.value.playing)
            compose.runOnIdle {
                vm.podcastBrowser.followed(fixture.show.id, false)
                vm.podcastBrowser.followed(other.id, false)
                vm.removePodcastQueueEpisode(latest.id)
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.pod_exp_title)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(uiString(R.string.pod_exp_title)).performClick()
            compose.onNodeWithTag("podcast-explore").assertIsDisplayed()
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.appearance("system"); vm.settings.orientation("auto") }
        } }
    }

    @Test fun unifiedQueueDialogSplitsIntoTwoPanesOnWidePadAndCentersOnPhone() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            compose.runOnIdle { vm.settings.appearance("light"); vm.settings.orientation("auto") }
            window(1100, 900)
            val address = fixture.server.url("/").toString()
            val login = compose.runOnIdle { vm.connect(address, "qa", "synthetic-password", true) }
            compose.waitUntil(60_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
            compose.onNodeWithTag("nav-podcast").performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("podcast-show-show-0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("podcast-show-show-0").performClick()
            compose.waitUntil(30_000) { vm.podcastBrowser.state.value.details["show-0"]?.episodes?.size == 3 }
            compose.onAllNodesWithText(uiString(R.string.podcast_queue_add)).onFirst().performClick()
            compose.waitUntil(30_000) { vm.podcastCloud.value.queue.size == 1 }

            compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-queue-banner").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("podcast-queue-banner").performTouchInput {
                click(androidx.compose.ui.geometry.Offset(width * 0.35f, centerY))
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-unified-queue-dialog").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-queue-episodes-pane").fetchSemanticsNodes().isNotEmpty() }

            val dialogNode = compose.onNodeWithTag("podcast-unified-queue-dialog").assertIsDisplayed().fetchSemanticsNode()
            val episodesBounds = compose.onNodeWithTag("podcast-queue-episodes-pane").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val rulesBounds = compose.onNodeWithTag("podcast-queue-rules-pane").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val dialogLeft = dialogNode.positionOnScreen.x
            val dialogRight = dialogLeft + dialogNode.boundsInRoot.width
            val screenRight = compose.runOnIdle { activity().window.decorView.width.toFloat() }
            assertTrue("wide Pad queue workbench must be centered inside window: left=$dialogLeft right=$dialogRight screen=$screenRight",
                dialogLeft > 0f && dialogRight < screenRight)
            assertTrue("episodes and rules panes must sit side by side: episodes=$episodesBounds rules=$rulesBounds",
                episodesBounds.right <= rulesBounds.left + 1f)

            appearance(vm, "light")
            capture("podcast-queue-workbench-1100-light")
            appearance(vm, "dark")
            capture("podcast-queue-workbench-1100-dark")
            appearance(vm, "light")

            window(390, 844)
            compose.onNodeWithTag("podcast-play-all-pending").assertIsDisplayed()
            compose.onNodeWithTag("podcast-queue-rules").assertIsDisplayed()
            compose.onNodeWithTag("podcast-queue-rules-pane").assertDoesNotExist()
            capture("podcast-queue-390-light")
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.appearance("system"); vm.settings.orientation("auto") }
        } }
    }
}
