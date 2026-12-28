package com.wildstring.app

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.google.gson.Gson
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicViewModel
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ContinuousCatalogTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val gson = Gson()
    private val names = (0 until 257).map { index -> when {
        index < 10 -> "${index} 旋律"
        index < 110 -> "A 旋律 $index"
        index < 160 -> "M 旋律 $index"
        index < 250 -> "Z 旋律 $index"
        else -> "♪ 旋律 $index"
    } }
    private val songs = names.mapIndexed { index, name -> Track("song-$index", if (index == 60) "$name · 一首用来核对长标题省略与封面对齐的歌曲" else name, listOf("演唱者"), "V", 12000,
        albumId = "album-v", trackNumber = index + 1) }
    private val albumSongs = (1..12).map { Track("album-song-$it", "专辑曲目 $it", listOf("演唱者"), "V", 12000,
        albumId = "album-v", trackNumber = it) }
    private val requests = CopyOnWriteArrayList<String>()
    private val failDiscovery = AtomicBoolean(false)
    private val failRange = AtomicBoolean(false)
    private val failAlbum = AtomicBoolean(false)
    private val multiDisc = AtomicBoolean(false)

    private fun fixture(server: MockWebServer, selectionAdds: MutableList<String>? = null, albumTitle: String = "V", role: String = "owner", canAdd: AtomicBoolean? = null) {
        val login = AtomicBoolean(false)
        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!; val path = url.encodedPath
                requests += path + "?" + url.encodedQuery.orEmpty()
                fun json(value: Any) = MockResponse().setHeader("Content-Type", "application/json").setBody(gson.toJson(value))
                fun page(items: List<Any>): MockResponse {
                    val offset = url.queryParameter("offset")?.toIntOrNull() ?: 0
                    val limit = url.queryParameter("limit")?.toIntOrNull() ?: 50
                    return json(mapOf("items" to items.drop(offset).take(limit), "total" to items.size, "limit" to limit, "offset" to offset))
                }
                return when {
                    selectionAdds != null && path == "/api/v1/playlists" ->
                        page(listOf(Playlist("selection-dest", "多选测试歌单", "manual", 1, 0, null)))
                    selectionAdds != null && path == "/api/v1/playlists/selection-dest/tracks" && request.method == "POST" -> {
                        selectionAdds.addAll(gson.fromJson(request.body.readUtf8(), AddTracks::class.java).trackIds)
                        json(emptyMap<String, String>())
                    }
                    path.endsWith("/agent/connections") -> page(listOf(mapOf("id" to "test", "name" to "测试", "model" to "test", "enabled" to true)))
                    path == "/api/v1/libraries" && canAdd != null ->
                        json(listOf(MusicLibrary("home", "家庭音乐", canAddTrack = canAdd.get())))
                    path == "/api/v1/auth/status" -> json(mapOf("configured" to true, "authenticated" to login.get(), "user" to if (login.get()) Account("browse-user", "listener", role) else null))
                    path == "/api/v1/auth/login" -> { login.set(true); json(emptyMap<String, String>()).setHeader("Set-Cookie", "wildstring_session=browse-test; Path=/; HttpOnly") }
                    path == "/api/v1/browse-index" -> {
                        val keys = listOf("0–9") + ('A'..'Z').map { it.toString() } + "#"
                        val starts = mapOf("0–9" to 0, "A" to 10, "M" to 110, "Z" to 160, "#" to 250)
                        val counts = mapOf("0–9" to 10, "A" to 100, "M" to 50, "Z" to 90, "#" to 7)
                        json(BrowseIndex(url.queryParameter("kind")!!, 257, keys.map { BrowseGroup(it, starts[it], counts[it] ?: 0) }))
                    }
                    path == "/api/v1/albums/album-v" -> json(Album("album-v", albumTitle, listOf("演唱者"), 12, null))
                    path == "/api/v1/albums/album-v/tracks" -> if (failAlbum.get()) MockResponse().setResponseCode(503) else {
                        val order = url.queryParameter("order") ?: "asc"
                        val sort = url.queryParameter("sort") ?: "title"
                        val members = if (multiDisc.get()) albumSongs.mapIndexed { index, track -> track.copy(trackNumber = index % 6 + 1, discNumber = index / 6 + 1) } else albumSongs
                        val sorted = if (sort == "name") members.sortedBy { it.title } else members
                        val offset = url.queryParameter("offset")?.toIntOrNull() ?: 0
                        val limit = url.queryParameter("limit")?.toIntOrNull() ?: 50
                        val items = if (order == "desc") sorted.reversed() else sorted
                        val numbers = if (order == "desc") listOf(2, 1) else listOf(1, 2)
                        json(Page(items.drop(offset).take(limit), 12, limit, offset, if (multiDisc.get()) numbers.mapIndexed { index, number -> DiscSummary(number, 6, 72000, index * 6) } else listOf(DiscSummary(1, 12, 144000, 0))))
                    }
                    path == "/api/v1/tracks" && url.queryParameter("played_only") == "true" -> {
                        if (failDiscovery.get()) MockResponse().setResponseCode(503)
                        else {
                            val recent = networkGson().toJson(Page(songs.take(6), songs.size, 6, 0))
                            MockResponse().setHeader("Content-Type", "application/json").setBody(recent)
                        }
                    }
                    path == "/api/v1/tracks" || path.matches(Regex("/api/v1/artists/[^/]+/tracks")) -> {
                        if (failRange.get() && url.queryParameter("offset") == "150") MockResponse().setResponseCode(503) else page(if (url.queryParameter("sort") == "added_at") songs.reversed() else songs)
                    }
                    path == "/api/v1/albums" || path.endsWith("/albums") -> page(names.mapIndexed { index, name -> Album("album-$index", name, listOf("演唱者"), 12, null) }.let { if (url.queryParameter("sort") == "added_at") it.reversed() else it })
                    path == "/api/v1/artists" -> page(names.mapIndexed { index, name -> Artist("artist-$index", name, 257, null) })
                    path.endsWith("/stream") -> audioStreamFixture(request, audio, "audio/mpeg", "\"continuous-v1\"")
                    path.endsWith("/lyrics") -> json(Lyrics())
                    path.matches(Regex("/api/v1/tracks/[^/]+")) -> json((songs + albumSongs).first { path.endsWith("/" + it.id) })
                    else -> page(emptyList())
                }
            }
        }
        server.start()
    }

    private fun connect(server: MockWebServer): MusicViewModel {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val address = server.url("/").toString()
        val connection = compose.runOnIdle { vm.settings.quality(0); vm.settings.appearance("light"); vm.settings.songListSize(SongListSize.MEDIUM); vm.connect(address, "listener", "test-password-original", true) }
        compose.waitUntil(15_000) { connection.isCompleted && vm.state.value.account?.id == "browse-user" && vm.state.value.server == address && !vm.state.value.loading }
        compose.runOnIdle { listOf("tracks", "albums", "artist-tracks", "artist-albums", "album-tracks", "recent").forEach { context -> vm.settings.catalogSort(vm.repository.session.cacheScope(), context, defaultCatalogSort(context)) } }
        return vm
    }
    private fun ready(vm: MusicViewModel) {
        try { compose.waitUntil(15_000) { !vm.state.value.loading && vm.state.value.total == 257 && vm.state.value.browseIndex != null } }
        catch (error: AssertionError) { throw AssertionError("Catalog state: ${vm.state.value.let { listOf(it.kind, it.collection, it.sort, it.order, it.total, it.error) }}; requests=${requests.takeLast(5)}", error) }
    }
    private fun capture(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 5_000)
        android.os.SystemClock.sleep(400)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        directory.mkdirs(); File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    }

    @Test fun contributorSeesTheTargetBeforeChoosingMusicAndLosesTheActionOnRevocation() {
        MockWebServer().use { server ->
            val grant = AtomicBoolean(true)
            fixture(server, role = "listener", canAdd = grant)
            val vm = connect(server)
            try {
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme); vm.navigate("library"); vm.kind("tracks") }
                val add = compose.onNodeWithTag("music-contribute")
                compose.waitUntil(10_000) { add.isDisplayed() }
                add.performClick()
                compose.onNodeWithText(uiString(R.string.share_library_target, "家庭音乐")).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.music_share_visibility)).assertIsDisplayed()
                capture("music-add-$theme.png")
                compose.onNodeWithText(uiString(R.string.cancel)).performClick()
                grant.set(false)
                compose.runOnIdle { vm.refreshLibraries() }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("music-contribute").fetchSemanticsNodes().isEmpty() }
                assertTrue(requests.none { it.contains("/library/upload") })
                assertNull(vm.state.value.current)
            } finally {
                compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun externalMouseAndKeyboardUseTheTargetedMenuWithoutPlaying() {
        MockWebServer().use { server ->
            fixture(server)
            val vm = connect(server)
            val input = InstrumentationRegistry.getInstrumentation()
            fun key(code: Int, modifiers: Int = 0) {
                val now = android.os.SystemClock.uptimeMillis()
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    input.sendKeySync(KeyEvent(now, android.os.SystemClock.uptimeMillis(), action, code, 0, modifiers))
                }
                compose.waitForIdle()
            }
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                ready(vm)
                val row = compose.onNodeWithTag("catalog-item-0")
                val title = compose.onNodeWithTag("track-title-0", useUnmergedTree = true)
                val info = compose.onNodeWithText(uiString(R.string.track_info))
                fun closeSheet() {
                    key(KeyEvent.KEYCODE_ESCAPE)
                    compose.waitUntil(5_000) {
                        compose.runOnIdle { compose.activity.hasWindowFocus() } &&
                            compose.onAllNodesWithTag("song-actions-sheet").fetchSemanticsNodes().isEmpty()
                    }
                }
                val artist = compose.onNodeWithTag("track-artist-0", useUnmergedTree = true)
                if (artist.isDisplayed()) {
                    artist.performMouseInput { click(button = MouseButton.Secondary) }
                    compose.onNodeWithTag("track-artist-0-copy").assertIsDisplayed()
                    info.assertDoesNotExist()
                    capture("right-click-artist.png")
                    key(KeyEvent.KEYCODE_ESCAPE)
                    compose.onNodeWithTag("track-artist-0-copy").assertDoesNotExist()
                }
                title.performMouseInput { click(button = MouseButton.Secondary) }
                info.assertExists()
                capture("right-click-track.png")
                closeSheet()
                info.assertDoesNotExist()
                // Tab puts Android into keyboard mode after the mouse gestures.
                key(KeyEvent.KEYCODE_TAB)
                row.requestFocus()
                for ((code, modifiers) in listOf(KeyEvent.KEYCODE_F10 to KeyEvent.META_SHIFT_ON, KeyEvent.KEYCODE_MENU to 0)) {
                    row.assertIsFocused()
                    key(code, modifiers)
                    compose.waitUntil(5_000) { compose.onAllNodesWithTag("song-actions-sheet").fetchSemanticsNodes().isNotEmpty() }
                    info.assertExists()
                    closeSheet()
                }
                compose.onNodeWithTag("catalog-exit-selection").assertDoesNotExist()
                assertNull(vm.state.value.current)
                val before = row.fetchSemanticsNode().boundsInRoot.top
                row.performMouseInput { moveTo(center); scroll(1f) }
                compose.waitUntil(5_000) { !row.isDisplayed() || row.fetchSemanticsNode().boundsInRoot.top < before }
                key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("catalog-search") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
                key(KeyEvent.KEYCODE_A)
                key(KeyEvent.KEYCODE_SPACE)
                key(KeyEvent.KEYCODE_B)
                compose.onNodeWithTag("catalog-search").assertTextContains("a b")
                capture("physical-search.png")
            } finally {
                compose.runOnIdle { vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun rapidPlayDoesNotBlockMainOnOfflineIndexAndKeepsLatestSelection() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            compose.waitUntil(10_000) { vm.controller != null }
            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = Thread {
                synchronized(vm.repository.downloads) {
                    locked.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            try {
                holder.start()
                assertTrue(locked.await(5, TimeUnit.SECONDS))
                val start = android.os.SystemClock.elapsedRealtime()
                compose.runOnIdle { vm.play(songs, 0); vm.play(songs, 160) }
                assertTrue("Play blocked on offline index", android.os.SystemClock.elapsedRealtime() - start < 3000)
                release.countDown()
                compose.waitUntil(10_000) { vm.state.value.current?.id == "song-160" }
                assertEquals(97, vm.state.value.queue.size)
            } finally {
                release.countDown(); holder.join(5000)
                compose.runOnIdle { vm.controller?.stop(); vm.controller?.clearMediaItems(); vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun manualQueueAdditionsStayOrderedWithoutBlockingOnOfflineIndex() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            compose.waitUntil(10_000) { vm.controller != null }
            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = Thread {
                synchronized(vm.repository.downloads) {
                    locked.countDown()
                    release.await(8, TimeUnit.SECONDS)
                }
            }
            val results = mutableListOf<Boolean>()
            try {
                compose.runOnIdle { vm.controller!!.stop(); vm.controller!!.clearMediaItems() }
                holder.start(); assertTrue(locked.await(5, TimeUnit.SECONDS))
                val start = android.os.SystemClock.elapsedRealtime()
                compose.runOnIdle {
                    vm.addToQueue(songs[0]) { results += it }
                    vm.addToQueue(songs[1]) { results += it }
                }
                assertTrue("Queue addition blocked on offline index", android.os.SystemClock.elapsedRealtime() - start < 5000)
                release.countDown()
                compose.waitUntil(15_000) { compose.runOnIdle { results.size == 2 && vm.state.value.queue.size == 2 } }
                compose.runOnIdle { vm.controller!!.pause() }
                assertEquals(listOf(true, true), results)
                assertEquals(listOf("song-0", "song-1"), vm.state.value.queue.map { it.trackId })
                compose.runOnIdle {
                    vm.addToQueue(songs[2], next = true) { results += it }
                    vm.addToQueue(songs[3], next = true) { results += it }
                }
                compose.waitUntil(15_000) { compose.runOnIdle { results.size == 4 && vm.state.value.queue.size == 4 } }
                assertEquals(listOf("song-0", "song-3", "song-2", "song-1"), vm.state.value.queue.map { it.trackId })
                assertTrue(results.all { it })
                compose.runOnIdle { vm.play(songs.take(99), 0) }
                compose.waitUntil(15_000) { vm.state.value.queue.size == 99 }
                compose.runOnIdle {
                    results.clear()
                    vm.addToQueue(songs[99]) { results += it }
                    vm.addToQueue(songs[100]) { results += it }
                }
                compose.waitUntil(15_000) { compose.runOnIdle { results.size == 2 } }
                assertEquals(listOf(true, false), results)
                assertEquals(100, compose.runOnIdle { vm.controller!!.mediaItemCount })
                val lockedAgain = CountDownLatch(1)
                val releaseAgain = CountDownLatch(1)
                val secondHolder = Thread {
                    synchronized(vm.repository.downloads) {
                        lockedAgain.countDown()
                        releaseAgain.await(8, TimeUnit.SECONDS)
                    }
                }
                try {
                    secondHolder.start(); assertTrue(lockedAgain.await(5, TimeUnit.SECONDS))
                    compose.runOnIdle {
                        results.clear()
                        vm.addToQueue(songs[101]) { results += it }
                        vm.clearQueue()
                    }
                } finally { releaseAgain.countDown(); secondHolder.join(5000) }
                compose.waitUntil(15_000) { compose.runOnIdle { results.size == 1 } }
                assertEquals(listOf(false), results)
                assertEquals(0, compose.runOnIdle { vm.controller!!.mediaItemCount })
                val lockedLibrary = CountDownLatch(1)
                val releaseLibrary = CountDownLatch(1)
                val libraryHolder = Thread {
                    synchronized(vm.repository.downloads) {
                        lockedLibrary.countDown()
                        releaseLibrary.await(8, TimeUnit.SECONDS)
                    }
                }
                try {
                    libraryHolder.start(); assertTrue(lockedLibrary.await(5, TimeUnit.SECONDS))
                    compose.runOnIdle {
                        results.clear()
                        vm.addToQueue(songs[102]) { results += it }
                        vm.repository.selectLibrary("other-library")
                    }
                } finally { releaseLibrary.countDown(); libraryHolder.join(5000) }
                compose.waitUntil(15_000) { compose.runOnIdle { results.size == 1 } }
                assertEquals(listOf(false), results)
                assertEquals(0, compose.runOnIdle { vm.controller!!.mediaItemCount })
                compose.runOnIdle { vm.repository.selectLibrary("all") }
                val lockedOwner = CountDownLatch(1)
                val releaseOwner = CountDownLatch(1)
                val ownerHolder = Thread {
                    synchronized(vm.repository.downloads) {
                        lockedOwner.countDown()
                        releaseOwner.await(8, TimeUnit.SECONDS)
                    }
                }
                val pending = try {
                    ownerHolder.start(); assertTrue(lockedOwner.await(5, TimeUnit.SECONDS))
                    compose.runOnIdle {
                        results.clear()
                        vm.addToQueue(songs[103]) { results += it }.also { vm.repository.session.invalidate() }
                    }
                } finally { releaseOwner.countDown(); ownerHolder.join(5000) }
                compose.waitUntil(15_000) { pending.isCompleted }
                assertTrue(results.isEmpty())
                assertEquals(0, compose.runOnIdle { vm.controller!!.mediaItemCount })
            } finally {
                release.countDown(); holder.join(5000)
                compose.runOnIdle { vm.controller?.stop(); vm.controller?.clearMediaItems(); vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun pendingManualAdditionDoesNotAppendAfterPlaybackReplacesQueue() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            compose.waitUntil(10_000) { vm.controller != null }
            val locked = CountDownLatch(1); val release = CountDownLatch(1)
            val holder = Thread { synchronized(vm.repository.downloads) { locked.countDown(); release.await(30, TimeUnit.SECONDS) } }
            val podcast = Track("podcast_ep_new", "New episode", emptyList(), null, 12000)
            var result: Boolean? = null
            try {
                holder.start(); assertTrue(locked.await(5, TimeUnit.SECONDS))
                compose.runOnIdle {
                    vm.addToQueue(songs[0]) { result = it }
                    vm.play(listOf(podcast), autoplay = false)
                }
                compose.waitUntil(20_000) { compose.runOnIdle { vm.controller!!.currentMediaItem?.mediaMetadata?.extras?.getString("track_id") == podcast.id } }
                release.countDown()
                compose.waitUntil(15_000) { compose.runOnIdle { result != null } }
                assertEquals(false, result)
                assertEquals(listOf(podcast.id), compose.runOnIdle { (0 until vm.controller!!.mediaItemCount).map { vm.controller!!.getMediaItemAt(it).mediaMetadata.extras!!.getString("track_id") } })
            } finally {
                release.countDown(); holder.join(5000)
                compose.runOnIdle { vm.controller?.stop(); vm.controller?.clearMediaItems(); vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun discoveryRestoresClearedReleaseFieldsWhileRefreshFails() {
        MockWebServer().use { server ->
            fixture(server)
            val vm = connect(server)
            try {
                assertEquals("song-0", vm.state.value.tracks.first().id)
                compose.onNodeWithTag("nav-library").performClick()
                compose.waitUntil(10_000) { vm.state.value.tab == "library" && !vm.state.value.loading }
                failDiscovery.set(true)
                compose.onNodeWithTag("nav-search").performClick()
                compose.waitUntil(10_000) { vm.state.value.kind == "discover" && !vm.state.value.loading && vm.state.value.error != null }
                assertEquals("song-0", vm.state.value.tracks.first().id)
                compose.onNodeWithTag("discovery-page").assertIsDisplayed()
                capture("discovery-cached-while-offline.png")
            } finally {
                compose.runOnIdle { vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun discoverySeparatesNewArrivalsFromListeningHistory() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                assertEquals("album-256", vm.state.value.albums.first().id)
                assertEquals("song-256", vm.state.value.addedTracks.first().id)
                assertEquals("song-0", vm.state.value.tracks.first().id)
                assertTrue(requests.any { it.startsWith("/api/v1/albums?") && it.contains("sort=added_at") && it.contains("order=desc") })
                assertTrue(requests.any { it.startsWith("/api/v1/tracks?") && it.contains("sort=added_at") && it.contains("order=desc") })
                assertTrue(requests.any { it.startsWith("/api/v1/tracks?") && it.contains("played_only=true") && it.contains("sort=last_played_at") })
                compose.onNodeWithTag("discovery-page").performScrollToNode(hasTestTag("discovery-added-song-256"))
                compose.waitUntil(10_000) { vm.controller != null }
                // On Pad the row centre is a separate artist link. Tap the song title.
                compose.onNodeWithTag("discovery-added-song-256").performTouchInput { click(Offset(width * .25f, center.y)) }
                compose.waitUntil(10_000) { vm.state.value.current?.id == "song-256" }
                assertEquals((251..256).reversed().map { "song-$it" }, vm.state.value.queue.map { it.trackId })
                capture("discovery-recently-added.png")
            } finally { compose.runOnIdle { vm.controller?.stop(); vm.controller?.clearMediaItems(); vm.repository.session.invalidate() } }
        }
    }

    @Test fun searchAndAlbumViewportKeepCountComplete() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                compose.runOnIdle { vm.navigate("search"); vm.search("步步") }
                ready(vm)
                compose.runOnIdle { vm.play(songs, 0) }
                compose.waitUntil(10_000) { vm.state.value.current?.id == songs.first().id }
                compose.runOnIdle { vm.controller!!.pause() }
                val samples = mutableListOf<Map<String, Any>>()
                fun sample(name: String) {
                    compose.onNodeWithTag("catalog-list").performScrollToIndex(0)
                    val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    compose.onNodeWithTag("catalog-count").assertIsDisplayed()
                        .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    assertEquals(1, layouts.single().lineCount)
                    val count = layouts.single()
                    assertFalse("$name count clipped: ${count.layoutInput.text} in ${count.size}, " +
                        "width=${count.didOverflowWidth}, height=${count.didOverflowHeight}", count.hasVisualOverflow)
                    val mini = compose.onNodeWithTag("mini-player").fetchSemanticsNode().boundsInRoot
                    val top = compose.onNodeWithTag("catalog-list").fetchSemanticsNode().boundsInRoot.top
                    val density = compose.activity.resources.displayMetrics.density
                    val rows = compose.onAllNodes(hasTestTagPrefix("catalog-item-")).fetchSemanticsNodes()
                    val complete = rows.count { it.boundsInRoot.top >= top && it.boundsInRoot.bottom <= mini.top && it.boundsInRoot.height >= 64 * density - 1 }
                    val toolbar = compose.onNodeWithTag("catalog-toolbar").fetchSemanticsNode().boundsInRoot
                    samples += mapOf("screen" to name, "complete_song_rows" to complete, "toolbar_height_dp" to toolbar.height / density,
                        "width_dp" to compose.activity.resources.configuration.screenWidthDp, "height_dp" to compose.activity.resources.configuration.screenHeightDp)
                    capture("$name.png")
                }
                sample("search-toolbar-full")
                compose.runOnIdle { vm.openAlbum(Album("album-v", "V", listOf("演唱者"), 12, null)) }
                compose.waitUntil(10_000) { vm.state.value.collectionId == "album-v" && !vm.state.value.loading }
                sample("album-toolbar-full")
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File) ?: context.getExternalFilesDir(null)!!
                directory.mkdirs(); File(directory, "toolbar-viewport.json").writeText(gson.toJson(samples))
            } finally { compose.runOnIdle { vm.controller?.stop(); vm.repository.session.invalidate() } }
        }
    }

    @Test fun jumpLoadsUnseenPageCanScrollBackAndPreservesAnchorAfterAlbum() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }; ready(vm)
                compose.onNodeWithContentDescription("下一页").assertDoesNotExist()
                compose.onNodeWithTag("alphabet-B").assertIsNotEnabled()
                compose.onNodeWithTag("alphabet-Z").performClick()
                compose.waitUntil(10_000) { vm.state.value.window.trackAt(160) != null }
                compose.onNodeWithTag("catalog-item-160").assertIsDisplayed()
                compose.onNodeWithTag("alphabet-Z").assertIsSelected()
                assertTrue(requests.any { it.startsWith("/api/v1/tracks?") && it.contains("offset=150") })
                compose.onNodeWithTag("catalog-list").performScrollToIndex(150)
                compose.waitUntil(10_000) { vm.state.value.window.trackAt(149) != null }
                compose.onNodeWithTag("catalog-item-149").assertIsDisplayed()
                compose.onNodeWithTag("alphabet-M").assertIsSelected()
                compose.onNodeWithTag("alphabet-Z").performClick()
                compose.onNodeWithContentDescription(uiString(R.string.track_actions_named, "Z 旋律 160")).performClick()
                compose.onNodeWithText(uiString(R.string.track_info)).performScrollTo().performClick()
                compose.onNodeWithTag("header-album").performScrollTo().performClick()
                compose.waitUntil(10_000) { vm.state.value.collectionId == "album-v" && !vm.state.value.loading }
                compose.onNodeWithTag("alphabet-rail").assertDoesNotExist()
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                ready(vm)
                compose.onNodeWithTag("catalog-item-160").assertIsDisplayed()
                capture("continuous-catalog-light.png")
                compose.runOnIdle { vm.settings.appearance("dark") }; capture("continuous-catalog-dark.png")
            } finally { compose.runOnIdle { vm.controller?.stop(); vm.repository.session.invalidate() } }
        }
    }

    @Test fun failedSliceDoesNotLoopRetriesOnTapAndStatisticsHideRail() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }; ready(vm)
                failRange.set(true)
                compose.onNodeWithTag("alphabet-Z").performClick()
                compose.waitUntil(10_000) { vm.state.value.rangeErrors.containsKey(150) }
                val attempts = requests.count { it.startsWith("/api/v1/tracks?") && it.contains("offset=150") }
                compose.waitForIdle()
                assertEquals(attempts, requests.count { it.startsWith("/api/v1/tracks?") && it.contains("offset=150") })
                failRange.set(false)
                compose.onNodeWithTag("catalog-placeholder-160").performClick()
                compose.waitUntil(10_000) { vm.state.value.window.trackAt(160) != null }
                compose.onNodeWithTag("catalog-item-160").assertIsDisplayed()
                compose.onNodeWithTag("catalog-list").performScrollToIndex(0)
                compose.onNodeWithTag("catalog-sort").performClick()
                compose.onNodeWithText(uiString(R.string.sort_plays)).performClick()
                compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.sort == "play_count" }
                compose.onNodeWithTag("alphabet-rail").assertDoesNotExist()
                compose.runOnIdle { vm.recent() }
                compose.waitUntil(10_000) { vm.state.value.kind == "recent" && !vm.state.value.loading }
                assertEquals("last_played_at", vm.state.value.sort)
                assertTrue(requests.last { it.startsWith("/api/v1/tracks?") && it.contains("played_only=true") }.contains("sort=last_played_at"))
                compose.onNodeWithTag("catalog-sort").performClick()
                compose.onNode(hasText(uiString(R.string.sort_track_name)) and hasClickAction()).performClick()
                compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.sort == "title" }
                val recentRequest = requests.last { it.startsWith("/api/v1/tracks?") && it.contains("played_only=true") }
                assertTrue(recentRequest.contains("sort=title"))
                assertFalse(recentRequest.contains("sort=last_played_at"))
            } finally { compose.runOnIdle { vm.repository.session.invalidate() } }
        }
    }

    @Test fun draggingJumpsBeforeReleaseAndAlbumArtistListsUseGlobalPositions() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                compose.runOnIdle { vm.navigate("library") }; ready(vm)
                compose.onNodeWithTag("alphabet-rail").performTouchInput {
                    down(Offset(center.x, height * .15f)); moveTo(Offset(center.x, height * 26.5f / 28f), delayMillis = 200)
                }
                compose.onNodeWithTag("alphabet-preview").assertIsDisplayed()
                compose.waitUntil(10_000) { vm.state.value.window.albumAt(160) != null }
                compose.onNodeWithTag("catalog-item-160").assertIsDisplayed()
                compose.onNodeWithTag("alphabet-rail").performTouchInput { up() }
                compose.waitUntil(10_000) { vm.state.value.window.albumAt(160) != null }
                compose.onNodeWithTag("catalog-item-160").assertIsDisplayed()
                compose.onNodeWithTag("alphabet-preview").assertDoesNotExist()
                compose.runOnIdle { vm.kind("artists") }; ready(vm)
                compose.onNodeWithTag("alphabet-Z").performClick()
                compose.waitUntil(10_000) { vm.state.value.window.artistAt(160) != null }
                compose.onNodeWithTag("catalog-item-160").assertIsDisplayed()
                compose.onNodeWithTag("catalog-list").performScrollToIndex(150)
                compose.waitUntil(10_000) { vm.state.value.window.artistAt(149) != null }
                compose.onNodeWithTag("catalog-item-149").assertIsDisplayed()
            } finally { compose.runOnIdle { vm.repository.session.invalidate() } }
        }
    }

    @Test fun searchEditorKeepsFocusAcrossDiscoverAndResultPages() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                compose.onNodeWithTag("catalog-search").performClick().performTextInput("许")
                compose.waitUntil(10_000) { vm.state.value.query == "许" && !vm.state.value.loading }
                compose.onNodeWithTag("catalog-search").assertIsFocused().performTextInput("嵩")
                compose.waitUntil(10_000) { vm.state.value.query == "许嵩" && !vm.state.value.loading }
                compose.onNodeWithTag("catalog-search").assertTextEquals("许嵩").assertIsFocused()
                compose.waitUntil(5_000) {
                    val insets = androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                    val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                    insets?.isVisible(ime) == true && insets.getInsets(ime).bottom > 0
                }
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("alphabet-rail").fetchSemanticsNodes().isEmpty() }
                compose.onNodeWithTag("alphabet-rail").assertDoesNotExist()
                capture("chinese-search-editor.png")
                compose.onNodeWithTag("catalog-search").performImeAction()
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("alphabet-rail").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription(uiString(R.string.clear_search)).performClick()
                compose.waitUntil(10_000) { vm.state.value.kind == "discover" && !vm.state.value.loading }
                compose.onNodeWithTag("catalog-search").assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString(""))).assertIsFocused()
            } finally { compose.runOnIdle { vm.repository.session.invalidate() } }
        }
    }

    @Test fun albumTitleOpensFullDetailsWithoutMovingTracks() {
        val title = "1989 (Big City Radio Release Special – Studio Sessions, Commentary and Bonus Tracks)"
        MockWebServer().use { server ->
            fixture(server, albumTitle = title, role = "listener")
            val vm = connect(server)
            try {
                compose.runOnIdle { vm.openAlbum(Album("album-v", title, listOf("演唱者"), 12, null)) }
                compose.waitUntil(10_000) { vm.state.value.collectionId == "album-v" && !vm.state.value.loading }
                val heading = compose.onNodeWithTag("album-title")
                heading.assertIsDisplayed().assertTextEquals(title)
                val collapsed = heading.fetchSemanticsNode().boundsInRoot.height
                capture("long-album-light.png")
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                heading.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
                assertEquals(2, layouts.single().layoutInput.maxLines)
                val firstTrack = compose.onNodeWithTag("track-title-0", useUnmergedTree = true)
                val before = firstTrack.fetchSemanticsNode().boundsInRoot
                val tracks = mutableListOf(before.top)
                val play = compose.onNodeWithTag("catalog-play-all")
                val buttons = mutableListOf(play.fetchSemanticsNode().boundsInRoot.top)
                compose.mainClock.autoAdvance = false
                try {
                    heading.performClick()
                    repeat(35) {
                        compose.mainClock.advanceTimeByFrame()
                        tracks += firstTrack.fetchSemanticsNode().boundsInRoot.top
                        buttons += play.fetchSemanticsNode().boundsInRoot.top
                    }
                } finally { compose.mainClock.autoAdvance = true }
                val drift = MotionAssertions.staysPut("first track", tracks, 1f) +
                    MotionAssertions.staysPut("play all", buttons, 1f)
                assertTrue("$drift", drift.isEmpty())
                compose.onNodeWithTag("album-full-title").assertTextEquals(title)
                compose.onNodeWithTag("album-edit").assertDoesNotExist()
                compose.runOnIdle { vm.settings.appearance("dark") }
                capture("long-album-detail-dark.png")
                compose.onNodeWithContentDescription(uiString(R.string.info_copy_album)).performClick()
                val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
                assertEquals(title, compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() })
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                assertEquals(collapsed, heading.fetchSemanticsNode().boundsInRoot.height, 1f)
                assertEquals(before, firstTrack.fetchSemanticsNode().boundsInRoot)
                compose.onNodeWithTag("album-info").performClick()
                compose.onNodeWithTag("album-select").performScrollTo().performClick()
                compose.onNodeWithTag("catalog-exit-selection").assertIsDisplayed().performClick()
            } finally { compose.runOnIdle { vm.settings.appearance("light"); vm.repository.session.invalidate() } }
        }
    }

    @Test fun compactAlbumAndNestedNavigationReturnToPlayerWithLyrics() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                compose.runOnIdle { vm.openAlbum(Album("album-v", "V", listOf("演唱者"), 12, null)) }
                compose.waitUntil(10_000) { vm.state.value.collectionId == "album-v" && !vm.state.value.loading && vm.controller != null }
                compose.runOnIdle { vm.play(albumSongs, 0) }
                compose.waitUntil(10_000) { vm.state.value.current?.id == albumSongs.first().id }
                compose.runOnIdle { vm.controller!!.pause() }
                compose.onNodeWithText("0 次 · 0 分钟").assertDoesNotExist()
                val mini = compose.onNodeWithTag("mini-player").fetchSemanticsNode().boundsInRoot
                val listTop = compose.onNodeWithTag("catalog-list").fetchSemanticsNode().boundsInRoot.top
                compose.onNodeWithTag("track-subtitle-0", useUnmergedTree = true).assertDoesNotExist()
                val rowHeight = compose.onNodeWithTag("catalog-item-0").fetchSemanticsNode().boundsInRoot.height
                assertTrue(rowHeight >= 48 * compose.activity.resources.displayMetrics.density)
                val fullyVisible = compose.onAllNodes(hasTestTagPrefix("catalog-item-")).fetchSemanticsNodes().count {
                    it.boundsInRoot.top >= listTop && it.boundsInRoot.bottom <= mini.top && it.boundsInRoot.height >= rowHeight - 1
                }
                // Budget the requested cover and toolbar before counting complete rows.
                val density = compose.activity.resources.displayMetrics.density
                val pad = compose.onNodeWithTag("bottom-navigation").isDisplayed().not()
                val header = compose.onNodeWithTag("album-detail").fetchSemanticsNode().boundsInRoot
                val split = pad && compose.activity.resources.configuration.screenWidthDp >= 840
                val headerLimit = (if (split) 0 else if (pad) 136 else 104) * density
                if (split) {
                    val list = compose.onNodeWithTag("catalog-list").fetchSemanticsNode().boundsInRoot
                    assertTrue("Album must sit beside songs", header.right <= list.left)
                    assertTrue(compose.onNodeWithTag("album-artwork").fetchSemanticsNode().boundsInRoot.width > 120 * density)
                } else assertTrue("Unexpected album header height: $header", header.height <= headerLimit + 1)
                val available = mini.top - listTop - headerLimit - (if (pad) 88 else 48) * density
                val expected = (available / rowHeight).toInt().coerceAtMost(6)
                assertTrue("Expected $expected full rows; actual=$fullyVisible", fullyVisible >= expected)
                capture("compact-album-light.png")
                compose.onNodeWithTag("catalog-more").assertDoesNotExist()
                compose.onNodeWithTag("album-download").assertIsDisplayed()
                compose.onNodeWithTag("catalog-global-more").assertDoesNotExist()
                compose.onNodeWithTag("album-info").performClick()
                compose.onNodeWithTag("catalog-ask-assistant").performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.lyrics_scan)).assertDoesNotExist()
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                compose.onNodeWithTag("album-info-sheet").assertDoesNotExist()
                assertEquals("album-v", vm.state.value.collectionId)
                val depth = vm.state.value.navigationDepth
                compose.onNodeWithTag("track-action-0").performClick()
                compose.onNodeWithText(uiString(R.string.track_info)).performScrollTo().performClick()
                compose.onNodeWithTag("header-album").performScrollTo().performClick()
                compose.onNodeWithTag("album-full-title").assertTextEquals("V")
                compose.onNodeWithContentDescription(uiString(R.string.back)).performClick()
                compose.onNodeWithTag("music-sheet-title").assertTextEquals(albumSongs.first().title)
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                assertEquals(depth, vm.state.value.navigationDepth)
                val beforeRefresh = requests.count { it.startsWith("/api/v1/albums/album-v/tracks?") }
                compose.onNodeWithTag("catalog-list").performTouchInput { swipeDown(startY = 40f, endY = 650f, durationMillis = 600) }
                compose.waitUntil(10_000) { requests.count { it.startsWith("/api/v1/albums/album-v/tracks?") } > beforeRefresh && !vm.state.value.loading }
                compose.onNodeWithTag("mini-player-open").performClick()
                // Wide players already show the lyrics beside the artwork.
                val tablet = compose.onNodeWithTag("player-tablet").isDisplayed()
                val player = compose.onNodeWithTag(if (tablet) "player-tablet" else "player-phone")
                if (tablet) compose.onNodeWithTag("player-visual-stage-tablet").assertIsDisplayed()
                else compose.onNodeWithTag("player-visual-stage").performClick()
                compose.onNodeWithTag("player-album").assertIsDisplayed()
                val queue = vm.state.value.queue.map { it.entryId }
                compose.onNodeWithTag("player-album").performClick()
                compose.waitUntil(10_000) { vm.state.value.navigationDepth == 2 && !vm.state.value.loading }
                player.assertDoesNotExist()
                compose.runOnIdle { vm.openArtist(Artist("artist-0", "艺人", 257, null)) }
                compose.waitUntil(10_000) { vm.state.value.collection == "artists" && !vm.state.value.loading }
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                player.assertDoesNotExist()
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                player.assertIsDisplayed()
                val playerBack = if (compose.onAllNodesWithContentDescription("返回封面").fetchSemanticsNodes().isNotEmpty()) "返回封面" else uiString(R.string.player_collapse)
                compose.onNodeWithContentDescription(playerBack).assertIsDisplayed()
                assertEquals(queue, vm.state.value.queue.map { it.entryId })
                failAlbum.set(true)
                compose.onNodeWithTag("player-album").performClick()
                compose.waitUntil(10_000) { vm.state.value.mutationMessage != null }
                player.assertIsDisplayed()
                assertEquals(queue, vm.state.value.queue.map { it.entryId })
                capture("player-album-origin.png")
            } finally { compose.runOnIdle { vm.controller?.stop(); vm.repository.session.invalidate() } }
        }
    }

    @Test fun songListSizeSettingsPersistAndKeepTheSameScrolledQueue() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }; ready(vm)
                compose.waitUntil(10_000) { vm.controller != null }
                compose.runOnIdle { vm.play(songs.take(3), 0) }
                compose.waitUntil(10_000) { vm.state.value.current?.id == songs.first().id && vm.state.value.queue.size == 3 && compose.runOnIdle { vm.controller!!.playbackState == androidx.media3.common.Player.STATE_READY } }
                compose.runOnIdle { vm.controller!!.pause(); vm.controller!!.seekTo(1500) }
                compose.waitUntil(10_000) { compose.runOnIdle { vm.controller!!.currentPosition >= 1500 } }
                val baseline = compose.runOnIdle { vm.controller!!.currentPosition }
                val queue = vm.state.value.queue.map { it.entryId }
                val route = vm.state.value.contentKey
                assertSongRowSize(0, SongListSize.MEDIUM)
                val current = compose.onNodeWithTag("track-title-0", true).fetchSemanticsNode().boundsInRoot
                val next = compose.onNodeWithTag("track-title-1", true).fetchSemanticsNode().boundsInRoot
                assertEquals("The waveform must not shift the title", next.left, current.left, 1f)
                compose.onNode(hasTestTag("playback-indicator") and hasAnyAncestor(hasTestTag("catalog-item-0")), true).assertIsDisplayed()
                capture("song-list-medium-top.png")
                compose.onNodeWithTag("catalog-list").performScrollToIndex(61)
                compose.waitUntil(10_000) { vm.state.value.window.trackAt(60) != null }
                assertSongRowSize(60, SongListSize.MEDIUM)
                capture("song-list-medium-scrolled.png")
                listOf(SongListSize.SMALL, SongListSize.LARGE, SongListSize.MEDIUM).forEach { size ->
                    compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
                    compose.onNodeWithTag("setting-category-appearance").performClick()
                    compose.onNodeWithTag("setting-song-list-size").performScrollTo().performClick()
                    if (size == SongListSize.SMALL) capture("song-list-size-settings.png")
                    compose.onNodeWithText(compose.activity.getString(com.wildstring.app.ui.songListSizeLabel(size))).performClick()
                    compose.onNodeWithTag("mini-player").assertIsDisplayed()
                    assertEquals(size, vm.settings.state.value.songListSize)
                    compose.waitUntil(5_000) {
                        val reopened = AppSettings(InstrumentationRegistry.getInstrumentation().targetContext)
                        reopened.bindAccount(vm.repository.session.activeServerId, vm.repository.session.account?.id)
                        reopened.state.value.songListSize == size
                    }
                    val split = compose.onNodeWithTag("settings-two-pane").isDisplayed()
                    compose.onNodeWithTag("settings-back").performClick()
                    if (!split) compose.onNodeWithTag("settings-back").performClick()
                    compose.onNodeWithTag("catalog-item-60").assertIsDisplayed()
                    assertSongRowSize(60, size)
                    assertEquals(compose.onNodeWithTag("catalog-list").fetchSemanticsNode().boundsInRoot.top,
                        compose.onNodeWithTag("catalog-item-60").fetchSemanticsNode().boundsInRoot.top, 1f)
                    assertEquals(route, vm.state.value.contentKey)
                    assertEquals(queue, vm.state.value.queue.map { it.entryId })
                    compose.runOnIdle {
                        assertFalse(vm.controller!!.isPlaying)
                        assertEquals(baseline, vm.controller!!.currentPosition)
                    }
                    compose.onNodeWithContentDescription("下一页").assertDoesNotExist()
                    compose.onNodeWithText("0 次 · 0 分钟").assertDoesNotExist()
                    capture("song-list-${size.key}.png")
                }
            } finally { compose.runOnIdle { vm.settings.songListSize(SongListSize.MEDIUM); vm.controller?.stop(); vm.repository.session.invalidate() } }
        }
    }

    private fun assertSongRowSize(index: Int, size: SongListSize) {
        compose.waitForIdle()
        val density = compose.activity.resources.displayMetrics.density
        val row = compose.onNodeWithTag("catalog-item-$index").fetchSemanticsNode().boundsInRoot
        val cover = compose.onNodeWithTag("track-cover-$index", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val action = compose.onNodeWithTag("track-action-$index", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag("track-title-$index", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(size.rowDp * density, row.height, 1f)
        assertEquals(size.coverDp * density, cover.width, 1f)
        assertEquals(size.coverDp * density, cover.height, 1f)
        assertEquals(row.center.y, cover.center.y, 1f)
        assertEquals(row.center.y, action.center.y, 1f)
        assertEquals(cover.right + 14 * density, title.left, 1f)
        assertTrue(action.width >= 48 * density - 1)
        assertTrue(action.height >= 48 * density - 1)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("track-title-$index", useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(size.titleSp.toFloat(), layouts.single().layoutInput.style.fontSize.value, .01f)
        assertEquals(1, layouts.single().layoutInput.maxLines)
        assertEquals(androidx.compose.ui.text.style.TextOverflow.Ellipsis, layouts.single().layoutInput.overflow)
        if (compose.onNodeWithTag("track-duration-$index", true).isDisplayed()) {
            compose.onNode(hasText("演唱者") and hasAnyAncestor(hasTestTag("track-artist-$index")), true).assertIsDisplayed()
            compose.onNodeWithTag("track-subtitle-$index", true).assertDoesNotExist()
        } else compose.onNodeWithTag("track-subtitle-$index", true).assertTextEquals("演唱者")
        val viewport = compose.onNodeWithTag("catalog-list").fetchSemanticsNode().boundsInRoot
        val fullRows = compose.onAllNodes(hasTestTagPrefix("catalog-item-")).fetchSemanticsNodes().count {
            it.boundsInRoot.top >= viewport.top && it.boundsInRoot.bottom <= viewport.bottom && it.boundsInRoot.height >= size.rowDp * density - 1
        }
        android.util.Log.i("SongListSizingTest", "size=${size.key} anchor=$index fullyVisible=$fullRows rowDp=${row.height / density}")
    }

    private fun hasTestTagPrefix(prefix: String) = SemanticsMatcher("tag starts with $prefix") {
        it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }

    @Test fun multiDiscTitlesRemainVisualAndSortingMatchesThePlaybackQueue() {
        multiDisc.set(true)
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                compose.runOnIdle { vm.openAlbum(Album("album-v", "双碟专辑", listOf("演唱者"), 12, null)); vm.sort("track_number") }
                compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.discs.size == 2 }
                compose.onNodeWithTag("disc-heading-1").assertIsDisplayed()
                capture("disc-title-android.png")
                compose.onNodeWithTag("catalog-list").performScrollToIndex(7)
                compose.onNodeWithTag("disc-heading-2").assertIsDisplayed()
                compose.runOnIdle { vm.playCollection("album-song-6") }
                compose.waitUntil(10_000) { vm.state.value.queue.size == 12 && vm.state.value.current?.id == "album-song-6" }
                compose.runOnIdle { vm.controller!!.seekToNextMediaItem() }
                compose.waitUntil(10_000) { vm.state.value.current?.id == "album-song-7" }
                assertEquals(listOf("album-song-6", "album-song-7"), vm.state.value.queue.drop(5).take(2).map { it.trackId })
                compose.runOnIdle { vm.sort("name"); vm.toggleSortOrder() }
                compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.sort == "name" && vm.state.value.order == "desc" }
                compose.onNodeWithTag("disc-heading-1").assertDoesNotExist()
                compose.onNodeWithTag("disc-heading-2").assertDoesNotExist()
                assertEquals(CatalogSort("name", "desc"), vm.settings.catalogSort(vm.repository.session.cacheScope(), "album-tracks"))
                assertTrue(requests.last { it.startsWith("/api/v1/albums/album-v/tracks?") }.contains("order=desc"))
                compose.runOnIdle { vm.playCollection() }
                compose.waitUntil(10_000) { vm.state.value.current?.id == albumSongs.sortedByDescending { it.title }.first().id }
            } finally { compose.runOnIdle { vm.controller?.pause(); vm.sort("track_number") } }
        }
    }

    @Test fun alphabetRailClearsCoversInGridAndListAndCapturesBothThemes() {
        MockWebServer().use { server ->
            fixture(server); val vm = connect(server)
            try {
                val density = compose.activity.resources.displayMetrics.density
                // The rail must sit outside every item of the visible row, not only the leftmost one.
                fun assertClear(itemTags: List<String>) {
                    val rail = compose.onNodeWithTag("alphabet-rail").fetchSemanticsNode().boundsInRoot
                    val letter = compose.onNodeWithTag("alphabet-visual-A", true).fetchSemanticsNode().boundsInRoot
                    assertEquals(48 * density, rail.width, 1f)
                    assertEquals(28 * density, letter.width, 1f)
                    itemTags.forEach { tag ->
                        val item = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
                        assertTrue("$tag ends at ${item.right} but the rail starts at ${rail.left}",
                            item.right <= rail.left + 1 && item.right <= letter.left - 4 * density + 1)
                    }
                }
                fun theme(mode: String) {
                    compose.runOnIdle { vm.settings.appearance(mode) }
                    compose.waitUntil(5_000) { vm.settings.state.value.appearance == mode }
                    compose.waitForIdle()
                }
                compose.runOnIdle { vm.navigate("library") }
                ready(vm)
                theme("dark")
                compose.onNodeWithTag("album-grid").performScrollToIndex(0)
                // However many columns the window fits, the rightmost item of the first row must clear the rail.
                val firstRow = compose.onNodeWithTag("catalog-item-0").fetchSemanticsNode().boundsInRoot
                assertClear(compose.onAllNodes(hasTestTagPrefix("catalog-item-")).fetchSemanticsNodes()
                    .filter { kotlin.math.abs(it.boundsInRoot.top - firstRow.top) < 2 * density }
                    .maxBy { it.boundsInRoot.right }.let { rightmost ->
                        val name = rightmost.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
                        listOf("catalog-item-0", name).filter { it != "catalog-item-" }.distinct()
                    })
                capture("alphabet-albums-dark.png")
                theme("light")
                capture("alphabet-albums-light.png")
                compose.mainClock.advanceTimeBy(3_000)
                capture("alphabet-albums-idle-light.png")
                compose.runOnIdle { vm.kind("tracks") }
                ready(vm)
                compose.onNodeWithTag("catalog-list").performScrollToIndex(0)
                assertClear(listOf("catalog-item-0", "catalog-item-6"))
                capture("alphabet-songs-light.png")
                theme("dark")
                capture("alphabet-songs-dark.png")
                compose.onNodeWithTag("alphabet-M").performClick()
                compose.waitUntil(10_000) { vm.state.value.window.trackAt(110) != null }
                compose.onNodeWithTag("catalog-item-110").assertIsDisplayed()
                compose.onNodeWithTag("alphabet-M").assertIsSelected()
                capture("alphabet-songs-active-dark.png")
            } finally { compose.runOnIdle { vm.settings.appearance("light"); vm.repository.session.invalidate() } }
        }
    }

    @Test fun songSelectionConfirmsLargeOfflineRequestsBeforeEnqueue() {
        MockWebServer().use { server ->
            val added = CopyOnWriteArrayList<String>()
            fixture(server, selectionAdds = added)
            val vm = connect(server)
            val downloads = vm.repository.downloads
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                ready(vm)
                compose.onNodeWithTag("catalog-more").assertDoesNotExist()
                compose.onNodeWithTag("alphabet-M").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("track-title-110", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                val first = compose.onNodeWithTag("catalog-item-110")
                val before = first.fetchSemanticsNode().boundsInRoot
                capture("inline-selection-before-light.png")
                first.performTouchInput { longClick() }
                first.assertIsOn()
                assertEquals(before, first.fetchSemanticsNode().boundsInRoot)
                capture("inline-selection-light.png")

                compose.onNodeWithTag("alphabet-Z").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("track-title-160", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                val later = compose.onNodeWithTag("catalog-item-160")
                later.performClick().assertIsOn()
                compose.onNodeWithText(uiString(R.string.pl_tools_selected_count, 2)).assertIsDisplayed()
                val afterJump = later.fetchSemanticsNode().boundsInRoot
                compose.onNodeWithTag("catalog-select-all").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText(uiString(R.string.pl_tools_selected_count, 257)).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("catalog-download-selection").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.offline_confirm_title, 257)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.offline_confirm_title, 257)).assertIsDisplayed()
                assertTrue(downloads.entries.value.isEmpty())
                compose.onNodeWithText(uiString(R.string.cancel)).performClick()
                assertTrue(downloads.entries.value.isEmpty())
                later.assertIsOn()
                assertEquals(afterJump, later.fetchSemanticsNode().boundsInRoot)
                compose.onNodeWithTag("catalog-exit-selection").performClick()
                assertEquals(afterJump, later.fetchSemanticsNode().boundsInRoot)

                compose.runOnIdle { vm.settings.appearance("dark") }
                compose.onNodeWithTag("track-action-160").performClick()
                compose.onNodeWithText(uiString(R.string.track_select_multiple)).performScrollTo().performClick()
                later.assertIsOn()
                capture("inline-selection-dark.png")
                compose.onNodeWithContentDescription(uiString(R.string.playlist_add)).performClick()
                compose.onNodeWithText("多选测试歌单").performClick()
                compose.waitUntil(10_000) { added == listOf("song-160") && !vm.state.value.loading }
                compose.onNodeWithTag("catalog-select-all").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText(uiString(R.string.pl_tools_selected_count, 257)).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("catalog-download-selection").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.offline_download_count, 257)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.offline_download_count, 257)).performClick()
                compose.waitUntil(15_000) { downloads.entries.value.size == 257 }
            } finally {
                compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.appearance("system") }
            }
        }
    }
}
