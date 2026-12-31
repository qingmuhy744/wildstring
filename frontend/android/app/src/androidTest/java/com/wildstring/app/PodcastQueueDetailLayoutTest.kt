package com.wildstring.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.wildstring.app.data.EpisodeProgress
import com.wildstring.app.data.LibraryRole
import com.wildstring.app.data.PodcastLibrary
import com.wildstring.app.data.PodcastDetail
import com.wildstring.app.data.PodcastEpisode
import com.wildstring.app.data.PodcastProgressUpdate
import com.wildstring.app.data.PodcastPublisher
import com.wildstring.app.data.PodcastQueueItem
import com.wildstring.app.data.PodcastQueueSnapshot
import com.wildstring.app.data.PodcastSummary
import com.wildstring.app.ui.MusicViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.AfterClass
import org.junit.Assert.assertEquals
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

    private class Fixture(canEdit: Boolean = false, linked: Boolean = false, queued: Int = 0) : AutoCloseable {
        val server = MockWebServer()
        val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
        private val gson = Gson()
        private val audio by lazy { InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() } }
        private val progress = java.util.concurrent.ConcurrentHashMap<String, EpisodeProgress>()
        val show = PodcastSummary(
            "show-0", "合成电台", author = "合成主播", feedUrl = "https://example.invalid/feed",
            coverUrl = "", description = "用于待播布局验证的节目简介。", followed = true,
            totalEpisodes = maxOf(3, queued), unplayedEpisodes = maxOf(3, queued),
            canEdit = canEdit,
            libraries = listOf(PodcastLibrary("family", "家庭电台", if (canEdit) LibraryRole.Editor else LibraryRole.Viewer)),
            publisher = if (linked) PodcastPublisher("studio", "合成主播") else null,
        )
        // episode-1 is half listened: its progress bar must not squeeze the title.
        val episodes = List(show.totalEpisodes) {
            PodcastEpisode(
                "episode-$it", "show-0", "$it", "合成单集 ${it + 1}：一个足够长的标题用来检查换行与挤压",
                audioUrl = "https://example.invalid/$it.mp3", durationSeconds = 1800,
                pubDate = "2026-11-${11 + it}T00:00:00Z", positionSeconds = if (it == 1) 900 else 0,
            )
        }
        @Volatile var shows = listOf(show)
        @Volatile var onQueueRead: (() -> Unit)? = null
        @Volatile private var queue = gson.toJson(PodcastQueueSnapshot(
            version = 1, deviceId = "qa", items = episodes.take(queued).map { PodcastQueueItem(it.id) },
        ))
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
                            """{"configured":true,"authenticated":${request.getHeader("Cookie") != null},"user":{"id":"qa-user","username":"qa","profile":"user"}}"""
                        )
                        path.endsWith("/auth/login") -> json("{}").setHeader("Set-Cookie", "wildstring_session=qa; Path=/; Max-Age=3600")
                        path == "/api/v1/podcasts/publishers" -> json(gson.toJson(listOfNotNull(show.publisher)))
                        path == "/api/v1/podcasts/publishers/studio" -> json(
                            gson.toJson(mapOf("publisher" to show.publisher, "podcasts" to listOf(show, show.copy(id = "show-1", title = "同出品方新节目"))))
                        )
                        path == "/api/v1/podcasts" -> json(gson.toJson(shows))
                        path == "/api/v1/podcasts/show-0" -> json("""{"podcast":${gson.toJson(show)},"episodes":${gson.toJson(episodes)}}""")
                        path.endsWith("/resume-mode") -> json("""{"resume_mode":"auto"}""")
                        path.endsWith("/stream") -> audioStreamFixture(request, audio, "audio/mpeg", "\"queue-playback\"")
                        path.endsWith("/progress") -> {
                            val id = path.substringBeforeLast('/').substringAfterLast('/')
                            if (request.method == "PUT") {
                                val update = gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                                progress[id] = EpisodeProgress(id, update.baseVersion + 1, update.sessionId, update.deviceId,
                                    update.sequence, update.positionSeconds, update.durationSeconds, update.event == "ended")
                            }
                            json(gson.toJson(progress[id] ?: EpisodeProgress(id)))
                        }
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
                        } else json(queue).also { onQueueRead?.invoke() }
                        path.endsWith("/sharing") -> json("""{"spaces":[{"id":"family","name":"家庭电台","kind":"podcast","role":"viewer","displayed":true}]}""")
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

    private fun openRadio(vm: MusicViewModel, fixture: Fixture, width: Int = 390, height: Int = 844) {
        compose.runOnIdle { vm.settings.orientation("auto") }
        window(width, height)
        val address = fixture.server.url("/").toString()
        val login = compose.runOnIdle { vm.connect(address, "qa", "synthetic-password", true) }
        try {
            compose.waitUntil(60_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
        } catch (error: Throwable) {
            throw AssertionError("Radio login timeout: completed=${login.isCompleted} requests=${fixture.requests}", error)
        }
        appearance(vm, "light")
        compose.onNodeWithTag("nav-podcast").performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("podcast-show-show-0").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun phoneShowDetailKeepsQueueControlsInsideTheHeader() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            openRadio(vm, fixture)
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
        Fixture(canEdit = true, linked = true).use { fixture -> try {
            openRadio(vm, fixture)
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
                    if (width == 390) {
                        assertTrue("phone overflow stays in the back bar above the episodes", overflowBounds.bottom <= episodesTop + 1f)
                    } else {
                        val cover = compose.onNodeWithTag("podcast-show-cover").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                        assertTrue("pad overflow shares the first row with the cover: $overflowBounds $cover",
                            overflowBounds.left > cover.right && overflowBounds.center.y in cover.top..cover.bottom)
                    }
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
                    compose.onNodeWithText(uiString(R.string.podcast_sync_source)).assertDoesNotExist()
                    compose.onNodeWithText(uiString(R.string.podcast_edit_info)).performClick()
                    compose.onNodeWithText(uiString(R.string.podcast_name)).assertIsDisplayed()
                    capture("show-edit-$width-$mode")
                    compose.onNodeWithText(uiString(R.string.cancel)).performClick()
                    anchor.performClick()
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

    private fun checkPhoneQueueMotion(vm: MusicViewModel) {
        val clock = compose.mainClock
        val scale = android.provider.Settings.Global.ANIMATOR_DURATION_SCALE
        val originalScale = android.provider.Settings.Global.getFloat(compose.activity.contentResolver, scale, 1f)
        val animations = vm.settings.state.value.interfaceAnimations
        val show = compose.onNodeWithTag("podcast-show-show-0")
        val anchor = show.assertIsDisplayed().fetchSemanticsNode().positionOnScreen
        val bottom = compose.runOnIdle { activity().window.decorView.height.toFloat() }
        val sheet = compose.onAllNodesWithTag("podcast-unified-queue-dialog")
        val rules = compose.onNodeWithTag("podcast-queue-rules")
        try {
            shell("settings put global $scale 1")
            compose.waitUntil(5_000) { android.animation.ValueAnimator.areAnimatorsEnabled() }
            for (animate in listOf(true, false)) {
                compose.runOnIdle { vm.settings.interfaceAnimations(animate) }
                compose.waitForIdle()
                clock.autoAdvance = false
                fun sample(opening: Boolean) {
                    val tops = mutableListOf<Float>()
                    val buttons = mutableListOf<Float>()
                    repeat(if (animate) 40 else 6) {
                        clock.advanceTimeByFrame()
                        assertEquals(anchor, show.fetchSemanticsNode().positionOnScreen)
                        // The sheet has a separate window. Track unclipped screen positions.
                        sheet.fetchSemanticsNodes().singleOrNull()?.let {
                            tops += it.positionOnScreen.y
                            buttons += rules.fetchSemanticsNode().positionOnScreen.y
                        }
                    }
                    val issues = MotionAssertions.movesTogether("sheet and rules", tops, buttons) + when {
                        !animate -> MotionAssertions.staysPut("reduced motion", tops, 0f)
                        opening -> MotionAssertions.continuousCurve("queue entry", listOf(bottom) + tops) +
                            MotionAssertions.staysPut("settled queue", tops.takeLast(6), 0f)
                        else -> MotionAssertions.continuousCurve("queue exit", tops + bottom)
                    }
                    assertTrue("$issues, sheet=$tops, rules=$buttons", issues.isEmpty())
                    if (opening) {
                        rules.assertIsDisplayed()
                        assertTrue("A single episode must leave the show visible: $tops", tops.last() > show.fetchSemanticsNode().boundsInRoot.bottom)
                    } else {
                        sheet.assertCountEquals(0)
                        assertTrue("Closing must slide down unless motion is reduced: $tops", if (animate) tops.size > 1 else tops.isEmpty())
                    }
                    println("Queue opening=$opening animated=$animate sheet=$tops rules=$buttons")
                }
                compose.onNodeWithTag("podcast-queue-banner").performClick()
                sample(opening = true)
                compose.onNodeWithContentDescription(uiString(R.string.pod_scr_close)).performClick()
                sample(opening = false)
                clock.autoAdvance = true
            }
        } finally {
            clock.autoAdvance = true
            shell("settings put global $scale $originalScale")
            compose.runOnIdle { vm.settings.interfaceAnimations(animations) }
        }
    }

    @Test fun emptyPhoneQueuePicksRecentEpisodesWithoutStartingPlayback() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            openRadio(vm, fixture)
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
            val other = fixture.show.copy(id = "other", title = "另一档节目")
            fixture.shows = listOf(fixture.show, other)
            compose.runOnIdle { vm.podcastBrowser.reloadList() }
            compose.waitUntil(10_000) { vm.podcastBrowser.state.value.podcasts.size == 2 }
            compose.onNodeWithText(uiString(R.string.podcast_select_show)).performClick()
            compose.onNode(hasText(fixture.show.title) and hasAnyAncestor(isPopup())).performClick()
            compose.onNodeWithTag("podcast-queue-rules").performClick()
            compose.onNodeWithText(uiString(R.string.podcast_rules_tab)).assertIsDisplayed()
            compose.onNodeWithText(latest.title).assertDoesNotExist()
            capture("podcast-queue-rules-dark")
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithText(latest.title).assertIsDisplayed()
            compose.onAllNodesWithText(uiString(R.string.podcast_queue_add)).onFirst().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-queue-row-${latest.id}").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(vm.podcastCloud.value.queue.single().episodeId == latest.id)
            assertTrue(!vm.state.value.playing)
            androidx.test.espresso.Espresso.pressBack()
            checkPhoneQueueMotion(vm)
            compose.onNodeWithTag("podcast-queue-banner").performClick()
            val row = compose.onNodeWithTag("podcast-queue-row-${latest.id}")
            row.performTouchInput { swipeLeft() }
            compose.waitUntil(5_000) { vm.podcastCloud.value.queue.isEmpty() }
            compose.onNodeWithText(uiString(R.string.queue_undo)).performClick()
            row.assertIsDisplayed()
            compose.runOnIdle {
                vm.podcastBrowser.followed(fixture.show.id, false)
                vm.podcastBrowser.followed(other.id, false)
                vm.removePodcastQueueEpisode(latest.id)
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.podcast_browse_shows)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(uiString(R.string.podcast_browse_shows)).performClick()
            compose.onNodeWithTag("library-show-${fixture.show.id}").assertIsDisplayed()
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.appearance("system"); vm.settings.orientation("auto") }
        } }
    }

    private fun awaitPlayback(vm: MusicViewModel, episode: PodcastEpisode, playing: Boolean) {
        compose.waitUntil(10_000) {
            vm.state.value.let { it.current?.podcastEpisodeId == episode.id && it.playing == playing && !it.buffering }
        }
        assertTrue(compose.runOnIdle { vm.followsPodcastQueue })
    }

    private fun endPlayback(vm: MusicViewModel) = compose.runOnIdle {
        vm.controller?.pause()
        vm.controller?.clearMediaItems()
        vm.repository.session.invalidate()
        vm.settings.appearance("system")
        vm.settings.orientation("auto")
    }

    @Test fun narrowPhoneQueueKeepsItsLastRowThroughRulesAndPlayback() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture(queued = 12).use { fixture -> try {
            openRadio(vm, fixture, 320, 640)
            compose.waitUntil(15_000) { vm.controller != null && vm.podcastCloud.value.queueRows.size == fixture.episodes.size }
            compose.onNodeWithTag("podcast-queue-banner").performClick()
            val rules = compose.onNodeWithTag("podcast-queue-rules")
            val header = rules.assertIsDisplayed().fetchSemanticsNode().positionOnScreen
            val list = compose.onNodeWithTag("podcast-queue-list")
            val last = fixture.episodes.last()
            val row = compose.onNodeWithTag("podcast-queue-row-${last.id}")
            row.assertIsNotDisplayed()
            list.performScrollToIndex(fixture.episodes.lastIndex)
            val anchor = row.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(anchor.bottom <= list.getBoundsInRoot().bottom)
            assertEquals(header, rules.fetchSemanticsNode().positionOnScreen)
            rules.performClick()
            androidx.test.espresso.Espresso.pressBack()
            assertEquals(anchor, row.getUnclippedBoundsInRoot())
            row.performTouchInput { click() }
            awaitPlayback(vm, last, true)
            assertEquals(anchor, row.assertIsSelected().getUnclippedBoundsInRoot())
            row.performTouchInput { click() }
            awaitPlayback(vm, last, false)
            assertEquals(anchor, row.getUnclippedBoundsInRoot())
            capture("podcast-queue-320-last-light")
            appearance(vm, "dark")
            capture("podcast-queue-320-last-dark")
        } finally { endPlayback(vm) } }
    }

    @Test fun phoneQueuePlaysInPlaceAndStartsFromTheReorderedHead() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            openRadio(vm, fixture)
            val first = fixture.episodes.last()
            val second = fixture.episodes.first()
            // A refresh started with an empty queue must not replace a later successful add.
            compose.waitUntil(10_000) { vm.controller != null && vm.podcastCloud.value.preferences != null }
            val read = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.onQueueRead = { read.countDown(); release.await(10, TimeUnit.SECONDS) }
            val refresh = compose.runOnIdle { vm.refreshPodcastCloud() }
            try {
                assertTrue(read.await(5, TimeUnit.SECONDS))
                fixture.onQueueRead = null
                compose.runOnIdle { vm.addPodcastEpisodeToQueue(first, fixture.show) }
                compose.waitUntil(10_000) { vm.podcastCloud.value.queueRows.size == 1 }
            } finally { release.countDown() }
            compose.waitUntil(10_000) { refresh.isCompleted }
            assertEquals(listOf(first.id), vm.podcastCloud.value.queue.map { it.episodeId })
            val banner = compose.onNodeWithTag("podcast-queue-banner")
            val sheet = compose.onNodeWithTag("podcast-unified-queue-dialog")
            val row = compose.onNodeWithTag("podcast-queue-row-${first.id}")
            capture("podcast-queue-home-light")
            banner.performClick()
            val single = sheet.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag("podcast-play-all-pending").assertDoesNotExist()
            compose.onNodeWithTag("podcast-queue-handle-${first.id}").assertDoesNotExist()
            compose.onNode(hasText("1") and hasAnyAncestor(hasTestTag("podcast-queue-row-${first.id}"))).assertDoesNotExist()
            val location = row.assertIsDisplayed().fetchSemanticsNode().positionOnScreen
            row.performTouchInput { click() }
            awaitPlayback(vm, first, true)
            assertEquals(location, row.assertIsSelected().fetchSemanticsNode().positionOnScreen)
            capture("podcast-queue-playing-light")
            row.performTouchInput { click() }
            awaitPlayback(vm, first, false)
            assertEquals(location, row.assertIsSelected().fetchSemanticsNode().positionOnScreen)
            appearance(vm, "dark")
            capture("podcast-queue-paused-dark")
            compose.onNodeWithContentDescription(uiString(R.string.pod_scr_close)).performClick()
            sheet.assertDoesNotExist()
            compose.onNodeWithTag("podcast-banner-play-all").performClick()
            awaitPlayback(vm, first, true)
            sheet.assertDoesNotExist()

            banner.performClick()
            row.performTouchInput { click() }
            awaitPlayback(vm, first, false)
            compose.runOnIdle { vm.addPodcastEpisodeToQueue(second, fixture.show) }
            compose.waitUntil(10_000) { vm.podcastCloud.value.queueRows.size == 2 }
            val multiple = sheet.fetchSemanticsNode().boundsInRoot
            assertTrue("The sheet must grow upwards: $single -> $multiple", multiple.top < single.top && multiple.bottom == single.bottom)
            val list = compose.onNodeWithTag("podcast-queue-list")
            val origin = list.fetchSemanticsNode().boundsInRoot.topLeft
            fun handle(id: String) = compose.onNodeWithTag("podcast-queue-handle-$id").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center - origin
            val start = handle(first.id)
            val end = handle(second.id)
            list.performTouchInput {
                down(start)
                moveTo(start + Offset(0f, 24f), delayMillis = 100)
                moveTo(end, delayMillis = 200)
                up()
            }
            compose.waitUntil(5_000) { vm.podcastCloud.value.queue.map { it.episodeId } == listOf(second.id, first.id) }
            assertTrue(!vm.state.value.playing)
            capture("podcast-queue-multiple-dark")
            appearance(vm, "light")
            capture("podcast-queue-multiple-light")
            compose.onNodeWithTag("podcast-play-all-pending").performClick()
            awaitPlayback(vm, second, true)
            sheet.assertIsDisplayed()
        } finally { endPlayback(vm) } }
    }

    @Test fun unifiedQueueSplitsOnWidePadAndFitsOneEpisodeOnPhone() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            openRadio(vm, fixture, 1100, 900)
            compose.onNodeWithTag("podcast-show-show-0").performClick()
            compose.waitUntil(30_000) { vm.podcastBrowser.state.value.details["show-0"]?.episodes?.size == 3 }
            compose.onAllNodesWithText(uiString(R.string.podcast_queue_add)).onFirst().performClick()
            compose.waitUntil(30_000) { vm.podcastCloud.value.queue.size == 1 }

            compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-queue-banner").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("podcast-queue-banner").performTouchInput {
                click(Offset(width * 0.35f, centerY))
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-unified-queue-dialog").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-queue-episodes-pane").fetchSemanticsNodes().isNotEmpty() }

            val dialogNode = compose.onNodeWithTag("podcast-unified-queue-dialog").assertIsDisplayed().fetchSemanticsNode()
            compose.onNodeWithTag("podcast-play-all-pending").assertIsDisplayed()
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
            compose.onNodeWithTag("podcast-play-all-pending").assertDoesNotExist()
            compose.onNodeWithTag("podcast-queue-rules").assertIsDisplayed()
            compose.onNodeWithTag("podcast-queue-rules-pane").assertDoesNotExist()
            capture("podcast-queue-390-light")
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.appearance("system"); vm.settings.orientation("auto") }
        } }
    }
}
