package com.wildstring.app

import android.content.ComponentName
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.KeyEvent
import android.view.ViewTreeObserver
import androidx.compose.ui.test.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.Player
import androidx.lifecycle.ViewModelProvider
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.data.CatalogQuery
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.SocketPolicy
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.wildstring.app.playback.PlaybackService
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fixtures live only in the test APK; the installed player has no sample catalog. */
class NativePlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private data class WindowSpec(val width: Int, val height: Int, val density: Int, val night: Int? = null) {
        /** `wm size` argument that produces this window on the running device. */
        fun shellSize() = "${width}x$height"
    }

    /** The phone window every non-tablet assertion runs in, pinned instead of inherited from the device. */
    private val phoneBaseline = WindowSpec(1080, 1920, 420)
    private lateinit var phoneWindow: WindowSpec
    private lateinit var expectedWindow: WindowSpec
    private val androidMain = Handler(Looper.getMainLooper())

    private fun stage(message: String) = android.util.Log.i("NativeStage", message)

    // Compose queries synchronize with its registered roots. During recreation one
    // of those roots can be an old, detached decor; its frame callback never runs.
    // Keep the Android-window prerequisite independent of Compose/Espresso and bounded.
    private fun <T> onAndroidMain(action: () -> T): T? {
        val value = AtomicReference<Result<T>>()
        val done = CountDownLatch(1)
        check(androidMain.post { value.set(runCatching(action)); done.countDown() })
        // A starved device can hold the main thread far longer than one poll; the caller
        // retries until its own deadline instead of failing the whole wait.
        if (!done.await(2, TimeUnit.SECONDS)) return null
        return value.get().getOrThrow()
    }

    /** Runs [action] on the main thread, retrying while the device keeps it busy past [timeoutMillis]. */
    private fun <T> onAndroidMainUntil(timeoutMillis: Long, action: () -> T): T {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (true) {
            onAndroidMain(action)?.let { return it }
            check(SystemClock.elapsedRealtime() < deadline) { "Android main thread stayed busy for ${timeoutMillis}ms" }
            SystemClock.sleep(100)
        }
    }

    /** Pin the phone window instead of inheriting whatever the device boots with. */
    private fun resetToPhoneBaseline() {
        shellForTest("wm size ${phoneBaseline.shellSize()}")
        shellForTest("wm density ${phoneBaseline.density}")
    }

    private fun resumedActivity(): MainActivity? = ActivityLifecycleMonitorRegistry.getInstance()
        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull()

    private fun globalWindows(): List<View> = if (android.os.Build.VERSION.SDK_INT >= 29)
        android.view.inspector.WindowInspector.getGlobalWindowViews() else emptyList()

    private fun windowMatches(activity: MainActivity, spec: WindowSpec): Boolean {
        val decor = activity.window.decorView
        val configuration = activity.resources.configuration
        return decor.isAttachedToWindow && decor.isLaidOut && decor.isShown &&
            decor.width == spec.width && decor.height == spec.height && configuration.densityDpi == spec.density &&
            configuration.orientation == (if (spec.width > spec.height) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT) &&
            (spec.night == null || configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == spec.night)
    }

    private fun waitForAndroidWindow(label: String, spec: WindowSpec = expectedWindow, dialog: Boolean = false) {
        stage("window begin $label expected=${spec.width}x${spec.height}@${spec.density} night=${spec.night} dialog=$dialog")
        val deadline = SystemClock.elapsedRealtime() + 15_000
        var lastObserved = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val rendered = CountDownLatch(1)
            val frameReady = AtomicBoolean(false)
            var observer: ViewTreeObserver? = null
            var listener: ViewTreeObserver.OnDrawListener? = null
            var candidate: View? = null
            onAndroidMain {
                val activity = resumedActivity()
                val decor = activity?.window?.decorView
                val configuration = activity?.resources?.configuration
                val observed = "activity=${activity?.hashCode()} decor=${decor?.width}x${decor?.height}@${configuration?.densityDpi} night=${configuration?.uiMode?.and(Configuration.UI_MODE_NIGHT_MASK)} attached=${decor?.isAttachedToWindow} focus=${decor?.hasWindowFocus()}" +
                    if (dialog) " windows=" + globalWindows().joinToString { "${it.javaClass.simpleName}:${it.width}x${it.height}:focus=${it.hasWindowFocus()}:attached=${it.isAttachedToWindow}" } else ""
                if (observed != lastObserved) { stage("window observed $label $observed"); lastObserved = observed }
                if (activity != null && windowMatches(activity, spec)) {
                    val activityDecor = activity.window.decorView
                    val target = if (dialog) globalWindows()
                        .firstOrNull { it !== activityDecor && it.isAttachedToWindow && it.isLaidOut && it.isShown && it.hasWindowFocus() }
                        else activityDecor.takeIf { it.hasWindowFocus() }
                    if (target != null) {
                        candidate = target
                        observer = target.viewTreeObserver
                        var draws = 0
                        listener = ViewTreeObserver.OnDrawListener {
                            if (resumedActivity() !== activity || !windowMatches(activity, spec) ||
                                !target.isAttachedToWindow || !target.hasWindowFocus()) {
                                rendered.countDown()
                            } else if (++draws >= 2) {
                                // Post after onDraw: the same final-size decor must finish two
                                // actual frames, including wm size + density's separate changes.
                                target.post { frameReady.set(true); rendered.countDown() }
                            } else target.postInvalidateOnAnimation()
                        }
                        observer!!.addOnDrawListener(listener)
                        target.postInvalidateOnAnimation()
                    }
                }
            }
            if (candidate != null) rendered.await(minOf(1_500L, maxOf(1L, deadline - SystemClock.elapsedRealtime())), TimeUnit.MILLISECONDS)
            val ready = onAndroidMain {
                if (observer?.isAlive == true && listener != null) observer!!.removeOnDrawListener(listener)
                val activity = resumedActivity()
                frameReady.get() && activity != null && windowMatches(activity, spec) &&
                    candidate?.isAttachedToWindow == true && candidate?.hasWindowFocus() == true &&
                    (dialog || activity.window.decorView === candidate)
            }
            if (ready == true) { stage("window ready $label"); return }
            // Poll a real readiness condition; no guessed animation-duration delay.
            SystemClock.sleep(25)
        }
        error("Android window was not ready for $label (${spec.width}x${spec.height}@${spec.density}); $lastObserved")
    }

    private fun captureFailure(name: String = "failure.png") {
        // Failure reporting must not enter Compose's potentially blocked synchronization.
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "native-failure-screenshot").apply { isDaemon = true } }
        try {
            executor.submit {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
                    ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
                directory.mkdirs()
                instrumentation.uiAutomation.takeScreenshot()?.let { image ->
                    File(directory, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    image.recycle()
                }
            }.get(3, TimeUnit.SECONDS)
        } finally { executor.shutdownNow() }
    }

    private fun capture(name: String, resized: Boolean = false, dark: Boolean? = null) {
        stage("capture begin $name")
        if (dark != null) {
            val tag = if (dark) "appearance-dark" else "appearance-light"
            compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: checkNotNull(context.getExternalFilesDir(null))
        directory.mkdirs()
        val file = File(directory, name)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        compose.waitForIdle()
        automation.waitForIdle(500, 5_000)
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (true) {
            val image = checkNotNull(automation.takeScreenshot())
            // SurfaceFlinger can still expose the old portrait buffer after layout has resized.
            val resizedFrame = !resized || (image.width == expectedWindow.width && image.height == expectedWindow.height &&
                android.graphics.Color.red(image.getPixel(image.width - 20, image.height / 2)) > 8)
            val frameReady = dark == null || android.graphics.Color.red(
                image.getPixel(image.width - 20, image.height / 2),
            ).let { if (dark) it in 9..110 else it >= 160 }
            val fresh = resizedFrame && frameReady
            if (fresh) {
                file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
                stage("capture complete $name")
                return
            }
            image.recycle()
            check(SystemClock.elapsedRealtime() < deadline) { "Display has not rendered a complete resized frame" }
            SystemClock.sleep(200)
        }
    }


    /**
     * Everything one test needs after signing in against its own fixture server and starting
     * the fixture track: each test builds this from scratch, so a failure in one area no longer
     * hides (or poisons) the others.
     */
    private class Session(
        val vm: MusicViewModel,
        val requests: ConcurrentLinkedQueue<RecordedRequest>,
        val offline: AtomicBoolean,
        val unauthorized: AtomicBoolean,
        val rejectAudio: AtomicBoolean,
        val audio: ByteArray,
        val player: MediaController,
        val release: () -> Unit,
    ) {
        fun streamRequests() = requests.count { it.path?.contains("/stream") == true }
    }

    private var activeVm: MusicViewModel? = null

    private fun withPlayback(name: String, playAll: Boolean = false, body: (Session) -> Unit) {
        stage("test begin $name")
        val previousNight = shellForTest("cmd uimode night").substringAfter("Night mode: ", "auto").trim().substringBefore('\n').let { if (it in listOf("yes", "no", "auto")) it else "auto" }
        try {
            MockWebServer().use { server ->
                val session = startPlayback(server, playAll)
                try { body(session) } finally { runCatching { session.release() } }
            }
        } catch (failure: Throwable) {
            android.util.Log.e("NativeStage", "test failed: $name", failure)
            // The view-model state explains most UI waits that time out (lingering error,
            // offline flag, queue contents), so keep it next to the screenshot.
            runCatching { android.util.Log.e("NativeStage", "vm state at failure: ${activeVm?.state?.value}") }
            runCatching { captureFailure() }
            throw failure
        } finally {
            runCatching { onAndroidMain { resumedActivity()?.let { ViewModelProvider(it)[MusicViewModel::class.java] }?.let { vm -> vm.settings.appearance("system"); vm.settings.orientation("auto"); vm.repository.session.invalidate(); vm.controller?.stop(); vm.controller?.clearMediaItems() } } }
            shellForTest("cmd uimode night $previousNight")
            activeVm = null
            stage("test cleanup complete $name")
        }
    }

    private fun checkPlayerActions(tablet: Boolean = false) {
        val header = compose.onNodeWithTag("music-player-header").getBoundsInRoot()
        val collapse = compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).getBoundsInRoot()
        val output = compose.onNodeWithTag("player-cast-button").getBoundsInRoot()
        val sleep = compose.onNodeWithTag("music-sleep-timer")
        val more = compose.onNodeWithContentDescription(uiString(R.string.current_track_actions))
        val anchor = more.getBoundsInRoot()
        assertTrue(collapse.left >= header.left && collapse.right <= output.left && output.right <= anchor.left && anchor.right <= header.right)
        if (tablet) {
            val timer = sleep.getBoundsInRoot()
            assertTrue(output.right <= timer.left && timer.right <= anchor.left)
            sleep.performClick()
            compose.onNodeWithText(uiString(R.string.sleep_cancel)).assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.close)).performClick()
        } else {
            sleep.assertDoesNotExist()
            compose.onNodeWithTag("player-lyrics-toggle").assertDoesNotExist()
            more.performClick()
            capture("phone-music-actions.png")
            compose.onNodeWithText(uiString(R.string.sleep_timer)).performScrollTo().performClick()
            compose.onNodeWithText(uiString(R.string.minutes_value, 15)).performClick()
            sleep.assertIsDisplayed().assertTextContains(uiString(R.string.minutes_value, 15))
            assertEquals(anchor, more.getBoundsInRoot())
            capture("phone-music-sleep.png")
            sleep.performClick()
            compose.onNodeWithText(uiString(R.string.sleep_cancel)).performClick()
            sleep.assertDoesNotExist()
            assertEquals(anchor, more.getBoundsInRoot())
        }
    }

    /** Signs in, plays the fixture track, then pauses on the phone player (lyrics hidden). */
    @Test fun loginCookieStreamingAndFullscreenLyrics() = withPlayback("lyrics", playAll = true) { session ->
        val vm = session.vm
        val player = session.player
        checkPlayerActions()
        val progress = compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label))
        progress.seekPlaybackTo(4500L)
        compose.waitUntil(10_000) { compose.runOnIdle { player.currentPosition == 4500L } }
        progress.assertPlaybackProgress(4500L, vm.state.value.duration)
        val more = compose.onNodeWithContentDescription(uiString(R.string.current_track_actions))
        val transport = progress.getBoundsInRoot()
        more.performClick()
        compose.onNodeWithText(uiString(R.string.lyrics_view)).performScrollTo().performClick()
        compose.onNodeWithText("来自测试接口的歌词").assertIsDisplayed()
        assertEquals(transport, progress.getBoundsInRoot())
        more.performClick()
        compose.onNodeWithText(uiString(R.string.player_return_cover)).performScrollTo().performClick()
        compose.onNodeWithTag("playback-visual-cover").performClick()
        compose.onNodeWithText("来自测试接口的歌词").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("playback-visual-cover").assertIsDisplayed()
        compose.onNodeWithTag("player-visual-stage").performTouchInput { click(androidx.compose.ui.geometry.Offset(4f, 4f)) }
        compose.waitUntil(15_000) { compose.onAllNodesWithText("来自测试接口的歌词").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("来自测试接口的歌词").assertIsDisplayed()
        compose.onNodeWithTag("player-phone").assertExists()
        compose.onAllNodesWithText("示例曲库").assertCountEquals(0)
        compose.onAllNodesWithText("原创示例歌词").assertCountEquals(0)
        capture("phone-lyrics.png")
        compose.waitUntil(20_000) { vm.audioCache.bytes() >= session.audio.size }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("artwork-atmosphere").fetchSemanticsNodes().isNotEmpty() }
        val nightPosition = compose.runOnIdle { player.currentPosition }
        compose.runOnIdle { vm.settings.appearance("system") }
        changeSystemNightMode("yes")
        waitForConfigurationTag("appearance-dark")
        compose.onNodeWithTag("player-phone").assertExists()
        capture("lyrics-dark-phone.png")
        changeSystemNightMode("no")
        waitForConfigurationTag("appearance-light")
        compose.onNodeWithTag("player-phone").assertExists()
        assertTrue(kotlin.math.abs(compose.runOnIdle { player.currentPosition } - nightPosition) < 500)
        capture("lyrics-light-phone.png")
        assertNotNull(runBlocking { vm.repository.cachedCatalog(CatalogQuery()) })
        assertNotNull(runBlocking { vm.repository.cachedLyrics("fixture-track") })
        assertTrue(session.requests.filter { it.path?.contains("/stream") == true }.all { it.getHeader("Cookie")?.contains("wildstring_session=instrumentation") == true })
        assertTrue(session.requests.filter { it.path?.contains("/auth/login") == true }.all { it.getHeader("X-Wildstring-Client") == "android" })
    }

    @Test fun playModePreviewsWithoutChangingThePausedQueueUntilRelease() = withPlayback("play-mode") { session ->
        val vm = session.vm
        val button = compose.onNodeWithContentDescription(uiString(R.string.play_mode_change))
        val picker = compose.onNodeWithTag("mode-options")
        val preview = compose.onNodeWithTag("mode-preview")
        val bounds = button.getBoundsInRoot()
        val start = compose.runOnIdle { session.player.currentPosition }
        fun expect(repeat: Int, shuffle: Boolean = false) {
            compose.waitUntil(5_000) { compose.runOnIdle {
                session.player.repeatMode == repeat && session.player.shuffleModeEnabled == shuffle &&
                    vm.state.value.repeatMode == repeat && vm.state.value.shuffle == shuffle
            } }
            assertEquals(bounds, button.getBoundsInRoot())
            compose.runOnIdle {
                assertFalse(session.player.playWhenReady)
                assertEquals(start, session.player.currentPosition)
            }
        }
        fun hold() {
            button.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(android.view.ViewConfiguration.getLongPressTimeout() + 100L)
            preview.assertIsDisplayed()
        }
        // Clearing a Media3 queue keeps the service’s last repeat and shuffle modes.
        compose.runOnIdle {
            session.player.repeatMode = Player.REPEAT_MODE_OFF
            session.player.shuffleModeEnabled = false
        }
        expect(Player.REPEAT_MODE_OFF)
        button.performTouchInput { click() }
        expect(Player.REPEAT_MODE_ALL)
        hold()
        button.performTouchInput { moveBy(Offset(52.dp.toPx(), 0f)) }
        compose.onNodeWithText(uiString(R.string.play_mode_shuffle)).assertIsDisplayed()
        expect(Player.REPEAT_MODE_ALL)
        capture("phone-mode-light.png")
        button.performTouchInput { up() }
        preview.assertDoesNotExist()
        expect(Player.REPEAT_MODE_ALL, true)
        hold()
        button.performTouchInput { moveBy(Offset(65.dp.toPx(), 0f)); moveTo(center); up() }
        picker.assertDoesNotExist()
        expect(Player.REPEAT_MODE_ALL, true)
        hold()
        button.performTouchInput { moveBy(Offset(28.dp.toPx(), 0f)); cancel() }
        preview.assertDoesNotExist()
        expect(Player.REPEAT_MODE_ALL, true)
        compose.runOnIdle { vm.settings.appearance("dark") }
        hold()
        capture("phone-mode-dark.png")
        button.performTouchInput { up() }
        picker.assertIsDisplayed()
        capture("phone-mode-options.png")
        compose.onNodeWithContentDescription(uiString(R.string.play_mode_repeat_one)).performTouchInput { click() }
        expect(Player.REPEAT_MODE_ONE)
        picker.assertDoesNotExist()
        button.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithContentDescription(uiString(R.string.play_mode_sequential)).performClick()
        expect(Player.REPEAT_MODE_OFF)
    }

    @Test fun phoneQualitySeparatesTheActualSourceFromSavedBitrate() = withPlayback("quality") { session ->
        val vm = session.vm
        val badge = compose.onNodeWithTag("playback-quality-button")
        val sheet = compose.onNodeWithTag("playback-quality-sheet")
        val progress = compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label))
        val position = progress.getBoundsInRoot()
        val original = compose.onNodeWithText(uiString(R.string.quality_original))
        val rates = listOf(128, 192, 256, 320).map { compose.onNodeWithContentDescription(uiString(R.string.quality_aac, it)) }
        badge.performClick()
        sheet.assertIsDisplayed()
        original.assertIsSelected()
        compose.onNodeWithText(uiString(R.string.quality_source_original, "MP3")).assertIsDisplayed()
        val bounds = rates.map { it.assertIsDisplayed().getBoundsInRoot() }
        assertTrue(bounds.zipWithNext().all { (a, b) -> a.top == b.top && a.right <= b.left })
        capture("phone-quality-light.png")
        rates[2].performClick()
        sheet.assertDoesNotExist()
        compose.waitUntil(10_000) { vm.settings.state.value.aacBitrate == 256 &&
            vm.state.value.playbackQuality == uiString(R.string.abs_player_quality_original) + " · MP3" }
        assertEquals(position, progress.getBoundsInRoot())
        compose.runOnIdle { assertFalse(session.player.playWhenReady); vm.settings.appearance("dark") }
        badge.performClick()
        rates[2].assertIsSelected()
        assertEquals(bounds, rates.map { it.getBoundsInRoot() })
        compose.waitUntil(8_000) { compose.onAllNodesWithText(uiString(R.string.quality_selected_aac, 256)).fetchSemanticsNodes().isEmpty() }
        capture("phone-quality-dark.png")
        original.performClick()
        sheet.assertDoesNotExist()
        compose.waitUntil(5_000) { vm.settings.state.value.aacBitrate == 0 }
        assertEquals(position, progress.getBoundsInRoot())
    }

    @Test fun switchingToALongTitleKeepsTheCoverAndTransportInPlace() = withPlayback("title") { session ->
        val vm = session.vm
        val original = vm.state.value.current!!
        val long = original.copy(id = "long", title = "海边最后一趟列车离开小站时，天空正好落下第一场雪",
            artists = listOf("林川", "海岸边的回声", "北岸"))
        val cover = compose.onNodeWithTag("playback-visual-cover")
        val seek = compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label))
        val artBounds = cover.getBoundsInRoot()
        val seekBounds = seek.getBoundsInRoot()
        compose.runOnIdle { vm.play(listOf(original, long), 1, autoplay = false) }
        compose.waitUntil(10_000) { vm.state.value.current?.id == long.id }
        compose.onNodeWithTag("player-artists").assertIsDisplayed()
        assertEquals(artBounds, cover.getBoundsInRoot())
        assertEquals(seekBounds, seek.getBoundsInRoot())
        capture("phone-long-title.png")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        val nav = compose.onNodeWithTag("bottom-navigation")
        val mini = compose.onNodeWithTag("mini-player")
        compose.waitUntil(10_000) { nav.isDisplayed() && mini.isDisplayed() }
        nav.assertHeightIsEqualTo(48.dp)
        mini.assertHeightIsEqualTo(52.dp)
        val thumb = compose.onNodeWithTag("mini-player-cover", useUnmergedTree = true)
        thumb.assertWidthIsEqualTo(36.dp).assertHeightIsEqualTo(36.dp)
        assertEquals(20f, thumb.getBoundsInRoot().left.value, .5f)
        val progress = compose.onNodeWithTag("mini-player-progress").assertHeightIsEqualTo(2.dp)
        assertEquals(mini.getBoundsInRoot().bottom, progress.getBoundsInRoot().bottom)
        assertEquals(2f, (nav.getBoundsInRoot().top - mini.getBoundsInRoot().bottom).value, .5f)
        val actions = listOf("mini-player-open", "mini-player-toggle", "mini-player-cast", "mini-player-queue")
        val bounds = actions.map { compose.onNodeWithTag(it).assertIsDisplayed().getBoundsInRoot() }
        assertTrue(bounds.zipWithNext().all { (left, right) -> left.right <= right.left })
        assertTrue(bounds.all { it.bottom <= nav.getBoundsInRoot().top })
        compose.runOnIdle { vm.settings.appearance("light") }
        capture("phone-mini-light.png", dark = false)
        compose.runOnIdle { vm.settings.appearance("dark") }
        capture("phone-mini-dark.png", dark = true)
        assertEquals(bounds, actions.map { compose.onNodeWithTag(it).getBoundsInRoot() })
        compose.onNodeWithTag("mini-player-open").performClick()
        compose.onNodeWithTag("player-phone").assertIsDisplayed()
    }

    @Test fun playbackFailureRetriesTheSameTrackWithoutMovingTransport() = withPlayback("playback-retry") { session ->
        val vm = session.vm
        val play = compose.onNodeWithTag("music-play-pause")
        val bounds = play.assertIsDisplayed().getBoundsInRoot()
        val track = vm.state.value.current!!.copy(id = "fixture-retry")
        session.rejectAudio.set(true)
        compose.runOnIdle { vm.play(listOf(track), positionMs = 2_000L) }
        compose.waitUntil(20_000) { vm.state.value.playbackError != null }
        val failed = vm.state.value
        assertEquals(track.id, failed.current?.id)
        compose.onNodeWithText(checkNotNull(failed.playbackError)).assertIsDisplayed()
        assertEquals(bounds, play.assertIsDisplayed().getBoundsInRoot())
        assertTrue(compose.onNodeWithTag("playback-error").getBoundsInRoot().bottom <= bounds.top)
        session.rejectAudio.set(false)
        compose.onNode(hasText(uiString(R.string.retry)) and hasAnyAncestor(hasTestTag("playback-error"))).performClick()
        compose.waitUntil(15_000) { vm.state.value.playing && vm.position.value >= 2_000L }
        assertEquals(failed.entryId, vm.state.value.entryId)
        compose.onNodeWithTag("playback-error").assertDoesNotExist()
    }

    @Test fun favoriteFailureIsVisibleInThePlayerAndAboveCollapsedPlayback() = withPlayback("favorite-feedback") { session ->
        val vm = session.vm
        val text = uiString(R.string.vm_favorite_not_saved, uiString(R.string.repo_server_unavailable))
        val feedback = compose.onNode(hasAnyAncestor(hasTestTag("mutation-feedback")) and hasText(text))
        compose.onNodeWithTag("player-phone").assertIsDisplayed()
        compose.onNodeWithContentDescription(uiString(R.string.favorite_add)).performClick()
        compose.waitUntil(10_000) { feedback.isDisplayed() }
        capture("favorite-feedback-fullscreen.png")

        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        val mini = compose.onNodeWithTag("mini-player-open")
        compose.waitUntil(10_000) { mini.isDisplayed() && feedback.isDisplayed() }
        val nav = compose.onNodeWithTag("bottom-navigation")
        assertTrue(feedback.getBoundsInRoot().bottom <= mini.getBoundsInRoot().top)
        assertTrue(feedback.getBoundsInRoot().bottom <= nav.getBoundsInRoot().top)
        capture("favorite-feedback-above-bottom-bars.png")
        assertFalse(vm.state.value.current!!.loved)
    }

    @Test fun tabletLayoutKeepsCoverLyricsAndPosition() = withPlayback("tablet") { session ->
        val vm = session.vm
        val player = session.player
        val before = compose.runOnIdle { player.currentPosition }
        try {
            shellForTest("wm density 160"); shellForTest("wm size 1600x1000")
            waitForConfigurationTag("player-tablet")
            compose.onNodeWithTag("player-visual-stage-tablet").assertIsDisplayed()
            checkPlayerActions(tablet = true)
            compose.onNodeWithTag("playback-quality-button").performClick()
            compose.onNodeWithText("AAC · 192 kbps").assertIsDisplayed()
            compose.onNodeWithTag("playback-quality-sheet").assertDoesNotExist()
            compose.onNodeWithText(uiString(R.string.close)).performClick()
            capture("tablet-player.png", resized = true)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("playback-visual-cover").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(15_000) { compose.onAllNodesWithText("来自测试接口的歌词").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("来自测试接口的歌词").assertIsDisplayed()
            assertTrue(kotlin.math.abs(compose.runOnIdle { player.currentPosition } - before) < 500)
            capture("tablet-lyrics.png", resized = true)
            compose.onNodeWithTag("player-lyrics-toggle").assertDoesNotExist()
            compose.onNodeWithTag("playback-visual-cover").performClick()
            compose.onNodeWithTag("artwork-preview").assertIsDisplayed()
            compose.onNodeWithContentDescription(uiString(R.string.art_prev_close)).performClick()
            compose.onNodeWithText("来自测试接口的歌词").assertIsDisplayed()

            compose.runOnIdle { vm.settings.appearance("light") }
            capture("player-tablet-landscape-light.png", resized = true, dark = false)
            compose.runOnIdle { vm.settings.appearance("dark") }
            capture("player-tablet-landscape-dark.png", resized = true, dark = true)
            shellForTest("wm size 1000x1600")
            expectedWindow = WindowSpec(1000, 1600, 160)
            waitForAndroidWindow("portrait tablet")
            compose.onNodeWithTag("player-tablet").assertIsDisplayed()
            compose.onNodeWithTag("playback-visual-cover").assertIsDisplayed()
            capture("player-tablet-portrait-dark.png", resized = true, dark = true)
            compose.runOnIdle { vm.settings.appearance("light") }
            capture("player-tablet-portrait-light.png", resized = true, dark = false)
            compose.runOnIdle { vm.settings.appearance("system") }
        } finally { resetToPhoneBaseline() }
        waitForConfigurationTag("player-phone")
    }

    @Test fun hardwareKeysActivateControlsAndRespectTextEditing() = withPlayback("keyboard") { session ->
        fun key(code: Int, modifiers: Int = 0) {
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                InstrumentationRegistry.getInstrumentation().sendKeySync(
                    KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0, modifiers),
                )
            }
            compose.waitForIdle()
        }
        compose.waitForKeyWindow(compose.onNodeWithContentDescription(uiString(R.string.player_collapse)))
        key(KeyEvent.KEYCODE_SPACE)
        compose.waitUntil(10_000) { session.vm.state.value.playing }
        key(KeyEvent.KEYCODE_SPACE)
        compose.waitUntil(10_000) { !session.vm.state.value.playing }
        val more = compose.onNodeWithContentDescription(uiString(R.string.current_track_actions))
        key(KeyEvent.KEYCODE_TAB)
        compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).assertIsFocused()
        key(KeyEvent.KEYCODE_TAB)
        compose.onNodeWithTag("player-cast-button").assertIsFocused()
        key(KeyEvent.KEYCODE_TAB)
        more.assertIsFocused()
        key(KeyEvent.KEYCODE_TAB)
        more.assertIsNotFocused()
        key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
        more.assertIsFocused()
        key(KeyEvent.KEYCODE_SPACE)
        waitForDialogWindow("song actions")
        compose.onNodeWithTag("song-actions-sheet").assertIsDisplayed()
        key(KeyEvent.KEYCODE_ESCAPE)
        waitForActivityWindow()
        compose.onNodeWithTag("song-actions-sheet").assertDoesNotExist()
        assertFalse(session.vm.state.value.playing)
        key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON)
        compose.waitUntil(10_000) { session.vm.state.value.playing }
        key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON)
        compose.waitUntil(10_000) { !session.vm.state.value.playing }
        key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("catalog-search") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForKeyWindow(compose.onNodeWithTag("catalog-search"))
        key(KeyEvent.KEYCODE_A)
        key(KeyEvent.KEYCODE_SPACE)
        key(KeyEvent.KEYCODE_B)
        key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON)
        compose.onNodeWithTag("catalog-search").assertTextContains("a b")
        assertFalse(session.vm.state.value.playing)
    }

    @Test fun artworkPreviewAndThemeKeepTheSameAudio() = withPlayback("cover") { session ->
        val vm = session.vm
        val player = session.player
        compose.waitUntil(20_000) { vm.audioCache.bytes() >= session.audio.size }
        val entry = compose.runOnIdle { player.currentMediaItem!!.mediaId }
        val position = compose.runOnIdle { player.currentPosition }
        val streams = session.streamRequests()
        for (dark in listOf(false, true)) {
            compose.runOnIdle { vm.settings.appearance(if (dark) "dark" else "light") }
            compose.onNodeWithTag("playback-visual-cover").assertIsDisplayed()
            capture(if (dark) "player-dark-phone.png" else "player-light-phone.png", dark = dark)
            compose.onNodeWithTag("playback-visual-cover").performTouchInput { longClick() }
            waitForArtworkWindow()
            if (dark) {
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            } else {
                capture("player-artwork-preview.png")
                compose.onNodeWithContentDescription(uiString(R.string.art_prev_close)).performClick()
            }
            waitForActivityWindow()
            compose.onNodeWithTag("artwork-preview").assertDoesNotExist()
            compose.onNodeWithTag("playback-visual-cover").assertIsDisplayed()
            assertEquals(entry, compose.runOnIdle { player.currentMediaItem!!.mediaId })
            assertFalse(compose.runOnIdle { player.playWhenReady })
            assertTrue(kotlin.math.abs(compose.runOnIdle { player.currentPosition } - position) < 250)
        }
        assertEquals("Preview must not reopen audio", streams, session.streamRequests())
    }

    @Test fun artworkPreviewPanTracksScreenDistanceAfterZoom() = withPlayback("artwork-pan") { _ ->
        fun openPreview() {
            compose.onNodeWithTag("playback-visual-cover").performTouchInput { longClick() }
            waitForArtworkWindow()
        }
        openPreview()
        val preview = compose.onNodeWithTag("artwork-preview")
        preview.performTouchInput { click(center) }
        preview.assertIsDisplayed()
        preview.performTouchInput { click(Offset(8f, 8f)) }
        preview.assertDoesNotExist()
        waitForActivityWindow()
        openPreview()

        // The fixture has a pale circle on blue. Its top and left edges remain
        // visible at this zoom, so their pixel coordinates measure rendered motion.
        fun circleTopLeft(): Offset {
            val bitmap = preview.captureToImage().asAndroidBitmap()
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            var left = bitmap.width
            var top = bitmap.height
            for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                val pixel = pixels[y * bitmap.width + x]
                if (android.graphics.Color.red(pixel) in 235..255 &&
                    android.graphics.Color.green(pixel) in 210..230 &&
                    android.graphics.Color.blue(pixel) in 150..170) {
                    left = minOf(left, x)
                    top = minOf(top, y)
                }
            }
            check(left < bitmap.width && top < bitmap.height) { "Fixture artwork did not load" }
            return Offset(left.toFloat(), top.toFloat())
        }
        compose.waitUntil(10_000) { runCatching { circleTopLeft() }.isSuccess }
        val initial = circleTopLeft()
        preview.performTouchInput {
            val radius = 110f
            down(0, center - Offset(radius, 0f))
            down(1, center + Offset(radius, 0f))
            updatePointerTo(0, center - Offset(radius * 1.5f, 0f))
            updatePointerTo(1, center + Offset(radius * 1.5f, 0f))
            move()
            up(1)
            up(0)
        }
        val zoomed = circleTopLeft()
        assertTrue("pinch must visibly enlarge the artwork", zoomed.x < initial.x - 20 && zoomed.y < initial.y - 20)
        // The first movement clears touch slop; measure the next movement only.
        fun assertPan(delta: Offset, outsideOriginal: Boolean = false) {
            preview.performTouchInput {
                val start = if (outsideOriginal) Offset(center.x, center.y - width / 2f - 25f) else center
                down(start)
                moveBy(delta * .4f, delayMillis = 100)
            }
            val before = circleTopLeft()
            preview.performTouchInput { moveBy(delta, delayMillis = 100) }
            val after = circleTopLeft()
            preview.performTouchInput { up() }
            assertEquals("horizontal screen displacement", delta.x, after.x - before.x, 4f)
            assertEquals("vertical screen displacement", delta.y, after.y - before.y, 4f)
        }
        assertPan(Offset(120f, 0f))
        // The second gesture starts outside the original bounds but on zoomed art.
        assertPan(Offset(0f, 120f), outsideOriginal = true)
        preview.performTouchInput { click(Offset(center.x, center.y + width / 2f + 25f)) }
        preview.assertIsDisplayed()
        compose.onNodeWithContentDescription(uiString(R.string.art_prev_close)).performClick()
        waitForActivityWindow()
    }

    /** Plays fully buffered audio on repeat; returns once prebuffering is over. */
    private fun playBuffered(player: MediaController) {
        compose.runOnIdle { player.repeatMode = Player.REPEAT_MODE_ONE; player.play() }
        // Measure UI work after resume and prebuffering have completed, not startup loading.
        compose.waitUntil(20_000) { compose.runOnIdle {
            player.isPlaying && player.playbackState == Player.STATE_READY && !player.isLoading &&
                player.currentPosition > 1000 && player.bufferedPosition >= player.duration - 100
        } }
    }

    @Test fun queueReorderKeepsPlaybackOnPhoneAndTablet() = withPlayback("queue") { session ->
        val vm = session.vm
        val player = session.player
        playBuffered(player)
        val playingEntry = compose.runOnIdle { player.currentMediaItem!!.mediaId }
        compose.runOnIdle { repeat(2) { vm.addToQueue(vm.state.value.current!!) } }
        compose.waitUntil(10_000) { vm.state.value.queue.size == 3 }
        val originalOrder = vm.state.value.queue.map { it.entryId }
        fun dragEntry(from: String, to: String) {
            val queue = compose.onNodeWithTag("playback-queue")
            val bounds = queue.fetchSemanticsNode().boundsInRoot
            val start = compose.onNodeWithTag("queue-handle-$from").fetchSemanticsNode().boundsInRoot.center - bounds.topLeft
            val end = compose.onNodeWithTag("queue-handle-$to").fetchSemanticsNode().boundsInRoot.center - bounds.topLeft
            // Let the real layout consume pickup and movement before releasing. A single
            // injected batch can be coalesced on a busy emulator after a density change.
            queue.performTouchInput { down(start); moveTo(start + (end - start) * .2f, delayMillis = 150) }
            queue.performTouchInput {
                moveTo(end + androidx.compose.ui.geometry.Offset(0f, if (end.y > start.y) 8f else -8f), delayMillis = 450)
            }
            queue.performTouchInput { up() }
        }
        compose.runOnIdle { vm.notify("播放队列操作反馈") }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("播放队列操作反馈").fetchSemanticsNodes().isNotEmpty() }
        val feedbackBounds = compose.onNodeWithTag("mutation-feedback").fetchSemanticsNode().boundsInRoot
        val queueButtonBounds = compose.onNodeWithContentDescription(uiString(R.string.play_queue)).fetchSemanticsNode().boundsInRoot
        assertFalse("Feedback must leave playback controls reachable", feedbackBounds.overlaps(queueButtonBounds))
        capture("phone-player-before-queue.png")
        compose.runOnIdle { vm.acknowledgeMessage("播放队列操作反馈") }
        compose.onNodeWithContentDescription(uiString(R.string.play_queue)).performClick()
        try { compose.waitUntil(10_000) { compose.onAllNodesWithTag("playback-queue").fetchSemanticsNodes().isNotEmpty() } }
        catch (failure: Throwable) {
            runCatching { captureFailure("phone-queue-failure.png") }
            throw failure
        }
        waitForActivityWindow()
        val toggle = compose.onNodeWithTag("queue-toggle")
        val menu = compose.onNodeWithTag("queue-more")
        toggle.assertDoesNotExist()
        menu.performClick()
        toggle.assertIsDisplayed().assertTextEquals(uiString(R.string.pause)).performClick()
        compose.waitUntil(10_000) { !vm.state.value.playing }
        toggle.assertDoesNotExist()
        menu.performClick()
        toggle.assertTextEquals(uiString(R.string.play))
        capture("phone-queue-actions.png")
        toggle.performClick()
        compose.waitUntil(10_000) { vm.state.value.playing }
        assertEquals(playingEntry, vm.state.value.entryId)
        val queuePosition = compose.runOnIdle { player.currentPosition }
        dragEntry(playingEntry, originalOrder.last())
        compose.waitUntil(10_000) { vm.state.value.queue.last().entryId == playingEntry }
        assertEquals(playingEntry, compose.runOnIdle { player.currentMediaItem!!.mediaId })
        assertTrue(compose.runOnIdle { player.isPlaying })
        assertTrue("Reordering must retain playback position", compose.runOnIdle { player.currentPosition } >= queuePosition)
        compose.waitUntil(10_000) { runBlocking { vm.repository.database.queue().entries().map { it.entryId } } == vm.state.value.queue.map { it.entryId } }
        fun assertQueueOrder() {
            var previousTop = -1f
            for ((index, row) in vm.state.value.queue.withIndex()) {
                val item = compose.onNodeWithTag("queue-row-${row.entryId}")
                val top = item.fetchSemanticsNode().boundsInRoot.top
                assertTrue("Queue rows must follow playback order", top > previousTop)
                previousTop = top
                if (row.entryId != playingEntry) item.assert(hasAnyDescendant(hasText((index + 1).toString())))
            }
        }
        assertQueueOrder()
        capture("phone-queue.png")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitForActivityWindow()
        compose.onNodeWithTag("playback-queue").assertDoesNotExist()
        try {
            shellForTest("wm density 160"); shellForTest("wm size 1600x1000")
            waitForConfigurationTag("player-tablet")
            capture("tablet-player-before-queue.png", resized = true)
            compose.onNodeWithContentDescription(uiString(R.string.play_queue)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("playback-queue").fetchSemanticsNodes().isNotEmpty() }
            // wm size and wm density recreate the activity separately. Wait for the new
            // SurfaceFlinger buffer as well as semantics before injecting coordinates.
            toggle.assertDoesNotExist()
            capture("tablet-queue-before-drag.png", resized = true)
            dragEntry(playingEntry, originalOrder[1])
            compose.waitUntil(10_000) { vm.state.value.queue.first().entryId == playingEntry }
            assertEquals(playingEntry, compose.runOnIdle { player.currentMediaItem!!.mediaId })
            assertQueueOrder()
            capture("tablet-queue.png", resized = true)
            compose.onNodeWithContentDescription(uiString(R.string.play_queue)).performClick()
        } catch (failure: Throwable) {
            runCatching { captureFailure("tablet-queue-failure.png") }
            throw failure
        } finally { resetToPhoneBaseline() }
        waitForConfigurationTag("player-phone")
        compose.runOnIdle { player.pause() }
    }

    @Test fun appearanceControlsDuringPlaybackDoNotRebuffer() = withPlayback("appearance") { session ->
        val vm = session.vm
        val player = session.player
        val buffers = AtomicInteger(0)
        val playbackEvents = ConcurrentLinkedQueue<String>()
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                playbackEvents += "state=$playbackState position=${player.currentPosition}/${player.duration} loading=${player.isLoading}"
                if (playbackState == Player.STATE_BUFFERING) buffers.incrementAndGet()
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                playbackEvents += "discontinuity=$reason ${oldPosition.positionMs}->${newPosition.positionMs}"
            }
        }
        compose.waitUntil(20_000) { vm.audioCache.bytes() >= session.audio.size }
        playBuffered(player)
        val underrunsBefore = compose.runOnIdle { player.addListener(listener); vm.playbackHealth.audioUnderruns.get() }
        try {
            stage("appearance controls begin")
            // Exercise actual controls during playback and inspect both appearance options.
            val appearanceBack = if (compose.onAllNodesWithContentDescription("返回封面").fetchSemanticsNodes().isNotEmpty()) "返回封面" else uiString(R.string.player_collapse)
            compose.onNodeWithContentDescription(appearanceBack).performClick()
            if (compose.onAllNodesWithContentDescription(uiString(R.string.settings_title)).fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithContentDescription(uiString(R.string.player_collapse)).fetchSemanticsNodes().isNotEmpty())
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription(uiString(R.string.settings_title)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
            compose.onNodeWithTag("setting-category-appearance").performClick()
            for (mode in listOf("dark", "light", "system")) {
                compose.onNodeWithTag("setting-theme-$mode").performScrollTo().performClick()
                compose.onNodeWithTag("setting-theme-$mode").assertIsSelected()
                if (mode != "system") {
                    compose.onNodeWithTag("appearance-$mode").assertExists()
                    capture("appearance-$mode.png")
                }
            }
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithTag("setting-category-storage").performClick()
            compose.onNodeWithTag("setting-audio-cache").performScrollTo().performClick()
            waitForDialogWindow("cache choice")
            compose.onNode(hasText("128 MB") and hasAnyAncestor(isDialog())).performClick()
            waitForActivityWindow()
            compose.waitUntil(10_000) { vm.settings.state.value.audioMb == 128 }
            capture("appearance-settings.png")
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithTag("settings-back").performClick()
            compose.onAllNodesWithText("接口测试歌曲").onLast().performClick()
            compose.onNodeWithTag("player-visual-stage").performTouchInput { click(androidx.compose.ui.geometry.Offset(4f, 4f)) }
            capture("player-phone-after-settings.png")
            for (iteration in 0..2) {
                compose.onNodeWithTag("player-visual-stage").performTouchInput { click(androidx.compose.ui.geometry.Offset(4f, 4f)) }
                compose.onNodeWithTag("player-visual-stage").performTouchInput { click(androidx.compose.ui.geometry.Offset(4f, 4f)) }
            }
            compose.waitUntil(10_000) { compose.runOnIdle { player.isPlaying && player.playbackState == Player.STATE_READY } }
            assertEquals("UI actions should not trigger audio rebuffering: ${playbackEvents.toList()}", 0, buffers.get())
            assertEquals("UI actions should not cause AudioTrack underruns", underrunsBefore, vm.playbackHealth.audioUnderruns.get())
        } finally {
            runCatching { onAndroidMainUntil(5_000) { player.removeListener(listener); player.pause() } }
        }
    }

    @Test fun cachedReplayWorksOfflineAndUnauthorizedClearsTheSession() = withPlayback("offline") { session ->
        val vm = session.vm
        val player = session.player
        compose.waitUntil(20_000) { vm.audioCache.bytes() >= session.audio.size }
        compose.waitUntil(10_000) { runBlocking { vm.repository.cachedCatalog(CatalogQuery()) } != null }
        stage("offline begin")
        val streamCount = session.streamRequests()
        session.offline.set(true)
        compose.runOnIdle { player.stop(); player.seekTo(0); player.prepare(); player.play() }
        compose.waitUntil(20_000) { compose.runOnIdle { player.playbackState == Player.STATE_READY && player.currentPosition > 250 } }
        assertEquals("Replaying cached audio must not require a stream request", streamCount, session.streamRequests())
        compose.runOnIdle { player.pause(); vm.back(); vm.load() }
        compose.waitUntil(30_000) { vm.state.value.offline && !vm.state.value.loading }
        assertTrue(vm.state.value.hasContent)
        assertEquals("接口测试专辑", vm.state.value.home?.albums?.single()?.title)
        session.offline.set(false); session.unauthorized.set(true)
        val requestsBeforeReload = session.requests.size
        compose.runOnIdle { vm.load() }
        // If this times out, the reload never reached the fixture server (see the request
        // count in the message): the app did not retry after the network came back.
        try { compose.waitUntil(20_000) { !vm.state.value.connected } }
        catch (failure: Throwable) {
            throw AssertionError("Still connected after reload; requests since reload=${session.requests.size - requestsBeforeReload} state=${vm.state.value}", failure)
        }
        assertNull(runBlocking { vm.repository.cachedCatalog(CatalogQuery()) })
        compose.waitUntil(10_000) { vm.audioCache.bytes() == 0L && runBlocking { vm.repository.database.queue().entries().isEmpty() } }
        stage("playback assertions complete")
    }

    private fun shellForTest(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { String(it.readBytes()) }
    }

    private fun changeSystemNightMode(mode: String) {
        stage("system night $mode")
        shellForTest("cmd uimode night $mode")
    }

    private fun rotate(orientation: Int) {
        stage("rotate $orientation")
        onAndroidMainUntil(15_000) { checkNotNull(resumedActivity()).requestedOrientation = orientation }
    }

    private fun waitForConfigurationTag(tag: String) {
        expectedWindow = when (tag) {
            "player-tablet" -> WindowSpec(1600, 1000, 160)
            "player-landscape" -> phoneWindow.copy(width = maxOf(phoneWindow.width, phoneWindow.height), height = minOf(phoneWindow.width, phoneWindow.height))
            "player-phone" -> phoneWindow
            "appearance-dark" -> expectedWindow.copy(night = Configuration.UI_MODE_NIGHT_YES)
            "appearance-light" -> expectedWindow.copy(night = Configuration.UI_MODE_NIGHT_NO)
            else -> error("Unknown configuration expectation $tag")
        }
        waitForAndroidWindow(tag)
        compose.onNodeWithTag(tag).assertIsDisplayed()
        stage("semantics ready $tag")
    }

    private fun waitForActivityWindow() {
        // The injected click schedules dialog dismissal on Compose's test clock.
        // Advance that clock without querying/synchronizing any possibly replaced root.
        compose.mainClock.advanceTimeByFrame()
        waitForAndroidWindow("activity")
    }

    private fun waitForDialogWindow(label: String) {
        compose.mainClock.advanceTimeByFrame()
        waitForAndroidWindow(label, dialog = true)
    }

    private fun waitForArtworkWindow() {
        // A Compose dialog can expose semantics before InputDispatcher gives its
        // Android window focus. Send Back only once that actual window is active.
        waitForDialogWindow("artwork")
        compose.onNodeWithTag("artwork-preview").assertIsDisplayed()
        compose.onNodeWithContentDescription(uiString(R.string.art_prev_download)).assertIsDisplayed()
    }


    private fun startPlayback(server: MockWebServer, playAll: Boolean): Session {
        phoneWindow = phoneBaseline
        expectedWindow = phoneWindow
        resetToPhoneBaseline()
        // Only the window matters here: the player screen does not exist until after login.
        waitForAndroidWindow("phone baseline")
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        activeVm = vm
        compose.runOnIdle {
            vm.settings.appearance("system"); vm.settings.orientation("sensor")
            if (vm.state.value.connected || vm.repository.session.endpoint != null) {
                vm.repository.session.invalidate(); vm.controller?.stop(); vm.controller?.clearMediaItems()
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.server_address)).fetchSemanticsNodes().isNotEmpty() }
        val requests = ConcurrentLinkedQueue<RecordedRequest>()
        val offline = AtomicBoolean(false)
        val unauthorized = AtomicBoolean(false)
        val rejectAudio = AtomicBoolean(false)
        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        val coverBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(20, 80, 210))
            val canvas = android.graphics.Canvas(this)
            val paint = android.graphics.Paint().apply { isAntiAlias = true; color = android.graphics.Color.rgb(245, 220, 160) }
            canvas.drawCircle(39f, 25f, 14f, paint)
            paint.color = android.graphics.Color.rgb(220, 95, 40)
            canvas.drawRect(0f, 46f, 64f, 64f, paint)
        }
        val cover = ByteArrayOutputStream().also { coverBitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        coverBitmap.recycle()
        val track = """{"id":"fixture-track","title":"接口测试歌曲","artists":["接口测试艺人"],"album":"接口测试专辑","duration_ms":12000,"has_cover":true,"loved":false,"format":"mp3","status":"available"}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                android.util.Log.i("NativeFixture", "${request.method} ${request.requestUrl!!.encodedPath}")
                val path = request.requestUrl!!.encodedPath
                if (offline.get()) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                if (unauthorized.get()) return MockResponse().setResponseCode(401)
                val authenticated = request.getHeader("Cookie")?.contains("wildstring_session=instrumentation") == true
                fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                if (path.endsWith("/auth/status")) return json("""{"configured":true,"authenticated":$authenticated}""")
                if (path.endsWith("/auth/login")) return json("""{"username":"admin"}""").setHeader("Set-Cookie", "wildstring_session=instrumentation; Path=/; Max-Age=3600; HttpOnly")
                if (!authenticated) return json("""{"detail":"authentication_required"}""").setResponseCode(401)
                if (path.endsWith("/auth/logout")) return MockResponse().setResponseCode(204).setHeader("Set-Cookie", "wildstring_session=; Max-Age=0; Path=/")
                if (path.endsWith("/fixture-track/playback")) return json("""{"mode":"original","reason":"lossy_passthrough","output":{"codec":"mp3"},"duration_ms":12000,"start_ms":0,"stream_url":"/api/v1/tracks/fixture-track/stream"}""")
                if (path.endsWith("/fixture-retry/playback")) return json("""{"mode":"original","reason":"lossy_passthrough","output":{"codec":"mp3"},"duration_ms":12000,"start_ms":0,"stream_url":"/api/v1/tracks/fixture-retry/stream"}""")
                if (path.endsWith("/stream")) {
                    if (rejectAudio.get()) return json("""{"detail":"audio_not_found"}""").setResponseCode(404)
                    return audioStreamFixture(request, audio, "audio/mpeg", "\"fixture-v1\"")
                }
                if (path.endsWith("/favorite")) return json("{}").setResponseCode(503)
                if (path.endsWith("/cover")) return MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(cover))
                if (path.endsWith("/lyrics")) return json("""{"kind":"synced","source":"sidecar_lrc","lines":[{"time_ms":0,"text":"来自测试接口的歌词"},{"time_ms":5000,"text":"下一行测试歌词"}]}""")
                if (path.endsWith("/listening")) return json("""{"accepted_ms":5000}""")
                if (path.endsWith("/recommendations/home")) return json("""{"albums":[{"id":"fixture-album","title":"接口测试专辑","artists":["接口测试艺人"],"track_count":1,"cover_track_id":null}],"books":[],"episodes":[]}""")
                if (path.endsWith("/recommendations/daily")) return json("""{"items":[]}""")
                if (path.endsWith("/albums")) return json("""{"items":[{"id":"fixture-album","title":"接口测试专辑","artists":["接口测试艺人"],"track_count":1,"cover_track_id":null}],"total":1,"limit":50,"offset":0}""")
                if (path.endsWith("/tracks")) return json("""{"items":[$track],"total":1,"limit":50,"offset":0}""")
                if (path.endsWith("/fixture-track")) return json(track)
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        stage("login begin")
        compose.onNodeWithText(uiString(R.string.server_address)).performTextReplacement(server.url("/").toString())
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("admin")
        compose.onNodeWithText(uiString(R.string.password), useUnmergedTree = true).assertExists()
        compose.onAllNodes(hasSetTextAction())[2].performTextInput("test-only-password")
        compose.activityRule.scenario.onActivity { activity ->
            WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        // Use the actual control action without racing IME/window movement during setup.
        compose.onNode(isToggleable()).apply {
            if (fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ToggleableState] != androidx.compose.ui.state.ToggleableState.On)
                performSemanticsAction(SemanticsActions.OnClick) { it() }
            assertIsOn()
        }
        compose.onNodeWithText(uiString(R.string.connect_sign_in)).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitUntil(30_000) { compose.onAllNodesWithText("接口测试专辑").fetchSemanticsNodes().isNotEmpty() }
        stage("login complete")
        compose.runOnIdle { vm.settings.appearance("system"); vm.settings.orientation("sensor") }
        compose.onNodeWithText("接口测试专辑").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithText("接口测试歌曲").fetchSemanticsNodes().isNotEmpty() }
        if (playAll) compose.onNodeWithTag("catalog-play-all").performClick()
        else compose.onNodeWithText("接口测试歌曲").performClick()
        compose.waitUntil(20_000) { requests.any { it.path?.startsWith("/api/v1/tracks/fixture-track/stream") == true } }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val future = compose.runOnIdle { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = future.get(15, TimeUnit.SECONDS)
        compose.waitUntil(20_000) { compose.runOnIdle { player.playbackState == Player.STATE_READY && player.currentPosition > 250 } }
        stage("audio ready")
        compose.runOnIdle { player.pause() }
        return Session(vm, requests, offline, unauthorized, rejectAudio, audio, player) {
            compose.runOnIdle { MediaController.releaseFuture(future) }
        }
    }
}
