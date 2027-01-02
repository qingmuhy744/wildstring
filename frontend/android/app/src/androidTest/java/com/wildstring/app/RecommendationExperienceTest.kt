package com.wildstring.app

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicViewModel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RecommendationExperienceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private class Fixture(@Volatile var canAddPodcasts: Boolean = true, val profile: String = "owner", val directoryCount: Int = 1) : java.io.Closeable {
        val server = MockWebServer(); val requests = ConcurrentLinkedQueue<Pair<String, String>>()
        val track = """{"id":"local-a","library_id":"mountain","title":"真实本库歌曲","artists":["合成艺人"],"album":"合成专辑","duration_ms":12000,"format":"mp3","status":"available","has_cover":false,"loved":false}"""
        val concert = """{"id":"local-b","title":"真实本库歌曲","artists":["合成艺人"],"album":"现场专辑","duration_ms":12000,"format":"mp3","status":"available","has_cover":false,"loved":false}"""
        @Volatile var dailyBusy = false
        @Volatile var libraries: String = """[{"id":"mountain","name":"Mountain","role":"editor","displayed":true}]"""
        @Volatile var dailyOffline = false
        @Volatile var home = """{"albums":[],"books":[],"episodes":[]}"""
        @Volatile var homeStatus = 200
        @Volatile var homeDelayMs = 0L
        @Volatile var dailyOverride: String? = null
        @Volatile var album = Album("a", "晚风里的歌", listOf("青山乐队"), 1, "local-a", "2024-06", "山野唱片",
            listOf("民谣"), "黄昏时分，乐手们在山脚的木屋里架起话筒。窗外松林起伏，远处的列车从山谷经过。".repeat(4), 2, libraryId = "mountain")
        @Volatile var summaryStatus = 200
        @Volatile var noListening = false
        // Written on the MockWebServer thread after the request is recorded; read by the test.
        @Volatile var preferences = """{"version":1,"use_ai":false,"use_lastfm":false,"count":20,"connection_id":"local","sources":["personal","community","discovery","revisit"],"lastfm_tags":[],"external_enabled":true,"external_refresh_days":7,"external_sources":["lastfm_charts"],"external_use_ai":false,"external_call_limit":6}"""
        var capabilities = """{
            "sources":["personal","community","discovery","revisit","apple_music_charts","listenbrainz_artists","lastfm_tags"],
            "external_sources":["apple_music_charts","lastfm_charts","lastfm_artists"]
        }"""
        private val directoryCover = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888).let { bitmap ->
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.rgb(143, 91, 57))
            val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(232, 209, 169) }
            canvas.drawCircle(32f, 32f, 18f, paint)
            java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
        }
        var wanted = false
        @Volatile var podcastAdded = false
        @Volatile var catalogGate: CountDownLatch? = null
        @Volatile var review = false
        @Volatile var directoryThrottled = false
        val podcastRole get() = if (!canAddPodcasts) "viewer" else if (profile == "owner") "manager" else "contributor"
        val podcast get() = """{"libraries":[{"id":"family","name":"电台","role":"$podcastRole"}],"can_manage":${podcastRole == "manager"},"id":"explore-show","title":"探索测试节目","author":"合成工作室","description":"公开节目简介","feed_url":"https://podcast.example/feed.xml","cover_url":"","total_episodes":1,"followed":true}"""
        val episode = """{"id":"explore-episode","podcast_id":"explore-show","guid":"episode-1","title":"探索后的第一集","audio_url":"https://podcast.example/episode.mp3","duration_seconds":1800,"pub_date":"2026-11-01T00:00:00Z"}"""
        val warnings = """[{"source":"ai","code":"budget_exhausted"},{"source":"apple_music_charts","code":"source_unavailable","region":"hk"}]"""
        val sources = """[{"id":"personal","status":"ok","matched":1},{"id":"listenbrainz_artists","status":"ok","matched":1},{"id":"apple_music_charts","status":"unavailable","matched":0,"error_code":"source_unavailable"}]"""
        fun daily() = """{"id":"daily","date":"2026-10-17","engine":"local+listenbrainz","connection_id":"local","source_status":$sources,"warnings":$warnings,"degraded":true,"items":[{"track":$track,"reason":"ListenBrainz 找到了与你常听或收藏的艺人相似的艺人","source_ids":["listenbrainz_artists","personal"]}]}"""
        fun external() = """{"id":"external-batch","status":"ready","connection_id":"local","generated_at":"2026-10-17T00:00:00Z","next_refresh_at":"2026-10-24T00:00:00Z","cached":true,"stale":false,"warnings":[],"source_status":[{"id":"apple_music_charts","status":"ok","matched":1,"candidate_count":2,"unmatched":1}],"items":[{"external_id":"outside","name":"想去寻找的新声音","artists":["库外艺人"],"album":null,"source_url":"https://music.apple.com/cn/album/synthetic/5?i=1","reason":"Apple Music 中国大陆榜 / Apple Music 台湾榜；尚未与本库精确匹配","evidence":[{"source":"apple_music_charts","summary":"Apple Music 中国大陆榜"},{"source":"apple_music_charts","summary":"Apple Music 台湾榜"}],"local_track":null,"wanted":$wanted},{"external_id":"inside","name":"真实本库歌曲","artists":["合成艺人"],"source_url":"https://www.last.fm/music/Local/song","reason":"本地匹配","evidence":[],"local_track":null,"local_versions":[$track,$concert],"wanted":true}]}"""
        init {
            val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
                    val path = request.requestUrl!!.encodedPath; val query = request.requestUrl!!.encodedQuery.orEmpty()
                    val body = request.body.readUtf8(); requests += "${request.method} $path?$query" to body
                    fun json(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
                    val user = """{"id":"experience-user","username":"alice","profile":"$profile","enabled":true,"version":1}"""
                    if (path.endsWith("/auth/login")) return@synchronized json(user).setHeader("Set-Cookie", "wildstring_session=experience; Path=/; Max-Age=3600; HttpOnly")
                    if (path.endsWith("/auth/status")) { val connected = request.getHeader("Cookie")?.contains("experience") == true; return@synchronized json("""{"configured":true,"authenticated":$connected,"user":${if (connected) user else "null"}}""") }
                    if (path.endsWith("/recommendations/home")) {
                        return@synchronized json(home).setResponseCode(homeStatus).setBodyDelay(homeDelayMs, TimeUnit.MILLISECONDS)
                    }
                    if (path.endsWith("/resume-mode")) return@synchronized json("""{"resume_mode":"auto"}""")
                    if (path.endsWith("/episodes/explore-episode")) return@synchronized json(episode)
                    if (path.endsWith("/episodes/explore-episode/progress")) return@synchronized json(
                        """{"episode_id":"explore-episode","position_seconds":4,"duration_seconds":12,"completed":false,"version":1,"device_id":"","session_id":"","sequence":0}""")
                    if (path.endsWith("/podcasts/discover") || path.endsWith("/podcasts/search")) {
                        if (directoryThrottled) return@synchronized json("""{"detail":{"code":"podcast_search_upstream_rate_limited","retry_after":60}}""").setResponseCode(429)
                        val results = (0 until directoryCount).joinToString(",") { index ->
                            val title = if (index == 0) "探索测试节目" else if (index % 2 == 0) "城市与声音：一段有很长标题的旅途 $index" else "The Long Weekend — conversations about music and everyday life $index"
                            val feed = if (index == 0) "https://podcast.example/feed.xml" else "https://podcast.example/feed-$index.xml"
                            """{"itunes_id":"${12345 + index}","title":"$title","author":"合成工作室 · Studio $index","feed_url":"$feed","artwork_url":"https://images.example.test/directory.png","artwork_key":${if (index % 4 == 3) "null" else "\"directory-fixture\""},"genres":["社会与文化"],"explicit":false,"catalog_podcast_id":null,"followed":${index % 4 == 2}}"""
                        }
                        return@synchronized json("""{"results":[$results],"regions":["${request.requestUrl!!.queryParameter("region") ?: "tw"}"],"explicit_hidden":0,"failed_regions":[]}""")
                    }
                    if (path.endsWith("/podcasts/directory-cover/directory-fixture")) return@synchronized MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(directoryCover))
                    if (path.endsWith("/podcasts/preview")) return@synchronized json("""{"title":"探索测试节目","author":"合成工作室","description":"<p>公开节目简介</p>","episode_count":1,"latest_episodes":[{"title":"探索后的第一集","pub_date":"2026-11-01"}],"catalog_podcast_id":null,"followed":false}""")
                    if (path.endsWith("/podcasts/downloads/mine")) {
                        val failed = listOf("podcast_download_too_large", "invalid_podcast_audio_url").mapIndexedNotNull { index, reason ->
                            val id = "failed-$index"
                            if (requests.any { it.first.startsWith("POST /api/v1/podcasts/episodes/$id/download") }) null
                            else """{"episode_id":"$id","episode_title":"Episode $index","podcast_title":"Show","error":"$reason"}"""
                        }
                        return@synchronized json("""{"failed_count":${failed.size},"failed":[${failed.joinToString()}],"total_pending":0}""")
                    }
                    if ("/podcasts/episodes/failed-" in path && path.endsWith("/download")) {
                        return@synchronized json("""{"id":"${path.substringBeforeLast('/').substringAfterLast('/')}","saved":true}""")
                    }
                    if (path.endsWith("/podcasts/explore-show/download-settings")) {
                        return@synchronized json("""{"version":2,"active":true,"download_policy":"none","retention_policy":"keep","slow_download":true}""")
                    }
                    if (path.endsWith("/podcasts/explore-show/settings")) return@synchronized json("""{"podcast":$podcast,"episodes":[$episode]}""")
                    if (path.endsWith("/podcasts/explore-show")) return@synchronized json("""{"podcast":$podcast,"episodes":[$episode]}""")
                    if (path.endsWith("/podcasts")) {
                        if (request.method == "POST" && review) return@synchronized json("""{"status":"pending","submission_id":"draft"}""").setResponseCode(202)
                        if (request.method == "POST") { podcastAdded = true; return@synchronized json("""{"podcast":$podcast,"episodes":[$episode]}""") }
                        return@synchronized json(if (podcastAdded) "[$podcast]" else "[]")
                    }
                    if (path.endsWith("/agent/access")) return@synchronized json("""{"enabled":true}""")
                    if (path.endsWith("/agent/connections")) return@synchronized json("""{"items":[{"id":"personal-one","name":"我的模型","model":"synthetic-one","enabled":true},{"id":"shared-one","name":"共享模型","model":"synthetic-two","enabled":true}],"total":2}""")
                    if (path.endsWith("/agent/notifications")) return@synchronized json("""{"items":[],"total":0,"unread_count":0,"high_watermark":0,"next_cursor":"test-cursor"}""")
                    if (path.endsWith("/recommendations/preferences")) {
                        if (request.method == "PUT") preferences = JsonParser.parseString(body).asJsonObject.apply { addProperty("version", 2) }.toString()
                        return@synchronized json(JsonParser.parseString(preferences).asJsonObject.apply {
                            add("source_capabilities", JsonParser.parseString(capabilities))
                        }.toString())
                    }
                    if (path.endsWith("/libraries")) return@synchronized json(libraries)
                    if (path.endsWith("/sharing")) {
                        catalogGate?.await(15, TimeUnit.SECONDS)
                        return@synchronized json("""{"spaces":[{"kind":"music","id":"mountain","role":"editor","name":"Mountain","displayed":true},{"id":"family","name":"电台","kind":"podcast","role":"$podcastRole","displayed":true,"require_confirmation":$review}]}""")
                    }
                    if (path.endsWith("/albums/a")) return@synchronized json(com.google.gson.Gson().toJson(album))
                    if (path.endsWith("/manage/metadata/albums")) {
                        if (request.requestUrl!!.queryParameter("library_id") != "mountain") return@synchronized json("{}").setResponseCode(422)
                        val edit = JsonParser.parseString(body).asJsonObject
                        if (album.metadataVersion == 2L) {
                            album = album.copy(description = "来自另一台设备", metadataVersion = 3)
                            return@synchronized json("""{"detail":"album_metadata_version_conflict"}""").setResponseCode(409)
                        }
                        album = album.copy(description = edit.text("album_description"), metadataVersion = 4)
                        return@synchronized json("""{"album_id":"a","updated":0}""")
                    }
                    if (path.endsWith("/daily/refresh") && dailyBusy) {
                        return@synchronized json("""{"detail":"recommendation_generation_in_progress"}""")
                            .setResponseCode(409).setBodyDelay(800, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    if (path.contains("/recommendations/daily")) {
                        if (dailyOffline) return@synchronized json("{}").setResponseCode(503)
                        return@synchronized json(dailyOverride ?: daily())
                    }
                    if (path.endsWith("/listening/summary")) {
                        if (summaryStatus != 200) {
                            return@synchronized json("""{"detail":"unavailable"}""").setResponseCode(summaryStatus)
                        }
                        return@synchronized json(if (noListening) "{}" else """{"play_count":279,"listened_ms":73560000,"tracks_played":136,"favorites":51}""")
                    }
                    if (path.endsWith("/recommendations/rankings")) {
                        if (noListening) return@synchronized json("""{"items":[]}""")
                        val period = request.requestUrl!!.queryParameter("period")
                        val coveredTrack = track.replace("\"has_cover\":false", "\"has_cover\":true")
                        if (period == "all") {
                            val other = coveredTrack.replace("local-a", "local-b")
                                .replace("真实本库歌曲", "在城市尽头的深夜电台录音")
                            return@synchronized json(
                                """{"scope":"personal","period":"all","metric":"plays","items":[
                                    {"rank":1,"track":$coveredTrack,"play_count":38},
                                    {"rank":2,"track":$other,"play_count":27}
                                ],"total":2,"limit":5,"offset":0}"""
                            )
                        }
                        return@synchronized json("""{"scope":"${request.requestUrl!!.queryParameter("scope")}","period":"$period","metric":"plays","items":[{"rank":1,"track":$coveredTrack,"play_count":8,"listened_ms":120000,"reason":"汇总"}],"total":1,"limit":20,"offset":0}""")
                    }
                    if (path.startsWith("/api/v1/books/book-") && path.endsWith("/cover")) {
                        val index = path.substringAfter("book-").substringBefore("/").toInt() - 1
                        val color = listOf("#E43834", "#127D99", "#F89424", "#743B98", "#19754F", "#CD325F")[index]
                        val bitmap = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bitmap)
                        canvas.drawColor(Color.parseColor(color))
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                        paint.color = Color.rgb(255, 228, 165)
                        canvas.drawCircle(62f + 22f * index, 112f, 47f, paint)
                        paint.color = Color.argb(95, 48, 21, 66)
                        canvas.drawCircle(260f - index * 24f, 409f, 190f, paint)
                        paint.color = Color.argb(110, 255, 178, 97)
                        canvas.drawCircle(12f + index * 26f, 428f, 145f, paint)
                        val bytes = java.io.ByteArrayOutputStream()
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                        bitmap.recycle()
                        return@synchronized MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(bytes.toByteArray()))
                    }
                    if (path.endsWith("/tracks/local-a/favorite") && request.method == "PUT") return@synchronized json("{}")
                    if (path.endsWith("/tracks/local-a/cover") || path.endsWith("/tracks/local-b/cover")) {
                        return@synchronized MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(directoryCover))
                    }
                    if (path.endsWith("/recommendations/external/feedback")) { wanted = JsonParser.parseString(body).asJsonObject.text("action") == "want"; return@synchronized json("""{"ok":true}""") }
                    if (path.contains("/recommendations/external")) return@synchronized json(external())
                    if (path.endsWith("/ai/discover")) return@synchronized json("""{"title":"本地候选歌单","mode":"local","connection_id":"personal-one","source_status":$sources,"warnings":$warnings,"degraded":true,"items":[{"track":$track,"reason":"本地检索","source_ids":["personal"]}]}""")
                    if (path.endsWith("/stream")) return@synchronized audioStreamFixture(request, audio, "audio/mpeg", "\"home\"")
                    if (path.endsWith("/lyrics")) return@synchronized json("""{"kind":"none","lines":[]}""")
                    if (path.endsWith("/listening") || path.endsWith("/recommendations/feedback")) return@synchronized json("{}")
                    if (path.endsWith("/playback/state")) return@synchronized json("""{"version":0,"track_ids":[],"position_ms":0,"index":0,"mode":"sequential"}""")
                    if (path.endsWith("/tracks") && libraries == "[]") return@synchronized json("{}").setResponseCode(403)
                    if (path.endsWith("/tracks")) return@synchronized json("""{"items":[$track],"total":1,"limit":50,"offset":0}""")
                    if (path.endsWith("/albums") || path.endsWith("/artists") || path.endsWith("/playlists")) return@synchronized json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                    json("{}").setResponseCode(404)
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }
        override fun close() = server.close()
    }
    private fun connect(fixture: Fixture): MusicViewModel {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val address = fixture.server.url("/").newBuilder().host("127.0.0.1").build().toString()
        val login = compose.runOnIdle { vm.repository.session.invalidate(); vm.settings.appearance("light"); vm.sharing.mode("off"); vm.connect(address, "alice", "synthetic-password", true) }
        compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.connecting && !vm.state.value.loading }
        // Login dismisses a separate window; state can be connected before touch focus returns.
        compose.waitUntil(10_000) {
            var focused = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync { focused = compose.activity.hasWindowFocus() }
            focused
        }
        return vm
    }
    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
    ).use { it.readBytes() }
    private fun openDaily() {
        compose.onNodeWithTag("nav-search").assertIsDisplayed().performClick()
        compose.onNodeWithTag("discovery-page").performScrollToNode(hasTestTag("home-open-daily"))
        compose.onNodeWithTag("home-open-daily").assertIsDisplayed().performClick()
    }
    private fun openMusicTool(label: Int) {
        compose.onNodeWithTag("nav-profile").performClick()
        compose.onNode(hasText(uiString(label)) and hasAnyAncestor(hasTestTag("music-shortcuts")) and hasClickAction())
            .performScrollTo().assertIsDisplayed().performClick()
    }
    private fun cleanup(vm: MusicViewModel) { compose.runOnIdle { vm.controller?.stop(); vm.controller?.clearMediaItems(); vm.repository.session.invalidate() } }
    private fun capture(name: String) {
        compose.waitForIdle(); val instrumentation = InstrumentationRegistry.getInstrumentation(); instrumentation.uiAutomation.waitForIdle(500, 5_000)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { java.io.File(it) } ?: instrumentation.targetContext.getExternalFilesDir(null)!!
        directory.mkdirs(); java.io.File(directory, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    }
    @Test fun homeRecommendationsMixed() {
        Fixture().use { fixture ->
            val albums = (1..6).joinToString(",") { index ->
                networkGson().toJson(fixture.album.copy(id = "album-$index", title = "晚风里的歌 · 第${index}辑"))
            }
            val books = (1..6).joinToString(",") { index ->
                """{"id":"book-$index","title":"沿河而行 · 第${index}卷","authors":["林川"],"library_id":"fiction","has_ebook":true,"has_cover":true}"""
            }
            val episodes = (1..4).joinToString(",") { index ->
                """{"id":"new-$index","podcast_id":"explore-show","podcast_title":"漫游工作室","title":"穿过山谷的列车与深夜电台 · $index","cover_url":null}"""
            }
            val currentTrack = fixture.track.replace("\"has_cover\":false", "\"has_cover\":true")
            fixture.home = """{"resume_track":$currentTrack,"position_ms":3200,
                "resume_episode":{"id":"explore-episode","podcast_id":"explore-show","podcast_title":"漫游工作室","title":"探索后的第一集","position_seconds":2},
                "resume_book":{"id":"river","title":"沿河而行","authors":["林川"],"library_id":"fiction","has_ebook":true,
                    "resume_kind":"reading","reading_progress":{"chapter_title":"第一章 旧桥"}},
                "episodes":[$episodes],"albums":[$albums],"books":[$books]}"""
            val daily = listOf("山林来信", "海上长夜与南方的风", "雨中的木屋", "回到城市").mapIndexed { index, title ->
                val song = fixture.track.replace("local-a", "picks-$index").replace("真实本库歌曲", title)
                """{"track":$song,"reason":"从本地曲库中选取","source_ids":["discovery"]}"""
            }
            fixture.dailyOverride = """{"id":"daily","date":"2026-11-07","items":$daily}"""
            val vm = connect(fixture)
            try {
                compose.waitUntil(15_000) { vm.state.value.librariesSupported && !vm.state.value.loading &&
                    vm.daily.value.batch?.items?.size == 4 && vm.controller != null }
                val list = compose.onNodeWithTag("discovery-page")
                val resume = compose.onNodeWithTag("home-continue")
                compose.onNodeWithTag("library-covers").assertDoesNotExist()
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme) }
                list.performScrollToIndex(0)
                resume.performScrollToIndex(0)
                val resumeIndex = resume.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
                assertEquals(listOf(0, 1, 2), listOf("music", "podcast", "book").map(resumeIndex))
                val sectionIndex = list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
                assertEquals(listOf(0, 1, 2, 3, 4), listOf("discovery-header", "home-daily", "home-episodes",
                    "discovery-albums", "discovery-books").map(sectionIndex))
                val left = list.getBoundsInRoot().left.value + 20f
                for (tag in listOf("catalog-search", "home-resume-music", "home-open-daily", "home-daily-picks-0")) {
                    assertEquals(tag, left, compose.onNodeWithTag(tag).assertIsDisplayed().getBoundsInRoot().left.value, 1f)
                }
                compose.onNodeWithTag("music-shortcuts").assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.recommendation_source_discovery)).assertDoesNotExist()
                capture("home-mixed-$theme.png")
                list.performScrollToNode(hasTestTag("home-daily-picks-2"))
                compose.onNodeWithTag("home-daily-picks-3").assertDoesNotExist()
                list.performScrollToNode(hasTestTag("home-episodes"))
                compose.onNodeWithTag("home-episode-new-1").assertIsDisplayed()
                capture("home-episodes-$theme.png")
                list.performScrollToIndex(4)
                val book = compose.onNodeWithTag("discovery-book-book-1").assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.recently_added_tracks)).assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.recently_played)).assertDoesNotExist()
                capture("home-books-$theme.png")
                list.performScrollToIndex(0)
                resume.performScrollToIndex(2)
                compose.onNodeWithTag("home-resume-book").assertIsDisplayed()
                resume.performScrollToIndex(0)
                // A restored local queue starts at zero while another device has a later bookmark.
                val first = checkNotNull(vm.state.value.home?.resumeTrack)
                compose.runOnIdle { vm.play(listOf(first, first.copy(id = "local-b")), autoplay = false, positionMs = 0L) }
                compose.waitUntil(10_000) { vm.state.value.queue.size == 2 && vm.state.value.current?.id == first.id && !vm.state.value.buffering }
                compose.onNodeWithTag("home-resume-music").performClick()
                compose.waitUntil(15_000) { vm.state.value.playing }
                assertTrue("Resume must apply the 3.2 s bookmark before natural playback catches up", vm.position.value >= 2800)
                assertEquals(listOf("local-a", "local-b"), vm.state.value.queue.map { it.trackId })
                compose.runOnIdle { vm.pausePlayback() }
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                val mini = compose.onNodeWithTag("mini-player")
                compose.waitUntil(10_000) { resume.isDisplayed() && mini.isDisplayed() && !vm.state.value.playing }
                assertTrue(vm.position.value > 0)
                auditShot("home-paused", settle = true)
                list.performScrollToIndex(4)
                val player = mini.fetchSemanticsNode().boundsInRoot
                val end = book.fetchSemanticsNode().boundsInRoot
                assertTrue("Last book must scroll clear of playback controls", end.bottom <= player.top + 1f)
                // Scroll back until the lower third of the coloured cover passes behind the mini player.
                val cover = compose.onNodeWithContentDescription("沿河而行 · 第1卷", useUnmergedTree = true)
                val artwork = cover.fetchSemanticsNode().boundsInRoot
                val scroll = artwork.top + artwork.height * 2f / 3f - player.center.y
                list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, scroll)) }
                compose.waitUntil(5_000) { cover.fetchSemanticsNode().boundsInRoot.overlaps(player) }
                compose.waitForIdle()
                assertTrue("Book artwork must pass behind the mini player", cover.fetchSemanticsNode().boundsInRoot.overlaps(player))
                auditShot("home-underlay", settle = true)
                list.performScrollToIndex(0)
                resume.performScrollToIndex(1)
                compose.onNodeWithTag("home-resume-podcast").performClick()
                compose.waitUntil(15_000) { vm.state.value.current?.podcastEpisodeId == "explore-episode" &&
                    fixture.requests.any { it.first.startsWith("GET /api/v1/podcasts/episodes/explore-episode/progress") } }
                capture("home-resumed-podcast.png")
            } finally { cleanup(vm) }
        }
    }

    @Test fun homeRecommendationsWithoutMusicAndRetry() {
        Fixture().use { fixture ->
            fixture.libraries = "[]"
            fixture.homeStatus = 503
            val vm = connect(fixture)
            try {
                compose.waitUntil(15_000) { vm.state.value.librariesSupported && !vm.state.value.loading && vm.state.value.homeError != null }
                compose.onNodeWithTag("home-open-daily").assertDoesNotExist()
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme) }
                capture("home-error.png")
                fixture.home = """{"episodes":[{"id":"new","podcast_id":"explore-show","title":"探索后的第一集","podcast_title":"探索测试节目"}]}"""
                fixture.homeStatus = 200
                fixture.homeDelayMs = 2300
                compose.onNodeWithText(uiString(R.string.retry)).performClick()
                compose.waitUntil(5_000) { compose.onNodeWithTag("discovery-skeleton").isDisplayed() }
                capture("home-loading.png")
                compose.waitUntil(10_000) { compose.onNodeWithTag("home-episode-new").isDisplayed() }
                compose.onNodeWithTag("home-continue").assertDoesNotExist()
                compose.onNodeWithTag("music-shortcuts").assertDoesNotExist()
                assertFalse(fixture.requests.any { it.first.contains("/recommendations/daily") })
                capture("home-podcast-only.png")
                fixture.home = """{"episodes":[],"books":[],"albums":[]}"""
                fixture.homeDelayMs = 0
                compose.runOnIdle { vm.load() }
                compose.waitUntil(10_000) { compose.onNodeWithTag("open-content-display").isDisplayed() }
                capture("home-empty.png")
                compose.onNodeWithTag("nav-profile").performClick()
                compose.onNodeWithTag("personal-shortcuts").assertIsDisplayed()
                compose.onNodeWithTag("music-shortcuts").assertDoesNotExist()
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                compose.waitUntil(10_000) { compose.onNodeWithTag("open-content-display").isDisplayed() }
                compose.onNodeWithTag("open-content-display").performClick()
                compose.waitUntil(10_000) { compose.onNodeWithTag("settings-page").isDisplayed() }
            } finally { cleanup(vm) }
        }
    }

    @Test fun dailyRefreshSurvivesLeavingAndPullOnlyReads() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                fixture.dailyBusy = true
                openDaily()
                compose.waitUntil(10_000) { vm.daily.value.batch != null && !vm.daily.value.busy }
                compose.onNodeWithTag("daily-refresh").performClick()
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(10_000) { vm.daily.value.error != null }
                assertEquals(uiString(R.string.daily_generating), vm.daily.value.error)
                openDaily()
                compose.waitUntil(10_000) { !vm.daily.value.busy && vm.daily.value.error == null }
                val reads = { fixture.requests.count { it.first.startsWith("GET /api/v1/recommendations/daily?") } }
                val before = reads()
                compose.onNodeWithTag("daily-recommendations").performTouchInput { swipeDown() }
                compose.waitUntil(10_000) { reads() > before }
                assertEquals(1, fixture.requests.count { it.first.startsWith("POST /api/v1/recommendations/daily/refresh") })
            } finally { cleanup(vm) }
        }
    }

    @Test fun revokedDailyCannotReturnFromCacheOrLateRefresh() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                compose.waitUntil(10_000) { vm.state.value.libraries.isNotEmpty() }
                openDaily()
                compose.waitUntil(10_000) { vm.daily.value.batch?.items?.size == 1 && !vm.daily.value.busy }
                fixture.dailyBusy = true
                compose.onNodeWithTag("daily-refresh").performClick()
                compose.waitUntil(5_000) { fixture.requests.any { it.first.contains("/daily/refresh") } }
                fixture.libraries = "[]"
                fixture.dailyOffline = true
                compose.runOnIdle { vm.refreshLibraries(recheck = true) }
                compose.waitUntil(10_000) { vm.state.value.libraries.isEmpty() && !vm.daily.value.busy && compose.onNodeWithText(uiString(R.string.home_no_music_access)).isDisplayed() }
                assertNull(vm.daily.value.batch)
                assertNull(runBlocking { vm.repository.cachedDaily() })
                compose.onNodeWithTag("daily-track-local-a").assertDoesNotExist()
                compose.onNodeWithTag("daily-play").assertIsNotEnabled()
                auditShot("daily-revoked")
            } finally { cleanup(vm) }
        }
    }

    @Test fun albumEditRecreationRequiresReviewOfNewVersion() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.openAlbum(fixture.album) }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("album-info").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("album-info").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("album-edit").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("album-edit").performClick()
                compose.onNodeWithTag("album-draft").performTextReplacement("保留我的草稿")
                fixture.album = fixture.album.copy(metadataVersion = 3, description = "版本三")
                compose.activityRule.scenario.recreate()
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.album_conflict)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("album-draft").assertTextContains("保留我的草稿")
                compose.onNode(hasText("版本三") and hasAnyAncestor(isDialog())).assertExists()
                assertTrue(fixture.requests.none { it.first.startsWith("PUT /api/v1/manage/metadata/albums") })
                auditShot("album-recreated")
                compose.onNodeWithTag("album-save").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("album-draft").fetchSemanticsNodes().isEmpty() }
                val body = fixture.requests.single { it.first.startsWith("PUT /api/v1/manage/metadata/albums") }.second
                assertEquals(3L, JsonParser.parseString(body).asJsonObject.number("album_metadata_version"))
                fixture.album = fixture.album.copy(metadataVersion = 5, description = "刷新后的简介")
                compose.onNodeWithTag("catalog-refresh-area").performTouchInput { swipeDown() }
                compose.waitUntil(10_000) { compose.onAllNodesWithText("刷新后的简介").fetchSemanticsNodes().isNotEmpty() }
                assertTrue(fixture.requests.any { it.first.contains("albums/a?include_unavailable=true") })
            } finally { cleanup(vm) }
        }
    }

    @Test fun albumDescriptionConflictPreservesDraftAndPlayerReturnsToCatalog() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
            val originalScale = Settings.Global.getString(compose.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE)
                ?.takeIf { it.isNotBlank() && it != "null" } ?: "1.0"
            try {
                shell("settings put global animator_duration_scale 1.0")
                compose.waitUntil(5_000) { ValueAnimator.areAnimatorsEnabled() }
                compose.runOnIdle {
                    vm.settings.appearance(theme)
                    vm.settings.interfaceAnimations(true)
                    vm.openAlbum(Album("a", "晚风里的歌", listOf("青山乐队"), 1, "local-a"))
                }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("album-description").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("album-meta").assertTextEquals("2024 · 山野唱片 · 民谣")
                if (compose.onNodeWithTag("bottom-navigation").isDisplayed()) {
                    compose.onNodeWithTag("track-subtitle-0", useUnmergedTree = true).assertTextEquals("合成艺人")
                }
                auditShot("album")
                val before = compose.onNodeWithTag("catalog-play-all").fetchSemanticsNode().boundsInRoot
                compose.onNodeWithTag("album-description").performClick()
                compose.onNodeWithTag("album-full-description").assertIsDisplayed()
                compose.waitForIdle()
                auditShot("album-info")
                compose.onNodeWithTag("album-edit").performScrollTo().performClick()
                compose.onNodeWithTag("album-draft").performTextReplacement("录于山间")
                compose.onNodeWithTag("album-save").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("来自另一台设备").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("album-draft").assertTextContains("录于山间")
                compose.onNodeWithTag("album-save").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("album-draft").fetchSemanticsNodes().isEmpty() }
                compose.onNodeWithTag("album-description").assertTextEquals("录于山间")
                compose.onNodeWithTag("album-info-sheet").assertDoesNotExist()
                compose.onNodeWithTag("album-description").performClick()
                compose.onNodeWithTag("album-full-description").assertTextEquals("录于山间")
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                assertTrue(compose.onNodeWithTag("catalog-play-all").fetchSemanticsNode().boundsInRoot.top <= before.top)
                val edits = fixture.requests.filter { it.first.startsWith("PUT /api/v1/manage/metadata/albums") }
                    .map { JsonParser.parseString(it.second).asJsonObject }
                assertEquals(listOf(2L, 3L), edits.map { it.number("album_metadata_version") })
                assertTrue(edits.all { it.keySet() == setOf("album_id", "album_description", "album_metadata_version") })
                compose.runOnIdle { vm.play(vm.state.value.tracks) }
                compose.waitUntil(15_000) { vm.state.value.playing && compose.onAllNodesWithTag("mini-player-open").fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                auditShot("mini")
                compose.mainClock.autoAdvance = false
                compose.onNodeWithTag("mini-player-open").performClick()
                compose.mainClock.advanceTimeBy(96)
                compose.waitForIdle()
                auditShot("player-transition")
                compose.mainClock.autoAdvance = true
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("artwork-atmosphere").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("artwork-atmosphere").assertIsDisplayed()
                compose.onNodeWithTag("playback-visual-cover").assertIsDisplayed()
                compose.waitForIdle()
                auditShot("player-cover")
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("album-description").assertIsDisplayed()
            } finally {
                try {
                    compose.mainClock.autoAdvance = true
                    shell("settings put global animator_duration_scale $originalScale")
                    compose.waitUntil(5_000) { ValueAnimator.areAnimatorsEnabled() == ((originalScale.toFloatOrNull() ?: 1f) > 0f) }
                } finally {
                    cleanup(vm)
                }
            }
        }
    }

    @Test fun aiDiscoveryRetainsThePromptAndSelectedSongs() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme) }
                openMusicTool(R.string.home_find_music)
                val prompt = "选一首最近没听过的歌"
                val panel = compose.onNodeWithTag("ai-discovery")
                compose.onNodeWithTag("ai-discovery-prompt").performTextReplacement(prompt)
                compose.onNodeWithText(uiString(R.string.rec_panel_ai_generate_candidates)).performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("ai-discovery-result").fetchSemanticsNodes().isNotEmpty() }
                val request = JsonParser.parseString(fixture.requests.single { it.first.startsWith("POST /api/v1/ai/discover?") }.second).asJsonObject
                assertEquals(prompt, request.text("prompt"))
                assertEquals("local", request.text("connection_id"))
                val row = hasText("真实本库歌曲") and isToggleable() and hasAnyAncestor(hasTestTag("ai-discovery"))
                panel.performScrollToNode(row)
                compose.onNode(row).assertIsOn().performClick().assertIsOff()
                val preview = hasText(uiString(R.string.rec_panel_preview_candidates))
                panel.performScrollToNode(preview)
                compose.onNode(preview).assertIsNotEnabled()
                compose.onNodeWithText(uiString(R.string.rec_panel_confirm_save_playlist)).assertIsNotEnabled()
                panel.performScrollToNode(row)
                compose.onNode(row).performClick().assertIsOn()
                panel.performScrollToNode(preview)
                compose.onNode(preview).assertIsEnabled()
                panel.performScrollToIndex(0)
                compose.onNodeWithTag("ai-discovery-prompt").assertTextContains(prompt)
                auditShot("ai-discovery", settle = true)
            } finally {
                compose.runOnIdle { vm.settings.appearance("system") }
                cleanup(vm)
            }
        }
    }
    @Test fun dailyPreferencesShareConnectionsAndRankingsOnlyExposePlayableAggregate() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                openDaily()
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("daily-summary") and hasText(uiString(R.string.daily_summary, 1), substring = true)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("daily-summary").assertTextContains(uiString(R.string.recommendation_source_personal), substring = true)
                compose.onNode(hasTestTag("daily-track-local-a") and hasText(uiString(R.string.recommendation_source_listenbrainz), substring = true)).assertDoesNotExist()
                compose.onNode(hasTestTag("daily-track-local-a") and hasText(uiString(R.string.rec_panel_reason_listenbrainz))).assertExists()
                compose.onNodeWithTag("daily-recommendations").performScrollToNode(hasTestTag("daily-track-local-a"))
                val more = hasTestTag("daily-more-local-a") and hasClickAction()
                // The clickable row merges descendants; target the actual nested button.
                compose.waitUntil(10_000) { compose.onAllNodes(more, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.recommendation_not_interested), substring = false).assertDoesNotExist()
                compose.onNode(more, useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
                compose.onNodeWithText(uiString(R.string.recommendation_not_interested), substring = false).assertIsDisplayed()
                InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                compose.onNodeWithTag("daily-recommendations").performScrollToIndex(0)
                compose.onNodeWithTag("daily-more-actions").performClick()
                compose.onNodeWithTag("recommendation-evidence").performClick()
                compose.onNodeWithText(uiString(R.string.rec_panel_issue_budget)).assertExists()
                compose.onNodeWithText(uiString(R.string.rec_panel_evidence_engine_local)).assertExists()
                compose.onNodeWithText("${uiString(R.string.rec_apple_hk)}：${uiString(R.string.rec_panel_issue_unavailable)}").assertExists()
                compose.onNodeWithTag("daily-more-actions").performClick()
                compose.onNodeWithTag("recommendation-settings").performClick()
                compose.onNodeWithText(uiString(R.string.rec_panel_save_preferences)).assertIsNotEnabled()
                compose.onNodeWithTag("recommendation-source-community").performScrollTo().assertIsOn().performClick().assertIsOff()
                compose.onNodeWithTag("recommendation-source-lastfm_charts").assertDoesNotExist()
                for (source in listOf("apple_music_charts", "listenbrainz_artists")) {
                    compose.onNodeWithTag("recommendation-source-$source").performScrollTo().assertIsOff().performClick().assertIsOn()
                }
                compose.onNodeWithTag("recommendation-source-lastfm_tags").performScrollTo()
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    capture("recommendation-sources-$theme.png")
                }
                compose.runOnIdle { vm.settings.appearance("light") }
                compose.onNodeWithTag("ai-connection-choice").performScrollTo().assertTextContains(uiString(R.string.rec_local_rules)).performClick()
                compose.onNodeWithTag("ai-connection-local").assertExists()
                capture("recommendation-model-choice.png")
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("ai-connection-personal-one").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("ai-connection-personal-one").performClick()
                compose.onNodeWithTag("ai-connection-choice").assertTextContains("我的模型 · synthetic-one")
                compose.onNodeWithText("保存偏好").performClick()
                compose.waitUntil(10_000) { fixture.requests.any { it.first.startsWith("PUT ") } }
                // The request is recorded before the fixture stores its body; wait for the stored copy.
                compose.waitUntil(10_000) { JsonParser.parseString(fixture.preferences).asJsonObject.number("version") == 2L }
                val saved = JsonParser.parseString(fixture.preferences).asJsonObject
                assertFalse(saved.has("source_capabilities"))
                assertEquals("lastfm_charts", saved["external_sources"].asJsonArray.single().asString)
                assertEquals("personal-one", saved.text("connection_id")); assertFalse(saved["sources"].asJsonArray.any { it.asString == "community" })
                assertTrue(saved["sources"].asJsonArray.map { it.asString }.containsAll(listOf("apple_music_charts", "listenbrainz_artists")))
                capture("recommendation-daily-phone.png")
                compose.onNodeWithTag("daily-recommendations").performScrollToIndex(0)
                compose.onNodeWithTag("daily-more-actions").performClick()
                compose.onNodeWithTag("daily-rankings").performClick()
                compose.onNode(hasText(uiString(R.string.listening_rankings)) and
                    hasAnyAncestor(hasTestTag("feature-daily"))).assertIsDisplayed()
                compose.onNodeWithText("大家常听", substring = false).performClick()
                compose.waitUntil(10_000) { fixture.requests.any { it.first.contains("/rankings?") && it.first.contains("scope=community") } }
                val privacy = uiString(R.string.rec_panel_rankings_community_hint)
                compose.onNodeWithText(privacy).assertDoesNotExist()
                compose.onNodeWithContentDescription(privacy, substring = true).assertExists()
                compose.onNode(hasText("真实本库歌曲") and hasAnyAncestor(hasTestTag("listening-rankings"))).performClick()
                compose.waitUntil(10_000) { vm.state.value.current?.id == "local-a" }
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    capture("rankings-$theme.png")
                }
                compose.runOnIdle { vm.settings.appearance("light") }
            } catch (error: Exception) {
                capture("recommendation-daily-failure.png")
                throw error
            } finally { cleanup(vm) }
        }
    }
    @Test fun dailySelectionAndLyricsKeepTheCurrentQueueAndPauseState() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                openDaily()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("daily-track-local-a").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("daily-play").performClick()
                compose.waitUntil(10_000) { vm.state.value.current?.id == "local-a" }
                compose.runOnIdle { vm.controller?.pause() }
                compose.waitUntil(5_000) { !vm.state.value.playing }
                val entry = vm.state.value.entryId
                val before = compose.runOnIdle { vm.controller!!.currentPosition }
                val list = compose.onNodeWithTag("daily-recommendations")
                list.performScrollToNode(hasTestTag("daily-track-local-a"))
                val more = compose.onNode(hasTestTag("daily-more-local-a") and hasClickAction(), useUnmergedTree = true)
                val heart = compose.onNodeWithTag("daily-favorite-local-a")
                val pad = compose.activity.resources.configuration.run { minOf(screenWidthDp, screenHeightDp) >= 600 }
                val bounds = list.getBoundsInRoot()
                if (pad && bounds.right - bounds.left >= 760.dp) {
                    heart.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
                        .assertContentDescriptionEquals(uiString(R.string.favorite_add)).performClick()
                } else {
                    heart.assertDoesNotExist()
                    more.performScrollTo().performClick()
                    compose.onNodeWithText(uiString(R.string.favorite_add)).performClick()
                }
                compose.waitUntil(5_000) { vm.state.value.pendingFavorites.isEmpty() &&
                    vm.state.value.current?.loved == true && vm.daily.value.batch?.items?.single()?.track?.loved == true }
                more.performScrollTo().performClick()
                compose.onNodeWithText(uiString(R.string.favorite_remove)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.lyrics_view), substring = false).performClick()
                compose.onNodeWithTag("recommendation-lyrics").assertExists()
                compose.onNodeWithText(uiString(R.string.lyrics_preview_close), substring = false).performClick()
                assertEquals(entry, vm.state.value.entryId)
                assertFalse(vm.state.value.playing)
                assertTrue(kotlin.math.abs(compose.runOnIdle { vm.controller!!.currentPosition } - before) < 250)
                // Long press starts the selection with that song already picked.
                compose.onNodeWithTag("daily-recommendations").performScrollToNode(hasTestTag("daily-track-local-a"))
                compose.onNodeWithTag("daily-track-local-a").performTouchInput { longClick() }
                compose.onNodeWithTag("daily-select-local-a", useUnmergedTree = true).assertIsOn()
                heart.assertDoesNotExist()
                compose.onNodeWithTag("daily-selection-play-next").performClick()
                compose.waitUntil(5_000) { vm.state.value.queue.size == 2 }
                assertEquals(entry, vm.state.value.entryId)
                assertFalse(vm.state.value.playing)
                assertEquals(listOf("local-a", "local-a"), vm.state.value.queue.map { it.trackId })
                capture("recommendation-selection-queue.png")
                compose.onNodeWithTag("daily-selection").assertDoesNotExist()
                compose.onNode(hasTestTag("mini-player-open") and hasAnyAncestor(hasTestTag("daily-mini-player"))).performClick()
                val stage = hasTestTag("player-visual-stage") or hasTestTag("player-visual-stage-tablet")
                compose.waitUntil(5_000) { compose.onAllNodes(stage).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(stage).assertIsDisplayed()
                compose.onNodeWithTag("feature-daily").assertDoesNotExist()
                compose.onNodeWithTag("recommendation-lyrics").assertDoesNotExist()
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("feature-daily").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(entry, vm.state.value.entryId)
            } finally { cleanup(vm) }
        }
    }

    @Test fun assistantEntryUsesCurrentMobileWorkspace() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.onNodeWithTag("nav-assistant").performClick()
                val assistantTitle = uiString(R.string.agent_ws_assistant_title)
                compose.waitUntil(10_000) { compose.onAllNodesWithText(assistantTitle).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(assistantTitle).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.agent_ws_prompt_example_1), substring = true).assertExists()
            } finally { cleanup(vm) }
        }
    }

    @Test fun pausedAssistantPlayerCollapsesAndCanBeReopenedWithoutLosingTheQueue() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.play(vm.state.value.tracks) }
                compose.waitUntil(10_000) { vm.state.value.playing }
                compose.runOnIdle { vm.controller?.pause() }
                compose.waitUntil(5_000) { !vm.state.value.playing }
                val entry = vm.state.value.entryId
                compose.onNodeWithTag("mini-player").assertExists()
                compose.onNodeWithTag("nav-assistant").performClick()
                compose.onNodeWithTag("mini-player").assertDoesNotExist()
                compose.onNodeWithTag("assistant-paused-player").assertIsDisplayed().performClick()
                assertEquals(entry, vm.state.value.entryId)
                assertFalse(vm.state.value.playing)
                // The paused mini bar remains composed beneath the assistant, but only the foreground
                // transport should expose a Play action to users.
                compose.onNodeWithTag("mini-player-toggle").assertDoesNotExist()
                compose.onNodeWithContentDescription(uiString(R.string.play)).performClick()
                compose.waitUntil(5_000) { vm.state.value.playing }
                InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("mini-player").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("assistant-paused-player").assertDoesNotExist()
                assertEquals(entry, vm.state.value.entryId)
            } finally { cleanup(vm) }
        }
    }

    @Test fun directoryCoverRendersOnPhoneAndTabletInBothThemes() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val accessibilityFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        fun shell(command: String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        shell("wm density 160")
        shell("wm size 390x844")
        try {
            Fixture(directoryCount = 18).use { fixture -> val vm = connect(fixture)
                try {
                    compose.onNodeWithTag("nav-podcast").performClick()
                    compose.onNodeWithTag("podcast-open-explore").performClick()
                    compose.waitUntil(10_000) { fixture.requests.any { it.first.startsWith("GET /api/v1/podcasts/directory-cover/") } }
                    for ((width, height) in listOf(390 to 844, 1100 to 840, 840 to 1100)) {
                        shell("wm size ${width}x$height")
                        compose.waitUntil(30_000) { InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.screenWidthDp == width }
                        for (theme in listOf("light", "dark")) {
                            compose.runOnIdle { vm.settings.appearance(theme) }
                            compose.onNodeWithTag("podcast-explore-12345").assertIsDisplayed()
                            if (width >= 840) {
                                // The first result is previewed automatically; selection never changes list geometry.
                                compose.waitUntil(10_000) { compose.onAllNodesWithText("公开节目简介").fetchSemanticsNodes().isNotEmpty() }
                                compose.onNodeWithTag("podcast-explore-results").assertIsDisplayed()
                                compose.onNodeWithTag("podcast-explore-12345").assertIsSelected()
                                val before = compose.onNodeWithTag("podcast-explore-results").fetchSemanticsNode().boundsInRoot
                                val preview = compose.onNodeWithTag("podcast-explore-preview").fetchSemanticsNode().boundsInRoot
                                assertTrue(preview.left > before.right)
                                capture("podcast-directory-$width-$theme.png")
                                compose.onNodeWithTag("podcast-explore-12346").performClick()
                                compose.onNodeWithTag("podcast-explore-12346").assertIsSelected()
                                assertEquals(before, compose.onNodeWithTag("podcast-explore-results").fetchSemanticsNode().boundsInRoot)
                                compose.onNodeWithTag("podcast-explore-12345").performClick()
                            } else {
                                capture("podcast-directory-$width-$theme.png")
                                compose.onNodeWithTag("podcast-explore-12345").performClick()
                                compose.waitUntil(10_000) { compose.onAllNodesWithText("公开节目简介").fetchSemanticsNodes().isNotEmpty() }
                                compose.onNodeWithTag("podcast-explore-results").assertDoesNotExist()
                                android.os.SystemClock.sleep(350)
                                capture("podcast-directory-preview-$width-$theme.png")
                                compose.onNodeWithContentDescription(uiString(R.string.pod_exp_back_to_list)).performClick()
                            }
                        }
                    }
                    compose.onNodeWithTag("podcast-explore-search").performTextInput("声音")
                    compose.waitUntil(10_000) { fixture.requests.any { it.first.startsWith("GET /api/v1/podcasts/search?") } }
                    compose.waitUntil(10_000) { compose.onAllNodesWithText("公开节目简介").fetchSemanticsNodes().isNotEmpty() }
                    val previewRequests = fixture.requests.count { it.first.startsWith("POST /api/v1/podcasts/preview") }
                    shell("wm size 700x1000")
                    compose.waitUntil(30_000) { InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.screenWidthDp == 700 }
                    compose.onNodeWithTag("podcast-explore-results").assertDoesNotExist()
                    compose.onNodeWithTag("podcast-explore-search").assertTextContains("声音")
                    compose.onNodeWithText("公开节目简介").assertIsDisplayed()
                    compose.onNodeWithTag("podcast-explore-follow").assertIsDisplayed()
                    compose.waitUntil(10_000) { automation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
                    fun followAboveKeyboard(): Pair<android.graphics.Rect, androidx.compose.ui.geometry.Rect>? {
                        val keyboard = automation.windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                            ?: return null
                        val keyboardBounds = android.graphics.Rect().also(keyboard::getBoundsInScreen)
                        val followBounds = compose.onNodeWithTag("podcast-explore-follow").fetchSemanticsNode().boundsInRoot
                        return keyboardBounds to followBounds
                    }
                    compose.waitUntil(5_000) { followAboveKeyboard()?.let { it.second.bottom <= it.first.top } == true }
                    val (keyboardBounds, followBounds) = checkNotNull(followAboveKeyboard())
                    capture("podcast-directory-split-700-dark.png")
                    assertTrue("Follow button $followBounds overlaps keyboard $keyboardBounds", followBounds.bottom <= keyboardBounds.top)
                    shell("wm size 1100x840")
                    compose.waitUntil(30_000) { InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.screenWidthDp == 1100 }
                    compose.onNodeWithTag("podcast-explore-results").assertIsDisplayed()
                    compose.onNodeWithTag("podcast-explore-12345").assertIsSelected()
                    assertEquals(previewRequests, fixture.requests.count { it.first.startsWith("POST /api/v1/podcasts/preview") })
                    assertFalse(fixture.podcastAdded)
                    assertTrue(fixture.requests.none { it.first.contains("images.example.test") })
                    compose.onNodeWithContentDescription(uiString(R.string.pod_exp_close_explore)).performClick()
                    compose.onNodeWithTag("podcast-explore").assertDoesNotExist()
                } finally { cleanup(vm) }
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
            automation.serviceInfo = automation.serviceInfo.apply { flags = accessibilityFlags }
        }
    }

    @Test fun podcastExplorePreviewsWithoutAddingAndOnlyFollowsOnConfirmation() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                compose.onNodeWithTag("nav-podcast").performClick()
                compose.onNodeWithTag("podcast-open-explore").assertIsDisplayed()
                capture("podcast-explore-entry-phone.png")
                compose.onNodeWithTag("podcast-open-explore").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-explore-12345").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("服务器默认", substring = false).performClick()
                compose.onNodeWithText("台湾", substring = false).performClick()
                compose.waitUntil(10_000) { fixture.requests.any { it.first == "GET /api/v1/podcasts/discover?region=tw&library_id=family" } }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-explore-12345").fetchSemanticsNodes().isNotEmpty() }
                capture("podcast-explore-list-phone.png")
                compose.onNodeWithTag("podcast-explore-12345").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("公开节目简介").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("探索后的第一集").assertIsDisplayed()
                assertFalse(fixture.podcastAdded)
                assertTrue(fixture.requests.none { it.first.startsWith("POST /api/v1/podcasts?") })
                capture("podcast-explore-preview-phone.png")
                // The tablet keeps the results beside the preview.
                if (compose.onNodeWithTag("podcast-explore-12345").isDisplayed()) {
                    compose.onNodeWithContentDescription("返回探索列表").assertDoesNotExist()
                } else compose.onNodeWithContentDescription("返回探索列表").performClick()
                compose.onNodeWithTag("podcast-explore-search").performTextInput("声音")
                compose.waitUntil(10_000) { fixture.requests.any { it.first.startsWith("GET /api/v1/podcasts/search?q=") } }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-explore-12345").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("podcast-explore-12345").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-explore-follow").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("podcast-explore-follow").performClick()
                compose.waitUntil(10_000) { vm.navigation.podcastPage.selectedId == "explore-show" }
                compose.onNodeWithTag("podcast-explore").assertDoesNotExist()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-episode-explore-episode").fetchSemanticsNodes().isNotEmpty() }
                val additions = fixture.requests.filter { it.first.startsWith("POST /api/v1/podcasts?") }
                assertEquals(1, additions.size)
                assertEquals("POST /api/v1/podcasts?library_id=family", additions.single().first)
                assertTrue(fixture.requests.any { it.first == "POST /api/v1/podcasts/preview?library_id=family" })
                val added = JsonParser.parseString(additions.single().second).asJsonObject
                assertEquals("https://podcast.example/feed.xml", added.text("feed_url"))
                assertEquals("12345", added.text("itunes_id"))
                assertNull(vm.state.value.current)
                compose.onNodeWithTag("nav-podcast").performClick()
                compose.waitUntil(10_000) { vm.navigation.podcastPage.selectedId == null }
                compose.onNodeWithTag("podcast-list").assertIsDisplayed()
                compose.onNodeWithTag("podcast-episode-explore-episode").assertDoesNotExist()
            } finally { cleanup(vm) }
        }
    }

    @Test fun contributorSubmissionWaitsForApprovalWithoutOpeningAShow() {
        Fixture(profile = "user").use { fixture ->
            fixture.review = true
            val vm = connect(fixture)
            try {
                compose.onNodeWithTag("nav-podcast").performClick()
                compose.onNodeWithTag("podcast-open-explore").performClick()
                compose.onNodeWithTag("podcast-explore-search").performTextInput("https://podcast.example/feed.xml")
                val submit = compose.onNodeWithTag("podcast-explore-follow")
                compose.waitUntil(10_000) { compose.onNode(hasTestTag("podcast-explore-follow") and isEnabled()).isDisplayed() }
                submit.assertTextContains(uiString(R.string.sharing_submit)).performClick()
                compose.waitUntil(10_000) { !compose.onNodeWithTag("podcast-explore").isDisplayed() }
                assertEquals(1, fixture.requests.count { it.first == "POST /api/v1/podcasts?library_id=family" })
                assertFalse(fixture.podcastAdded)
                assertNull(vm.navigation.podcastPage.selectedId)
            } finally { cleanup(vm) }
        }
    }

    @Test fun failedPodcastDownloadsShareOneSummaryAndRetryIndividually() {
        Fixture(profile = "user").use { fixture ->
            fixture.podcastAdded = true
            val vm = connect(fixture)
            try {
                compose.onNodeWithTag("nav-podcast").performClick()
                val more = hasContentDescription(uiString(R.string.pod_scr_more_options)) and hasAnyAncestor(hasTestTag("podcast-list"))
                compose.waitUntil(10_000) { compose.onNode(more).isDisplayed() }
                compose.onNode(more).performClick()
                compose.onNodeWithText(uiString(R.string.pod_scr_menu_auto_download)).performClick()
                val queue = compose.onNodeWithTag("podcast-open-download-queue")
                compose.waitUntil(5_000) { queue.isDisplayed() }
                queue.performClick()
                fun summary(count: Int) = uiString(R.string.pod_dl_failed_count, count)
                compose.waitUntil(5_000) { compose.onNodeWithText(summary(2)).isDisplayed() }
                compose.onAllNodesWithText(summary(2)).assertCountEquals(1)
                compose.onNodeWithText(uiString(R.string.pod_dl_err_size_exceeded)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.pod_dl_err_invalid_audio)).assertIsDisplayed()
                compose.onAllNodesWithText(uiString(R.string.pod_dl_retry)).assertCountEquals(2).onFirst().performClick()
                compose.waitUntil(5_000) { compose.onNodeWithText(summary(1)).isDisplayed() }
                compose.onNodeWithText(summary(2)).assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.pod_dl_err_size_exceeded)).assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.pod_dl_err_invalid_audio)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.pod_dl_retry_all)).performClick()
                compose.waitUntil(5_000) { !compose.onNodeWithText(summary(1)).isDisplayed() && compose.onNodeWithText(uiString(R.string.pod_dl_retry_all_notice, 1)).isDisplayed() }
                val writes = fixture.requests.filter { it.first.startsWith("POST /api/v1/podcasts/episodes/") && "/download?" in it.first }
                assertEquals(listOf("failed-0", "failed-1"), writes.map { it.first.substringBefore("/download?").substringAfterLast('/') })
            } finally { cleanup(vm) }
        }
    }

    @Test fun followerOnlyWritesPersonalDownloadPreferences() {
        Fixture(profile = "user").use { fixture ->
            fixture.podcastAdded = true
            val vm = connect(fixture)
            try {
                compose.onNodeWithTag("nav-podcast").performClick()
                val more = hasContentDescription(uiString(R.string.pod_scr_more_options)) and hasAnyAncestor(hasTestTag("podcast-list"))
                compose.waitUntil(10_000) { compose.onNode(more).isDisplayed() }
                compose.onNode(more).performClick()
                compose.onNodeWithText(uiString(R.string.pod_scr_menu_auto_download)).performClick()
                compose.waitUntil(5_000) { compose.onNodeWithTag("podcast-auto-download-policy").isDisplayed() }
                compose.onNodeWithTag("podcast-slow-download-switch").assertDoesNotExist()
                compose.onNodeWithTag("podcast-auto-download-policy").performClick()
                compose.onNodeWithText(uiString(R.string.pod_dl_policy_latest_3)).performClick()
                compose.onNodeWithText(uiString(R.string.pod_dl_save)).performClick()
                compose.waitUntil(5_000) { !compose.onNodeWithTag("podcast-auto-download-policy").isDisplayed() }
                val request = fixture.requests.single { it.first.startsWith("PUT /api/v1/podcasts/explore-show/") }
                val body = JsonParser.parseString(request.second).asJsonObject
                assertTrue(request.first.startsWith("PUT /api/v1/podcasts/explore-show/download-settings"))
                assertEquals("latest_3", body.text("download_policy"))
                assertFalse(body.has("slow_download"))
            } finally { cleanup(vm) }
        }
    }

    @Test fun podcastDownloadSettingsUseFreshServerValueAndOnlyPatchTheChangedField() {
        Fixture().use { fixture ->
            fixture.podcastAdded = true
            val vm = connect(fixture)
            try {
                compose.onNodeWithTag("nav-podcast").performClick()
                val more = hasContentDescription(uiString(R.string.pod_scr_more_options)) and
                    hasAnyAncestor(hasTestTag("podcast-list"))
                compose.waitUntil(10_000) { compose.onNode(more).isDisplayed() }
                compose.onNode(more).performClick()
                compose.onNodeWithText(uiString(R.string.pod_scr_menu_auto_download)).performClick()
                val toggle = compose.onNodeWithTag("podcast-slow-download-switch")
                compose.waitUntil(5_000) { toggle.isDisplayed() }
                // The list still says off. The settings endpoint says on.
                toggle.assertIsOn().performClick()
                compose.onNodeWithText(uiString(R.string.pod_dl_save)).performClick()
                val endpoint = "PUT /api/v1/podcasts/explore-show/"
                compose.waitUntil(5_000) { !toggle.isDisplayed() }
                val writes = fixture.requests.filter { it.first.startsWith(endpoint) }
                val personal = writes.single { it.first.startsWith(endpoint + "download-settings") }
                assertFalse(JsonParser.parseString(personal.second).asJsonObject.has("slow_download"))
                val shared = writes.single { it.first == endpoint + "settings?library_id=family" }
                assertEquals(JsonParser.parseString("""{"slow_download":false}"""), JsonParser.parseString(shared.second))
            } finally {
                cleanup(vm)
            }
        }
    }

    @Test fun podcastExploreDisappearsWhenMembershipChangesOnReturn() {
        Fixture(profile = "user").use { fixture ->
            fixture.podcastAdded = true
            val vm = connect(fixture)
            val refresh = CountDownLatch(1)
            try {
                val podcastPage = compose.onNodeWithTag("nav-podcast")
                val button = compose.onNodeWithTag("podcast-open-explore")
                val add = uiString(R.string.pod_scr_explore_and_add)
                podcastPage.performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText("探索测试节目").fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithContentDescription(add).fetchSemanticsNodes().isNotEmpty()
                }
                val bounds = button.assertIsDisplayed().getBoundsInRoot()
                compose.onNodeWithTag("nav-library").performClick()
                button.assertDoesNotExist()

                fixture.catalogGate = refresh
                fixture.canAddPodcasts = false
                podcastPage.performClick()
                button.assertContentDescriptionEquals(add)
                assertEquals(bounds, button.getBoundsInRoot())
                capture("podcast-return-pending.png")
                refresh.countDown()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-open-explore").fetchSemanticsNodes().isEmpty() }
                compose.onNodeWithTag("podcast-library").assertIsDisplayed()
                compose.runOnIdle { vm.settings.appearance("dark") }
                capture("podcast-return-revoked.png")
            } finally {
                refresh.countDown()
                cleanup(vm)
            }
        }
    }

    @Test fun podcastContributorCanRetryThrottling() {
        Fixture(profile = "user").use { fixture ->
            fixture.directoryThrottled = true
            val vm = connect(fixture)
            compose.runOnIdle { vm.repository.clearDiscoveryCache() }
            try {
                compose.onNodeWithTag("nav-podcast").performClick()
                compose.onNodeWithTag("podcast-open-explore").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("播客目录暂时限制了请求，请稍后重试。").fetchSemanticsNodes().isNotEmpty() }
                fixture.directoryThrottled = false
                compose.onNodeWithText(uiString(R.string.retry), substring = false).performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-explore-12345").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("podcast-explore-12345").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("podcast-explore-follow").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("podcast-explore-follow").assertIsEnabled()
                assertFalse(fixture.podcastAdded)
                assertTrue(fixture.requests.none { it.first.startsWith("POST /api/v1/podcasts?") })
            } finally { cleanup(vm) }
        }
    }
    @Test fun disabledSourcesCanBeRemovedWithoutLosingOtherPreferences() {
        Fixture().use { fixture ->
            fixture.capabilities = """{"sources":["personal","community","discovery","revisit"],"external_sources":[]}"""
            fixture.preferences = """{
                "version":1,"sources":["personal","listenbrainz_artists"],"daily_enabled":true,"daily_time":"08:30",
                "lastfm_tags":["soul, funk"],"external_enabled":true,"external_sources":["apple_music_charts"],
                "external_use_ai":true,"connection_id":"local"
            }"""
            val vm = connect(fixture)
            try {
                openMusicTool(R.string.discover_new_music)
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("external-music-settings") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("external-music-settings").performClick()
                compose.onNodeWithTag("external-source-lastfm_charts").assertDoesNotExist()
                val apple = compose.onNodeWithTag("external-source-apple_music_charts")
                apple.performScrollTo().assertIsOn().assertTextContains(uiString(R.string.rec_source_unavailable))
                capture("recommendation-disabled.png")
                apple.performClick().assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.rec_no_sources)).assertExists()
                compose.onNodeWithTag("ai-connection-choice").performScrollTo().assertTextContains(uiString(R.string.rec_local_rules)).performClick()
                compose.onNodeWithTag("ai-connection-personal-one").performClick()
                compose.onNodeWithTag("ai-connection-choice").performScrollTo().performClick()
                compose.onNodeWithTag("ai-connection-local").performClick()
                compose.onNodeWithText(uiString(R.string.ext_music_save_settings)).assertIsEnabled().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.ext_music_settings_saved)).fetchSemanticsNodes().isNotEmpty() }
                val saved = JsonParser.parseString(fixture.requests.single { it.first.startsWith("PUT /api/v1/recommendations/preferences") }.second).asJsonObject
                assertFalse(saved.has("source_capabilities"))
                assertEquals(0, saved["external_sources"].asJsonArray.size())
                assertTrue(saved.flag("external_use_ai"))
                assertEquals("local", saved.text("connection_id"))
                assertEquals(listOf("personal", "listenbrainz_artists"), saved["sources"].asJsonArray.map { it.asString })
                assertEquals("08:30", saved.text("daily_time"))
                assertEquals("soul, funk", saved["lastfm_tags"].asJsonArray.single().asString)
                compose.onNodeWithTag("external-music-settings").performClick()
                compose.onNodeWithTag("external-source-apple_music_charts").assertDoesNotExist()
                compose.onNodeWithTag("external-source-lastfm_charts").assertDoesNotExist()
            } finally { cleanup(vm) }
        }
    }

    @Test fun externalMusicHasNoFakePlaybackSupportsWantAndManualRefreshFrequency() {
        Fixture().use { fixture -> val vm = connect(fixture)
            try {
                openMusicTool(R.string.discover_new_music)
                compose.waitUntil(10_000) { compose.onAllNodesWithText("想去寻找的新声音").fetchSemanticsNodes().isNotEmpty() }
                compose.onAllNodes(hasText(uiString(R.string.play), substring = false) and hasAnyAncestor(hasTestTag("external-item-outside"))).assertCountEquals(0)
                compose.onNodeWithText("库外音乐 · 需自行获取后导入").assertExists()
                compose.onNodeWithText(uiString(R.string.rec_apple_cn)).assertExists()
                compose.onNodeWithText(uiString(R.string.rec_apple_tw)).assertExists()
                compose.onNodeWithText(" · ${uiString(R.string.ext_music_cached_suffix)}", substring = true).assertIsDisplayed()
                compose.onNodeWithTag("external-item-inside").assertDoesNotExist()
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    capture("external-$theme.png")
                }
                compose.runOnIdle { vm.settings.appearance("light") }
                compose.onNode(hasText("想听", substring = false) and hasAnyAncestor(hasTestTag("external-item-outside"))).performScrollTo().performClick()
                compose.waitUntil(10_000) { fixture.wanted }
                compose.waitUntil(10_000) { compose.onAllNodesWithText("已想听").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("external-music").performScrollToNode(hasTestTag("external-music-settings"))
                compose.onNodeWithTag("external-music-settings").performClick()
                compose.onNodeWithTag("external-source-listenbrainz_artists").assertDoesNotExist()
                compose.onNodeWithTag("external-source-lastfm_tags").assertDoesNotExist()
                compose.onNodeWithText("每 7 天（推荐）").performClick(); compose.onNodeWithText("仅手动").performClick()
                compose.onNodeWithTag("external-source-apple_music_charts").performScrollTo().assertIsOff().performClick().assertIsOn()
                compose.onNodeWithTag("external-source-lastfm_artists").performScrollTo()
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    capture("recommendation-external-sources-$theme.png")
                }
                compose.runOnIdle { vm.settings.appearance("light") }
                compose.onNodeWithText("保存设置").performClick()
                compose.waitUntil(10_000) { JsonParser.parseString(fixture.preferences).asJsonObject.number("external_refresh_days") == 0L }
                val prefs = JsonParser.parseString(fixture.preferences).asJsonObject
                assertFalse(prefs.has("source_capabilities"))
                assertTrue(prefs["external_sources"].asJsonArray.any { it.asString == "apple_music_charts" })
                assertFalse(prefs.flag("external_use_ai")); assertEquals("local", prefs.text("connection_id"))
                compose.onAllNodesWithText("复制歌名").onFirst().performClick()
                compose.onNodeWithText("已复制艺人和歌名").assertExists()
                assertEquals(2, fixture.requests.count { it.first.startsWith("GET /api/v1/recommendations/external?") })
                compose.onNodeWithTag("external-music").performScrollToIndex(0)
                compose.onNode(hasText(uiString(R.string.ext_music_want_to_listen), substring = false) and hasClickAction())
                    .performClick()
                compose.onNodeWithTag("external-music").performScrollToNode(hasTestTag("external-item-inside"))
                compose.onNodeWithText(uiString(R.string.ext_music_in_library_versions, 2), substring = false).assertExists()
                compose.onNodeWithText(uiString(R.string.ext_music_choose_version), substring = false).performClick()
                capture("recommendation-external-version-picker.png")
                compose.onNodeWithTag("external-version-local-b").performClick()
                compose.waitUntil(10_000) { vm.state.value.current?.id == "local-b" }
            } finally { cleanup(vm) }
        }
    }

    @Test fun listeningStatisticsShowsTotalsPlaysRankedTrackAndRetries() {
        Fixture().use { fixture ->
            fixture.summaryStatus = 503
            val vm = connect(fixture)
            try {
                openMusicTool(R.string.listening_rankings)
                compose.onNodeWithTag("listening-rankings").assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.back)).performClick()
                val entry = hasText(uiString(R.string.listening_statistics), substring = false) and hasClickAction()
                compose.waitUntil(10_000) { compose.onAllNodes(entry).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(entry).performClick()
                val retry = hasText(uiString(R.string.retry), substring = false) and
                    hasAnyAncestor(hasTestTag("listening-statistics"))
                compose.waitUntil(10_000) { compose.onAllNodes(retry).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.statistics_summary_unavailable)).assertIsDisplayed()
                capture("listening-statistics-error.png")
                fixture.summaryStatus = 200
                compose.onNode(retry).performClick()
                val duration = uiString(R.string.statistics_hours_minutes, 20, 26)
                compose.waitUntil(10_000) { compose.onAllNodesWithText(duration).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("279", substring = false).assertIsDisplayed()
                compose.onNodeWithText("136", substring = false).assertIsDisplayed()
                compose.onNodeWithText("51", substring = false).assertIsDisplayed()
                assertTrue(fixture.requests.any { it.first.contains("/rankings?scope=personal&period=all&metric=plays&limit=5") })
                compose.onNodeWithTag("statistics-track-local-a").assertIsDisplayed()
                capture("listening-statistics-light.png")
                compose.runOnIdle { vm.settings.appearance("dark") }
                capture("listening-statistics-dark.png")
                compose.onNodeWithTag("statistics-track-local-b").performClick()
                compose.waitUntil(10_000) { vm.state.value.current?.id == "local-b" }
                compose.onNodeWithContentDescription(uiString(R.string.back)).performClick()
                fixture.noListening = true
                compose.onNode(entry).performClick()
                val empty = uiString(R.string.statistics_no_records)
                compose.waitUntil(10_000) { compose.onAllNodesWithText(empty).fetchSemanticsNodes().isNotEmpty() }
                capture("listening-statistics-empty.png")
                compose.onNodeWithContentDescription(uiString(R.string.back)).performClick()
                fixture.summaryStatus = 403
                compose.onNode(entry).performClick()
                val denied = uiString(R.string.statistics_access_denied)
                compose.waitUntil(10_000) { compose.onAllNodesWithText(denied).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(retry).assertDoesNotExist()
                capture("listening-statistics-permission.png")
            } finally { cleanup(vm) }
        }
    }
}
