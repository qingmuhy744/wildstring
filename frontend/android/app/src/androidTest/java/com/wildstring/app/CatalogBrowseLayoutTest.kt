package com.wildstring.app

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.activity.BackEventCompat
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.gson.Gson
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicViewModel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test

/** Real catalog navigation against a disposable library, including the indexed phone grid. */
class CatalogBrowseLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    companion object {
        private fun shell(command: String) {
            ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).use { it.readBytes() }
        }
        @BeforeClass @JvmStatic fun prepareWindow() {
            if (InstrumentationRegistry.getArguments().getString("nativePhone") == "true") return
            shell("wm density 160")
            shell("wm size 390x844")
            val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
            while (InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.screenWidthDp != 390) {
                check(android.os.SystemClock.elapsedRealtime() < deadline)
                android.os.SystemClock.sleep(50)
            }
        }
        @AfterClass @JvmStatic fun restoreWindow() {
            shell("wm size reset")
            shell("wm density reset")
        }
    }

    private fun activity() = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
        .filterIsInstance<MainActivity>().single()

    private fun window(width: Int, height: Int) {
        shell("wm size ${width}x$height")
        compose.waitUntil(30_000) { compose.runOnIdle {
            activity().window.decorView.let { it.width == width && it.height == height }
        } }
        compose.waitForIdle()
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        auditShot(name)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 5_000)
        android.os.SystemClock.sleep(300)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        directory.mkdirs()
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun loaded(vm: MusicViewModel, kind: String) {
        compose.waitUntil(15_000) { vm.state.value.let { it.kind == kind && !it.loading } }
        assertNull(vm.state.value.error)
    }

    private fun connect(vm: MusicViewModel, fixture: Fixture) {
        compose.runOnIdle { vm.settings.orientation("auto"); vm.settings.interfaceAnimations(false) }
        val login = compose.runOnIdle { vm.connect(fixture.server.url("/").toString(), "catalog", "synthetic-password", true) }
        compose.waitUntil(20_000) { login.isCompleted && !vm.state.value.connecting && !vm.state.value.loading }
        assertTrue("Connection failed: ${vm.state.value.error}", vm.state.value.connected)
        compose.onNodeWithTag("nav-library").performClick()
    }

    @Test fun phoneAssistantRevealsTheSameScrolledAlbumWithoutReloading() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        val clock = compose.mainClock
        val scale = android.provider.Settings.Global.ANIMATOR_DURATION_SCALE
        val original = android.provider.Settings.Global.getFloat(compose.activity.contentResolver, scale, 1f)
        Fixture().use { fixture -> try {
            shell("settings put global $scale 1")
            compose.waitUntil(5000) { android.animation.ValueAnimator.areAnimatorsEnabled() }
            connect(vm, fixture)
            compose.runOnIdle {
                vm.settings.interfaceAnimations(true)
                vm.navigate("search")
                vm.openAlbum(fixture.detail)
            }
            loaded(vm, "tracks")
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("album-meta", true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("catalog-list").performScrollToIndex(4)
            val song = compose.onNodeWithTag("catalog-item-5", true)
            val anchor = song.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val reads = fixture.detailReads.get()
            fun edge(tag: String) = compose.onAllNodesWithTag(tag, true).fetchSemanticsNodes().singleOrNull()?.positionInRoot?.x
            fun sample(open: Boolean) {
                val page = mutableListOf<Float>()
                val button = mutableListOf<Float>()
                val rows = mutableListOf(anchor.top)
                val parts = compose.onAllNodes(
                    hasTestTag("assistant-toolbar") or hasTestTag("assistant-back") or hasTestTag("catalog-item-5"),
                    useUnmergedTree = true,
                )
                repeat(24) {
                    clock.advanceTimeByFrame()
                    // One semantics pass and one UI-thread read per frame. Separate queries can
                    // pair the toolbar from the first frame with its button from the second.
                    val nodes = parts.fetchSemanticsNodes()
                    compose.runOnUiThread {
                        for (node in nodes) when (node.config[SemanticsProperties.TestTag]) {
                            "assistant-toolbar" -> page += node.positionInRoot.x
                            "assistant-back" -> button += node.positionInRoot.x
                            "catalog-item-5" -> rows += node.positionInRoot.y
                        }
                    }
                    assertEquals("Toolbar and back button must be present in the same frames", page.size, button.size)
                }
                val travel = if (page.isEmpty()) 0f else (page.first() - page.last()) * (if (open) 1 else -1)
                assertTrue("Assistant switched without a continuous transition: $page", travel > MotionAssertions.MIN_TRAVEL_PX)
                val problems = MotionAssertions.continuousCurve("assistant", page) +
                    MotionAssertions.movesTogether("assistant toolbar and back", page, button) +
                    MotionAssertions.staysPut("album row", rows, 0f)
                assertTrue("$problems, page=$page, rows=$rows", problems.isEmpty())
                if (open) assertEquals(0f, page.last(), 0f)
                else compose.onNodeWithTag("assistant-toolbar").assertDoesNotExist()
                println("assistant opening=$open edges=$page rowTop=${rows.min()}..${rows.max()}")
            }
            val star = compose.onNodeWithTag("nav-assistant")
            val back = compose.onNodeWithTag("assistant-back")
            clock.autoAdvance = false
            star.performClick()
            sample(true)
            star.assertDoesNotExist()
            compose.onNodeWithTag("bottom-navigation").assertDoesNotExist()
            back.performClick()
            sample(false)
            assertEquals(anchor, song.fetchSemanticsNode().boundsInRoot)
            assertEquals(reads, fixture.detailReads.get())
            val dispatcher = compose.runOnIdle { activity().onBackPressedDispatcher }
            // Back can arrive before the assistant's own arrow is even in the viewport.
            star.performClick()
            repeat(5) { clock.advanceTimeByFrame() }
            compose.runOnIdle { dispatcher.onBackPressed() }
            repeat(22) { clock.advanceTimeByFrame() }
            back.assertDoesNotExist()
            assertEquals(anchor, song.fetchSemanticsNode().boundsInRoot)
            clock.autoAdvance = true
            star.performClick()
            fun event(progress: Float) = BackEventCompat(0f, 300f, progress, BackEventCompat.EDGE_LEFT)
            compose.runOnIdle { dispatcher.dispatchOnBackStarted(event(0f)) }
            compose.runOnIdle { dispatcher.dispatchOnBackProgressed(event(.45f)) }
            compose.waitUntil(5000) { (edge("assistant-toolbar") ?: 0f) > 1f }
            compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            compose.waitUntil(5000) { edge("assistant-toolbar") == 0f }
            back.assertIsDisplayed()
            compose.runOnIdle { dispatcher.onBackPressed() }
            compose.waitUntil(5000) { edge("assistant-toolbar") == null }
            assertEquals(anchor, song.fetchSemanticsNode().boundsInRoot)
            compose.runOnIdle { vm.settings.interfaceAnimations(false) }
            compose.waitForIdle()
            clock.autoAdvance = false
            star.performClick()
            clock.advanceTimeByFrame()
            assertEquals(0f, checkNotNull(edge("assistant-toolbar")), 0f)
            back.performClick()
            clock.advanceTimeByFrame()
            back.assertDoesNotExist()
            assertEquals(anchor, song.fetchSemanticsNode().boundsInRoot)
            assertEquals(reads, fixture.detailReads.get())
        } finally {
            clock.autoAdvance = true
            shell("settings put global $scale $original")
            compose.runOnIdle { vm.settings.interfaceAnimations(true); vm.repository.session.invalidate() }
        } }
    }

    @Test fun phonePersonalPredictiveBackCanCancelThenRestoreTheScrolledGrid() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        val scale = android.provider.Settings.Global.ANIMATOR_DURATION_SCALE
        val original = android.provider.Settings.Global.getFloat(compose.activity.contentResolver, scale, 1f)
        Fixture().use { fixture -> try {
            shell("settings put global $scale 1")
            compose.waitUntil(5_000) { android.animation.ValueAnimator.areAnimatorsEnabled() }
            connect(vm, fixture)
            compose.runOnIdle { vm.settings.interfaceAnimations(true) }
            compose.onNodeWithTag("catalog-albums").performClick()
            loaded(vm, "albums")
            compose.onNodeWithTag("album-grid").performScrollToIndex(6)
            val album = compose.onNodeWithTag("album-cover-6", true)
            val anchor = album.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag("nav-profile").performClick()
            loaded(vm, "profile")
            val personal = compose.onNodeWithTag("personal-shortcuts")
            val front = personal.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val dispatcher = compose.runOnIdle { activity().onBackPressedDispatcher }
            fun event(progress: Float) = BackEventCompat(0f, 300f, progress, BackEventCompat.EDGE_LEFT)
            compose.runOnIdle { dispatcher.dispatchOnBackStarted(event(0f)) }
            compose.runOnIdle { dispatcher.dispatchOnBackProgressed(event(.45f)) }
            // The previous page is revealed before the user commits a back gesture.
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("album-grid", true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("profile", vm.state.value.tab)
            compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("album-grid", true).fetchSemanticsNodes().isEmpty() }
            assertEquals(front, personal.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            compose.runOnIdle { dispatcher.dispatchOnBackStarted(event(0f)) }
            compose.runOnIdle { dispatcher.dispatchOnBackProgressed(event(.75f)) }
            compose.runOnIdle { dispatcher.onBackPressed() }
            loaded(vm, "albums")
            personal.assertDoesNotExist()
            assertEquals(anchor, album.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        } finally {
            shell("settings put global $scale $original")
            compose.runOnIdle { vm.settings.interfaceAnimations(true); vm.repository.session.invalidate() }
        } }
    }

    @Test fun indexedCatalogKeepsGridMenusRolesAndNavigationUsable() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            for ((profile, size) in listOf("phone" to (390 to 844), "pad" to (1200 to 800))) {
                window(size.first, size.second)
                for (mode in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(mode) }
                    compose.waitUntil(15_000) { compose.onAllNodesWithTag("appearance-$mode").fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithTag("catalog-albums").performClick()
                    loaded(vm, "albums")
                    compose.runOnIdle { vm.sort("title") }
                    loaded(vm, "albums")
                    compose.waitUntil(15_000) { vm.state.value.browseIndex != null }
                    compose.onNodeWithTag("catalog-result-count").assertDoesNotExist()
                    val first = compose.onNodeWithTag("album-cover-0", true).fetchSemanticsNode().boundsInRoot
                    val second = compose.onNodeWithTag("album-cover-1", true).fetchSemanticsNode().boundsInRoot
                    val third = compose.onNodeWithTag("album-cover-2", true).fetchSemanticsNode().boundsInRoot
                    assertEquals("Covers must share a row", first.top, second.top, 1f)
                    assertEquals("Covers must be square", first.width, first.height, 1f)
                    assertEquals("Covers must have equal width", first.width, second.width, 1f)
                    assertTrue(first.right < second.left)
                    if (profile == "phone") assertTrue("Phone must wrap after two albums", third.top > first.bottom)
                    else assertEquals("Pad must use additional columns", first.top, third.top, 1f)
                    val rail = compose.onNodeWithTag("alphabet-rail").fetchSemanticsNode().boundsInRoot
                    val toolbar = compose.onNodeWithTag("catalog-toolbar").fetchSemanticsNode().boundsInRoot
                    val grid = compose.onNodeWithTag("album-grid").fetchSemanticsNode().boundsInRoot
                    assertEquals(48f, toolbar.height, 1f)
                    assertEquals(grid.left + 16f, first.left, 1f)
                    val albumSort = compose.onNodeWithTag("catalog-sort").fetchSemanticsNode().boundsInRoot
                    assertEquals(first.left, albumSort.left, 1f)
                    fun assertAligned(tag: String) {
                        val control = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
                        assertEquals("Leading edge of $tag", albumSort.left, control.left, 1f)
                        assertEquals("Center of $tag", albumSort.center.y, control.center.y, 1f)
                    }
                    assertEquals(48f, rail.width, 1f)
                    assertEquals(toolbar.bottom, rail.top, 1f)
                    assertTrue(second.right <= rail.left + 1f)
                    capture("catalog-$profile-albums-$mode")
                    compose.onNodeWithTag("catalog-sort").performClick()
                    compose.onNodeWithTag("catalog-sort-order-desc").performClick()
                    loaded(vm, "albums")
                    assertEquals("desc", vm.state.value.order)
                    compose.onNodeWithTag("catalog-item-0").performClick()
                    loaded(vm, "tracks")
                    assertEquals("album-0", vm.state.value.collectionId)
                    compose.runOnIdle { vm.back() }
                    loaded(vm, "albums")

                    compose.onNodeWithTag("catalog-artists").performClick()
                    loaded(vm, "artists")
                    compose.onNodeWithTag("catalog-result-count").assertDoesNotExist()
                    val artistToolbar = compose.onNodeWithTag("catalog-toolbar").fetchSemanticsNode().boundsInRoot
                    assertEquals(toolbar.top, artistToolbar.top, 1f)
                    assertEquals(toolbar.bottom, artistToolbar.bottom, 1f)
                    assertEquals(first.left, compose.onNodeWithTag("artist-cover-0", true).fetchSemanticsNode().boundsInRoot.left, 1f)
                    assertAligned("artist-role-strip")
                    val menu = compose.onNodeWithTag("artist-role-menu")
                    if (profile == "phone") {
                        val arrow = menu.assertIsDisplayed().getBoundsInRoot()
                        val strip = compose.onNodeWithTag("artist-role-strip")
                        assertTrue(strip.getBoundsInRoot().right <= arrow.left)
                        capture("catalog-phone-strip-$mode")
                        strip.performTouchInput { swipeLeft() }
                        compose.onNodeWithTag("artist-role-arranger").assertIsDisplayed()
                        assertEquals(arrow, menu.getBoundsInRoot())
                        menu.performClick()
                        capture("catalog-phone-roles-$mode")
                        compose.onNodeWithTag("artist-role-option-arranger").performScrollTo().performClick()
                        loaded(vm, "artists")
                        compose.onNodeWithTag("artist-role-arranger").assertIsDisplayed().assertIsSelected()
                        compose.onNodeWithText(uiString(R.string.artist_role_empty)).assertIsDisplayed()
                        compose.onNodeWithTag("alphabet-rail").assertDoesNotExist()
                        assertEquals(arrow, menu.getBoundsInRoot())
                        menu.performClick()
                        androidx.test.espresso.Espresso.pressBack()
                        compose.onNodeWithTag("artist-role-option-arranger").assertDoesNotExist()
                        assertEquals("arranger", vm.state.value.role)
                    } else menu.assertDoesNotExist()
                    compose.onNodeWithTag("artist-role-lyricist").performScrollTo().performClick()
                    loaded(vm, "artists")
                    assertEquals("lyricist", vm.state.value.role)
                    capture("catalog-$profile-artists-$mode")

                    compose.onNodeWithTag("catalog-tracks").performClick()
                    loaded(vm, "tracks")
                    compose.waitUntil(15_000) { vm.state.value.browseIndex != null }
                    val action = compose.onNodeWithTag("track-action-0").fetchSemanticsNode().boundsInRoot
                    val nextAction = compose.onNodeWithTag("track-action-1").fetchSemanticsNode().boundsInRoot
                    assertEquals(action.right, nextAction.right, 1f)
                    assertTrue(action.width >= with(compose.density) { 48f * density } - 1f)
                    val trackToolbar = compose.onNodeWithTag("catalog-toolbar").fetchSemanticsNode().boundsInRoot
                    assertAligned(if (profile == "phone") "catalog-play-all" else "catalog-sort")
                    assertEquals(toolbar.top, trackToolbar.top, 1f)
                    assertEquals(toolbar.bottom, trackToolbar.bottom, 1f)
                    assertEquals(first.left, compose.onNodeWithTag("track-cover-0", true).fetchSemanticsNode().boundsInRoot.left, 1f)
                    assertTrue(action.right <= compose.onNodeWithTag("alphabet-rail").fetchSemanticsNode().boundsInRoot.left + 1f)
                    compose.onNodeWithTag("catalog-count", true).assertTextEquals(uiString(if (profile == "phone") R.string.song_total_grouped else R.string.track_count, fixture.tracks.size))
                    val play = compose.onNodeWithTag("catalog-play-all")
                    if (profile == "phone") play.assertIsDisplayed().assertTextContains(uiString(R.string.play_from_start))
                    else play.assertIsDisplayed().assertTextEquals(uiString(R.string.play_all))
                    capture("catalog-$profile-tracks-$mode")
                    if (profile == "phone") {
                        val previousQueue = vm.state.value.queue
                        val sort = compose.onNodeWithTag("catalog-sort")
                        val bounds = sort.fetchSemanticsNode().boundsInRoot
                        val trackRail = compose.onNodeWithTag("alphabet-rail").fetchSemanticsNode().boundsInRoot
                        assertEquals("Song controls share the outer insets", first.left - grid.left, trackRail.right - bounds.right, 1f)
                        assertTrue("The index must start below the sort button", trackRail.top >= bounds.bottom - 1f)
                        sort.performTouchInput { click(centerRight - Offset(8f, 0f)) }
                        compose.onNodeWithTag("catalog-sort-order-desc").assertIsDisplayed()
                        compose.onAllNodesWithTag("catalog-play-all").assertCountEquals(1)
                        capture("catalog-phone-tracks-menu-$mode")
                        androidx.test.espresso.Espresso.pressBack()
                        play.assertIsDisplayed()
                        assertEquals(previousQueue, vm.state.value.queue)
                        assertEquals(trackToolbar, compose.onNodeWithTag("catalog-toolbar").fetchSemanticsNode().boundsInRoot)
                        compose.runOnIdle { vm.sort("play_count") }
                        loaded(vm, "tracks")
                        compose.onNodeWithTag("alphabet-rail").assertDoesNotExist()
                        assertEquals("Hiding the index must not move the arrow", bounds.right, sort.fetchSemanticsNode().boundsInRoot.right, 1f)
                        compose.runOnIdle { vm.sort("title") }
                        loaded(vm, "tracks")
                    }
                    compose.onNodeWithTag("track-action-0").performClick()
                    compose.onNodeWithTag("song-actions-sheet").assertIsDisplayed()
                    compose.onNodeWithText(uiString(R.string.queue_add)).performScrollTo().performClick()
                    compose.waitUntil(15_000) { vm.state.value.queue.any { it.trackId == "track-0" } }
                    compose.onNodeWithTag("song-actions-sheet").assertDoesNotExist()
                }
            }
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.interfaceAnimations(true) }
        } }
    }

    @Test fun phoneSongButtonRebuildsQueueInDisplayedOrder() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            if (InstrumentationRegistry.getArguments().getString("nativePhone") != "true") window(390, 844)
            connect(vm, fixture)
            compose.onNodeWithTag("catalog-tracks").performClick()
            loaded(vm, "tracks")
            assertEquals(fixture.tracks.first().id, vm.state.value.tracks.first().id)
            compose.waitUntil(15_000) { vm.controller != null }
            compose.runOnIdle { vm.play(fixture.tracks.take(2), index = 1, autoplay = false) }
            compose.waitUntil(10_000) { vm.state.value.current?.id == "track-1" }
            val sort = compose.onNodeWithTag("catalog-sort")
            sort.performClick()
            compose.onNodeWithTag("catalog-sort-order-desc").performScrollTo().performClick()
            loaded(vm, "tracks")
            val expected = fixture.tracks.reversed().map { it.id }
            assertEquals(expected, vm.state.value.tracks.map { it.id })
            compose.onNodeWithTag("catalog-play-all").assertIsEnabled().performTouchInput { click() }
            compose.waitUntil(15_000) { vm.state.value.current?.id == expected.first() && vm.state.value.playing }
            assertEquals(expected, vm.state.value.queue.map { it.trackId })
            compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
            compose.onNodeWithTag("catalog-play-all").assertIsDisplayed()
            assertEquals("desc", vm.state.value.order)
        } finally {
            compose.runOnIdle {
                vm.controller?.stop()
                vm.controller?.clearMediaItems()
                vm.repository.session.invalidate()
                vm.settings.interfaceAnimations(true)
            }
        } }
    }

    @Test fun auditMusicAndAssistantLayouts() {
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: return
        fun offlineShot(name: String) {
            // System bars and platform ripples run on the device clock outside the Compose clock.
            android.os.SystemClock.sleep(450)
            auditShot(name)
        }
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            compose.runOnIdle { vm.settings.appearance(theme); vm.settings.interfaceAnimations(true); vm.settings.quality(0) }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("appearance-$theme").fetchSemanticsNodes().isNotEmpty() }
            for ((profile, size) in listOf("phone" to (390 to 844), "pad" to (1200 to 800))) {
                window(size.first, size.second)
                compose.runOnIdle { vm.navigate("library"); vm.kind("albums"); vm.sort("title") }
                loaded(vm, "albums")
                compose.waitUntil(15_000) { vm.state.value.browseIndex != null }
                compose.onNodeWithTag("album-grid").performScrollToIndex(0)
                compose.onNodeWithTag("catalog-sort").assertIsDisplayed()
                auditShot("catalog-$profile-albums")
                compose.onNodeWithTag("catalog-artists").performClick()
                loaded(vm, "artists")
                compose.waitUntil(15_000) { vm.state.value.browseIndex != null }
                compose.onNodeWithTag("catalog-list").performScrollToIndex(0)
                compose.onNodeWithTag("artist-cover-0", true).assertIsDisplayed()
                auditShot("catalog-$profile-artists")
                val rail = compose.onNodeWithTag("alphabet-rail")
                rail.performTouchInput {
                    down(Offset(center.x, height * 2.5f / 28))
                    moveTo(Offset(center.x, height * 8.5f / 28), delayMillis = 120)
                }
                compose.onNodeWithTag("alphabet-preview").assertIsDisplayed()
                auditShot("catalog-$profile-artist-bubble")
                rail.performTouchInput { up() }
                compose.onNodeWithTag("catalog-tracks").performClick()
                loaded(vm, "tracks")
                compose.waitUntil(15_000) { vm.state.value.browseIndex != null && vm.controller != null }
                compose.onNodeWithTag("catalog-list").performScrollToIndex(0)
                compose.runOnIdle { vm.play(vm.state.value.tracks, 0) }
                compose.waitUntil(15_000) { vm.state.value.playing && vm.state.value.current?.id == "track-0" }
                compose.onNode(hasTestTag("playback-indicator") and hasAnyAncestor(hasTestTag("catalog-item-0")), true).assertIsDisplayed()
                val current = compose.onNodeWithTag("track-title-0", true).fetchSemanticsNode().boundsInRoot
                val next = compose.onNodeWithTag("track-title-1", true).fetchSemanticsNode().boundsInRoot
                assertEquals(current.left, next.left, 1f)
                auditShot("catalog-$profile-tracks-playing")
                compose.runOnIdle { vm.controller!!.pause() }
                compose.waitUntil(10_000) { !vm.state.value.playing && !vm.state.value.buffering }
                compose.onNodeWithTag("nav-profile").performClick()
                loaded(vm, "profile")
                compose.onNode(hasText(uiString(R.string.offline_save)) and hasAnyAncestor(hasTestTag("personal-shortcuts"))).performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("offline-empty").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("offline-empty").assertIsDisplayed()
                offlineShot("offline-$profile-empty")
                compose.onNodeWithTag("offline-settings").performClick()
                compose.onNodeWithText(uiString(R.string.download_wifi_only)).assertIsDisplayed()
                offlineShot("offline-$profile-settings")
                if (profile == "phone") compose.onAllNodesWithContentDescription(uiString(R.string.back)).onLast().performClick()
                else compose.onNodeWithTag("offline-settings").performClick()
                val downloads = vm.repository.downloads
                val songs = fixture.tracks.take(2)
                downloads.enqueue(songs)
                downloads.pauseAll()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("offline-track-track-1").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.download_resume_all)).assertIsDisplayed()
                offlineShot("offline-$profile-tracks")
                songs.forEach { downloads.remove(it.id) }
                compose.onAllNodesWithContentDescription(uiString(R.string.back)).onLast().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("feature-offline").fetchSemanticsNodes().isEmpty() }
                compose.onNodeWithTag("nav-assistant").performClick()
                compose.waitUntil(15_000) { compose.onAllNodes(hasContentDescription(uiString(R.string.agent_ws_new_chat)) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("assistant-paused-player").assertIsDisplayed()
                val model = compose.onNodeWithTag("assistant-model").fetchSemanticsNode().boundsInRoot
                assertTrue("Model must remain legible with a paused player: $model", model.width >= 140f)
                auditShot("assistant-$profile")
                if (profile == "phone") {
                    compose.onNodeWithContentDescription(uiString(R.string.agent_ws_more)).performClick()
                    compose.onNodeWithText(uiString(R.string.agent_ws_history)).assertIsDisplayed()
                    androidx.test.espresso.Espresso.pressBack()
                }
                compose.runOnIdle { vm.controller?.stop(); vm.controller?.clearMediaItems() }
            }
        } finally {
            compose.runOnIdle {
                vm.controller?.stop()
                vm.controller?.clearMediaItems()
                vm.repository.session.invalidate()
                vm.settings.appearance("system")
            }
        } }
    }

    @Test fun offlineAndAssistantRemainUsableAtPhoneWidth() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            val theme = InstrumentationRegistry.getArguments().getString("auditTheme")
            if (InstrumentationRegistry.getArguments().getString("nativePhone") != "true") window(390, 844)
            connect(vm, fixture)
            if (theme != null) compose.runOnIdle { vm.settings.appearance(theme) }
            val downloads = vm.repository.downloads
            downloads.capacityGb = 4
            compose.onNodeWithTag("nav-profile").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("personal-shortcuts").fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasText(uiString(R.string.offline_save)) and hasAnyAncestor(hasTestTag("personal-shortcuts"))).performClick()
            compose.onNodeWithTag("offline-empty").assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.download_pause_all)).assertDoesNotExist()
            compose.onNodeWithText(uiString(R.string.download_resume_all)).assertDoesNotExist()
            compose.onNodeWithText(uiString(R.string.download_capacity)).assertDoesNotExist()
            compose.onNodeWithTag("offline-settings").assertContentDescriptionEquals(uiString(R.string.download_settings_expand))
            auditShot("offline-empty")
            compose.onNodeWithText(uiString(R.string.download_browse)).performClick()
            compose.waitUntil(10_000) { vm.state.value.tab == "library" }
            compose.onNodeWithTag("nav-profile").performClick()
            compose.onNode(hasText(uiString(R.string.offline_save)) and hasAnyAncestor(hasTestTag("personal-shortcuts"))).performClick()
            compose.onNodeWithTag("offline-settings").performClick()
            compose.onNodeWithText(uiString(R.string.download_wifi_only)).assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.download_quality)).assertIsDisplayed()
            compose.onNodeWithTag("offline-list").assertDoesNotExist()
            auditShot("offline-settings")
            compose.onNodeWithTag("setting-offline-capacity").performClick()
            compose.onNodeWithTag("setting-option-offline-capacity-8").performScrollTo().performClick()
            assertEquals(8, downloads.capacityGb)
            compose.onNodeWithTag("setting-offline-quality").performClick()
            compose.onNodeWithTag("setting-option-offline-quality-192").performScrollTo().performClick()
            assertEquals(192, downloads.bitrate)
            compose.onAllNodesWithContentDescription(uiString(R.string.back)).onLast().performClick()
            compose.onNodeWithText(uiString(R.string.offline_usage, "0 MiB", 8)).assertIsDisplayed()
            downloads.enqueue(listOf(Track("sample", "示例歌曲", listOf("合成艺人"), "合成专辑", 10000, format = "mp3")))
            compose.onNodeWithText(uiString(R.string.download_pause_all)).assertDoesNotExist()
            compose.onNode(hasContentDescription(uiString(R.string.pause)) and hasAnyAncestor(hasTestTag("offline-track-sample"))).performClick()
            compose.waitUntil(10_000) { downloads.entries.value.singleOrNull()?.state == "paused" }
            compose.onNodeWithText(uiString(R.string.download_resume_all)).assertDoesNotExist()
            compose.onNodeWithTag("offline-track-sample").assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.download_paused_count, 1)).assertIsDisplayed()
            compose.onNodeWithContentDescription(uiString(R.string.download_continue)).assertIsDisplayed()
            auditShot("offline-paused")
            downloads.remove("sample")
            downloads.enqueue(fixture.tracks)
            compose.onNodeWithText(uiString(R.string.download_pause_all)).performClick()
            compose.waitUntil(10_000) { downloads.entries.value.all { it.state == "paused" } }
            compose.onNodeWithText(uiString(R.string.download_resume_all)).assertIsDisplayed()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("offline-track-track-0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("offline-list").performScrollToIndex(6)
            val row = compose.onNodeWithTag("offline-track-track-5")
            val position = row.assertIsDisplayed().getBoundsInRoot()
            compose.onNodeWithTag("offline-settings").performClick()
            compose.onNodeWithTag("offline-preferences").assertIsDisplayed()
            androidx.test.espresso.Espresso.pressBack()
            assertEquals(position, row.assertIsDisplayed().getBoundsInRoot())
            fixture.tracks.forEach { downloads.remove(it.id) }
            downloads.capacityGb = 4
            downloads.bitrate = 0
            compose.onAllNodesWithContentDescription(uiString(R.string.back)).onLast().performClick()
            compose.onNodeWithTag("nav-assistant").performClick()
            compose.waitUntil(15_000) { compose.onAllNodes(hasContentDescription(uiString(R.string.agent_ws_history)) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            val model = compose.onNodeWithTag("assistant-model").fetchSemanticsNode().boundsInRoot
            val history = compose.onNodeWithContentDescription(uiString(R.string.agent_ws_history)).fetchSemanticsNode().boundsInRoot
            assertTrue(model.width >= 96f && model.right <= history.left + 1f)
            compose.onNodeWithContentDescription(uiString(R.string.agent_ws_new_chat)).assertIsDisplayed()
            compose.onNodeWithTag("open-notifications").assertIsDisplayed()
            auditShot("assistant")
            val prompt = uiString(R.string.agent_ws_prompt_example_1)
            val example = compose.onNode(hasText(prompt) and hasAnyAncestor(hasTestTag("agent-messages")))
            example.performScrollTo().performClick()
            compose.onNodeWithTag("agent-chat-input").assertTextContains(prompt)
            example.assertIsNotEnabled()
            auditShot("assistant-input")
            compose.onNodeWithContentDescription(uiString(R.string.agent_ws_more)).performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_settings)).assertIsDisplayed()
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.interfaceAnimations(true); vm.settings.appearance("system") }
        } }
    }

    @Test fun albumSearchRetainsCountsLoadingEmptyErrorAndPermissionStates() {
        val vm = compose.runOnIdle { ViewModelProvider(activity())[MusicViewModel::class.java] }
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            for ((profile, size) in listOf("phone" to (390 to 844), "pad" to (1200 to 800))) {
                window(size.first, size.second)
                for (mode in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(mode) }
                    compose.waitUntil(15_000) { compose.onAllNodesWithTag("appearance-$mode").fetchSemanticsNodes().isNotEmpty() }
                    compose.runOnIdle { vm.search("result-$profile-$mode"); vm.kind("albums") }
                    loaded(vm, "albums")
                    compose.onNodeWithTag("catalog-result-count").assertTextEquals(uiString(R.string.album_count, 12))
                    compose.runOnIdle { vm.kind("artists") }
                    loaded(vm, "artists")
                    val count = compose.onNodeWithTag("catalog-result-count").assertTextEquals(uiString(R.string.artist_count, 12))
                    val strip = compose.onNodeWithTag("artist-role-strip").getBoundsInRoot()
                    val countBounds = count.assertIsDisplayed().getBoundsInRoot()
                    assertTrue(countBounds.top >= strip.bottom && countBounds.bottom > countBounds.top)
                    assertEquals(strip.left, countBounds.left)
                    capture("catalog-$profile-artist-search-$mode")
                    fixture.loading = CountDownLatch(1)
                    compose.runOnIdle { vm.search("loading-$profile-$mode"); vm.kind("albums") }
                    compose.waitUntil(15_000) { compose.onAllNodesWithTag("album-skeleton-1").fetchSemanticsNodes().isNotEmpty() }
                    val first = compose.onNodeWithTag("album-skeleton-0").fetchSemanticsNode().boundsInRoot
                    val second = compose.onNodeWithTag("album-skeleton-1").fetchSemanticsNode().boundsInRoot
                    assertEquals(first.top, second.top, 1f)
                    capture("catalog-$profile-loading-$mode")
                    fixture.loading.countDown()
                    loaded(vm, "albums")
                    fixture.loading = CountDownLatch(1)
                    compose.runOnIdle { vm.kind("artists") }
                    compose.waitUntil(15_000) { compose.onAllNodesWithTag("artist-role-strip").fetchSemanticsNodes().isNotEmpty() }
                    assertEquals(strip, compose.onNodeWithTag("artist-role-strip").getBoundsInRoot())
                    capture("catalog-$profile-artist-loading-$mode")
                    fixture.loading.countDown()
                    loaded(vm, "artists")
                    for (query in listOf("empty", "error", "denied")) {
                        compose.runOnIdle { vm.search("$query-$profile-$mode"); vm.kind("albums") }
                        compose.waitUntil(15_000) { !vm.state.value.loading }
                        if (query == "empty") compose.onNodeWithText(uiString(R.string.catalog_no_matches)).assertIsDisplayed()
                        else {
                            assertNotNull("$query must explain failure", vm.state.value.error)
                            val retry = compose.onNodeWithText(uiString(R.string.retry))
                            if (query == "denied") retry.assertDoesNotExist() else retry.assertIsDisplayed()
                            compose.onNodeWithTag("catalog-result-count").assertDoesNotExist()
                        }
                        capture("catalog-$profile-$query-$mode")
                        compose.runOnIdle { vm.kind("artists") }
                        compose.waitUntil(15_000) { !vm.state.value.loading }
                        compose.onNodeWithTag("catalog-result-count").assertDoesNotExist()
                        val roles = compose.onNodeWithTag("artist-role-strip")
                        if (query == "denied") roles.assertDoesNotExist() else assertEquals(strip, roles.getBoundsInRoot())
                        if (query == "empty") compose.onNodeWithText(uiString(R.string.artist_no_matches)).assertIsDisplayed()
                        else {
                            val error = compose.onNodeWithText(checkNotNull(vm.state.value.error)).assertIsDisplayed()
                            assertEquals(strip.left, error.getBoundsInRoot().left)
                        }
                        capture("catalog-$profile-artist-$query-$mode")
                    }
                }
            }
        } finally {
            fixture.loading.countDown()
            compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.interfaceAnimations(true) }
        } }
    }

    private class Fixture : AutoCloseable {
        val server = MockWebServer()
        @Volatile var loading = CountDownLatch(1)
        private val gson = Gson()
        private val audio by lazy { InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() } }
        val detailReads = java.util.concurrent.atomic.AtomicInteger()
        val detail = Album("album-0", "合成专辑", listOf("合成艺人和很长的名字"), 12, null, releaseDate = "2017")
        val tracks = (0..11).map { Track("track-$it", if (it == 0) "男二号和一段很长很长的合成歌曲标题用于验证截断" else "合成歌曲 $it", listOf("合成艺人和很长的名字"), "合成专辑", 195000, format = "mp3", albumId = "album-0") }
        private val albums = (0..11).map { Album("album-$it", if (it == 0) "十一月的肖邦和一段很长的合成专辑标题用于验证两行截断" else "合成专辑 $it", listOf("合成艺人与很长很长的名字"), 12, null) }
        private val artists = (0..11).map { Artist("artist-$it", "合成艺人 $it", 12, null) }

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    val path = url.encodedPath
                    val query = url.queryParameter("q").orEmpty()
                    fun json(value: Any) = MockResponse().setHeader("Content-Type", "application/json").setBody(gson.toJson(value))
                    fun page(values: List<Any>): MockResponse {
                        if (query.startsWith("loading")) loading.await(15, TimeUnit.SECONDS)
                        if (query.startsWith("denied")) return json(mapOf("detail" to "forbidden")).setResponseCode(403)
                        if (query.startsWith("error")) return json(mapOf("detail" to "synthetic_failure")).setResponseCode(500)
                        val items = if (query.startsWith("empty")) emptyList() else values
                        val offset = url.queryParameter("offset")?.toInt() ?: 0
                        val limit = url.queryParameter("limit")?.toInt() ?: 50
                        return json(mapOf("items" to items.drop(offset).take(limit), "total" to items.size, "offset" to offset, "limit" to limit))
                    }
                    return when {
                        path.endsWith("/auth/status") -> json(mapOf("configured" to true, "authenticated" to (request.getHeader("Cookie") != null), "user" to mapOf("id" to "catalog-user", "username" to "catalog", "profile" to "user")))
                        path.endsWith("/auth/login") -> json(emptyMap<String, Any>()).setHeader("Set-Cookie", "wildstring_session=catalog; Path=/; Max-Age=3600")
                        path.endsWith("/playlists") -> page(emptyList())
                        path.endsWith("/agent/access") -> json(mapOf("enabled" to true))
                        path.endsWith("/agent/connections") -> page(listOf(mapOf("id" to "sample", "name" to "合成连接名称很长", "model" to "sample-model-with-a-long-label", "enabled" to true)))
                        path.startsWith("/api/v1/agent/") -> page(emptyList())
                        path.endsWith("/stream") -> audioStreamFixture(request, audio, "audio/mpeg", "\"catalog-v1\"")
                        path.endsWith("/lyrics") -> json(Lyrics())
                        path.matches(Regex("/api/v1/tracks/track-[0-9]+")) -> json(tracks.first { path.endsWith("/" + it.id) })
                        path.endsWith("/tracks") -> page(if (url.queryParameter("order") == "desc") tracks.asReversed() else tracks)
                        path.endsWith("/albums/album-0") -> { detailReads.incrementAndGet(); json(detail) }
                        path.endsWith("/albums") -> page(albums)
                        path.endsWith("/artists") -> page(if (url.queryParameter("role") == "arranger") emptyList() else artists)
                        path.endsWith("/browse-index") && url.queryParameter("kind") == "artists" &&
                            url.queryParameter("role") == "arranger" -> json(BrowseIndex("artists", 0, emptyList()))
                        path.endsWith("/browse-index") -> json(BrowseIndex(url.queryParameter("kind")!!, 12,
                            (listOf("0–9") + ('A'..'Z').map { it.toString() } + "#").map { BrowseGroup(it, if (it == "H") 0 else null, if (it == "H") 12 else 0) }))
                        path.endsWith("/favorites/ids") -> json(mapOf("ids" to emptyList<String>()))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
        }
        override fun close() { loading.countDown(); server.shutdown() }
    }
}
