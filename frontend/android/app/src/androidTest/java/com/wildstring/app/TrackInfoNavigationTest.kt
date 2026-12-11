package com.wildstring.app

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicViewModel
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TrackInfoNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun listenerBrowsesTrackMetadataAndPlaysFilteredWorks() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        Fixture().use { fixture ->
            val address = "http://127.0.0.1:${fixture.server.port}/"
            try {
                val login = compose.runOnIdle {
                    vm.settings.quality(0)
                    vm.settings.appearance("light")
                    vm.settings.playbackStyle("cover")
                    vm.connect(address, "listener", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.librariesSupported && !vm.state.value.loading }
                assertEquals("listener", vm.state.value.account?.profile)
                compose.runOnIdle { vm.selectLibrary(LIBRARY) }
                compose.waitUntil(10_000) { vm.state.value.selectedLibraryId == LIBRARY && !vm.state.value.loading }
                compose.runOnIdle { vm.search(fixture.rich.title) }
                waitForTracks(vm, fixture.rich)
                openTrackInfo(uiString(R.string.track_actions_named, fixture.rich.title))
                for (value in listOf("伤感", "华语流行", "海蝶音乐", "HD-001", "2010-04-20", fixture.rich.description)) {
                    compose.onNodeWithText(value).performScrollTo().assertIsDisplayed()
                }
                contributor(R.string.lyricists, "许嵩").performScrollTo().assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                compose.onNodeWithTag("track-info-sheet").assertDoesNotExist()

                compose.onNodeWithTag("track-title-0", useUnmergedTree = true).performTouchInput { click() }
                waitForPlayback(vm, fixture.rich)
                openTrackInfo(uiString(R.string.current_track_actions))
                compose.onNodeWithText(fixture.rich.description).assertIsDisplayed()
                captureBothThemes(vm, "track-info")

                compose.onNodeWithText("伤感").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich, fixture.match)
                assertTagResults()
                assertTrue(fixture.requested("/api/v1/tracks", "tag" to "伤感"))
                compose.waitUntil(10_000) { fixture.requested("/api/v1/browse-index", "tag" to "伤感") }
                captureBothThemes(vm, "tag-filtered-tracks")

                // A catalog Back restores the expanded player and its current song.
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).assertIsDisplayed()
                openTrackInfo(uiString(R.string.current_track_actions))
                compose.onNodeWithText("伤感").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich, fixture.match)

                compose.onNodeWithTag("track-title-1", useUnmergedTree = true).performTouchInput { click() }
                waitForPlayback(vm, fixture.match)
                assertEquals(listOf(fixture.rich.id, fixture.match.id), vm.state.value.queue.map { it.trackId })
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                compose.onNodeWithTag("catalog-play-all").performClick()
                waitForPlayback(vm, fixture.rich)
                assertEquals(listOf(fixture.rich.id, fixture.match.id), vm.state.value.queue.map { it.trackId })

                openTrackInfo(uiString(R.string.current_track_actions))
                contributor(R.string.lyricists, "许嵩").performScrollTo().performClick()
                waitForTracks(vm, fixture.lyricistWork)
                compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).assertDoesNotExist()
                compose.onNodeWithTag("catalog-metadata-filter").assertDoesNotExist()
                assertEquals("lyricist", vm.state.value.role)
                compose.onNodeWithTag("artist-role-lyricist").assertIsDisplayed().assertIsSelected()
                assertTrue(fixture.requested("/api/v1/artists", "q" to "许嵩", "role" to "lyricist"))
                assertTrue(fixture.requested("/api/v1/artists/xu-song/tracks", "role" to "lyricist"))
                captureBothThemes(vm, "lyricist-works")

                compose.onNode(hasText(uiString(R.string.albums)) and hasClickAction()).performClick()
                compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.albums.size == 1 }
                compose.onNodeWithTag("artist-role-lyricist").assertIsDisplayed().assertIsSelected()
                assertTrue(fixture.requested("/api/v1/artists/xu-song/albums", "role" to "lyricist"))
                compose.onNode(hasText(uiString(R.string.tracks)) and hasClickAction()).performClick()
                waitForTracks(vm, fixture.lyricistWork)
                compose.onNodeWithTag("artist-role-composer").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich)
                compose.onNodeWithTag("artist-role-composer").assertIsDisplayed().assertIsSelected()
                assertTrue(fixture.requested("/api/v1/artists/xu-song/tracks", "role" to "composer"))

                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                assertTagResults()
                compose.onNodeWithTag("catalog-metadata-filter").performClick()
                waitForTracks(vm, fixture.rich, fixture.match, fixture.lyricistWork)
                compose.onNodeWithTag("catalog-metadata-filter").assertDoesNotExist()
                openTrackInfo(uiString(R.string.track_actions_named, fixture.rich.title))
                compose.onNodeWithText("华语流行").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich)
                assertTrue(fixture.requested("/api/v1/tracks", "genre" to "华语流行", "tag" to null))
                openTrackInfo(uiString(R.string.track_actions_named, fixture.rich.title))
                compose.onNodeWithText("海蝶音乐").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich)
                assertTrue(fixture.requested("/api/v1/tracks", "label" to "海蝶音乐", "genre" to null))
                compose.onNodeWithTag("catalog-metadata-filter").performClick()
                waitForTracks(vm, fixture.rich, fixture.match, fixture.lyricistWork)

                openTrackInfo(uiString(R.string.track_actions_named, fixture.lyricistWork.title))
                compose.onNodeWithText(uiString(R.string.track_info_empty)).assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                compose.runOnIdle { vm.openTagFilter("无匹配") }
                compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.total == 0 }
                compose.onNodeWithText(uiString(R.string.catalog_no_matches)).assertIsDisplayed()
                compose.onNodeWithTag("catalog-play-all").assertIsNotEnabled()
                compose.onNodeWithTag("catalog-metadata-filter").performClick()
                waitForTracks(vm, fixture.rich, fixture.match, fixture.lyricistWork)
            } finally {
                compose.runOnIdle { vm.controller?.stop(); vm.controller?.clearMediaItems(); vm.repository.session.invalidate() }
            }
        }
    }

    private fun assertTagResults() {
        compose.onNodeWithTag("track-info-sheet").assertDoesNotExist()
        compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).assertDoesNotExist()
        compose.onNodeWithTag("catalog-metadata-filter").assertTextContains(uiString(R.string.track_info_filter_tag, "伤感"))
        compose.onNodeWithTag("catalog-play-all").assertIsEnabled()
    }

    private fun waitForTracks(vm: MusicViewModel, vararg tracks: Track) {
        compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.tracks.map { it.id } == tracks.map { it.id } }
        compose.waitForIdle()
        compose.onNodeWithTag("track-title-0", useUnmergedTree = true).assertTextEquals(tracks.first().title)
    }

    private fun waitForPlayback(vm: MusicViewModel, track: Track) {
        compose.waitUntil(15_000) { vm.state.value.playing && vm.state.value.current?.id == track.id }
        compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).assertIsDisplayed()
        // Keep the same track selected while inspecting the sheets and taking screenshots.
        compose.runOnIdle { vm.controller!!.pause() }
    }

    private fun openTrackInfo(menu: String) {
        compose.onNodeWithContentDescription(menu).performClick()
        compose.onNodeWithTag("song-action-${uiString(R.string.track_info)}").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("track-info-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("song-actions-sheet").assertDoesNotExist()
    }

    private fun contributor(label: Int, name: String) =
        compose.onNode(hasText(name) and hasClickAction() and hasAnyAncestor(hasTestTag("metadata-${uiString(label)}")))

    private fun captureBothThemes(vm: MusicViewModel, name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = instrumentation.targetContext.getExternalFilesDir(null)!!
        for (theme in listOf("light", "dark")) {
            compose.runOnIdle { vm.settings.appearance(theme) }
            compose.onNodeWithTag("appearance-$theme").assertExists()
            instrumentation.uiAutomation.waitForIdle(350, 5_000)
            // System bar appearance animates separately from Compose.
            android.os.SystemClock.sleep(350)
            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            File(directory, "$name-$theme.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        compose.runOnIdle { vm.settings.appearance("light") }
    }

    private class Fixture : AutoCloseable {
        val server = MockWebServer()
        private val requests = ConcurrentLinkedQueue<RecordedRequest>()
        private val gson = Gson()
        private val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        val rich = Track("rich", "半城烟沙", listOf("许嵩"), "半城烟沙", 12000, format = "mp3",
            albumId = "album-one", libraryId = LIBRARY, tags = listOf("伤感"), genres = listOf("华语流行"),
            lyricists = listOf("许嵩"), composers = listOf("许嵩"), label = "海蝶音乐", catalogNumber = "HD-001",
            releaseDate = "2010-04-20", description = "用笛声和弦乐铺陈的古风歌曲。")
        val match = Track("match", "一场旧梦", listOf("陈舟"), "记忆中的夏天", 12000, format = "mp3",
            libraryId = LIBRARY, tags = listOf("伤感"))
        val lyricistWork = Track("work", "山水之间", listOf("合成艺人"), "雨后", 12000, format = "mp3", libraryId = LIBRARY)
        private val tracks = listOf(rich, match, lyricistWork)

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    val url = request.requestUrl!!
                    val role = url.queryParameter("role")
                    fun json(value: Any) = MockResponse().setHeader("Content-Type", "application/json").setBody(gson.toJson(value))
                    fun page(items: List<Any>): MockResponse {
                        val limit = url.queryParameter("limit")?.toInt() ?: 50
                        val offset = url.queryParameter("offset")?.toInt() ?: 0
                        return json(Page(items.drop(offset).take(limit), items.size, limit, offset))
                    }
                    val filtered = when {
                        url.queryParameter("tag") == "伤感" -> listOf(rich, match)
                        url.queryParameter("tag") == "无匹配" -> emptyList()
                        url.queryParameter("q") == rich.title || url.queryParameter("genre") == "华语流行" ||
                            url.queryParameter("label") == "海蝶音乐" -> listOf(rich)
                        role == "lyricist" -> listOf(lyricistWork)
                        role == "composer" -> listOf(rich)
                        else -> tracks
                    }
                    return when (val path = url.encodedPath) {
                        "/api/v1/auth/login" -> json(emptyMap<String, String>())
                            .setHeader("Set-Cookie", "wildstring_session=rich-fixture; Path=/; HttpOnly")
                        "/api/v1/auth/status" -> json(AuthStatus(true, request.getHeader("Cookie") != null, Account("rich-listener", "listener")))
                        "/api/v1/libraries" -> json(listOf(MusicLibrary(LIBRARY, "测试曲库")))
                        "/api/v1/tracks" -> page(filtered)
                        "/api/v1/browse-index" -> json(BrowseIndex("tracks", filtered.size,
                            (listOf("0–9") + ('A'..'Z').map(Char::toString) + "#").map { key ->
                                if (key == "#" && filtered.isNotEmpty()) BrowseGroup(key, 0, filtered.size) else BrowseGroup(key, null, 0)
                            }))
                        "/api/v1/artists" -> if (role == "lyricist" && url.queryParameter("q") == "许嵩") {
                            page(listOf(Artist("xu-song", "许嵩", 1, null)))
                        } else page(emptyList())
                        "/api/v1/artists/xu-song/tracks" -> page(if (role in listOf("lyricist", "composer")) filtered else emptyList())
                        "/api/v1/artists/xu-song/albums" -> page(
                            if (role == "lyricist") listOf(Album("lyricist-album", "雨后", listOf("合成艺人"), 1, null))
                            else emptyList(),
                        )
                        "/api/v1/albums" -> page(emptyList())
                        else -> when {
                            path.endsWith("/stream") -> audioStreamFixture(request, audio, "audio/mpeg", "\"rich-fixture\"")
                            path.endsWith("/lyrics") -> json(Lyrics())
                            path.startsWith("/api/v1/tracks/") && path.count { it == '/' } == 4 ->
                                tracks.firstOrNull { it.id == path.substringAfterLast('/') }?.let(::json) ?: MockResponse().setResponseCode(404)
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
        }

        fun requested(path: String, vararg parameters: Pair<String, String?>) = requests.any { request ->
            val url = request.requestUrl!!
            url.encodedPath == path && request.getHeader("X-Wildstring-Library") == LIBRARY &&
                parameters.all { (key, value) -> url.queryParameter(key) == value }
        }

        override fun close() = server.close()
    }

    private companion object { const val LIBRARY = "fixture-library" }
}
