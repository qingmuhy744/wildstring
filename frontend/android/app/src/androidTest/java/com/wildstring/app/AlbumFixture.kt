package com.wildstring.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicViewModel
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

internal class AlbumFixture(val role: String = "manager", val storage: String = "local") : Dispatcher(), AutoCloseable {
    private val gson = Gson()
    private val server = MockWebServer()
    private val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
    val paths = ConcurrentLinkedQueue<String>()
    val album = Album("album-one", "山海之间", listOf("南风乐团"), 3, null, libraryId = "music-one")
    @Volatile var tracks = listOf(Track("song-one", "山谷回声", album.artists, album.title, 12000, format = "mp3",
        albumId = album.id, libraryId = album.libraryId, trackNumber = 1))
    var handler: (RecordedRequest) -> MockResponse? = { null }

    fun json(value: Any) = MockResponse().setHeader("Content-Type", "application/json").setBody(gson.toJson(value))

    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        val path = url.encodedPath
        paths += path
        handler(request)?.let { return it }
        fun page(items: List<Any>): MockResponse {
            val offset = url.queryParameter("offset")?.toInt() ?: 0
            val limit = url.queryParameter("limit")?.toInt() ?: 50
            return json(Page(items.drop(offset).take(limit), items.size, limit, offset))
        }
        return when {
            path.endsWith("/auth/status") -> json(AuthStatus(true, request.getHeader("Cookie") != null, Account("album-user", "listener")))
            path.endsWith("/auth/login") -> json(emptyMap<String, String>())
                .setHeader("Set-Cookie", "wildstring_session=album-test; Path=/; Max-Age=3600")
            path == "/api/v1/libraries" -> json(listOf(mapOf("id" to "music-one", "name" to "合成曲库",
                "enabled" to true, "displayed" to true, "role" to role, "storage_backend" to storage)))
            path == "/api/v1/albums" -> page(listOf(album))
            path == "/api/v1/albums/${album.id}" -> json(album)
            path == "/api/v1/albums/${album.id}/tracks" && url.queryParameter("fold_editions") == "1" -> page(tracks)
            path == "/api/v1/tracks" -> page(tracks)
            path.endsWith("/stream") -> audioStreamFixture(request, audio, "audio/mpeg", "\"album-test-v1\"")
            path.endsWith("/lyrics") -> json(Lyrics())
            path.startsWith("/api/v1/tracks/") -> tracks
                .flatMap { listOfNotNull(it, it.splitGroup?.motherTrack) + it.alternates }
                .find { path == "/api/v1/tracks/${it.id}" }?.let(::json) ?: MockResponse().setResponseCode(404)
            else -> page(emptyList())
        }
    }

    fun open(compose: AndroidComposeTestRule<*, MainActivity>): MusicViewModel {
        server.dispatcher = this
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val login = compose.runOnIdle {
            vm.settings.quality(0)
            vm.connect("http://127.0.0.1:${server.port}/", "listener", "synthetic-password", true)
        }
        compose.waitUntil(20_000) { login.isCompleted && !vm.state.value.loading && vm.state.value.libraries.any { it.id == album.libraryId } &&
            compose.runOnIdle { vm.controller != null && compose.activity.hasWindowFocus() } }
        compose.runOnIdle {
            vm.settings.appearance(InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light")
            vm.navigate("library")
            vm.openAlbum(album)
        }
        compose.waitUntil(10_000) { vm.state.value.collectionId == album.id && !vm.state.value.loading &&
            compose.onAllNodesWithTag("track-action-0").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("track-action-0").performScrollTo().assertIsDisplayed()
        return vm
    }

    override fun close() = server.close()
}
