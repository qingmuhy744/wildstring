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
import android.view.ViewTreeObserver
import androidx.compose.ui.test.*
import androidx.compose.ui.geometry.Offset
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

    private fun capture(name: String, resized: Boolean = false, style: String? = null, dark: Boolean? = null) {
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
            if (style != null) {
                compose.mainClock.advanceTimeBy(50)
                compose.waitForIdle()
            }
            val image = checkNotNull(automation.takeScreenshot())
            // SurfaceFlinger can still expose the old portrait buffer after layout has resized.
            val resizedFrame = !resized || (image.width == expectedWindow.width && image.height == expectedWindow.height &&
                android.graphics.Color.red(image.getPixel(image.width - 20, image.height / 2)) > 8)
            // Semantics can update before the emulator compositor presents the new visual.
            // Check a blank part of the cassette label / record surface in the real screenshot.
            val styleFrame = if (style == null) true else {
                val bounds = compose.onNodeWithTag("playback-visual-$style").fetchSemanticsNode().boundsInRoot
                val side = minOf(bounds.width, bounds.height)
                val x = (bounds.left + side * if (style == "cassette") .85f else .5f).toInt()
                val y = (bounds.top + side * if (style == "cassette") .44f else .18f).toInt()
                if (x !in 0 until image.width || y !in 0 until image.height) false else {
                    val pixel = image.getPixel(x, y)
                    val red = android.graphics.Color.red(pixel)
                    val green = android.graphics.Color.green(pixel)
                    val blue = android.graphics.Color.blue(pixel)
                    if (style == "cassette") kotlin.math.abs(red - 233) < 12 && kotlin.math.abs(green - 221) < 12 && kotlin.math.abs(blue - 196) < 12
                    else red in 15..65 && green in 20..75 && blue in 10..60
                }
            }
            // The cassette paper is light in both themes. Also check the surrounding deck.
            val frameReady = dark == null || android.graphics.Color.red(
                image.getPixel(image.width - 20, image.height / 2),
            ).let { if (dark) it in 9..110 else it >= 160 }
            val fresh = resizedFrame && styleFrame && frameReady
            if (fresh) {
                file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
                stage("capture complete $name")
                return
            }
            image.recycle()
            check(SystemClock.elapsedRealtime() < deadline) { "Display has not rendered a complete ${style ?: "resized"} frame" }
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
        val audio: ByteArray,
        val player: MediaController,
        val release: () -> Unit,
    ) {
        fun streamRequests() = requests.count { it.path?.contains("/stream") == true }
    }

    private var activeVm: MusicViewModel? = null

    private fun withPlayback(name: String, body: (Session) -> Unit) {
        stage("test begin $name")
        val previousNight = shellForTest("cmd uimode night").substringAfter("Night mode: ", "auto").trim().substringBefore('\n').let { if (it in listOf("yes", "no", "auto")) it else "auto" }
        try {
            MockWebServer().use { server ->
                val session = startPlayback(server)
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
            runCatching { onAndroidMain { resumedActivity()?.let { ViewModelProvider(it)[MusicViewModel::class.java] }?.let { vm -> vm.settings.playbackStyle("cover"); vm.settings.appearance("system"); vm.settings.orientation("auto"); vm.repository.session.invalidate(); vm.controller?.stop(); vm.controller?.clearMediaItems() } } }
            shellForTest("cmd uimode night $previousNight")
            activeVm = null
            stage("test cleanup complete $name")
        }
    }

    private fun checkPlayerActions() {
        val header = compose.onNodeWithTag("music-player-header").getBoundsInRoot()
        val collapse = compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).getBoundsInRoot()
        val output = compose.onNodeWithTag("player-cast-button").getBoundsInRoot()
        val sleep = compose.onNodeWithTag("music-sleep-timer").getBoundsInRoot()
        val more = compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).getBoundsInRoot()
        assertTrue(collapse.right <= output.left && output.right <= sleep.left && sleep.right <= more.left)
        assertTrue(collapse.left >= header.left && more.right <= header.right)
        compose.onNodeWithTag("music-sleep-timer").performClick()
        compose.onNodeWithText(uiString(R.string.sleep_cancel)).assertIsDisplayed()
        compose.onNodeWithText(uiString(R.string.close)).performClick()
    }

    /** Signs in, plays the fixture track, then pauses on the phone player (lyrics hidden). */
    @Test fun loginCookieStreamingAndFullscreenLyrics() = withPlayback("lyrics") { session ->
        val vm = session.vm
        val player = session.player
        checkPlayerActions()
        val progress = compose.onNodeWithContentDescription(uiString(R.string.playback_progress_label))
        progress.seekPlaybackTo(4500L)
        compose.waitUntil(10_000) { compose.runOnIdle { player.currentPosition == 4500L } }
        progress.assertPlaybackProgress(4500L, vm.state.value.duration)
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
        capture("classic-dark-phone.png")
        changeSystemNightMode("no")
        waitForConfigurationTag("appearance-light")
        compose.onNodeWithTag("player-phone").assertExists()
        assertTrue(kotlin.math.abs(compose.runOnIdle { player.currentPosition } - nightPosition) < 500)
        capture("classic-light-phone.png")
        assertNotNull(runBlocking { vm.repository.cachedCatalog(CatalogQuery()) })
        assertNotNull(runBlocking { vm.repository.cachedLyrics("fixture-track") })
        assertTrue(session.requests.filter { it.path?.contains("/stream") == true }.all { it.getHeader("Cookie")?.contains("wildstring_session=instrumentation") == true })
        assertTrue(session.requests.filter { it.path?.contains("/auth/login") == true }.all { it.getHeader("X-Wildstring-Client") == "android" })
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

    /** One display change for every tablet check: the record and tape styles, then lyrics. */
    @Test fun tabletLayoutKeepsStylesLyricsAndPosition() = withPlayback("tablet") { session ->
        val vm = session.vm
        val player = session.player
        val before = compose.runOnIdle { player.currentPosition }
        try {
            shellForTest("wm density 160"); shellForTest("wm size 1600x1000")
            waitForConfigurationTag("player-tablet")
            compose.onNodeWithTag("player-visual-stage-tablet").assertIsDisplayed()
            checkPlayerActions()
            capture("tablet-player.png", resized = true)
            for (style in listOf("vinyl", "cassette")) {
                compose.runOnIdle { vm.settings.playbackStyle(style) }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("playback-visual-$style").fetchSemanticsNodes().isNotEmpty() }
                compose.mainClock.advanceTimeBy(450)
                compose.waitForIdle()
                capture("player-$style-tablet.png", resized = true, style = style)
            }
            compose.runOnIdle { vm.settings.playbackStyle("cover") }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("playback-visual-cover").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(15_000) { compose.onAllNodesWithText("来自测试接口的歌词").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("来自测试接口的歌词").assertIsDisplayed()
            assertTrue(kotlin.math.abs(compose.runOnIdle { player.currentPosition } - before) < 500)
            capture("tablet-lyrics.png", resized = true)

            // A landscape window shows the cassette deck itself, not the wide two-column layout.
            compose.runOnIdle { vm.settings.playbackStyle("cassette") }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("cassette-deck").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { vm.settings.appearance("light") }
            capture("cassette-tablet-landscape-light.png", resized = true, style = "cassette", dark = false)
            compose.runOnIdle { vm.settings.appearance("dark") }
            capture("cassette-tablet-landscape-dark.png", resized = true, style = "cassette", dark = true)

            // Portrait keeps the cassette on top with a lyric frame below it.
            shellForTest("wm size 1000x1600")
            expectedWindow = WindowSpec(1000, 1600, 160)
            waitForAndroidWindow("portrait tablet")
            compose.onNodeWithTag("player-tablet").assertIsDisplayed()
            compose.onNodeWithTag("cassette-deck").assertDoesNotExist()
            capture("cassette-tablet-portrait-dark.png", resized = true, style = "cassette", dark = true)
            compose.runOnIdle { vm.settings.appearance("light") }
            capture("cassette-tablet-portrait-light.png", resized = true, style = "cassette", dark = false)
            compose.runOnIdle { vm.settings.appearance("system"); vm.settings.playbackStyle("cover") }
        } finally { resetToPhoneBaseline() }
        waitForConfigurationTag("player-phone")
    }

    /** Styles share the same Media3 entry and fully cached audio while paused. */
    @Test fun playbackStylesKeepTheSameAudioAndArtworkPreview() = withPlayback("styles") { session ->
        val vm = session.vm
        val player = session.player
        compose.waitUntil(20_000) { vm.audioCache.bytes() >= session.audio.size }
        compose.runOnIdle { vm.settings.appearance("system") }
        val styleEntry = compose.runOnIdle { player.currentMediaItem!!.mediaId }
        val stylePosition = compose.runOnIdle { player.currentPosition }
        val styleStreams = session.streamRequests()
        for ((key, labelResource) in listOf("vinyl" to R.string.style_vinyl, "cassette" to R.string.style_cassette, "cover" to R.string.style_cover)) {
            val label = compose.activity.getString(labelResource)
            stage("style begin $key")
            val playerBack = if (compose.onAllNodesWithContentDescription("返回封面").fetchSemanticsNodes().isNotEmpty()) "返回封面" else uiString(R.string.player_collapse)
            compose.onNodeWithContentDescription(playerBack).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(uiString(R.string.settings_title)).fetchSemanticsNodes().isNotEmpty() || compose.onAllNodesWithTag("mini-player-open").fetchSemanticsNodes().isNotEmpty() || compose.onAllNodesWithTag("player-phone").fetchSemanticsNodes().isNotEmpty() }
            if (compose.onAllNodesWithContentDescription(uiString(R.string.settings_title)).fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithTag("mini-player-open").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("mini-player-open").performClick()
            } else if (compose.onAllNodesWithContentDescription(uiString(R.string.settings_title)).fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithTag("player-visual-stage").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("player-visual-stage").performTouchInput { swipeDown(startY = 120f, endY = 680f, durationMillis = 500) }
            }
            compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription(uiString(R.string.settings_title)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
            compose.onNodeWithTag("setting-category-appearance").performClick()
            compose.onNodeWithTag("setting-playback-style").performScrollTo().performClick()
            waitForDialogWindow("style choice $key")
            compose.onNode(hasText(label) and hasAnyAncestor(isDialog()), useUnmergedTree = true).performClick()
            waitForActivityWindow()
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithTag("mini-player-open").performClick()
            compose.mainClock.advanceTimeBy(250)
            compose.waitForIdle()
            // The platform dialog exits on Android's clock, independently of Compose's clock.
            compose.waitUntil(10_000) {
                runCatching { compose.onNodeWithTag("playback-visual-$key").assertIsDisplayed() }.isSuccess
            }
            compose.onNodeWithTag("playback-visual-$key").assertIsDisplayed()
            compose.onNodeWithContentDescription(uiString(R.string.settings_playback_style)).assertDoesNotExist()
            assertEquals(key, vm.settings.state.value.playbackStyle)
            assertEquals(styleEntry, compose.runOnIdle { player.currentMediaItem!!.mediaId })
            assertFalse(compose.runOnIdle { player.playWhenReady })
            assertTrue(kotlin.math.abs(compose.runOnIdle { player.currentPosition } - stylePosition) < 250)
            compose.onNodeWithTag("playback-visual-$key").performTouchInput { longClick() }
            waitForArtworkWindow()
            if (key == "vinyl") capture("player-artwork-preview.png")
            if (key == "cassette") InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            else compose.onNodeWithContentDescription(uiString(R.string.art_prev_close)).performClick()
            waitForActivityWindow()
            compose.onNodeWithTag("artwork-preview").assertDoesNotExist()
            compose.onNodeWithTag("playback-visual-$key").assertIsDisplayed()
            assertEquals(styleEntry, compose.runOnIdle { player.currentMediaItem!!.mediaId })
            assertFalse(compose.runOnIdle { player.playWhenReady })
            assertTrue(kotlin.math.abs(compose.runOnIdle { player.currentPosition } - stylePosition) < 250)
            if (key != "cover") {
                capture("player-$key-phone.png", style = key)
            }
            if (key == "vinyl") {
                changeSystemNightMode("yes")
                waitForConfigurationTag("appearance-dark")
                compose.onNodeWithTag("playback-visual-vinyl").assertIsDisplayed()
                capture("player-vinyl-dark-phone.png", style = key)
                changeSystemNightMode("no")
                waitForConfigurationTag("appearance-light")
            }
            stage("style complete $key")
        }
        assertEquals("Changing style must not reopen audio", styleStreams, session.streamRequests())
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
        compose.onNodeWithContentDescription(uiString(R.string.play_queue)).performClick()
        try { compose.waitUntil(10_000) { compose.onAllNodesWithTag("playback-queue").fetchSemanticsNodes().isNotEmpty() } }
        catch (failure: Throwable) {
            runCatching { captureFailure("phone-queue-failure.png") }
            throw failure
        }
        waitForActivityWindow()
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
            compose.onNodeWithTag("setting-day-night").performScrollTo().performClick()
            waitForDialogWindow("dark choice")
            compose.onNode(hasText(compose.activity.getString(R.string.appearance_dark)) and hasAnyAncestor(isDialog())).performClick()
            waitForActivityWindow()
            compose.onNodeWithTag("appearance-dark").assertExists()
            compose.onNodeWithTag("setting-day-night").performScrollTo().performClick()
            waitForDialogWindow("light choice")
            compose.onNode(hasText(compose.activity.getString(R.string.appearance_light)) and hasAnyAncestor(isDialog())).performClick()
            waitForActivityWindow()
            compose.onNodeWithTag("appearance-light").assertExists()
            compose.onNodeWithTag("setting-day-night").performScrollTo().performClick()
            waitForDialogWindow("system choice")
            compose.onNode(hasText(compose.activity.getString(R.string.appearance_system)) and hasAnyAncestor(isDialog())).performClick()
            waitForActivityWindow()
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
        assertEquals("接口测试专辑", vm.state.value.albums.single().title)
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


    private fun startPlayback(server: MockWebServer): Session {
        phoneWindow = phoneBaseline
        expectedWindow = phoneWindow
        resetToPhoneBaseline()
        // Only the window matters here: the player screen does not exist until after login.
        waitForAndroidWindow("phone baseline")
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        activeVm = vm
        compose.runOnIdle {
            vm.settings.playbackStyle("cover"); vm.settings.appearance("system"); vm.settings.orientation("sensor")
            if (vm.state.value.connected || vm.repository.session.endpoint != null) {
                vm.repository.session.invalidate(); vm.controller?.stop(); vm.controller?.clearMediaItems()
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.server_address)).fetchSemanticsNodes().isNotEmpty() }
        val requests = ConcurrentLinkedQueue<RecordedRequest>()
        val offline = AtomicBoolean(false)
        val unauthorized = AtomicBoolean(false)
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
                if (path.endsWith("/stream")) {
                    return audioStreamFixture(request, audio, "audio/mpeg", "\"fixture-v1\"")
                }
                if (path.endsWith("/favorite")) return json("{}").setResponseCode(503)
                if (path.endsWith("/cover")) return MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(cover))
                if (path.endsWith("/lyrics")) return json("""{"kind":"synced","source":"sidecar_lrc","lines":[{"time_ms":0,"text":"来自测试接口的歌词"},{"time_ms":5000,"text":"下一行测试歌词"}]}""")
                if (path.endsWith("/listening")) return json("""{"accepted_ms":5000}""")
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
        compose.runOnIdle { vm.settings.playbackStyle("cover"); vm.settings.appearance("system"); vm.settings.orientation("sensor") }
        compose.onNodeWithText("接口测试专辑").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithText("接口测试歌曲").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("接口测试歌曲").performClick()
        compose.waitUntil(20_000) { requests.any { it.path?.startsWith("/api/v1/tracks/fixture-track/stream") == true } }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val future = compose.runOnIdle { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = future.get(15, TimeUnit.SECONDS)
        compose.waitUntil(20_000) { compose.runOnIdle { player.playbackState == Player.STATE_READY && player.currentPosition > 250 } }
        stage("audio ready")
        compose.runOnIdle { player.pause() }
        return Session(vm, requests, offline, unauthorized, audio, player) {
            compose.runOnIdle { MediaController.releaseFuture(future) }
        }
    }
}
