package com.wildstring.app

import android.content.ComponentName
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.MusicViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.wildstring.app.playback.PlaybackService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Fixtures belong to the test APK. This exercises the real app navigation and screen restoration. */
class NativeNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).use { it.readBytes() }
    }
    private fun phoneWindow() { shell("wm size 1080x1920"); shell("wm density 420") }
    @Before fun prepareWindow() { phoneWindow() }
    private fun capture(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 5_000)
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        directory.mkdirs()
        // Allow SurfaceFlinger to present the frame after Compose has completed its layout.
        android.os.SystemClock.sleep(500)
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(directory, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }
    @Test fun discoveryAdaptsAndOpensTrackMetadata() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        val user = """{"id":"discovery-user","username":"ui-test","profile":"user","enabled":true,"version":1}"""
        val track = """{"id":"discovery-track","title":"布局测试歌曲","artists":["测试艺人","合作艺人"],"album":"布局测试专辑","album_id":"album-1","duration_ms":12000,"has_cover":false,"format":"mp3","status":"available"}"""
        val albums = (1..20).joinToString(",") { """{"id":"album-$it","title":"布局测试专辑 $it","artists":["测试艺人"],"track_count":1}""" }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    fun json(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
                    val authenticated = request.getHeader("Cookie")?.contains("wildstring_session=discovery") == true
                    if (path.endsWith("/auth/status")) return json("""{"configured":true,"authenticated":$authenticated,"user":${if (authenticated) user else "null"}}""")
                    if (path.endsWith("/auth/login")) return json(user).setHeader("Set-Cookie", "wildstring_session=discovery; Path=/; Max-Age=3600; HttpOnly")
                    if (!authenticated) return MockResponse().setResponseCode(401)
                    return when {
                        path.endsWith("/auth/logout") -> MockResponse().setResponseCode(204)
                        path.endsWith("/stream") -> audioStreamFixture(request, audio, "audio/mpeg", "\"discovery-v1\"")
                        path.endsWith("/recommendations/home") -> json("""{"albums":[$albums]}""")
                        path.endsWith("/recommendations/daily") -> json("""{"items":[{"track":$track,"reason":"从本地曲库中选取","source_ids":["discovery"]}]}""")
                        path.endsWith("/albums") -> json("""{"items":[$albums],"total":20,"limit":50,"offset":0}""")
                        path.endsWith("/artists") -> json("""{"items":[{"id":"artist-1","name":"测试艺人","track_count":1},{"id":"artist-2","name":"合作艺人","track_count":1}],"total":2,"limit":50,"offset":0}""")
                        path.endsWith("/tracks") -> json("""{"items":[$track],"total":1,"limit":50,"offset":0}""")
                        path.endsWith("/discovery-track") -> json(track)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            try {
                compose.runOnIdle { vm.settings.appearance("light") }
                compose.onAllNodes(hasSetTextAction())[0].performTextReplacement(server.url("/").toString())
                compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("ui-test")
                compose.onAllNodes(hasSetTextAction())[2].performTextReplacement("test-password-original")
                compose.activityRule.scenario.onActivity { activity -> WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime()) }
                compose.onNode(isToggleable()).performScrollTo().apply {
                    if (fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ToggleableState] != androidx.compose.ui.state.ToggleableState.On) performClick()
                }
                compose.onNodeWithText(uiString(R.string.connect_sign_in)).performScrollTo().performClick()
                compose.waitUntil(15_000) { vm.state.value.home?.albums?.size == 20 && vm.daily.value.batch?.items?.size == 1 && !vm.state.value.loading }
                shell("wm density 160")
                for ((name, size) in listOf("phone" to "390x844", "tablet-portrait" to "800x1200", "tablet-landscape" to "1200x800")) {
                    shell("wm size $size")
                    val width = size.substringBefore('x').toInt()
                    compose.waitUntil(15_000) { compose.onNodeWithTag("catalog-refresh-area").fetchSemanticsNode().size.width.let { if (name == "phone") it == width else it < width && it > 600 } }
                    val left = compose.onNodeWithTag("discovery-page").getBoundsInRoot().left.value + 20f
                    for (tag in listOf("catalog-search", "home-open-daily", "home-daily-discovery-track", "home-album-album-1")) {
                        assertEquals("$name $tag", left, compose.onNodeWithTag(tag).getBoundsInRoot().left.value, 1f)
                    }
                    for (theme in listOf("light", "dark")) {
                        compose.runOnIdle { vm.settings.appearance(theme) }
                        compose.onNodeWithTag("discovery-page").performScrollToIndex(0)
                        capture("discovery-$name-$theme.png")
                        if (name == "phone") {
                            compose.onNodeWithTag("nav-library").performClick()
                            val open = compose.onNodeWithTag("music-open-search")
                            open.assertIsDisplayed().assertContentDescriptionEquals(uiString(R.string.search_music))
                            capture("music-$theme.png")
                            open.performClick()
                            compose.onNodeWithTag("catalog-search").assertIsDisplayed().assertIsFocused()
                            capture("search-$theme.png")
                            compose.onNodeWithTag("catalog-search").performImeAction()
                        }
                    }
                }
                compose.runOnIdle { vm.settings.appearance("light") }
                val search = compose.onNodeWithTag("catalog-search")
                search.performClick().performTextInput("测试")
                compose.waitUntil(15_000) { vm.state.value.kind == "tracks" && vm.state.value.query == "测试" && !vm.state.value.loading }
                search.assertIsFocused().assertTextContains("测试")
                compose.onNodeWithContentDescription(uiString(R.string.clear_search)).performClick()
                compose.waitUntil(15_000) { vm.state.value.kind == "discover" && !vm.state.value.loading }
                search.performImeAction()
                compose.waitUntil(15_000) { compose.runOnIdle { ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false } }
                val carousel = compose.onNodeWithTag("discovery-albums")
                carousel.performScrollToIndex(0)
                compose.onNodeWithText("布局测试专辑 1", substring = false).assertIsDisplayed()
                carousel.performTouchInput { swipeLeft() }
                compose.onNodeWithText("布局测试专辑 1", substring = false).assertIsNotDisplayed()
                carousel.performScrollToIndex(19)
                compose.onNodeWithText("布局测试专辑 20").assertIsDisplayed()
                // Wide metadata links now live in Songs and the listening history.
                for (kind in listOf("tracks", "recent")) {
                    if (kind == "tracks") {
                        compose.onNodeWithTag("nav-library").performClick()
                        compose.onNodeWithTag("catalog-tracks").performClick()
                        compose.onNodeWithTag("catalog-sort").performClick()
                        compose.onNodeWithText(uiString(R.string.sort_added)).performClick()
                    } else {
                        compose.onNodeWithTag("nav-profile").performClick()
                        compose.onNodeWithText(uiString(R.string.recently_played)).performClick()
                    }
                    compose.waitUntil(15_000) { vm.state.value.kind == kind && !vm.state.value.loading }
                    compose.onNodeWithTag("track-artist-0", useUnmergedTree = true).performClick()
                    compose.onNodeWithTag("track-artist-choice-0-1").performClick()
                    compose.waitUntil(15_000) { vm.state.value.collection == "artists" && vm.state.value.collectionId == "artist-2" && !vm.state.value.loading }
                    compose.runOnIdle { vm.back() }
                    compose.waitUntil(15_000) { vm.state.value.kind == kind && !vm.state.value.loading }
                    compose.onNodeWithTag("track-album-0", useUnmergedTree = true).performClick()
                    compose.waitUntil(15_000) { vm.state.value.collection == "albums" && vm.state.value.collectionId == "album-1" && !vm.state.value.loading }
                    compose.runOnIdle { vm.back() }
                    compose.waitUntil(15_000) { vm.state.value.kind == kind && !vm.state.value.loading }
                }
                compose.onNodeWithTag("nav-search").performClick()
                val dailyRow = compose.onNodeWithTag("home-daily-discovery-track")
                compose.waitUntil(15_000) { dailyRow.isDisplayed() }
                assertEquals(uiString(R.string.play_named, "布局测试歌曲"),
                    dailyRow.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].label)
                dailyRow.performTouchInput { click() }
                compose.waitUntil(15_000) { vm.state.value.current?.id == "discovery-track" && vm.state.value.playing }
            } finally {
                phoneWindow()
                compose.runOnIdle { vm.settings.appearance("system"); vm.logout() }
                compose.waitUntil(10_000) { !vm.state.value.connected }
            }
        }
    }
    @Test fun nativeDestinationsPreserveCatalogAndAdaptToTablet() {
        val connectionRequests = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val requests = AtomicInteger()
        val streamRequests = AtomicInteger()
        val history = AtomicBoolean(true)
        val slowRefresh = AtomicBoolean(false)
        val refreshGate = CountDownLatch(1)
        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        compose.runOnIdle { vm.settings.appearance("light"); vm.settings.quality(0) }
        val cover = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).let { bitmap ->
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.rgb(37, 72, 60))
            val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(218, 177, 130); isAntiAlias = true }
            canvas.drawCircle(64f, 32f, 22f, paint)
            paint.color = android.graphics.Color.rgb(160, 70, 45)
            canvas.drawRect(0f, 68f, 96f, 96f, paint)
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
        }
        val user = """{"id":"navigation-user","username":"ui-test","profile":"user","enabled":true,"version":1}"""
        val track = """{"id":"navigation-track","title":"布局测试歌曲","artists":["测试艺人"],"duration_ms":12000,"has_cover":true,"loved":false,"format":"mp3","status":"available"}"""
        val albums = (1..20).joinToString(",") { """{"id":"album-$it","title":"布局测试专辑 ${it.toString().padStart(2, '0')}","artists":["测试艺人"],"track_count":1,"cover_track_id":"cover-$it"}""" }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    val path = url.encodedPath
                    connectionRequests += path
                    fun json(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
                    val authenticated = request.getHeader("Cookie")?.contains("wildstring_session=navigation") == true
                    if (path.endsWith("/auth/status")) return json("""{"configured":true,"authenticated":$authenticated,"user":${if (authenticated) user else "null"}}""")
                    if (path.endsWith("/auth/login")) return json(user).setHeader("Set-Cookie", "wildstring_session=navigation; Path=/; Max-Age=3600; HttpOnly")
                    if (!authenticated) return MockResponse().setResponseCode(401)
                    if (path.endsWith("/auth/logout")) return MockResponse().setResponseCode(204)
                    if (path.endsWith("/cover")) return MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(cover))
                    if (path.endsWith("/stream")) {
                        streamRequests.incrementAndGet()
                        return audioStreamFixture(request, audio, "audio/mpeg", "\"navigation-v1\"")
                    }
                    if (path.endsWith("/navigation-track")) return json(track)
                    if (path.endsWith("/lyrics")) return json("""{"kind":"none","lines":[]}""")
                    if (path.endsWith("/listening")) return json("""{"accepted_ms":1000}""")
                    if (path.endsWith("/lastfm")) return json("""{"configured":false,"connected":false,"scrobble":false,"now_playing":false,"version":0}""")
                    // Lifecycle inbox/continuity probes are independent of catalog restoration.
                    if (listOf("/albums", "/artists", "/playlists", "/tracks", "/browse-index").any(path::endsWith)) requests.incrementAndGet()
                    return when {
                        path.endsWith("/recommendations/home") -> {
                            if (slowRefresh.get() && !refreshGate.await(15, TimeUnit.SECONDS)) MockResponse().setResponseCode(504)
                            else json("""{"albums":[$albums]}""")
                        }
                        path.endsWith("/recommendations/daily") -> json("""{"items":[{"track":$track,"reason":"从本地曲库中选取","source_ids":["discovery"]}]}""")
                        path.endsWith("/albums") -> json("""{"items":[$albums],"total":20,"limit":50,"offset":0}""")
                        path.endsWith("/artists") -> json("""{"items":[{"id":"artist","name":"测试艺人","track_count":1}],"total":1,"limit":50,"offset":0}""")
                        path.endsWith("/agent/access") -> json("""{"enabled":true}""")
                        path.endsWith("/agent/connections") -> json("""{"items":[{"id":"local","name":"合成连接","model":"example","enabled":true}]}""")
                        path.endsWith("/missing-tracks") || path.startsWith("/api/v1/agent/") ->
                            json("""{"items":[],"total":0,"unread_count":0}""")
                        path.endsWith("/playlists") -> json("""{"items":[{"id":"playlist","name":"布局测试歌单","kind":"manual","track_count":1}],"total":1,"limit":50,"offset":0}""")
                        path.endsWith("/tracks") -> if (url.queryParameter("played_only") == "true" && !history.get()) json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                            else json("""{"items":[$track],"total":1,"limit":50,"offset":0}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val address = server.url("/").newBuilder().host("127.0.0.1").build().toString()
            var pauseObserver: MediaController? = null
            try {
                compose.onAllNodes(hasSetTextAction())[0].performTextReplacement(address)
                compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("ui-test")
                compose.onAllNodes(hasSetTextAction())[2].performTextReplacement("test-password-original")
                compose.activityRule.scenario.onActivity { activity -> WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime()) }
                compose.onNode(isToggleable()).performScrollTo().apply {
                    if (fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ToggleableState] != androidx.compose.ui.state.ToggleableState.On) performClick()
                }
                compose.onNodeWithText(uiString(R.string.connect_sign_in)).performScrollTo().performClick()
                try {
                    compose.waitUntil(15_000) { vm.state.value.home?.albums?.size == 20 && !vm.state.value.loading }
                } catch (error: Throwable) {
                    throw AssertionError("Initial connection failed: ${vm.state.value.error}; connecting=${vm.state.value.connecting}; requests=${connectionRequests.toList()}", error)
                }
                compose.onNodeWithTag("bottom-navigation").assertIsDisplayed()
                compose.onNodeWithTag("nav-search").assertIsSelected()
                compose.onNodeWithTag("discovery-albums").assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.recently_played)).assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.recently_added_tracks)).assertDoesNotExist()
                compose.onNodeWithTag("music-shortcuts").assertDoesNotExist()
                capture("reference-phone-discovery.png")
                compose.onNodeWithTag("catalog-global-more").assertDoesNotExist()
                compose.onNodeWithTag("open-notifications").assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).assertIsDisplayed()
                compose.onNodeWithText("刷新曲库").assertDoesNotExist()
                capture("discovery-actions.png")
                val beforePull = connectionRequests.count { it == "/api/v1/recommendations/home" }
                slowRefresh.set(true)
                // A pull starting on a playable daily pick should still refresh the feed.
                compose.onNodeWithTag("home-daily-navigation-track").performTouchInput { swipeDown(startY = 20f, endY = 650f, durationMillis = 600) }
                compose.waitUntil(10_000) { connectionRequests.count { it == "/api/v1/recommendations/home" } > beforePull }
                compose.onNodeWithTag("wildstring-refresh").assertIsDisplayed()
                capture("discovery-pull-refresh.png")
                refreshGate.countDown()
                compose.waitUntil(10_000) { !vm.state.value.loading }
                slowRefresh.set(false)
                val beforeAccessibleRefresh = connectionRequests.count { it == "/api/v1/recommendations/home" }
                val accessibleActions = compose.onNodeWithTag("catalog-refresh-area").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.CustomActions]
                compose.runOnIdle { assertTrue(accessibleActions.single { it.label == uiString(R.string.refresh_page) }.action()) }
                compose.waitUntil(10_000) { connectionRequests.count { it == "/api/v1/recommendations/home" } > beforeAccessibleRefresh && !vm.state.value.loading }
                compose.onNodeWithTag("nav-library").performClick()
                compose.waitUntil(15_000) { vm.state.value.kind == "albums" && !vm.state.value.loading }
                compose.onNodeWithTag("nav-library").assertIsSelected()
                val tabBounds = listOf("albums", "artists", "tracks", "playlists").map { compose.onNodeWithTag("catalog-$it").fetchSemanticsNode().boundsInRoot }
                assertTrue("Native tabs must not overlap", tabBounds.zipWithNext().all { (a, b) -> a.right <= b.left + 1f })
                capture("native-phone-library.png")
                compose.onNodeWithTag("album-grid").performScrollToIndex(16)
                compose.onNodeWithText("布局测试专辑 17").assertIsDisplayed()
                compose.onNodeWithText("布局测试专辑 17").performClick()
                compose.waitUntil(15_000) { vm.state.value.collection == "albums" && !vm.state.value.loading }
                val musicTab = compose.onNodeWithTag("nav-library")
                musicTab.performClick()
                compose.waitUntil(15_000) { !vm.state.value.canGoBack && !vm.state.value.loading }
                compose.onNodeWithText("布局测试专辑 17").assertIsDisplayed()
                repeat(3) { musicTab.performClick() }
                compose.onNodeWithText("布局测试专辑 01").assertIsDisplayed()
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    compose.waitUntil(5_000) { compose.onAllNodesWithTag("appearance-$theme").fetchSemanticsNodes().isNotEmpty() }
                    capture("native-phone-library-reselected-$theme.png")
                }
                compose.runOnIdle { vm.settings.appearance("light") }

                compose.onNodeWithTag("album-grid").performScrollToIndex(16)
                compose.onNodeWithText("布局测试专辑 17").performClick()
                compose.waitUntil(15_000) { vm.state.value.collection == "albums" && !vm.state.value.loading }
                compose.onNodeWithTag("nav-search").performClick()
                compose.onAllNodesWithText(uiString(R.string.view_all)).onFirst().performClick()
                compose.waitUntil(15_000) { vm.state.value.kind == "albums" && !vm.state.value.loading }
                assertNull("Recent additions must not reopen the saved album detail", vm.state.value.collection)
                assertEquals("added_at", vm.state.value.sort)
                assertEquals("desc", vm.state.value.order)
                assertTrue("Recent additions retain the route back to discovery", vm.state.value.canGoBack)
                // This is a new query, with its own viewport. Establish its
                // scrolled position before checking settings preserve it.
                compose.onNodeWithTag("album-grid").performScrollToIndex(16)
                compose.onNodeWithText("布局测试专辑 17").assertIsDisplayed()
                val count = requests.get()
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
                compose.onNodeWithTag("settings-page").assertIsDisplayed()
                compose.onNodeWithTag("bottom-navigation").assertDoesNotExist()
                capture("native-phone-settings.png")
                compose.onNodeWithTag("settings-back").performClick()
                compose.onNodeWithText("布局测试专辑 17").assertIsDisplayed()
                assertEquals(count, requests.get())
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
                // Configuration changes retain the destination, and tablets constrain the settings column.
                shell("wm density 160"); shell("wm size 1600x1000")
                compose.waitUntil(15_000) { compose.onNodeWithTag("settings-page").fetchSemanticsNode().size.width > 1200 }
                capture("native-tablet-settings.png")
                assertTrue(compose.onNodeWithTag("settings-scroll").fetchSemanticsNode().size.width <= 720)
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithTag("navigation-rail").assertIsDisplayed()
                assertEquals("Opening and closing settings must not reload the catalog", count, requests.get())
                capture("native-tablet-library.png")
                compose.onNodeWithTag("nav-search").performClick()
                compose.waitUntil(15_000) { vm.state.value.kind == "discover" && !vm.state.value.loading }
                assertEquals(0, vm.navigation.depth)
                compose.onNodeWithTag("nav-search").performClick()
                compose.onNodeWithTag("discovery-albums").assertIsDisplayed()
                capture("native-tablet-discovery-reselected-light.png")
                compose.runOnIdle { vm.settings.appearance("dark") }
                capture("native-tablet-discovery-reselected-dark.png")
                compose.runOnIdle { vm.settings.appearance("light") }
                compose.onAllNodesWithText(uiString(R.string.view_all)).onFirst().performClick()
                compose.waitUntil(15_000) { vm.state.value.kind == "albums" && !vm.state.value.loading }
                phoneWindow()
                compose.waitUntil(15_000) { compose.onAllNodesWithTag("bottom-navigation").fetchSemanticsNodes().isNotEmpty() }
                capture("native-phone-library-restored.png")
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
                compose.onNodeWithTag("setting-category-storage").performScrollTo().assertIsDisplayed()
                capture("native-phone-settings-after-tablet.png")
                compose.onNodeWithTag("settings-back").performClick()
                compose.onNodeWithTag("album-grid").performScrollToIndex(16)
                val previous = vm.state.value.contentKey
                compose.onNodeWithTag("nav-profile").performClick()
                compose.onNodeWithTag("nav-profile").assertDoesNotExist()
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                compose.waitUntil(15_000) { vm.state.value.contentKey == previous && !vm.state.value.loading }
                compose.onNodeWithText("布局测试专辑 17").assertIsDisplayed()
                compose.onNodeWithTag("nav-search").performClick()
                compose.onNodeWithTag("catalog-search").performTextInput("测试")
                compose.onNodeWithContentDescription(uiString(R.string.clear_search)).performClick()
                compose.onNodeWithTag("catalog-search").assert(hasText("", substring = false))
                assertEquals("", vm.state.value.query)
                compose.onNodeWithTag("catalog-search").performImeAction()
                // Hiding the IME moves the bottom bar. Do not inject a tap using its old bounds.
                compose.waitUntil(15_000) { compose.runOnIdle {
                    ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
                } }
                InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 5_000)
                compose.onNodeWithTag("nav-profile").performClick()
                compose.onNodeWithTag("nav-profile").assertDoesNotExist()
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).assertIsDisplayed()
                compose.onNodeWithTag("open-notifications").assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).assertIsDisplayed()
                compose.onNodeWithTag("personal-shortcuts").assertIsDisplayed()
                compose.onNodeWithText("布局测试歌单").assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.login_devices)).assertDoesNotExist()
                capture("native-phone-profile.png")
                compose.onNodeWithTag("nav-assistant").performClick()
                compose.onNodeWithTag("assistant-back").performClick()
                compose.onNodeWithTag("personal-shortcuts").assertIsDisplayed()
                compose.onNodeWithTag("open-notifications").performClick()
                compose.onNodeWithTag("agent-notifications").assertIsDisplayed()
                androidx.test.espresso.Espresso.pressBack()
                compose.onNodeWithTag("personal-shortcuts").assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
                compose.onNodeWithTag("settings-back").performClick()
                compose.onNodeWithTag("personal-shortcuts").assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.recently_played)).performClick()
                compose.waitUntil(15_000) { vm.state.value.kind == "recent" && !vm.state.value.loading }
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                compose.waitUntil(15_000) { vm.state.value.kind == "profile" }
                compose.onNodeWithTag("nav-library").performClick()
                compose.waitUntil(15_000) { vm.state.value.collection == "albums" && !vm.state.value.loading }
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                compose.waitUntil(15_000) { vm.state.value.kind == "albums" && vm.state.value.collection == null && !vm.state.value.loading }
                // Recent additions also update the album sort preference, so
                // returning to the album root creates a new sorted viewport.
                compose.onNodeWithTag("album-grid").performScrollToIndex(16)
                compose.onNodeWithText("布局测试专辑 17").assertIsDisplayed()
                compose.onNodeWithTag("catalog-tracks").performClick()
                compose.waitUntil(15_000) { vm.state.value.tracks.isNotEmpty() }
                compose.onNodeWithText("布局测试歌曲").assertIsDisplayed()
                compose.onNodeWithTag("catalog-artists").performClick()
                compose.waitUntil(15_000) { vm.state.value.artists.isNotEmpty() }
                compose.onNodeWithText("测试艺人").assertIsDisplayed()
                compose.onNodeWithTag("catalog-playlists").performClick()
                compose.waitUntil(15_000) { vm.state.value.playlists.isNotEmpty() }
                compose.onNodeWithText("布局测试歌单").assertIsDisplayed()
                // System back from a secondary root returns to the start destination.
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                // The floating capsule works in the catalog and settings without resetting audio.
                compose.waitUntil(15_000) { vm.state.value.kind == "discover" && !vm.state.value.loading }
                compose.onNodeWithTag("home-daily-navigation-track").performClick()
                compose.waitUntil(15_000) { compose.runOnIdle { vm.controller!!.playbackState == Player.STATE_READY && vm.controller!!.currentPosition > 250 } }
                compose.waitUntil(15_000) { vm.audioCache.bytes() >= audio.size }
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val observerFuture = compose.runOnIdle {
                    MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
                }
                val observer = try { observerFuture.get(15, TimeUnit.SECONDS) } catch (failure: Throwable) {
                    MediaController.releaseFuture(observerFuture); throw failure
                }
                pauseObserver = observer
                compose.waitUntil(15_000) { compose.runOnIdle { observer.playWhenReady } }
                compose.runOnIdle { vm.controller!!.pause() }
                // Media3 1.9.3 estimates controller positions and can correct them after pause
                // in later PlayerInfo/loading or periodic updates (default interval: 3 seconds).
                // Establish a settled baseline, then keep the exact position assertion below.
                var lastPausedPositions: Pair<Long, Long>? = null
                var unchangedSince = android.os.SystemClock.elapsedRealtime()
                compose.waitUntil(25_000) {
                    val positions = compose.runOnIdle {
                        val controller = vm.controller!!
                        if (!observer.playWhenReady && !observer.isPlaying &&
                            !controller.playWhenReady && !controller.isPlaying)
                            controller.currentPosition to observer.currentPosition else null
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (positions == null || positions != lastPausedPositions) {
                        lastPausedPositions = positions; unchangedSince = now; false
                    } else now - unchangedSince >= 3_500
                }
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                compose.onNodeWithTag("mini-player").assertIsDisplayed()
                val entry = vm.state.value.entryId
                val position = compose.runOnIdle { vm.controller!!.currentPosition }
                val streams = streamRequests.get()
                capture("reference-phone-discovery-player.png")
                compose.onNodeWithTag("mini-player-queue").performClick()
                compose.onNodeWithTag("playback-queue").assertIsDisplayed()
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    capture("queue-$theme.png")
                }
                compose.runOnIdle { vm.settings.appearance("light") }
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
                compose.onNodeWithTag("mini-player").assertIsDisplayed()
                val about = compose.onNodeWithTag("setting-category-about").performScrollTo().assertIsDisplayed()
                val playerTop = compose.onNodeWithTag("mini-player").getUnclippedBoundsInRoot().top
                assertTrue("Settings must scroll clear of the player", about.getUnclippedBoundsInRoot().bottom <= playerTop)
                capture("reference-phone-settings-player.png")
                compose.onNodeWithTag("setting-category-storage").performScrollTo().performClick()
                compose.onNodeWithTag("setting-audio-cache").performScrollTo().assertIsDisplayed()
                val cacheRowTop = compose.onNodeWithTag("setting-audio-cache").fetchSemanticsNode().boundsInRoot.top
                compose.onNodeWithTag("mini-player-open").performClick()
                compose.onNodeWithTag("player-phone").assertIsDisplayed()
                // The covered settings page must not handle the player's Back.
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithTag("player-phone").assertDoesNotExist()
                compose.onNodeWithTag("settings-page").assertIsDisplayed()
                compose.onNodeWithTag("setting-audio-cache").assertIsDisplayed()
                assertEquals("Returning from the player must preserve the settings scroll position", cacheRowTop,
                    compose.onNodeWithTag("setting-audio-cache").fetchSemanticsNode().boundsInRoot.top, 0.5f)
                assertEquals(entry, vm.state.value.entryId)
                assertEquals(position, compose.runOnIdle { vm.controller!!.currentPosition })
                assertEquals("Settings, capsule and queue actions must not reopen the stream", streams, streamRequests.get())
                assertFalse(compose.runOnIdle { vm.controller!!.isPlaying })
                val phoneSettingsWidth = compose.onNodeWithTag("settings-page").fetchSemanticsNode().size.width
                shell("wm density 160"); shell("wm size 1600x1000")
                compose.waitUntil(15_000) { compose.onNodeWithTag("settings-page").fetchSemanticsNode().size.width > 1200 }
                // Tablet settings now use the same full-width mini player as the
                // catalog surface; verify it remains laid out instead of capping
                // the width to the old capsule maximum.
                assertTrue(compose.onNodeWithTag("mini-player").fetchSemanticsNode().size.width > 0)
                capture("reference-tablet-settings-player.png")
                phoneWindow()
                compose.waitUntil(15_000) { compose.onNodeWithTag("settings-page").fetchSemanticsNode().size.width == phoneSettingsWidth }
                compose.onNodeWithTag("settings-back").performClick()
                compose.onNodeWithTag("settings-back").performClick()
                history.set(false)
                compose.runOnIdle { vm.load() }
                compose.waitUntil(15_000) { !vm.state.value.loading && vm.state.value.tracks.isEmpty() }
                compose.onNodeWithTag("home-daily-navigation-track").assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.recently_played)).assertDoesNotExist()
                assertTrue(!vm.state.value.home?.albums.isNullOrEmpty())
            } catch (failure: Throwable) {
                runCatching { capture("native-navigation-failure.png") }
                throw failure
            } finally {
                refreshGate.countDown()
                compose.runOnIdle { pauseObserver?.release() }
                phoneWindow()
                compose.runOnIdle { vm.settings.appearance("system"); vm.logout() }
                compose.waitUntil(10_000) { !vm.state.value.connected }
            }
        }
    }
}
