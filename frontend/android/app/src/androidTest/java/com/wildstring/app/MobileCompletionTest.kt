package com.wildstring.app

import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.cast.DirectDlnaDiscovery
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicPlayMode
import com.wildstring.app.ui.MusicViewModel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** New phone workflows exercise real Compose controls, Media3 playback and private files. */
class MobileCompletionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val gson = Gson()
    private fun dismissKeyboard() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val info = automation.serviceInfo
        val previous = info.flags
        try {
            info.flags = info.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = info
            if (automation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }) {
                // A disappearing dialog can leave a stale IME accessibility window.
                // Global BACK then navigates the app instead of hiding that keyboard.
                compose.runOnUiThread {
                    val focused = if (android.os.Build.VERSION.SDK_INT >= 29) android.view.inspector.WindowInspector.getGlobalWindowViews()
                        .firstOrNull { it.isAttachedToWindow && it.hasWindowFocus() } else null
                    val view = focused ?: compose.activity.window.decorView
                    androidx.core.view.ViewCompat.getWindowInsetsController(view)?.hide(androidx.core.view.WindowInsetsCompat.Type.ime())
                }
                compose.waitUntil(5_000) { automation.windows.none { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
                automation.waitForIdle(300, 5_000)
            }
        } finally { info.flags = previous; automation.serviceInfo = info }
        compose.waitForIdle()
    }
    private fun capture(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // Semantics can precede the compositor frame in the emulator.
        instrumentation.uiAutomation.waitForIdle(500, 5_000)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { java.io.File(it) }
            ?: instrumentation.targetContext.getExternalFilesDir(null)!!
        directory.mkdirs(); java.io.File(directory, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    }
    private class Fixture(val count: Int = 3) : java.io.Closeable {
        val server = MockWebServer()
        val failPage = AtomicBoolean(false)
        val dailyTracks = mutableListOf(0)
        var cachedDailyStatus = 200
        val holdCollection = AtomicBoolean(false)
        val releaseCollection = CountDownLatch(1)
        val headCode = AtomicInteger(200)
        val disconnected = AtomicBoolean(false)
        val requests = ConcurrentLinkedQueue<String>()
        val mutations = ConcurrentLinkedQueue<Pair<String, String>>()
        val playlistReplies = ConcurrentLinkedQueue<MockResponse>()
        val handoffEvents = ConcurrentLinkedQueue<String>()
        @Volatile var hiddenChapter = false
        @Volatile var bookStatus = 200
        val slow = AtomicBoolean(false)
        val showSuggestions = AtomicBoolean(false)
        val failLyrics = AtomicBoolean(false)
        val applied = AtomicBoolean(false)
        val rejected = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val failRejection = AtomicBoolean(false)
        val slowCatalog = AtomicBoolean(false)
        val aacDownloads = AtomicBoolean(false)
        val deletedPlaylist = AtomicBoolean(false)
        val holdPlaylistDetails = AtomicBoolean(false)
        val playlistDetailsRequested = CountDownLatch(1)
        val releasePlaylistDetails = CountDownLatch(1)
        var snapshot = """{"version":0,"device_id":"","track_ids":[],"index":0,"position_ms":0,"mode":"sequential","updated_at":null,"playback_state":"unknown","paused_at":null,"handoff_supported":true,"handoff_eligible":false}"""
        @Volatile var resumeAfterSnapshot: String? = null
        val latchTimedOut = AtomicBoolean(false)
        @Volatile var playbackStateRequested: CountDownLatch? = null
        @Volatile var releasePlaybackStateGet: CountDownLatch? = null
        fun holdNextPlaybackStateGet(): Pair<CountDownLatch, CountDownLatch> {
            val requested = CountDownLatch(1)
            val release = CountDownLatch(1)
            playbackStateRequested = requested
            releasePlaybackStateGet = release
            return requested to release
        }
        @Volatile var trackRequested: CountDownLatch? = null
        @Volatile var releaseTrackGet: CountDownLatch? = null
        fun holdNextTrackGet(): Pair<CountDownLatch, CountDownLatch> {
            val requested = CountDownLatch(1)
            val release = CountDownLatch(1)
            trackRequested = requested
            releaseTrackGet = release
            return requested to release
        }
        var importSettings = """{"version":1,"enabled":false,"interval_seconds":60,"stable_seconds":120,"download_policy":{"wait_for_album":true,"partial_suffixes":[".part",".tmp"]}}"""
        var lyrics = "第一句\n第二句"
        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        fun track(index: Int) = """{"id":"completion-$index","library_id":"music","title":"手机测试歌曲 $index","artists":["测试艺人"],"album":"手机测试专辑","duration_ms":12000,"has_cover":false,"loved":false,"format":"mp3","status":"available","play_count":2,"listened_ms":6000,"last_played_at":"2026-10-17T00:00:00Z"}"""
        fun reviewPage(): String {
            val rows = com.google.gson.JsonArray()
            (0..1).forEach { n ->
                val row = JsonParser.parseString("""{"id":"completion-$n","title":"手机测试歌曲 $n","album":"手机测试专辑","album_id":"review-album","artists":["测试艺人"],"has_cover":false,"metadata_version":1,"current":{"title":"手机测试歌曲 $n","album":"人工专辑"},"original":{"title":"原始","album":"文件专辑"},"overrides":{"album":"人工专辑"},"suggestions":[]}""").asJsonObject
                if (!applied.get()) row.add("suggestions", JsonParser.parseString("""[{"id":"pending-$n","metadata_version":1,"provider":"musicbrainz","fields":{"title":"建议标题","album":"建议专辑"},"candidate_digest":"${"a".repeat(64)}","cover_url":"https://coverartarchive.org/candidate.jpg","duplicate_count":2,"match":{"score":0.98}},{"id":"stale-$n","metadata_version":0,"provider":"lastfm","fields":{"title":"过期建议"},"candidate_digest":"${"b".repeat(64)}","match":{}}]"""))
                val suggestions = row.getAsJsonArray("suggestions")
                for (i in suggestions.size() - 1 downTo 0) if (suggestions[i].asJsonObject.text("id") in rejected) suggestions.remove(i)
                rows.add(row)
            }
            return JsonParser.parseString("""{"album_id":"review-album","provider_names":{"musicbrainz":"MusicBrainz","lastfm":"Last.fm"},"limit":500,"offset":0,"total":2}""").asJsonObject.apply { add("items", rows) }.toString()
        }
        var manual = """{"id":"manual","name":"测试歌单","kind":"manual","version":1,"track_count":3,"cover_track_id":null}"""
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!; val path = url.encodedPath
                    requests += request.method + " " + path + "?" + url.encodedQuery.orEmpty()
                    fun json(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
                    val user = """{"id":"completion-user","username":"mobile-admin","profile":"owner","enabled":true,"version":1}"""
                    if (path.endsWith("/agent/access")) return json("""{"enabled":true}""")
                    if (path.endsWith("/agent/connections")) return json("""{"items":[{"id":"test","name":"测试","model":"test","enabled":true}],"total":1}""")
                    if (path.endsWith("/auth/status")) { val authenticated = request.getHeader("Cookie")?.contains("wildstring_session=completion") == true; return json("""{"configured":true,"authenticated":$authenticated,"user":${if (authenticated) user else "null"}}""") }
                    if (path.endsWith("/auth/login")) return json(user).setHeader("Set-Cookie", "wildstring_session=completion; Path=/; Max-Age=3600; HttpOnly")
                    if (request.method in listOf("POST", "PUT", "DELETE")) mutations += path to request.body.clone().readUtf8()
                    if (path.endsWith("/manage/intake/settings")) {
                        if (request.method == "PUT") { val value = JsonParser.parseString(request.body.readUtf8()).asJsonObject; value.addProperty("version", value.get("version").asInt + 1); importSettings = value.toString() }
                        return json(importSettings)
                    }
                    if (path.endsWith("/auth/logout")) return MockResponse().setResponseCode(204)
                    if (path.endsWith("/libraries")) return json("""[{"kind":"music","id":"music","name":"合成曲库","role":"editor","displayed":true}]""")
                    if (path.endsWith("/sharing")) return json("""{"spaces":[{"kind":"music","id":"music","name":"合成曲库","role":"editor","displayed":true,"storage_mode":"copy"}]}""")
                    if (path.endsWith("/missing-tracks")) return json("""{"items":[],"total":0,"offset":0,"limit":50}""")
                    if (path.endsWith("/podcasts/queue")) return json("""{"version":2,"items":[{"episode_id":"ep"},{"episode_id":"next"}]}""")
                    if (path.endsWith("/podcasts/series") || path.endsWith("/episodes/ep") || path.endsWith("/episodes/next")) {
                        val show = PodcastSummary("series", "合成节目", feedUrl = "https://example.invalid/feed")
                        val episode = PodcastEpisode("ep", show.id, "guid", "待播单集", audioUrl = "https://example.invalid/test.mp3", durationSeconds = 12)
                        val next = episode.copy(id = "next", title = "后续单集")
                        return json(Gson().toJson(when {
                            path.endsWith("/series") -> PodcastDetail(show, listOf(episode, next))
                            path.endsWith("/next") -> next
                            else -> episode
                        }))
                    }
                    if (path.endsWith("/books/book")) return json("""{"id":"book","title":"合成有声书","has_audiobook":true,"library_id":"lib"}""").setResponseCode(bookStatus)
                    if (path.endsWith("/books/book/audiobook")) return json("""{"chapters":[
                        {"chapter_index":0,"file_index":0,"title":"开篇","start_file_ms":0,"end_file_ms":3000},
                        {"chapter_index":1,"file_index":0,"title":"第二章","start_file_ms":3000,"end_file_ms":12000,"hidden":$hiddenChapter}]}""")
                    if (path.endsWith("/episodes/ep/progress") || path.endsWith("/books/book/listening-progress")) {
                        if (request.method == "PUT") {
                            val payload = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            handoffEvents.add(request.getHeader("X-Wildstring-Handoff").orEmpty() + ":" + payload.text("event"))
                            payload.addProperty("episode_id", "ep")
                            payload.addProperty("version", 2 + handoffEvents.size)
                            return json(payload.toString())
                        }
                        if (path.endsWith("/listening-progress")) return json("""{"version":2,"chapter_index":1,"chapter_position_ms":2000,"playback_rate":1.5}""")
                        return json("""{"episode_id":"ep","version":2,"device_id":"web","session_id":"remote-session","position_seconds":3,"duration_seconds":12}""")
                    }
                    if (path.endsWith("/playback/state")) {
                        if (request.method == "PUT") { val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject; assertFalse(body.has("updated_at")); if (body["version"].asInt != JsonParser.parseString(snapshot).asJsonObject["version"].asInt) return json("""{"detail":"playback_version_conflict"}""").setResponseCode(409); body.addProperty("version", body["version"].asInt + 1); body.addProperty("updated_at", java.time.Instant.now().toString()); body.addProperty("handoff_supported", true)
                            val previous = JsonParser.parseString(snapshot).asJsonObject
                            val paused = body.text("playback_state") == "paused"
                            if (paused) body.addProperty("paused_at", if (previous.text("playback_state") == "paused" && previous.text("device_id") == body.text("device_id")) previous.text("paused_at") else java.time.Instant.now().toString())
                            else body.add("paused_at", com.google.gson.JsonNull.INSTANCE)
                            body.addProperty("handoff_eligible", paused && body.getAsJsonArray("track_ids").size() > 0)
                            snapshot = body.toString() }
                        if (request.method == "GET") {
                            val requested = playbackStateRequested
                            val release = releasePlaybackStateGet
                            if (requested != null && release != null) {
                                playbackStateRequested = null
                                releasePlaybackStateGet = null
                                requested.countDown()
                                if (!release.await(8, TimeUnit.SECONDS)) latchTimedOut.set(true)
                            }
                        }
                        val response = json(snapshot)
                        if (request.method == "GET") resumeAfterSnapshot?.let { snapshot = it; resumeAfterSnapshot = null }
                        return response
                    }
                    if (path.endsWith("/recommendations/preferences")) return json("""{
                        "version":1,"use_ai":false,"use_lastfm":false,"count":20,
                        "source_capabilities":{
                            "sources":["personal","community","discovery","revisit","lastfm_similar","lastfm_charts","lastfm_tags"],
                            "external_sources":["lastfm_charts","lastfm_tags","lastfm_artists","lastfm_similar"]
                        }
                    }""")
                    if (path.endsWith("/recommendations/daily/cached") && cachedDailyStatus != 200) return MockResponse().setResponseCode(cachedDailyStatus)
                    if (path.contains("/recommendations/daily")) {
                        val items = dailyTracks.joinToString(",") { """{"track":${track(it)},"reason":"久未重听"}""" }
                        return json("""{"id":"daily","date":"${java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))}","engine":"local","items":[$items]}""")
                    }
                    if (path.endsWith("/ai/discover")) return json("""{"title":"手机 AI 歌单","mode":"local","warning":"ai_unavailable_local_fallback","items":[{"track":${track(1)},"reason":"本地检索"}]}""")
                    if (path.endsWith("/recommendations/feedback") || path.endsWith("/listening")) return json("{}")
                    if (path.endsWith("/listening/summary")) return json("""{"play_count":8,"listened_ms":120000,"tracks_played":3,"favorites":1}""")
                    if (path.endsWith("/lastfm")) return json("""{"configured":false,"connected":false,"scrobble":false,"now_playing":false,"version":1}""")
                    if (path.endsWith("/agent/metadata-review/albums")) return json("""{"items":[{"id":"review-album","title":"手机测试专辑","artists":["测试艺人"],"count":2}],"total":1}""")
                    if (path.endsWith("/agent/metadata-review/reject")) {
                        if (failRejection.getAndSet(false)) return json("""{"detail":"metadata_candidate_changed"}""").setResponseCode(409)
                        rejected.add(JsonParser.parseString(request.body.readUtf8()).asJsonObject.text("suggestion_id"))
                        return json("""{"status":"ignored","ignored_count":2,"already_ignored":false}""")
                    }
                    if (path.endsWith("/agent/metadata-review/accept")) { applied.set(true); return json("""{"status":"applied","draft":{"id":"receipt"}}""") }
                    if (path.endsWith("/agent/metadata-review")) return json(reviewPage()).setBodyDelay(500, TimeUnit.MILLISECONDS)
                    if (path.contains("/manage/")) return when {
                        path.endsWith("/overview") -> json("""{"counts":{"tracks":3,"size_bytes":1000},"albums":1,"artists":1}""")
                        path.endsWith("/intake/settings") -> json("""{"version":1,"enabled":false,"interval_seconds":60,"stable_seconds":120}""")
                        (path.endsWith("/intake/items") || path.endsWith("/jobs")) && request.method == "GET" -> json("""{"items":[],"total":0,"limit":20,"offset":0}""")
                        path.endsWith("/jobs") && request.method == "POST" -> json("""{"id":"test-job","kind":"import","status":"queued","full":false}""").setResponseCode(202)
                        path.endsWith("/metadata") -> json("""{"track_id":"completion-0","version":1,"observed":{"title":"原始"},"overrides":{"album":"人工专辑"},"effective":{"title":"手机测试歌曲 0","artists":["测试艺人"],"album":"人工专辑","album_artists":[],"vocalists":[],"lyricists":[],"composers":[],"arrangers":[],"track_number":1,"disc_number":null}}""")
                        path.endsWith("/lyrics/preview") -> json("""{"kind":"plain","source":"user","lines":[{"time_ms":null,"text":"预览"}]}""")
                        path.endsWith("/lyrics") -> { if (request.method == "PUT" && failLyrics.get()) return json("{\"detail\":\"lyrics_version_conflict\"}").setResponseCode(409); if (request.method == "PUT") lyrics = JsonParser.parseString(request.body.readUtf8()).asJsonObject["text"].asString; json("""{"track_id":"completion-0","version":1,"file_version":"${"a".repeat(64)}","text":${Gson().toJson(lyrics)},"effective":{"kind":"plain","lines":[]}}""") }
                        path.endsWith("/providers/refresh") -> json("""{"queued":1,"already_active":0,"total":1}""")
                        path.contains("/providers/tracks/") -> if (!showSuggestions.get()) json("""{"suggestions":[],"jobs":[]}""") else json("""{"suggestions":[
                            {"id":"already-applied","status":"applied","metadata_version":1,"provider":"musicbrainz","fields":{"title":"不应再次显示的建议"}},
                            {"id":"pending","status":"${if (applied.get()) "applied" else "pending"}","metadata_version":1,"provider":"musicbrainz","fields":{"title":"建议标题"},"cover_url":"https://coverartarchive.org/release/public-candidate/front"},
                            {"id":"stale","status":"pending","metadata_version":0,"provider":"lastfm","fields":{"title":"过期建议"}}
                        ],"jobs":[]}""")
                        path.endsWith("/suggestions/pending/apply") -> { applied.set(true); json("{}") }
                        path.endsWith("/cover-preview") -> MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aF1cAAAAASUVORK5CYII=", 0)))
                        else -> MockResponse().setResponseCode(404)
                    }
                    if (path.endsWith("/stream")) {
                        if (disconnected.get()) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        if (request.method == "HEAD") {
                            return audioStreamFixture(request, audio, "audio/mpeg", "\"source-v1\"").setResponseCode(headCode.get())
                        }
                        if (aacDownloads.get() && url.queryParameter("format") == "aac") {
                            val aac = InstrumentationRegistry.getInstrumentation().context.assets.open("aac-full.m4a").use { it.readBytes() }
                            return MockResponse().setHeader("Content-Type", "audio/mp4").setHeader("X-Wildstring-Playback", "transcode").setChunkedBody(Buffer().write(aac), 1024)
                        }
                        val start = request.getHeader("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                        val response = MockResponse().setHeader("Content-Type", "audio/mpeg").setHeader("ETag", "\"source-v1\"").setHeader("Accept-Ranges", "bytes").setBody(Buffer().write(audio, start, audio.size - start))
                        if (start > 0) response.setResponseCode(206).setHeader("Content-Range", "bytes $start-${audio.lastIndex}/${audio.size}")
                        if (slow.get()) response.throttleBody(1024, 20, TimeUnit.MILLISECONDS)
                        return response
                    }
                    if (path.endsWith("/lyrics")) return json("""{"kind":"none","lines":[]}""")
                    if (path.endsWith("/recommendations/home")) return json("""{"albums":[{"id":"completion-album","library_id":"music","title":"手机测试专辑","artists":["测试艺人"],"track_count":$count,"cover_track_id":null}],"books":[],"episodes":[]}""")
                    if (path.endsWith("/albums")) return json("""{"items":[{"id":"completion-album","library_id":"music","title":"手机测试专辑","artists":["测试艺人"],"track_count":$count,"cover_track_id":null}],"total":1,"limit":50,"offset":0}""")
                    if (path.endsWith("/artists")) return json("""{"items":[{"id":"person","name":"测试艺人","track_count":$count,"cover_track_id":null}],"total":1,"limit":50,"offset":0}""")
                    if (path.endsWith("/tracks")) {
                        val offset = url.queryParameter("offset")?.toInt() ?: 0
                        if ((offset > 0 || url.queryParameter("limit") == "100") && failPage.get()) return MockResponse().setResponseCode(503)
                        val limit = url.queryParameter("limit")?.toInt() ?: 50
                        if (holdCollection.get() && (limit >= 100 || offset > 0)) {
                            releaseCollection.await(30, TimeUnit.SECONDS)
                        }
                        return json("""{"items":[${(offset until minOf(count, offset + limit)).joinToString(",") { track(it) }}],"total":$count,"limit":$limit,"offset":$offset}""")
                    }
                    if (path.endsWith("/playlists")) playlistReplies.poll()?.let { return it }
                    if (path.endsWith("/playlists")) return if (request.method == "POST") json(manual) else json("""{"items":[${if (deletedPlaylist.get()) "" else manual}],"total":${if (deletedPlaylist.get()) 0 else 1},"limit":${url.queryParameter("limit") ?: "50"},"offset":0}""").apply { if (slowCatalog.get()) setBodyDelay(1200, TimeUnit.MILLISECONDS) }
                    if (path.endsWith("/manual") || path.endsWith("/order")) {
                        if (path.endsWith("/manual") && request.method == "GET" && holdPlaylistDetails.get()) {
                            playlistDetailsRequested.countDown()
                            if (!releasePlaylistDetails.await(20, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                        }
                        if (request.method == "DELETE") deletedPlaylist.set(true)
                        if (request.method == "PUT") {
                            val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val record = JsonParser.parseString(manual).asJsonObject
                            record.addProperty("name", body["name"].asString); record.addProperty("version", record["version"].asInt + 1); manual = record.toString()
                        }
                        return json(manual)
                    }
                    if (Regex(".*/completion-\\d+$").matches(path)) {
                        val requested = trackRequested
                        val release = releaseTrackGet
                        if (requested != null && release != null) {
                            trackRequested = null
                            releaseTrackGet = null
                            requested.countDown()
                            if (!release.await(8, TimeUnit.SECONDS)) latchTimedOut.set(true)
                        }
                        return json(track(path.substringAfterLast('-').toInt()))
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }
        override fun close() { releasePlaybackStateGet?.countDown(); releaseTrackGet?.countDown(); releasePlaylistDetails.countDown(); server.close() }
    }
    private fun connect(fixture: Fixture): MusicViewModel {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val address = fixture.server.url("/").newBuilder().host("127.0.0.1").build().toString()
        val connection = compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.quality(0); vm.sharing.mode("off"); vm.connect(address, "mobile-admin", "test-password", true) }
        compose.waitUntil(20_000) { connection.isCompleted && vm.state.value.connected && vm.state.value.server == address && !vm.state.value.loading }
        compose.waitUntil(10_000) { compose.runOnIdle { vm.controller != null } }
        compose.runOnIdle {
            vm.controller?.let {
                it.pause()
                it.stop()
                it.clearMediaItems()
                it.repeatMode = Player.REPEAT_MODE_OFF
                it.shuffleModeEnabled = false
            }
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                vm.controller?.let {
                    !it.isPlaying && !it.playWhenReady && it.mediaItemCount == 0 &&
                        it.repeatMode == Player.REPEAT_MODE_OFF && !it.shuffleModeEnabled
                } == true
            }
        }
        InstrumentationRegistry.getArguments().getString("testTheme")?.let { mode ->
            compose.runOnIdle { vm.settings.appearance(mode) }
            compose.waitUntil(5000) { vm.settings.state.value.appearance == mode }
            compose.waitForIdle()
        }
        return vm
    }
    private fun cleanup(vm: MusicViewModel) { compose.runOnIdle { vm.sleep.cancel(); vm.repository.session.invalidate(); vm.controller?.let { it.stop(); it.clearMediaItems(); it.repeatMode = Player.REPEAT_MODE_OFF; it.shuffleModeEnabled = false } } }

    @Test fun visibleSongPlaysBeforeWindowArrivesAndFillingPreservesPausedEntry() {
        Fixture(257).use { fixture ->
            val vm = connect(fixture)
            try {
                fixture.holdCollection.set(true)
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 257 && !vm.state.value.loading }
                compose.runOnIdle { vm.syncMode("ask"); vm.playCollection("completion-5", 5) }
                compose.waitUntil(5000) { fixture.requests.any { it.contains("limit=100") } }
                compose.waitUntil(5000) { vm.state.value.current?.id == "completion-5" && vm.state.value.playing }
                assertEquals((0..5).map { "completion-$it" }, vm.state.value.queue.take(6).map { it.trackId })
                val entry = compose.runOnIdle {
                    vm.next()
                    val c = vm.controller!!
                    c.pause()
                    c.seekTo(2000)
                    c.repeatMode = Player.REPEAT_MODE_ONE
                    vm.navigate("search")
                    c.currentMediaItem!!.mediaId
                }
                fixture.releaseCollection.countDown()
                compose.waitUntil(10000) { vm.state.value.queue.size == 100 }
                compose.runOnIdle {
                    val c = vm.controller!!
                    assertEquals(entry, c.currentMediaItem!!.mediaId)
                    assertEquals("completion-6", vm.state.value.current?.id)
                    assertEquals(2000L, c.currentPosition)
                    assertEquals(Player.REPEAT_MODE_ONE, c.repeatMode)
                    assertFalse(c.playWhenReady)
                }
                compose.waitUntil(10000) {
                    val snapshot = gson.fromJson(fixture.snapshot, SharedPlayback::class.java)
                    snapshot.trackIds.size == 100 && snapshot.index == 6 && snapshot.positionMs == 2000L &&
                        snapshot.mode == "repeat_one" && snapshot.playbackState == "paused"
                }
            } finally { fixture.releaseCollection.countDown(); cleanup(vm) }
        }
    }

    @Test fun naturalEndOfVisiblePageWaitsForTheMissingNextTrack() {
        Fixture(257).use { fixture ->
            val vm = connect(fixture)
            try {
                fixture.holdCollection.set(true)
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 257 && !vm.state.value.loading }
                compose.runOnIdle { vm.playCollection("completion-49", 49) }
                compose.waitUntil(10000) { vm.state.value.playing && fixture.requests.any { it.contains("limit=100") } }
                compose.runOnIdle { vm.controller!!.seekTo(11500) }
                compose.waitUntil(10000) { compose.runOnIdle { vm.controller!!.playbackState == Player.STATE_ENDED } }
                fixture.releaseCollection.countDown()
                compose.waitUntil(10000) { vm.state.value.current?.id == "completion-50" && vm.state.value.playing }
                assertFalse(fixture.requests.any { it.contains("/recommendations/daily/cached") })
            } finally { fixture.releaseCollection.countDown(); cleanup(vm) }
        }
    }

    @Test fun failedBackgroundPageKeepsPlayingTheVisibleSelection() {
        Fixture(257).use { fixture ->
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 257 && !vm.state.value.loading }
                fixture.failPage.set(true)
                compose.runOnIdle { vm.playCollection("completion-5", 5) }
                compose.waitUntil(10000) { vm.state.value.playing && vm.state.value.mutationMessage != null }
                assertEquals("completion-5", vm.state.value.current?.id)
                assertEquals((0 until 50).map { "completion-$it" }, vm.state.value.queue.map { it.trackId })
            } finally { cleanup(vm) }
        }
    }

    @Test fun boundedCollectionFailurePreservesPausedQueue() {
        Fixture(257).use { fixture -> val vm = connect(fixture)
            try {
                val first = gson.fromJson(fixture.track(0), Track::class.java)
                compose.runOnIdle { vm.play(listOf(first), autoplay = false, positionMs = 1000) }
                compose.waitUntil(10_000) { vm.state.value.current?.id == first.id }
                compose.runOnIdle { vm.openAlbum(Album("completion-album", "手机测试专辑", listOf("测试艺人"), 257, null)) }
                compose.waitUntil(10_000) { !vm.state.value.loading }
                val oldEntry = compose.runOnIdle { vm.controller!!.currentMediaItem!!.mediaId }
                fixture.failPage.set(true)
                compose.onNodeWithTag("catalog-play-all").performClick()
                compose.waitUntil(15_000) { !vm.state.value.collecting && vm.state.value.mutationMessage != null }
                assertEquals(oldEntry, compose.runOnIdle { vm.controller!!.currentMediaItem!!.mediaId })
                assertEquals(1, compose.runOnIdle { vm.controller!!.mediaItemCount }); assertFalse(compose.runOnIdle { vm.controller!!.playWhenReady })
                fixture.failPage.set(false)
                compose.onNodeWithTag("catalog-play-all").performClick()
                compose.waitUntil(20_000) { !vm.state.value.collecting && compose.runOnIdle { vm.controller!!.mediaItemCount == 100 } }
                assertTrue(fixture.requests.any { it.contains("limit=100") })
                compose.runOnIdle { vm.controller!!.pause(); vm.controller!!.seekTo(0, 11_500); vm.sleep.endOfTrack(vm.controller!!.currentMediaItem!!.mediaId); vm.controller!!.play() }
                compose.waitUntil(15_000) { vm.sleep.state.value.entryId == null && !vm.state.value.playing }
            } finally { cleanup(vm) }
        }
    }

    @Test fun catalogSelectionFollowsLastTapAndReusesEditedQueue() {
        Fixture(500).use { fixture ->
            val vm = connect(fixture)
            try {
                fixture.holdCollection.set(true)
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 500 && !vm.state.value.loading }
                compose.runOnIdle { vm.playCollection("completion-1", 1) }
                compose.waitUntil(5000) { vm.state.value.current?.id == "completion-1" }
                compose.onNodeWithTag("track-title-2", useUnmergedTree = true).performTouchInput { click() }
                compose.waitUntil(5000) { vm.state.value.current?.id == "completion-2" && vm.state.value.playing }
                fixture.releaseCollection.countDown()
                compose.waitUntil(10000) { vm.state.value.queue.size == 100 }
                assertEquals("completion-2", vm.state.value.current?.id)
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                // A manually inserted duplicate and a removed entry must survive the next selection.
                val addition = compose.runOnIdle {
                    checkNotNull(vm.removeQueueEntry(vm.controller!!.getMediaItemAt(6).mediaId))
                    vm.addToQueue(vm.state.value.tracks[3], next = true)
                }
                compose.waitUntil(10_000) { addition.isCompleted }
                val expected = compose.runOnIdle { val c = vm.controller!!; (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId } }
                fixture.requests.clear()
                compose.onNodeWithTag("track-title-3", useUnmergedTree = true).performTouchInput { click() }
                compose.waitUntil(10000) { vm.state.value.current?.id == "completion-3" }
                val actual = compose.runOnIdle { val c = vm.controller!!; (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId } }
                assertEquals(expected, actual)
                assertFalse(fixture.requests.any { it.contains("limit=100") || it.contains("limit=200") })
                val removedTrack = compose.runOnIdle {
                    val c = vm.controller!!
                    val target = c.getMediaItemAt(9)
                    val other = c.getMediaItemAt(10)
                    vm.removeQueueEntry(target.mediaId); vm.removeQueueEntry(other.mediaId)
                    target.mediaMetadata.extras!!.getString("track_id")!!
                }
                val locked = CountDownLatch(1); val release = CountDownLatch(1)
                val holder = Thread { synchronized(vm.repository.downloads) { locked.countDown(); release.await(8, TimeUnit.SECONDS) } }
                var started = false
                try {
                    holder.start(); assertTrue(locked.await(5, TimeUnit.SECONDS))
                    compose.runOnIdle {
                        vm.addToQueue(vm.state.value.tracks[4])
                        vm.playCollection(removedTrack) { started = true }
                    }
                } finally { release.countDown(); holder.join(5000) }
                compose.waitUntil(15_000) { compose.runOnIdle { started && vm.state.value.current?.id == removedTrack } }
                assertEquals(removedTrack, compose.runOnIdle { vm.controller!!.currentMediaItem!!.mediaMetadata.extras!!.getString("track_id") })
            } finally { fixture.releaseCollection.countDown(); cleanup(vm) }
        }
    }

    @Test fun leavingCatalogDuringSelectionKeepsPausedQueue() {
        Fixture(201).use { fixture ->
            val vm = connect(fixture)
            try {
                fixture.holdCollection.set(true)
                val first = gson.fromJson(fixture.track(0), Track::class.java)
                compose.runOnIdle { vm.play(listOf(first), autoplay = false) }
                compose.waitUntil(10_000) { vm.state.value.current?.id == first.id }
                val oldEntry = compose.runOnIdle {
                    vm.navigate("library"); vm.kind("tracks")
                    vm.controller!!.currentMediaItem!!.mediaId
                }
                compose.waitUntil(15000) { vm.state.value.total == 201 && !vm.state.value.loading }
                // An unloaded row still needs the page before committing playback.
                compose.runOnIdle { vm.playCollection("completion-150", 150) }
                compose.waitUntil(5000) { fixture.requests.any { it.contains("limit=100") } }
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                fixture.releaseCollection.countDown()
                compose.waitUntil(10000) { !vm.state.value.collecting && vm.state.value.tab != "library" }
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).assertDoesNotExist()
                assertEquals(oldEntry, compose.runOnIdle { vm.controller!!.currentMediaItem!!.mediaId })
                assertFalse(compose.runOnIdle { vm.controller!!.playWhenReady })
            } finally { fixture.releaseCollection.countDown(); cleanup(vm) }
        }
    }

    @Test fun deepCatalogSelectionContinuesIntoCachedHeartBatchAtNaturalEnd() {
        Fixture(20000).use { fixture ->
            fixture.dailyTracks.apply { clear(); addAll(listOf(19999, 7001, 14001)) }
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 20000 && !vm.state.value.loading }
                fixture.requests.clear()
                compose.runOnIdle { vm.playCollection("completion-9999", 9999) }
                compose.waitUntil(15000) { vm.state.value.current?.id == "completion-9999" && vm.state.value.playing }
                val original = compose.runOnIdle { vm.state.value.queue.map { it.trackId } }
                assertEquals((9974 until 10074).map { "completion-$it" }, original)
                assertTrue(fixture.requests.any { it.contains("offset=9974") && it.contains("limit=100") })
                assertFalse(fixture.requests.any { it.contains("limit=200") })
                val forward = vm.state.value.queue[95]
                compose.runOnIdle { vm.controller!!.seekTo(95, 1000) }
                compose.waitUntil(10000) { vm.state.value.queue.first().trackId == "completion-10044" }
                assertEquals(forward.entryId, vm.state.value.entryId)
                assertEquals((10044 until 10144).map { "completion-$it" }, vm.state.value.queue.map { it.trackId })
                val backward = vm.state.value.queue[4]
                compose.runOnIdle { vm.controller!!.seekTo(4, 1000) }
                compose.waitUntil(10000) { vm.state.value.queue.first().trackId == "completion-9974" }
                assertEquals(backward.entryId, vm.state.value.entryId)
                assertEquals(original, vm.state.value.queue.map { it.trackId })
                assertFalse(fixture.requests.any { it.contains("/recommendations/daily/cached") })
                compose.runOnIdle { vm.playCollection("completion-19999", 19999) }
                compose.waitUntil(15000) { vm.state.value.current?.id == "completion-19999" && vm.state.value.playing }
                compose.runOnIdle { vm.controller!!.seekTo(11500) }
                compose.waitUntil(20000) { vm.state.value.heartBatch?.recommended == true && vm.state.value.playing }
                assertEquals(true, vm.state.value.heartBatch?.recommended)
                assertEquals(setOf("completion-7001", "completion-14001"), vm.state.value.queue.map { it.trackId }.toSet())
                assertTrue(fixture.requests.any { it.contains("/recommendations/daily/cached") })
                assertFalse(fixture.requests.any { (it.contains("/recommendations/daily") && !it.contains("/daily/cached")) || it.contains("/ai/discover") })
                if (InstrumentationRegistry.getArguments().getString("capturePreparing") == "true") {
                    compose.onNodeWithTag("mini-player-open").performClick()
                    val title = uiString(R.string.heart_queue_active, 2)
                    if (compose.onAllNodesWithText(title).fetchSemanticsNodes().isEmpty()) {
                        compose.onNodeWithContentDescription(uiString(R.string.play_queue)).performClick()
                    }
                    compose.onNodeWithText(title).assertIsDisplayed()
                    capture("heart-active.png")
                }
                val lastId = vm.state.value.queue.last().trackId
                compose.runOnIdle {
                    val c = vm.controller!!
                    c.seekTo(1, 11500)
                    vm.sleep.endOfTrack(c.currentMediaItem!!.mediaId)
                }
                compose.waitUntil(15000) { vm.sleep.state.value.entryId == null && !vm.state.value.playing }
                assertEquals(lastId, vm.state.value.current?.id)
            } finally { cleanup(vm) }
        }
    }

    @Test fun oldServerUsesOnlyPreviouslySavedDailyBatch() {
        Fixture(101).use { fixture ->
            fixture.cachedDailyStatus = 404
            val vm = connect(fixture)
            try {
                runBlocking { vm.repository.daily() } // The user had opened Daily Recommendations.
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 101 && !vm.state.value.loading }
                fixture.requests.clear()
                compose.runOnIdle { vm.playCollection("completion-100", 100) }
                compose.waitUntil(15000) { vm.state.value.current?.id == "completion-100" && vm.state.value.playing }
                compose.runOnIdle { vm.controller!!.seekTo(11500) }
                compose.waitUntil(20000) { vm.state.value.current?.id == "completion-0" && vm.state.value.playing }
                assertTrue(vm.state.value.heartBatch?.recommended == true)
                assertEquals(1, fixture.requests.count { it.contains("/recommendations/daily") })
                assertTrue(fixture.requests.any { it.contains("/recommendations/daily/cached") })
            } finally { cleanup(vm) }
        }
    }

    @Test fun lastSongOfLongListStopsWhenDailyHasNoPicks() {
        Fixture(101).use { fixture ->
            // The home screen also saves the ordinary daily response for offline playback.
            fixture.dailyTracks.clear()
            fixture.cachedDailyStatus = 204
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 101 && !vm.state.value.loading }
                compose.runOnIdle { vm.playCollection("completion-100", 100) }
                compose.waitUntil(15000) { vm.state.value.current?.id == "completion-100" && vm.state.value.playing }
                assertEquals(100, vm.state.value.queue.size)
                assertEquals("completion-1", vm.state.value.queue.first().trackId)
                compose.runOnIdle { vm.controller!!.seekTo(11500) }
                compose.waitUntil(15000) { fixture.requests.any { it.contains("/recommendations/daily/cached") } }
                compose.waitUntil(15000) { compose.runOnIdle { vm.controller!!.playbackState == Player.STATE_ENDED } }
                assertEquals(false, vm.state.value.heartBatch?.recommended)
                assertEquals("completion-100", vm.state.value.current?.id)
            } finally { cleanup(vm) }
        }
    }

    @Test fun exactlyOneHundredLeavesNormalQueueAndPreventsOverflow() {
        Fixture(100).use { fixture ->
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 100 && !vm.state.value.loading }
                compose.runOnIdle { vm.playCollection("completion-1", 1) }
                compose.waitUntil(15000) { vm.state.value.current?.id == "completion-1" && vm.state.value.playing && vm.state.value.queue.size == 100 }
                assertNull(vm.state.value.heartBatch)
                val current = vm.state.value.entryId
                val original = vm.state.value.queue
                var result: Boolean? = null
                compose.runOnIdle { vm.addToQueue(List(101) { vm.state.value.tracks.first() }) { result = it } }
                compose.waitUntil(10_000) { compose.runOnIdle { result != null } }
                assertEquals(false, result)
                assertEquals(original, vm.state.value.queue)
                result = null
                compose.runOnIdle { vm.addToQueue(vm.state.value.tracks.first()) { result = it } }
                compose.waitUntil(10_000) { compose.runOnIdle { result != null } }
                assertEquals(true, result)
                assertEquals(current, vm.state.value.entryId)
                assertEquals(original.dropLast(1), vm.state.value.queue.dropLast(1))
                val manual = vm.state.value.queue.last().entryId
                val removed = compose.runOnIdle {
                    val c = vm.controller!!
                    vm.removeQueueEntry(c.getMediaItemAt(0).mediaId)!!
                }
                result = null
                compose.runOnIdle { vm.addToQueue(vm.state.value.tracks.first()) { result = it } }
                compose.waitUntil(10_000) { compose.runOnIdle { result != null } }
                assertEquals(true, result)
                compose.runOnIdle { vm.restoreQueueEntry(removed.first, removed.second); assertEquals(100, vm.controller!!.mediaItemCount) }
                assertTrue(vm.state.value.queue.any { it.entryId == manual })
                assertEquals(current, vm.state.value.entryId)
            } finally { cleanup(vm) }
        }
    }

    @Test fun searchPlaysSingleOrInsertsAfterCurrentAndReturnsToQueue() {
        Fixture(257).use { fixture ->
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.search("手机") }
                compose.waitUntil(15000) { vm.state.value.total == 257 && !vm.state.value.loading }
                compose.runOnIdle { vm.playCollection("completion-8", 8) }
                compose.waitUntil(10000) { vm.state.value.current?.id == "completion-8" && vm.state.value.playing }
                assertEquals(listOf("completion-8"), vm.state.value.queue.map { it.trackId })
                compose.runOnIdle { vm.play(vm.state.value.tracks.take(4), 1, autoplay = false) }
                compose.waitUntil(10000) { vm.state.value.queue.size == 4 }
                val original = vm.state.value.queue.map { it.entryId }
                compose.runOnIdle { vm.playCollection("completion-8", 8) }
                compose.waitUntil(10000) { vm.state.value.current?.id == "completion-8" && vm.state.value.playing }
                assertEquals(original, vm.state.value.queue.filterIndexed { i, _ -> i != 2 }.map { it.entryId })
                compose.runOnIdle { vm.previous() }
                compose.waitUntil(5000) { vm.state.value.entryId == original[1] }
                compose.runOnIdle { vm.next(); vm.controller!!.seekTo(11500) }
                compose.waitUntil(10000) { vm.state.value.entryId == original[2] && vm.state.value.playing }
                val episode = PodcastEpisode("ep", "series", "guid", "节目", audioUrl = "https://example.invalid/test.mp3", durationSeconds = 12)
                    .toTrack(PodcastSummary("series", "合成节目", feedUrl = "https://example.invalid/feed"))
                compose.runOnIdle {
                    vm.controller!!.repeatMode = Player.REPEAT_MODE_ONE
                    vm.play(listOf(episode), autoplay = false)
                }
                compose.waitUntil(10000) { vm.state.value.current?.isPodcast == true }
                assertEquals(Player.REPEAT_MODE_OFF, vm.state.value.repeatMode)
                compose.runOnIdle { vm.playCollection("completion-9", 9) }
                compose.waitUntil(10000) { vm.state.value.current?.id == "completion-9" && vm.state.value.playing }
                assertEquals(listOf("completion-9"), vm.state.value.queue.map { it.trackId })
                assertEquals(Player.REPEAT_MODE_ONE, vm.state.value.repeatMode)
            } finally { cleanup(vm) }
        }
    }

    @Test fun searchInsertionReturnsToQueueInShuffle() = checkSearchInsertion(MusicPlayMode.Shuffle)
    @Test fun searchInsertionReturnsToQueueInRepeatOne() = checkSearchInsertion(MusicPlayMode.RepeatOne)

    private fun checkSearchInsertion(mode: MusicPlayMode) {
        Fixture(30).use { fixture ->
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.search("手机") }
                compose.waitUntil(15000) { vm.state.value.total == 30 && !vm.state.value.loading }
                compose.runOnIdle { vm.play(vm.state.value.tracks.take(20), 1, autoplay = false) }
                compose.waitUntil(10000) { vm.state.value.queue.size == 20 }
                val original = vm.state.value.queue
                var modeChanged = false
                val observer = object : Player.Listener {
                    override fun onRepeatModeChanged(repeatMode: Int) { modeChanged = true }
                    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) { modeChanged = true }
                }
                compose.runOnIdle { vm.setPlaybackMode(mode) }
                compose.waitUntil(5000) { MusicPlayMode.from(vm.state.value.repeatMode, vm.state.value.shuffle) == mode }
                compose.runOnIdle {
                    vm.controller!!.addListener(observer)
                    vm.playCollection("completion-28", 28)
                }
                compose.waitUntil(10000) { vm.state.value.current?.id == "completion-28" && vm.state.value.playing }
                val inserted = vm.state.value.entryId
                fun replayInserted() {
                    compose.runOnIdle { vm.playQueue(2) }
                    compose.waitUntil(5000) { vm.state.value.entryId == inserted && vm.state.value.playing }
                }
                fun expectOriginal(index: Int) {
                    compose.waitUntil(5000) { vm.state.value.entryId != inserted && vm.state.value.playing }
                    assertEquals(original[index].entryId, vm.state.value.entryId)
                }
                compose.runOnIdle { vm.previous() }
                expectOriginal(1)
                replayInserted()
                compose.runOnIdle { vm.next() }
                expectOriginal(2)
                replayInserted()
                compose.runOnIdle { vm.controller!!.seekTo(11500) }
                expectOriginal(2)
                assertEquals(mode, MusicPlayMode.from(vm.state.value.repeatMode, vm.state.value.shuffle))
                replayInserted()
                compose.runOnIdle {
                    vm.controller!!.removeListener(observer)
                    assertFalse("Insertion must not flash a different playback mode", modeChanged)
                    vm.setPlaybackMode(MusicPlayMode.Sequential)
                    vm.next()
                }
                expectOriginal(2)
                assertFalse(vm.state.value.shuffle)
                assertEquals(Player.REPEAT_MODE_OFF, vm.state.value.repeatMode)
            } finally { cleanup(vm) }
        }
    }

    @Test fun manualInsertionCancelsFillAndSurvivesTheNextWindow() {
        Fixture(257).use { fixture ->
            val vm = connect(fixture)
            try {
                fixture.holdCollection.set(true)
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                compose.waitUntil(15000) { vm.state.value.total == 257 && !vm.state.value.loading }
                compose.runOnIdle {
                    vm.controller!!.repeatMode = Player.REPEAT_MODE_ALL
                    vm.controller!!.shuffleModeEnabled = true
                    vm.playCollection("completion-5", 5)
                }
                compose.waitUntil(10000) { vm.state.value.playing && fixture.requests.any { it.contains("limit=100") } }
                assertTrue(vm.state.value.shuffle)
                assertEquals(Player.REPEAT_MODE_ALL, vm.state.value.repeatMode)
                val add = compose.runOnIdle { vm.addToQueue(vm.state.value.tracks[0], next = true) }
                compose.waitUntil(10000) { add.isCompleted && vm.state.value.queue.size == 51 }
                val manual = vm.state.value.queue[6].entryId
                fixture.releaseCollection.countDown()
                compose.runOnIdle { vm.playQueue(48) }
                compose.waitUntil(10000) { vm.state.value.queue.size == 100 }
                assertTrue(vm.state.value.queue.any { it.entryId == manual })
                assertEquals("completion-47", vm.state.value.current?.id)
                assertTrue(vm.state.value.shuffle)
            } finally { fixture.releaseCollection.countDown(); cleanup(vm) }
        }
    }

    @Test fun longSharedQueueResumesAtSavedSongAndPosition() {
        Fixture(300).use { fixture ->
            val vm = connect(fixture)
            try {
                fixture.snapshot = remotePause(50, ids = (0 until 300).map { "completion-$it" }, index = 198, position = 2500)
                runBlocking { vm.resumeShared(gson.fromJson(fixture.snapshot, SharedPlayback::class.java)) }
                compose.waitUntil(15000) { vm.state.value.current?.id == "completion-198" }
                compose.runOnIdle {
                    val c = vm.controller!!
                    assertEquals(100, c.mediaItemCount)
                    assertEquals("completion-297", c.getMediaItemAt(99).mediaMetadata.extras?.getString("track_id"))
                    assertEquals(2500L, c.currentPosition)
                    assertFalse(c.playWhenReady)
                    assertNull(vm.state.value.heartBatch)
                }
            } finally { cleanup(vm) }
        }
    }

    @Test fun completeOfflineFileResumesPlaysWithoutNetworkAndRevocationRemovesIt() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                val track = gson.fromJson(fixture.track(0), Track::class.java)
                val downloads = vm.repository.downloads
                downloads.wifiOnly = false; downloads.capacityGb = 4
                fixture.slow.set(true); downloads.enqueue(listOf(track))
                val job = CoroutineScope(Dispatchers.IO).launch { downloads.run {} }
                compose.waitUntil(15_000) { downloads.entries.value.any { it.bytes > 0 && it.state == "downloading" } }
                downloads.pause(track.id); runBlocking { withTimeout(10_000) { job.join() } }
                assertNull(downloads.file(track.id)); assertEquals("paused", downloads.entries.value.single().state)
                fixture.slow.set(false); downloads.resume(track.id)
                runBlocking { withTimeout(15_000) { downloads.run {} } }
                assertEquals(fixture.audio.size.toLong(), downloads.file(track.id)!!.length())
                assertEquals("complete", downloads.entries.value.single().state)
                val fetched = fixture.requests.count { it.startsWith("GET ") && it.contains("/stream") }
                fixture.disconnected.set(true)
                compose.runOnIdle { vm.play(listOf(track)) }
                compose.waitUntil(15_000) { compose.runOnIdle { vm.controller!!.isPlaying } }
                compose.runOnIdle { vm.controller!!.pause() }
                assertEquals("Offline playback must not fetch audio", fetched, fixture.requests.count { it.startsWith("GET ") && it.contains("/stream") })
                assertNotNull(downloads.file(track.id))
                fixture.disconnected.set(false); fixture.headCode.set(403)
                try { downloads.playableFile(vm.repository.originalStream(track.id)); fail("Revoked content must fail") } catch (_: OfflineAccessException) { }
                assertNull(downloads.file(track.id)); assertTrue(downloads.entries.value.isEmpty())
            } finally { cleanup(vm) }
        }
    }

    @Test fun advancedLibraryGovernanceRemainsWebOnlyOnPhone() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
                compose.onNodeWithTag("setting-category-account").performScrollTo().performClick()
                compose.onNodeWithText(compose.activity.getString(R.string.settings_group_server_admin), substring = false).performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.manage_open_web)).performScrollTo().assertIsDisplayed().assertHasClickAction()
                compose.onNodeWithText(uiString(R.string.review_copy)).assertHasClickAction()
                compose.onNodeWithText(uiString(R.string.library_management), substring = false).assertDoesNotExist()
                compose.onNodeWithText("音乐库与权限", substring = false).assertDoesNotExist()
                compose.onNodeWithText("数据源插件", substring = false).assertDoesNotExist()
                compose.onNodeWithTag("setting-models").assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.lyrics_scan), substring = false).assertDoesNotExist()
            } finally { cleanup(vm) }
        }
    }

    @Test fun playlistCreateRetainsSelectionAndChecksUnconfirmedWrite() {
        Fixture(2).use { fixture ->
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks") }
                val first = compose.onNodeWithTag("catalog-item-0")
                compose.waitUntil(10_000) { vm.state.value.kind == "tracks" && vm.state.value.tracks.size == 2 && first.isDisplayed() }
                first.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
                compose.onNodeWithTag("catalog-item-1").performClick().assertIsOn()
                compose.onNodeWithContentDescription(uiString(R.string.playlist_add)).performClick()
                val create = compose.onNodeWithText(uiString(R.string.playlist_new))
                compose.waitUntil(5_000) { create.isDisplayed() }
                create.performClick()
                val name = compose.onNodeWithTag("playlist-create-name")
                name.performTextInput("River")
                dismissKeyboard()

                fixture.playlistReplies += MockResponse().setResponseCode(422)
                fixture.playlistReplies += MockResponse().setResponseCode(504)
                fixture.playlistReplies += MockResponse().setResponseCode(503)
                fixture.playlistReplies += MockResponse().setBody("""{"items":[
                    {"id":"new","name":"River","kind":"manual","version":1,"track_count":2}
                ],"total":1,"limit":100,"offset":0}""")
                compose.onNodeWithText(uiString(R.string.save)).performClick()
                val retry = compose.onNodeWithText(uiString(R.string.retry))
                compose.waitUntil(5_000) { retry.isDisplayed() }
                name.assertTextContains("River")
                retry.performClick()
                val unconfirmed = compose.onNodeWithText(uiString(R.string.playlist_unconfirmed))
                compose.waitUntil(5_000) { unconfirmed.isDisplayed() }
                name.assertTextContains("River")
                retry.assertDoesNotExist()
                val refresh = compose.onNodeWithText(uiString(R.string.refresh))
                refresh.performClick()
                compose.waitUntil(5_000) { !unconfirmed.isDisplayed() && fixture.playlistReplies.size == 1 }
                name.assertTextContains("River")
                retry.assertDoesNotExist()
                compose.waitUntil(5_000) { compose.onNode(hasText(uiString(R.string.refresh)) and isEnabled()).isDisplayed() }
                refresh.performClick()
                compose.waitUntil(5_000) { !name.isDisplayed() && fixture.requests.any { it.startsWith("GET /api/v1/playlists/new/tracks?") } }
                val posts = fixture.mutations.filter { it.first.startsWith("/api/v1/playlists") }
                assertEquals(2, posts.size)
                for ((path, payload) in posts) {
                    assertEquals("/api/v1/playlists", path)
                    val body = JsonParser.parseString(payload).asJsonObject
                    assertEquals("River", body["name"].asString)
                    assertEquals(listOf("completion-0", "completion-1"), body.getAsJsonArray("track_ids").map { it.asString })
                }
            } finally { cleanup(vm) }
        }
    }

    @Test fun phoneRecommendationAssistantAndPlaylistEntriesHaveWorkingControls() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.onNodeWithTag("nav-profile").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("personal-shortcuts").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("personal-shortcuts").assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.daily_recommendations), substring = false).assertDoesNotExist()
                compose.onNodeWithText("数据源插件", substring = false).assertDoesNotExist()
                capture("mobile-profile-compact.png")
                compose.onNodeWithTag("nav-search").performClick()
                compose.onNodeWithText(uiString(R.string.daily_recommendations), substring = false).performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("daily-track-completion-0").fetchSemanticsNodes().isNotEmpty() }
                capture("mobile-daily.png")
                // This server enables Last.fm as its only online recommendation provider.
                compose.onNodeWithTag("daily-more-actions").performClick()
                compose.onNodeWithTag("recommendation-settings").performClick()
                compose.onNodeWithTag("recommendation-source-lastfm_charts").performScrollTo().assertIsOff()
                compose.onNodeWithTag("recommendation-source-apple_music_charts").assertDoesNotExist()
                compose.onNodeWithTag("recommendation-source-listenbrainz_artists").assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.rec_panel_cancel)).performClick()
                // A click while the panel is still busy loading lands on a disabled button and
                // is silently dropped; wait for the enabled state instead of racing it.
                compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("daily-save") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("daily-save").performClick()
                try { compose.waitUntil(20_000) { fixture.mutations.any { it.first.endsWith("/playlists/manual/tracks") } } }
                catch (error: Throwable) { capture("mobile-daily-save-failure.png"); throw AssertionError("Daily save requests=${fixture.requests.toList()} mutations=${fixture.mutations.toList()}", error) }
                compose.onAllNodesWithContentDescription(uiString(R.string.back)).onLast().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("feature-daily").fetchSemanticsNodes().isEmpty() }
                compose.onNodeWithTag("nav-assistant").performClick()
                // Match AgentWorkspaceTest: the assistant destination is slow
                // on the software-rendered CI emulator.
                compose.waitUntil(30_000) { compose.onAllNodesWithTag("agent-chat-input").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("agent-chat-input").assertIsDisplayed()
                compose.onNodeWithTag("bottom-navigation").assertDoesNotExist()
                if (compose.onNodeWithTag("navigation-rail").isDisplayed()) {
                    compose.onNodeWithTag("nav-profile").assertIsDisplayed()
                } else {
                    compose.onNodeWithTag("assistant-back").assertIsDisplayed().performClick()
                    compose.waitUntil(10_000) { compose.onAllNodesWithTag("bottom-navigation").fetchSemanticsNodes().isNotEmpty() }
                }
                compose.onNodeWithTag("nav-library").performClick()
                compose.onNodeWithTag("catalog-playlists").performClick()
                compose.onNodeWithContentDescription(uiString(R.string.playlist_new)).performClick()
                compose.onNodeWithText(uiString(R.string.pl_tools_playlist_name)).performTextInput("手机规则歌单")
                dismissKeyboard()
                compose.onNode(isToggleable()).performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.pl_tools_only_loved)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.pl_tools_only_loved)).performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.pl_tools_save_playlist)).performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { click -> assertTrue(click()) }
                compose.waitUntil(10_000) { fixture.mutations.any { it.first.endsWith("/playlists") && it.second.contains("\"kind\":\"smart\"") } }
                compose.runOnIdle { vm.openAlbum(Album("completion-album", "手机测试专辑", listOf("测试艺人"), 3, null)) }
                compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(uiString(R.string.track_actions_named, "手机测试歌曲 0")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription(uiString(R.string.track_actions_named, "手机测试歌曲 0")).performClick()
                compose.onNodeWithText(uiString(R.string.track_edit)).performScrollTo().performClick()
                val titleField = hasText(uiString(R.string.lib_mgmt_field_title)) and hasSetTextAction()
                compose.waitUntil(10_000) { compose.onAllNodes(titleField).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.lib_mgmt_save_changes)).assertIsNotEnabled()
                if (compose.activity.resources.configuration.screenWidthDp >= 840) {
                    for ((left, right) in listOf(
                        R.string.lib_mgmt_field_title to R.string.lib_mgmt_field_vocalists,
                        R.string.lib_mgmt_field_artists to R.string.lib_mgmt_field_lyricists,
                        R.string.lib_mgmt_field_album to R.string.lib_mgmt_field_composers,
                        R.string.lib_mgmt_field_album_artists to R.string.lib_mgmt_field_arrangers,
                    )) {
                        fun top(label: Int) = compose.onNode(hasText(uiString(label)) and hasSetTextAction())
                            .fetchSemanticsNode().boundsInRoot.top
                        assertEquals(top(left), top(right), 1f)
                    }
                }
                capture("mobile-metadata.png")
                compose.onNode(titleField).performTextReplacement("手机修正标题")
                capture("mobile-metadata-edit-footer.png")
                compose.onNodeWithContentDescription(uiString(R.string.back)).performClick()
                compose.onNodeWithText(uiString(R.string.books_discard_edits)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.cancel)).performClick()
                compose.onNode(titleField).assertTextContains("手机修正标题")
                val people = compose.onNode(hasText(uiString(R.string.lib_mgmt_field_artists)) and hasSetTextAction())
                people.performTextReplacement("AC/DC, Live\nWind; Brass")
                // The footer remains visible while the focused field requests the IME.
                // Exercise its real accessibility click action rather than racing a changing
                // keyboard animation with a previously measured screen coordinate.
                compose.onNodeWithText(uiString(R.string.lib_mgmt_save_changes)).assertIsDisplayed().assertIsEnabled()
                    .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { click -> assertTrue(click()) }
                try { compose.waitUntil(10_000) { fixture.mutations.any { it.first.endsWith("/metadata") } } }
                catch (error: Throwable) { capture("mobile-metadata-save-failure.png"); throw AssertionError("Metadata save requests=${fixture.requests.toList()} mutations=${fixture.mutations.toList()}", error) }
                val saved = JsonParser.parseString(fixture.mutations.first { it.first.endsWith("/metadata") }.second).asJsonObject.getAsJsonObject("overrides")
                assertEquals("手机修正标题", saved["title"].asString); assertEquals("人工专辑", saved["album"].asString)
                assertEquals(listOf("AC/DC, Live", "Wind; Brass"), saved.getAsJsonArray("artists").map { it.asString })
            } finally { cleanup(vm) }
        }
    }
    @Test fun longTimingListKeepsControlsVisibleAndSeeksWithoutChangingMarks() {
        Fixture().use { fixture ->
            fixture.lyrics = (1..31).joinToString("\n") { index ->
                (if (index == 1) "[00:01.000]" else "") + "合成歌词第 $index 句"
            }
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.openAlbum(Album("completion-album", "手机测试专辑", listOf("测试艺人"), 3, null)) }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("track-action-0").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("track-action-0").performClick()
                compose.onNodeWithText(uiString(R.string.lyrics_edit_timing)).performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.lib_mgmt_start_timing)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.lib_mgmt_start_timing)).performScrollTo().performClick()
                val mark = compose.onNodeWithTag("timing-mark")
                val before = mark.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                compose.onNodeWithTag("timing-line-0").performClick()
                compose.waitUntil(15_000) { vm.state.value.playing && vm.position.value >= 900 }
                compose.onNodeWithTag("timing-undo").assertIsNotEnabled()
                compose.onNodeWithTag("timing-lines").performScrollToIndex(30)
                compose.onNodeWithTag("timing-line-30").performClick().assertIsSelected()
                assertEquals(before, mark.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
                compose.onNodeWithTag("timing-play").assertIsDisplayed()
                compose.onNodeWithTag("timing-progress").assertIsDisplayed()
                compose.onNodeWithTag("timing-undo").assertIsNotEnabled()
                capture("timing-end.png")
                mark.performClick()
                compose.onNodeWithTag("timing-line-1").assertIsSelected().assertIsDisplayed()
                capture("timing-start.png")
                compose.onNodeWithTag("timing-undo").performClick()
                compose.onNodeWithTag("timing-line-30").assertIsSelected()
                compose.runOnIdle { vm.controller!!.pause() }
            } finally { cleanup(vm) }
        }
    }

    @Test fun lyricsConflictPreservesDraftAndSyncVersion() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.openAlbum(Album("completion-album", "手机测试专辑", listOf("测试艺人"), 3, null)) }
                compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(uiString(R.string.track_actions_named, "手机测试歌曲 0")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription(uiString(R.string.track_actions_named, "手机测试歌曲 0")).performClick()
                compose.onNodeWithText(uiString(R.string.lyrics_edit_timing)).performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.lib_mgmt_paste_lyrics_label)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.lib_mgmt_save_lyrics)).assertIsNotEnabled()
                compose.onNodeWithText(uiString(R.string.lib_mgmt_paste_lyrics_label)).performTextReplacement("新的第一句\n新的第二句")
                fixture.failLyrics.set(true)
                compose.onNodeWithText(uiString(R.string.lib_mgmt_save_lyrics)).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { it() }
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.repo_content_changed)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("新的第一句\n新的第二句").assertExists()
                fixture.failLyrics.set(false)
                compose.onNodeWithText(uiString(R.string.lib_mgmt_save_lyrics)).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { it() }
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.lib_mgmt_lyrics_saved)).fetchSemanticsNodes().isNotEmpty() }
                val lyricBody = JsonParser.parseString(fixture.mutations.last { it.first.endsWith("/lyrics") }.second).asJsonObject
                assertEquals("a".repeat(64), lyricBody["file_version"].asString); assertEquals(1, lyricBody["version"].asInt)
                compose.onNodeWithText(uiString(R.string.lib_mgmt_start_timing)).performScrollTo().performClick()
                compose.onNodeWithTag("timing-play").performClick()
                compose.waitUntil(15_000) { vm.state.value.playing && !vm.state.value.buffering }
                compose.onNodeWithTag("timing-mark").assertIsDisplayed().performClick()
                val firstMark = vm.position.value
                compose.waitUntil(10_000) { vm.position.value >= firstMark + 600 }
                compose.onNodeWithTag("timing-line-1").assertIsSelected()
                compose.onNodeWithTag("timing-mark").performClick()
                compose.onNodeWithTag("timing-undo").performClick()
                compose.onNodeWithText(uiString(R.string.lib_mgmt_generate_synced_lyrics)).assertIsNotEnabled()
                compose.onNodeWithTag("timing-mark").performClick()
                compose.onNodeWithText(uiString(R.string.lib_mgmt_generate_synced_lyrics)).assertIsDisplayed().performClick()
                compose.onNodeWithText(uiString(R.string.lib_mgmt_save_lyrics)).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { it() }
                compose.waitUntil(10_000) { fixture.lyrics.startsWith("[") }
                assertEquals(2, fixture.lyrics.lines().size)
                assertTrue(fixture.lyrics.lines().all { it.matches(Regex("\\[\\d{2}:\\d{2}\\.\\d{3}].*")) })
                compose.runOnIdle { vm.controller!!.pause() }
            } finally { cleanup(vm) }
        }
    }
    @Test fun metadataReviewStaysOutOfTheAndroidTrackMenu() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.openAlbum(Album("completion-album", "手机测试专辑", listOf("测试艺人"), 3, null)) }
                compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(uiString(R.string.track_actions_named, "手机测试歌曲 0")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription(uiString(R.string.track_actions_named, "手机测试歌曲 0")).performClick()
                compose.onNodeWithText(uiString(R.string.track_edit)).performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.lyrics_edit_timing)).performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.metadata_suggestions)).assertDoesNotExist()
            } finally { cleanup(vm) }
        }
    }
    @Test fun interruptedOldDownloadCannotReplaceSameTrackAfterNewLogin() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                val downloads = vm.repository.downloads
                val track = gson.fromJson(fixture.track(0), Track::class.java)
                downloads.wifiOnly = false; fixture.slow.set(true); downloads.enqueue(listOf(track.copy(title = "旧账户标题")))
                val firstOwner = vm.repository.session.cacheScope()
                val old = CoroutineScope(Dispatchers.IO).launch { downloads.run {} }
                compose.waitUntil(15_000) { downloads.entries.value.any { it.bytes > 0 } }
                compose.runOnIdle { vm.repository.session.invalidate() }
                compose.waitUntil(10_000) { !vm.state.value.connected }
                val address = fixture.server.url("/").newBuilder().host("127.0.0.1").build().toString()
                compose.runOnIdle { vm.connect(address, "mobile-admin", "test-password", true) }
                compose.waitUntil(15_000) { vm.state.value.connected && !vm.state.value.loading }
                assertNotEquals(firstOwner, vm.repository.session.cacheScope())
                fixture.slow.set(false); downloads.enqueue(listOf(track.copy(title = "新账户标题")))
                runBlocking { withTimeout(15_000) { old.join(); downloads.run {} } }
                assertEquals("新账户标题", downloads.entries.value.single().track.title)
                assertEquals("complete", downloads.entries.value.single().state)
                assertEquals(fixture.audio.size.toLong(), downloads.file(track.id)!!.length())
            } finally { cleanup(vm) }
        }
    }

    @Test fun automaticPlaylistDownloadsUseChosenQualityAndKeepExistingFiles() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                val downloads = vm.repository.downloads
                downloads.wifiOnly = false; downloads.bitrate = 192; fixture.aacDownloads.set(true)
                downloads.followPlaylist("manual", true)
                runBlocking { withContext(Dispatchers.Main) { vm.syncOfflinePlaylists() } }
                compose.waitUntil(20_000) { downloads.entries.value.count { it.state == "complete" } == 3 }
                assertTrue(fixture.requests.any { it.contains("format=aac") && it.contains("bitrate_kbps=192") })
                val entry = downloads.entries.value.first()
                assertEquals(192, entry.bitrate); assertEquals("m4a", entry.audioFormat)
                assertEquals("\"source-v1\"", entry.sourceEtag)
                assertEquals("m4a", downloads.formatForStream(vm.repository.originalStream(entry.track.id)))
                val count = fixture.requests.count { it.startsWith("GET ") && it.contains("/stream") }
                downloads.bitrate = 128
                runBlocking { withContext(Dispatchers.Main) { vm.syncOfflinePlaylists() } }
                assertEquals(count, fixture.requests.count { it.startsWith("GET ") && it.contains("/stream") })
                downloads.followPlaylist("manual", false)
                assertEquals(3, downloads.entries.value.count { it.state == "complete" })
                assertEquals(192, downloads.entries.value.first().bitrate)
            } finally { vm.repository.downloads.bitrate = 0; cleanup(vm) }
        }
    }

    @Test fun longPressPlaylistExposesEditDeleteAndDownloadActions() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("playlists") }
                compose.waitUntil(10_000) { vm.state.value.playlists.isNotEmpty() && !vm.state.value.loading }
                compose.onNodeWithText("测试歌单", useUnmergedTree = true).performTouchInput { longClick() }
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.playlist_auto_download)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.playlist_auto_download)).assertIsDisplayed()
                fixture.holdPlaylistDetails.set(true)
                compose.onNodeWithText(uiString(R.string.playlist_edit)).performClick()
                compose.waitUntil(10_000) { fixture.playlistDetailsRequested.count == 0L }
                compose.onNodeWithText(uiString(R.string.pl_tools_playlist_name)).assertIsNotEnabled()
                fixture.releasePlaylistDetails.countDown()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText(uiString(R.string.pl_tools_playlist_name)) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(uiString(R.string.pl_tools_playlist_name)).performTextClearance()
                compose.onNodeWithText(uiString(R.string.pl_tools_playlist_name)).performTextInput("长按改名")
                compose.onNodeWithText(uiString(R.string.pl_tools_save_playlist)).performScrollTo().performClick()
                compose.waitUntil(10_000) { vm.state.value.playlists.any { it.name == "长按改名" } }
                dismissKeyboard()
                assertEquals("Closing the editor keyboard must preserve the current tab", "library", vm.state.value.tab)
                // The editor's IME can leave the saved lazy viewport below/above this row.
                compose.onNodeWithTag("catalog-list").performScrollToIndex(1)
                compose.waitUntil(10_000) { compose.onAllNodesWithText("长按改名", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("长按改名", useUnmergedTree = true).performTouchInput { longClick() }
                compose.onNodeWithText(uiString(R.string.playlist_delete)).performClick()
                compose.onNodeWithText(uiString(R.string.delete), useUnmergedTree = true).performClick()
                compose.waitUntil(10_000) { fixture.deletedPlaylist.get() && vm.state.value.playlists.isEmpty() }
                assertTrue(fixture.requests.any { it.startsWith("DELETE ") && it.contains("/playlists/manual") })
            } finally { fixture.releasePlaylistDetails.countDown(); cleanup(vm) }
        }
    }

    @Test fun playlistsPullToRefreshUsesWaveIndicatorAndRealRequest() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.navigate("library"); vm.kind("playlists") }
                compose.waitUntil(10_000) { vm.state.value.playlists.isNotEmpty() && !vm.state.value.loading }
                val before = fixture.requests.count { it.contains("/playlists?") }
                fixture.slowCatalog.set(true)
                compose.onNodeWithTag("catalog-list").performTouchInput { swipeDown(startY = 80f, endY = 650f, durationMillis = 600) }
                compose.waitUntil(10_000) { fixture.requests.count { it.contains("/playlists?") } > before }
                compose.onNodeWithTag("wildstring-refresh").assertIsDisplayed()
                capture("playlists-wave-refresh")
                compose.waitUntil(10_000) { !vm.state.value.loading }
            } finally { cleanup(vm) }
        }
    }

    private fun recentAt(minutesAgo: Long = 1) = java.time.Instant.now().minusSeconds(minutesAgo * 60).toString()
    private fun remotePause(version: Int, state: String = "paused", at: String = recentAt(), eligible: Boolean = state == "paused", device: String = "other-device", ids: List<String> = listOf("completion-0"), index: Int = 0, position: Int = 2000): String =
        jsonBody("version" to version, "device_id" to device, "track_ids" to jsonStrings(ids), "index" to index, "position_ms" to position,
            "mode" to "repeat_all", "playback_state" to state, "paused_at" to if (state == "paused") at else null,
            "handoff_supported" to true, "handoff_eligible" to eligible, "updated_at" to at).toString()

    private fun awaitHandoffNotice(vm: MusicViewModel, version: Int) {
        try {
            // The API/state update can finish before the first measured frame.
            // Wait for the actual notice and action to be visible, not just composed.
            // The handoff notice stays until the test explicitly accepts or dismisses it.
            if (vm.state.value.handoff?.version != version) {
                // Media3 can finish its asynchronous stop just after the initial
                // check; retry once after the controller has settled.
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
            }
            compose.waitUntil(5_000) {
                vm.state.value.handoff?.version == version &&
                    compose.onNodeWithTag("playback-handoff-notice").isDisplayed() &&
                    compose.onNodeWithText(uiString(R.string.load)).isDisplayed()
            }
        } catch (error: Throwable) {
            val tree = runCatching { compose.onRoot(useUnmergedTree = true).printToString() }.getOrDefault("UI unavailable")
            throw AssertionError(
                "Expected visible handoff $version; actual=${vm.state.value.handoff?.version}, " +
                    "playing=${vm.state.value.playing}, connected=${vm.state.value.connected}, " +
                    "mode=${vm.sharing.mode.value}, seen=${vm.sharing.lastSeen()}, " +
                    "offered=${vm.sharing.lastOfferedPause()}, error=${vm.state.value.error}\n$tree",
                error,
            )
        }
        val offer = requireNotNull(vm.state.value.handoff)
        compose.onNodeWithText(uiString(R.string.handoff_available, offer.index + 1, offer.trackIds.size,
            formatTime(offer.positionMs).padStart(5, '0'))).assertIsDisplayed()
        compose.onNodeWithTag("playback-handoff-notice").assertIsDisplayed().assertHeightIsEqualTo(52.dp)
        compose.onNodeWithTag("mini-player-open").assertDoesNotExist()
        compose.onNodeWithText(uiString(R.string.load)).assertIsEnabled()
    }

    @Test fun podcastHandoffPlaysOnLoadAndKeepsAutomaticRestorePaused() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            val pause = LongFormHandoff("podcast", "ep", "web", recentAt(), 2, "合成节目", "待播单集", 3000, source = "queue")
            fun poll(event: LongFormHandoff) {
                fixture.snapshot = gson.toJson(SharedPlayback(longForm = event, handoffSupported = true))
                runBlocking { vm.checkSharedPlayback() }
            }
            try {
                compose.runOnIdle { vm.observeProgress(false); vm.syncMode("ask") }
                poll(pause.copy(deviceId = vm.podcastProgress.deviceId()))
                assertNull(vm.state.value.handoff)
                poll(pause)
                compose.waitUntil(5000) { compose.onNodeWithText(pause.subtitle).isDisplayed() }
                compose.onNodeWithText(pause.title).assertIsDisplayed()
                compose.mainClock.advanceTimeBy(400)
                capture("handoff-podcast.png")
                fixture.headCode.set(404)
                assertTrue(runCatching { runBlocking { vm.acceptHandoff() } }.exceptionOrNull() is retrofit2.HttpException)
                assertTrue(vm.state.value.queue.isEmpty())
                fixture.headCode.set(200)
                compose.runOnIdle { vm.controller!!.repeatMode = Player.REPEAT_MODE_ALL; vm.controller!!.shuffleModeEnabled = true }
                compose.onNodeWithText(uiString(R.string.load)).performClick()
                compose.waitUntil(10_000) { vm.state.value.handoff == null && vm.state.value.queue.size == 2 }
                compose.runOnIdle {
                    assertEquals("ep", vm.state.value.current?.podcastEpisodeId)
                    assertTrue(vm.followsPodcastQueue)
                    assertFalse(vm.controller!!.shuffleModeEnabled)
                    assertEquals(Player.REPEAT_MODE_OFF, vm.controller!!.repeatMode)
                    assertTrue(vm.controller!!.playWhenReady)
                    assertTrue(vm.controller!!.currentPosition >= 3000L)
                }
                poll(pause.copy(positionMs = 2000, version = 3))
                assertNull(vm.state.value.handoff)
                compose.waitUntil(10_000) { vm.state.value.playing && "queue:play" in fixture.handoffEvents }
                compose.runOnIdle { vm.toggle() }
                compose.waitUntil(10_000) { "queue:pause" in fixture.handoffEvents }
                val writes = fixture.handoffEvents.size
                compose.runOnIdle { vm.syncMode("auto") }
                poll(pause.copy(source = "show", pausedAt = recentAt(2)))
                compose.runOnIdle {
                    assertFalse(vm.followsPodcastQueue)
                    assertFalse(vm.controller!!.playWhenReady)
                    assertEquals(3000L, vm.controller!!.currentPosition)
                }
                assertEquals(writes, fixture.handoffEvents.size)
                compose.runOnIdle { vm.syncMode("off"); vm.toggle() }
                compose.waitUntil(10_000) { "off:play" in fixture.handoffEvents }
                assertFalse(fixture.mutations.any { it.first.endsWith("/playback/state") || it.first.endsWith("/podcasts/queue") })
            } finally { cleanup(vm) }
        }
    }

    @Test fun audiobookHandoffRechecksVersionAccessAndChapterBeforeReplacingLocalPlayback() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            val pause = LongFormHandoff("audiobook", "book", "web", recentAt(), 2, "合成有声书", "第二章", 2000,
                chapterIndex = 1, playbackRate = 1.5f)
            fun snapshot(event: LongFormHandoff) = gson.toJson(SharedPlayback(longForm = event, handoffSupported = true))
            try {
                compose.runOnIdle { vm.observeProgress(false); vm.syncMode("ask") }
                fixture.snapshot = snapshot(pause.copy(deviceId = vm.repository.bookDeviceId()))
                runBlocking { vm.checkSharedPlayback() }
                assertNull(vm.state.value.handoff)
                fixture.snapshot = snapshot(pause)
                runBlocking { vm.checkSharedPlayback() }
                compose.waitUntil(5000) { compose.onNodeWithText(pause.subtitle).isDisplayed() }
                compose.onNodeWithText(pause.title).assertIsDisplayed()
                compose.mainClock.advanceTimeBy(400)
                capture("handoff-audiobook.png")
                fixture.bookStatus = 403
                assertTrue(runCatching { runBlocking { vm.acceptHandoff() } }.exceptionOrNull() is retrofit2.HttpException)
                fixture.bookStatus = 200
                fixture.headCode.set(404)
                assertTrue(runCatching { runBlocking { vm.acceptHandoff() } }.exceptionOrNull() is retrofit2.HttpException)
                fixture.headCode.set(200)
                fixture.hiddenChapter = true
                assertTrue(runCatching { runBlocking { vm.acceptHandoff() } }.exceptionOrNull() is java.io.IOException)
                fixture.hiddenChapter = false
                fixture.resumeAfterSnapshot = snapshot(pause.copy(version = 3, positionMs = 4000))
                assertTrue(runCatching { runBlocking { vm.acceptHandoff() } }.exceptionOrNull() is java.io.IOException)
                assertNull(vm.bookPlayback.state.value.book)
                fixture.snapshot = snapshot(pause)
                runBlocking { vm.acceptHandoff() }
                compose.waitUntil(10_000) { vm.bookPlayback.state.value.attached && vm.state.value.bookBarActive }
                compose.runOnIdle {
                    val state = vm.bookPlayback.state.value
                    assertEquals("book", state.book?.id)
                    assertEquals(1, state.index)
                    assertTrue(vm.bookPlayback.positionMs.value >= 2000L)
                    assertEquals(1.5f, state.speed)
                    assertTrue(vm.state.value.queue.isEmpty())
                }
                compose.waitUntil(10_000) { vm.bookPlayback.state.value.playing && "playing:" in fixture.handoffEvents }
                fixture.snapshot = remotePause(50)
                runBlocking { vm.checkSharedPlayback() }
                assertNull(vm.state.value.handoff)
                compose.runOnIdle { vm.bookPlayback.pause() }
                compose.waitUntil(10_000) { "paused:" in fixture.handoffEvents }
                compose.runOnIdle { vm.bookPlayback.seekTo(1000) }
                compose.waitUntil(10_000) { "seek:" in fixture.handoffEvents }
            } finally {
                compose.runOnIdle { vm.bookPlayback.stopAndClose() }
                cleanup(vm)
            }
        }
    }

    @Test
    fun musicCastDoesNotPublishAnArtificialPause() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Direct DLNA requires Wi-Fi or Ethernet", DirectDlnaDiscovery.findLanIpv4(context) != null)
        Fixture().use { fixture ->
            val vm = connect(fixture)
            CastUiTest.StallingSpeaker().use { speaker ->
                try {
                    val song = gson.fromJson(fixture.track(0), Track::class.java)
                    val next = gson.fromJson(fixture.track(1), Track::class.java)
                    compose.runOnIdle {
                        vm.syncMode("ask")
                        vm.play(listOf(song, next), index = 0)
                    }
                    compose.waitUntil(12_000) {
                        vm.state.value.playing && gson.fromJson(fixture.snapshot, SharedPlayback::class.java).playbackState == "playing"
                    }
                    compose.runOnIdle {
                        vm.cast.applyLocalDiscovery(listOf(speaker.device))
                        vm.selectCastDirect(speaker.device)
                    }
                    compose.waitUntil(12_000) { !vm.cast.state.value.busy && vm.cast.state.value.activeState?.error == "dlna_music_start_stalled" }
                    val snapshot = gson.fromJson(fixture.snapshot, SharedPlayback::class.java)
                    assertFalse("Pausing the local transport to cast must not manufacture a pause offer", snapshot.handoffEligible)
                    speaker.unfreezeOnPlay.set(speaker.playCount.get() + 1)
                    compose.runOnIdle { vm.toggle() }
                    compose.waitUntil(10_000) { !vm.cast.state.value.busy && vm.cast.state.value.activeState?.state == "playing" }
                    speaker.unfreezeOnPlay.set(speaker.playCount.get() + 1)
                    speaker.nextTime = "0:00:05"
                    compose.runOnIdle { vm.next() }
                    compose.waitUntil(5_000) { speaker.playCount.get() == speaker.unfreezeOnPlay.get() }
                    compose.onNodeWithTag("mini-player-toggle").assertIsNotEnabled()
                    compose.waitUntil(10_000) { !vm.cast.state.value.busy && vm.cast.state.value.activeState?.trackId == next.id }
                    compose.onNodeWithTag("mini-player-toggle").assertIsEnabled()
                    assertFalse(gson.fromJson(fixture.snapshot, SharedPlayback::class.java).handoffEligible)
                    compose.runOnIdle { vm.selectCastLocal() }
                    compose.waitUntil(8_000) { !vm.cast.state.value.isCasting }
                    val previousVersion = gson.fromJson(fixture.snapshot, SharedPlayback::class.java).version
                    compose.runOnIdle { vm.toggle() }
                    compose.waitUntil(10_000) {
                        vm.state.value.playing && gson.fromJson(fixture.snapshot, SharedPlayback::class.java).version > previousVersion
                    }
                    compose.runOnIdle { vm.toggle() }
                    compose.waitUntil(8_000) { gson.fromJson(fixture.snapshot, SharedPlayback::class.java).handoffEligible }
                } finally {
                    compose.runOnIdle { vm.cast.reset(); vm.syncMode("off") }
                    cleanup(vm)
                }
            }
        }
    }

    @Test fun crossDevicePromptPlaysOnLoadAndAutoRestoreStaysPaused() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.observeProgress(false); vm.sharing.mode("ask") }
                for (ignored in listOf(remotePause(65, "playing"), remotePause(66, "unknown"), remotePause(67, eligible = false), remotePause(68, device = vm.deviceId()))) {
                    fixture.snapshot = ignored
                    runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                    compose.runOnIdle { assertNull(vm.state.value.handoff) }
                }
                fixture.snapshot = remotePause(70, ids = listOf("completion-0", "completion-1"), index = 1, position = 3000)
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                awaitHandoffNotice(vm, 70)
                compose.onNodeWithText(uiString(R.string.load)).performClick()
                try { compose.waitUntil(10_000) { vm.state.value.handoff == null && vm.state.value.queue.size == 2 } }
                catch (e: Throwable) {
                    val tree = runCatching { val roots = compose.onAllNodes(isRoot(), useUnmergedTree = true); (0 until roots.fetchSemanticsNodes().size).joinToString("\n") { roots[it].printToString() } }.getOrDefault("UI unavailable")
                    throw AssertionError("handoff=${vm.state.value.handoff != null}, queue=${vm.state.value.queue.size}, error=${vm.state.value.error}\n$tree", e)
                }
                compose.waitUntil(10_000) { compose.runOnIdle {
                    vm.controller!!.currentMediaItemIndex == 1 && vm.controller!!.currentPosition >= 3000L && vm.state.value.playing
                } }
                compose.runOnIdle { vm.seek(5000); vm.toggle() }
                compose.waitUntil(10_000) { compose.runOnIdle { !vm.controller!!.playWhenReady && !vm.controller!!.isPlaying } }
                compose.waitUntil(10_000) {
                    val saved = JsonParser.parseString(fixture.snapshot).asJsonObject
                    saved["position_ms"].asLong >= 4900 && saved.text("playback_state") == "paused"
                }
                assertTrue(fixture.mutations.any { it.first.endsWith("/playback/state") })
                val paused = gson.fromJson(fixture.snapshot, SharedPlayback::class.java)
                // Media3 can still deliver queued seek/pause events. Assert the
                // final state here; isolated duplicate-publish coverage below
                // does not race those legitimate position updates.
                assertEquals("paused", paused.playbackState)
                assertNotNull(paused.pausedAt)
                fixture.snapshot = remotePause(90)
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                runBlocking { withContext(Dispatchers.Main) { vm.dismissHandoff() } }
                compose.runOnIdle { assertNull(vm.state.value.handoff); vm.syncMode("off") }
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                compose.runOnIdle { assertNull(vm.state.value.handoff); vm.sharing.mode("auto") }
                fixture.snapshot = remotePause(91, at = recentAt(5))
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                compose.waitUntil(10_000) { vm.state.value.queue.size == 1 }
                compose.waitUntil(10_000) { compose.runOnIdle { vm.controller!!.currentPosition == 2000L } }
                compose.runOnIdle { assertFalse(vm.controller!!.playWhenReady) }
            } finally { vm.sharing.mode("off"); cleanup(vm) }
        }
    }
    @Test fun peerPauseWaitsBehindTheExpandedPlayer() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                val track = gson.fromJson(fixture.track(0), Track::class.java)
                compose.runOnIdle {
                    vm.observeProgress(false)
                    vm.syncMode("ask")
                    vm.play(listOf(track), 0, autoplay = false)
                }
                compose.waitUntil(10_000) { vm.state.value.current?.id == track.id }
                val slot = compose.onNodeWithTag("playback-slot")
                val localBounds = slot.assertHeightIsEqualTo(52.dp).getBoundsInRoot()
                compose.onNodeWithTag("mini-player-open").performClick()
                compose.onNodeWithTag("player-artists").assertIsDisplayed()
                fixture.snapshot = remotePause(120, ids = listOf("completion-1"))
                runBlocking { vm.checkSharedPlayback() }
                compose.runOnIdle { assertEquals(120, vm.state.value.handoff?.version) }
                compose.onNodeWithTag("playback-handoff-notice").assertDoesNotExist()
                capture("handoff-behind-player.png")
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                awaitHandoffNotice(vm, 120)
                assertEquals(localBounds, slot.getBoundsInRoot())
                capture("handoff-after-collapse.png")
                compose.onNodeWithTag("handoff-dismiss").performClick()
                compose.onNodeWithTag("playback-handoff-notice").assertDoesNotExist()
                compose.onNodeWithTag("mini-player-open").assertIsDisplayed()
                assertEquals(localBounds, slot.getBoundsInRoot())
                assertEquals(track.id, vm.state.value.current?.id)
                assertFalse(vm.state.value.playing)
                capture("handoff-dismissed.png")
            } finally { vm.sharing.mode("off"); cleanup(vm) }
        }
    }

    @Test fun resumeOfferDisappearsWhenPeerPlaysAndEachPauseIsOnlyOfferedOnce() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.observeProgress(false); vm.syncMode("ask") }
                fixture.snapshot = remotePause(120)
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                awaitHandoffNotice(vm, 120)
                fixture.snapshot = remotePause(121, "playing")
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                compose.onNodeWithTag("playback-handoff-notice").assertDoesNotExist()
                fixture.snapshot = remotePause(122)
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                runBlocking { withContext(Dispatchers.Main) { vm.dismissHandoff() } }
                compose.runOnIdle { assertNull(vm.state.value.handoff) }
                fixture.snapshot = remotePause(123, at = recentAt(10))
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                awaitHandoffNotice(vm, 123)
                fixture.snapshot = remotePause(124, "playing")
                val queueBefore = vm.state.value.queue
                runBlocking { withContext(Dispatchers.Main) { vm.acceptHandoff() } }
                compose.runOnIdle { assertNull(vm.state.value.handoff); assertEquals(queueBefore, vm.state.value.queue) }
                fixture.snapshot = remotePause(125, at = recentAt(20))
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                fixture.resumeAfterSnapshot = remotePause(126, "playing")
                try {
                    runBlocking { withContext(Dispatchers.Main) { vm.acceptHandoff() } }
                    fail("A peer resuming during queue loading must cancel the handoff")
                } catch (error: java.io.IOException) { assertTrue(error.message.orEmpty().contains(uiString(R.string.vm_other_device_resumed_or_expired))) }
                compose.runOnIdle { assertNull(vm.state.value.handoff); assertEquals(queueBefore, vm.state.value.queue) }
                assertFalse(fixture.mutations.any { it.first.endsWith("/playback/state") })
            } finally { vm.sharing.mode("off"); cleanup(vm) }
        }
    }


    @Test fun identicalPausedSnapshotsDoNotPublishAgain() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                val snapshot = SharedPlayback(trackIds = listOf("completion-0"), positionMs = 5000, playbackState = "paused")
                compose.runOnIdle { vm.sharing.mode("ask"); vm.sharing.localPlaybackStarted() }
                val saved = runBlocking { vm.sharing.publish(snapshot, force = true) }
                assertNotNull(saved)
                val writes = fixture.mutations.count { it.first.endsWith("/playback/state") }
                assertEquals(1, writes)
                repeat(3) { assertNull(runBlocking { vm.sharing.publish(saved!!, force = true) }) }
                assertEquals(writes, fixture.mutations.count { it.first.endsWith("/playback/state") })
                assertEquals("paused", gson.fromJson(fixture.snapshot, SharedPlayback::class.java).playbackState)
            } finally { cleanup(vm) }
        }
    }

    @Test fun automaticHandoffDoesNotOverwriteQueueAdditionCompletedInFlight() {
        Fixture(10).use { fixture ->
            val vm = connect(fixture)
            val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val holderThreads = mutableListOf<Thread>()
            val downloadReleases = mutableListOf<CountDownLatch>()
            val downloadsHoldTimedOut = AtomicBoolean(false)
            var activeGetRelease: CountDownLatch? = null
            try {
                val first = gson.fromJson(fixture.track(0), Track::class.java)
                val second = gson.fromJson(fixture.track(2), Track::class.java)
                val third = gson.fromJson(fixture.track(3), Track::class.java)
                val fourth = gson.fromJson(fixture.track(4), Track::class.java)
                compose.runOnIdle {
                    vm.observeProgress(false)
                    vm.play(listOf(first), autoplay = false)
                }
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        vm.state.value.current?.id == first.id &&
                            vm.state.value.queue.map { it.trackId } == listOf(first.id) &&
                            vm.controller?.let { !it.playWhenReady && !it.isPlaying } == true
                    }
                }
                fixture.snapshot = remotePause(50, ids = listOf("completion-1"), index = 0, position = 2500)
                compose.runOnIdle { vm.syncMode("auto") }

                // Case 1: checkSharedPlayback() captures sharedHandoffEpoch while enqueueTracks() holds downloads IO.
                val locked1 = CountDownLatch(1)
                val releaseDownloads1 = CountDownLatch(1).also { downloadReleases += it }
                val holder1 = Thread {
                    synchronized(vm.repository.downloads) {
                        locked1.countDown()
                        if (!releaseDownloads1.await(8, TimeUnit.SECONDS)) downloadsHoldTimedOut.set(true)
                    }
                }.also { holderThreads += it }
                holder1.start()
                assertTrue(locked1.await(5, TimeUnit.SECONDS))
                val added1 = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
                compose.runOnIdle { vm.addToQueue(second) { added1.set(it) } }
                val (requested1, releaseGet1) = fixture.holdNextPlaybackStateGet()
                activeGetRelease = releaseGet1
                val handoffJob = testScope.launch(Dispatchers.Main) { vm.checkSharedPlayback() }
                assertTrue(requested1.await(5, TimeUnit.SECONDS))
                releaseDownloads1.countDown()
                holder1.join(5_000)
                compose.waitUntil(10_000) { compose.runOnIdle { added1.get() == true } }
                releaseGet1.countDown()
                runBlocking { withTimeout(10_000) { handoffJob.join() } }
                compose.waitForIdle()
                assertEquals(
                    listOf("completion-0", "completion-2"),
                    compose.runOnIdle { vm.state.value.queue.map { it.trackId } },
                )
                assertEquals("completion-0", compose.runOnIdle { vm.state.value.current?.id })

                // Case 2: resumeShared() captures sharedHandoffEpoch before track fetch, so an in-flight enqueue completing during track lookup must abort handoff.
                val locked2 = CountDownLatch(1)
                val releaseDownloads2 = CountDownLatch(1).also { downloadReleases += it }
                val holder2 = Thread {
                    synchronized(vm.repository.downloads) {
                        locked2.countDown()
                        if (!releaseDownloads2.await(8, TimeUnit.SECONDS)) downloadsHoldTimedOut.set(true)
                    }
                }.also { holderThreads += it }
                holder2.start()
                assertTrue(locked2.await(5, TimeUnit.SECONDS))
                val added2 = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
                compose.runOnIdle { vm.addToQueue(third) { added2.set(it) } }
                val (requested2, releaseGet2) = fixture.holdNextTrackGet()
                activeGetRelease = releaseGet2
                val savedSnapshot = gson.fromJson(fixture.snapshot, SharedPlayback::class.java)
                val resumeFailure = testScope.async(Dispatchers.Main) {
                    runCatching { vm.resumeShared(savedSnapshot, requirePausedHandoff = true) }.exceptionOrNull()
                }
                assertTrue(requested2.await(5, TimeUnit.SECONDS))
                releaseDownloads2.countDown()
                holder2.join(5_000)
                compose.waitUntil(10_000) { compose.runOnIdle { added2.get() == true } }
                releaseGet2.countDown()
                val failure = runBlocking { withTimeout(10_000) { resumeFailure.await() } }
                assertTrue("Expected IllegalStateException, got $failure", failure is IllegalStateException)
                assertTrue(failure!!.message.orEmpty().contains(uiString(R.string.vm_local_playback_changed)))
                compose.waitForIdle()
                assertEquals(
                    listOf("completion-0", "completion-2", "completion-3"),
                    compose.runOnIdle { vm.state.value.queue.map { it.trackId } },
                )
                assertEquals("completion-0", compose.runOnIdle { vm.state.value.current?.id })

                // Case 3: acceptHandoff() captures sharedHandoffEpoch before its initial sharedPlayback() request, so an in-flight enqueue completing before resumeShared() must abort manual handoff.
                compose.runOnIdle { vm.syncMode("ask") }
                fixture.snapshot = remotePause(51, at = recentAt(2), ids = listOf("completion-1"), index = 0, position = 2500)
                runBlocking { withContext(Dispatchers.Main) { vm.checkSharedPlayback() } }
                compose.waitUntil(5_000) { compose.runOnIdle { vm.state.value.handoff?.version == 51 } }
                val locked3 = CountDownLatch(1)
                val releaseDownloads3 = CountDownLatch(1).also { downloadReleases += it }
                val holder3 = Thread {
                    synchronized(vm.repository.downloads) {
                        locked3.countDown()
                        if (!releaseDownloads3.await(8, TimeUnit.SECONDS)) downloadsHoldTimedOut.set(true)
                    }
                }.also { holderThreads += it }
                holder3.start()
                assertTrue(locked3.await(5, TimeUnit.SECONDS))
                val added3 = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
                compose.runOnIdle { vm.addToQueue(fourth) { added3.set(it) } }
                val (requested3, releaseGet3) = fixture.holdNextPlaybackStateGet()
                activeGetRelease = releaseGet3
                val acceptFailure = testScope.async(Dispatchers.Main) {
                    runCatching { vm.acceptHandoff() }.exceptionOrNull()
                }
                assertTrue(requested3.await(5, TimeUnit.SECONDS))
                releaseDownloads3.countDown()
                holder3.join(5_000)
                compose.waitUntil(10_000) { compose.runOnIdle { added3.get() == true } }
                releaseGet3.countDown()
                val failure3 = runBlocking { withTimeout(10_000) { acceptFailure.await() } }
                assertTrue("Expected IllegalStateException, got $failure3", failure3 is IllegalStateException)
                assertTrue(failure3!!.message.orEmpty().contains(uiString(R.string.vm_local_playback_changed)))
                compose.waitForIdle()
                assertEquals(
                    listOf("completion-0", "completion-2", "completion-3", "completion-4"),
                    compose.runOnIdle { vm.state.value.queue.map { it.trackId } },
                )
                assertEquals("completion-0", compose.runOnIdle { vm.state.value.current?.id })
                assertFalse("downloads hold latch timed out", downloadsHoldTimedOut.get())
                assertFalse("MockWebServer hold latch timed out", fixture.latchTimedOut.get())
            } finally {
                activeGetRelease?.countDown()
                downloadReleases.forEach { it.countDown() }
                holderThreads.forEach { it.join(2_000) }
                testScope.cancel()
                vm.sharing.mode("off")
                cleanup(vm)
            }
        }
    }
}
