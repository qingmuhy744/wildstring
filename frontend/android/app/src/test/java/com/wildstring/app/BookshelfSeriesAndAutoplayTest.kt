package com.wildstring.app

import android.app.Application
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import com.wildstring.app.data.*
import com.wildstring.app.ui.BookMediaTransport
import com.wildstring.app.ui.BookPlaybackController
import com.wildstring.app.ui.ShelfFilters
import com.wildstring.app.ui.draftKindLabel
import com.wildstring.app.ui.extractTagOptions
import com.wildstring.app.ui.localizeNoticeTitle
import com.wildstring.app.ui.summarizeBookOrRuleDraft
import java.net.InetAddress
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore"],
    shadows = [BookshelfSeriesAndAutoplayTest.MemorySessionKey::class],
)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class BookshelfSeriesAndAutoplayTest {
    @Test fun normalizationSortingAndOptionExtractionMatchSeriesRules() {
        assertNull(normalizeSeriesKey("   "))
        assertEquals("saye", normalizeSeriesKey("  ＳａＹｅ  "))
        assertEquals("n1\u0000n2", normalizedNarratorKey(listOf(" N2 ", "Ｎ１", "n2")))

        val omnibus = testBook(id = "z-omni", title = "合集", seriesName = "雨夜系列", seriesIndex = null)
        val vol1 = testBook(id = "a-v1", title = "第一卷", seriesName = "雨夜系列", seriesIndex = 1.0)
        val vol2 = testBook(
            id = "b-v2",
            title = "第二卷",
            seriesName = "雨夜系列",
            seriesIndex = 2.0,
            listeningProgress = BookCarrierProgress("Ch 1", 0.3, false, 0, 100L, updatedAt = 500.0),
        )
        assertEquals(listOf("z-omni", "a-v1", "b-v2"), sortSeriesBooks(listOf(vol2, vol1, omnibus)).map { it.id })

        val otherAlpha = testBook(id = "other-a", title = "Alpha", libraryId = "lib-2", seriesName = "Alpha")
        val noProgress = testBook(id = "other-b", title = "Beta", libraryId = "lib-1", seriesName = "Beta Series")
        val allOptions = extractSeriesOptions(listOf(noProgress, vol1, vol2, otherAlpha), libraryFilter = "lib-1")
        assertEquals(listOf("雨夜系列", "Beta Series"), allOptions.map { it.seriesName })
        assertEquals(500.0, allOptions.first().latestProgressAt, 0.001)
    }

    @Test fun tagOptionsAndSelectionsFollowTheCurrentLibrary() {
        val books = listOf(
            testBook("a", "雨夜").copy(tags = listOf("小说", " Sci-Fi ", " ")),
            testBook("b", "星河").copy(tags = listOf("sci-fi")),
            testBook("c", "自传", libraryId = "lib-2").copy(tags = listOf("传记")),
            testBook("d", "日记", libraryId = "lib-3"),
        )
        assertEquals(listOf("Sci-Fi", "传记", "小说"), extractTagOptions(books, null))
        assertEquals(listOf("Sci-Fi", "小说"), extractTagOptions(books, "lib-1"))
        assertTrue(extractTagOptions(books, "lib-3").isEmpty())

        val filters = ShelfFilters(library = "lib-1", format = "ebook", tag = "Sci-Fi", series = "星河")
        assertEquals(filters, filters.withLibrary("lib-1"))
        assertEquals(ShelfFilters(library = "lib-2", format = "ebook"), filters.withLibrary("lib-2"))
        assertEquals(ShelfFilters(format = "ebook"), filters.withLibrary(null))
    }

    @Test fun buildBookshelfEntriesCollapsesFlattensAndDrillsIntoSeries() {
        val singleSeries = testBook(id = "s-single", title = "独卷", seriesName = "单卷系列", seriesIndex = 1.0)
        val vol2 = testBook(id = "s-v2", title = "第二卷", seriesName = "雨夜系列", seriesIndex = 2.0)
        val standalone = testBook(id = "plain", title = "独立书目")
        val vol1 = testBook(id = "s-v1", title = "第一卷", seriesName = "雨夜系列", seriesIndex = 1.0)
        val visible = listOf(singleSeries, vol2, standalone, vol1)

        val collapsed = buildBookshelfEntries(visible, groupBySeries = true, seriesFilterKey = null)
        assertEquals(3, collapsed.size)
        assertEquals(ShelfGridEntry.Book(singleSeries), collapsed[0])
        val group = (collapsed[1] as ShelfGridEntry.Series).group
        assertEquals("雨夜系列", group.seriesName)
        assertEquals(listOf("s-v1", "s-v2"), group.books.map { it.id })
        assertEquals(ShelfGridEntry.Book(standalone), collapsed[2])

        val flat = buildBookshelfEntries(visible, groupBySeries = false, seriesFilterKey = null)
        assertEquals(visible.map(ShelfGridEntry::Book), flat)

        val drilled = buildBookshelfEntries(visible, groupBySeries = true, seriesFilterKey = normalizeSeriesKey("雨夜系列"))
        assertEquals(listOf("s-v1", "s-v2"), drilled.map { (it as ShelfGridEntry.Book).book.id })
    }

    @Test fun selectNextSeriesAudiobookEnforcesLibraryFormatNarratorsAndUniqueMinIndex() {
        val current = testBook(
            id = "b1",
            title = "第一卷",
            libraryId = "lib-1",
            seriesName = "雨夜系列",
            seriesIndex = 1.0,
            narrators = listOf("周建龙"),
        )
        val ebookOnly = testBook(
            id = "b1.5",
            title = "番外文字版",
            libraryId = "lib-1",
            hasEbook = true,
            hasAudiobook = false,
            seriesName = "雨夜系列",
            seriesIndex = 1.5,
            narrators = listOf("周建龙"),
        )
        val otherLib = testBook(
            id = "b2-lib2",
            title = "异库第二卷",
            libraryId = "lib-2",
            seriesName = "雨夜系列",
            seriesIndex = 2.0,
            narrators = listOf("周建龙"),
        )
        val otherNarrator = testBook(
            id = "b2-other-voice",
            title = "其他演播",
            libraryId = "lib-1",
            seriesName = "雨夜系列",
            seriesIndex = 2.0,
            narrators = listOf("艾宝良"),
        )
        val vol3 = testBook(
            id = "b3",
            title = "第三卷",
            libraryId = "lib-1",
            seriesName = "ＳａＹｅ_x",
            seriesIndex = 3.0,
            narrators = listOf("周建龙"),
        )
        val vol2 = testBook(
            id = "b2",
            title = "第二卷",
            libraryId = "lib-1",
            seriesName = "  雨夜系列  ",
            seriesIndex = 2.0,
            narrators = listOf(" 周建龙 "),
        )
        assertEquals(
            "b2",
            selectNextSeriesAudiobook(current, listOf(current, ebookOnly, otherLib, otherNarrator, vol3, vol2))?.id,
        )

        val tiedA = vol2.copy(id = "b2-a")
        val tiedB = vol2.copy(id = "b2-b")
        assertNull(selectNextSeriesAudiobook(current, listOf(current, tiedA, tiedB)))
        assertNull(selectNextSeriesAudiobook(current, listOf(current, ebookOnly, otherLib, otherNarrator)))
        assertNull(selectNextSeriesAudiobook(current.copy(seriesIndex = null), listOf(vol2)))
    }

    @Test fun seriesAutoplayAdvancesRespectsToggleNarratorAndCompletedRestart() = BookFixture().use { fixture ->
        val vol1Json = bookJson("book-1", "雨夜1", "雨夜系列", 1.0, listOf("周建龙"), completed = false)
        val vol2CompletedJson = bookJson("book-2", "雨夜2", "雨夜系列", 2.0, listOf("周建龙"), completed = true)
        val wrongNarratorJson = bookJson("book-3", "雨夜3", "雨夜系列", 3.0, listOf("另一人"), completed = false)
        var seriesItemsJson = """{"items":[$vol1Json,$vol2CompletedJson]}"""

        val seriesQueries = mutableListOf<String>()
        fixture.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v1/books/book-1/audiobook") -> json(
                        """{"total_duration_ms":60000,"chapters":[{"chapter_index":0,"file_index":0,"start_file_ms":0,"end_file_ms":60000,"start_book_ms":0,"duration_ms":60000,"title":"Book 1 Ch 1"}]}""",
                    )
                    path.startsWith("/api/v1/books/book-1/listening-progress") -> json(
                        """{"book_id":"book-1","chapter_index":0,"chapter_position_ms":0,"book_position_ms":0,"playback_rate":1.0,"completed":false,"version":1,"sequence":1}""",
                    )
                    path.startsWith("/api/v1/books/book-2/audiobook") -> json(
                        """{"total_duration_ms":120000,"chapters":[""" +
                            """{"chapter_index":0,"file_index":0,"start_file_ms":0,"end_file_ms":60000,"start_book_ms":0,"duration_ms":60000,"title":"Hidden Intro","hidden":true},""" +
                            """{"chapter_index":1,"file_index":0,"start_file_ms":60000,"end_file_ms":120000,"start_book_ms":60000,"duration_ms":60000,"title":"Visible Main","hidden":false}]}""",
                    )
                    path.startsWith("/api/v1/books/book-2/listening-progress") -> json(
                        """{"book_id":"book-2","chapter_index":1,"chapter_position_ms":50000,"book_position_ms":110000,"playback_rate":1.0,"completed":true,"version":3,"sequence":3}""",
                    )
                    path.startsWith("/api/v1/books?") -> {
                        seriesQueries += path
                        json(seriesItemsJson)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val fakeTransport = FakeBookMediaTransport()
        val controller = BookPlaybackController(
            repository = fixture.repository,
            scope = scope,
            context = fixture.context,
            onPlayStarted = {},
            onSessionCleared = {},
            transport = fakeTransport,
        )
        try {
            runBlocking {
                assertTrue(controller.state.value.seriesAutoplay)
                val vol1 = testBook(
                    id = "book-1",
                    title = "雨夜1",
                    seriesName = "雨夜系列",
                    seriesIndex = 1.0,
                    narrators = listOf("周建龙"),
                )
                controller.open(vol1, autoplay = false)
                withTimeout(5_000) {
                    controller.state.first { !it.loading && it.book?.id == "book-1" }
                }

                // Disabled seriesAutoplay blocks advancement.
                controller.setSeriesAutoplay(false)
                assertFalse(controller.state.value.seriesAutoplay)
                fakeTransport.emitPlaybackState(Player.STATE_ENDED)
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals(0, seriesQueries.size)

                // Re-enabling preserves preference across open/stopAndClose; narrator mismatch stops cleanly.
                controller.setSeriesAutoplay(true)
                seriesItemsJson = """{"items":[$vol1Json,$wrongNarratorJson]}"""
                fakeTransport.emitPlaybackState(Player.STATE_ENDED)
                withTimeout(5_000) {
                    while (seriesQueries.isEmpty()) kotlinx.coroutines.delay(20)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals("book-1", controller.state.value.book?.id)

                // STATE_READY clears endedBookEpoch so re-triggering on matching vol2 advances & skips hidden ch 0.
                seriesItemsJson = """{"items":[$vol1Json,$vol2CompletedJson]}"""
                fakeTransport.emitPlaybackState(Player.STATE_READY)
                fakeTransport.emitPlaybackState(Player.STATE_ENDED)
                withTimeout(5_000) {
                    controller.state.first { !it.loading && it.book?.id == "book-2" }
                }
                assertEquals(1, fakeTransport.lastStartIndex)
                assertEquals(0L, fakeTransport.lastStartPositionMs)
                assertTrue(fakeTransport.playWhenReady)
                assertTrue(controller.state.value.seriesAutoplay)

                // Preference remains persisted across stopAndClose and a fresh controller instance.
                controller.setSeriesAutoplay(false)
                controller.stopAndClose()
                assertFalse(controller.state.value.seriesAutoplay)
                val secondController = BookPlaybackController(
                    repository = fixture.repository,
                    scope = scope,
                    context = fixture.context,
                    onPlayStarted = {},
                    onSessionCleared = {},
                    transport = FakeBookMediaTransport(),
                )
                try {
                    assertFalse(secondController.state.value.seriesAutoplay)
                } finally {
                    secondController.release()
                }
            }
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    @Test fun bookCurationAndRuleDraftHelpersFormatLocalizedSummariesSafely() = BookFixture().use { fixture ->
        assertNotNull(draftKindLabel("book_curation"))
        assertNotNull(draftKindLabel("book_curation_batch"))
        assertNotNull(draftKindLabel("book_rule"))
        assertNotNull(draftKindLabel("lyrics_batch"))
        assertNotNull(draftKindLabel("playlist"))
        assertNull(draftKindLabel("unknown_kind"))

        val singleDraft = JsonParser.parseString(
            """
            {
              "id": "d1",
              "kind": "book_curation",
              "before": {"book_title": "盗墓笔记1"},
              "payload": {
                "metadata": {"series_name": "盗墓笔记", "series_index": 1},
                "chapters": null,
                "skipped_files": [{"file": "extra.txt"}]
              }
            }
            """.trimIndent(),
        ).asJsonObject
        val singleLines = summarizeBookOrRuleDraft(singleDraft)
        assertEquals(
            listOf(
                "盗墓笔记1",
                AppLanguage.string(R.string.agent_ws_book_curation_changes, 2, 0, 1),
            ),
            singleLines,
        )

        val batchDraft = JsonParser.parseString(
            """
            {
              "id": "d2",
              "kind": "book_curation_batch",
              "before": {
                "items": [
                  {"book_id": "1", "book_title": "卷一"},
                  {"book_id": "2", "book_title": "卷二"},
                  {"book_id": "3", "book_title": "卷三"},
                  {"book_id": "4", "book_title": "卷四"}
                ]
              },
              "payload": {"items": [{}, {}, {}, {}]}
            }
            """.trimIndent(),
        ).asJsonObject
        assertEquals(
            listOf(
                AppLanguage.string(R.string.agent_ws_book_batch_count, 4),
                AppLanguage.string(R.string.agent_ws_book_batch_sample, "卷一 · 卷二 · 卷三"),
            ),
            summarizeBookOrRuleDraft(batchDraft),
        )

        val ruleDraftApply = JsonParser.parseString(
            """
            {
              "id": "d3",
              "kind": "book_rule",
              "before": {"library_name": "有声小说"},
              "payload": {
                "library_id": "lib-audio",
                "proposed_rules": {"series_aliases": {"盗笔": "盗墓笔记"}, "noise_words": ["精校版", "全本"]},
                "apply_to_existing": true,
                "book_ids": ["b1", "b2"]
              }
            }
            """.trimIndent(),
        ).asJsonObject
        assertEquals(
            listOf(
                AppLanguage.string(R.string.agent_ws_book_rule_library, "有声小说"),
                AppLanguage.string(R.string.agent_ws_book_rule_summary, 1, 2),
                AppLanguage.string(R.string.agent_ws_book_rule_apply_existing, 2),
            ),
            summarizeBookOrRuleDraft(ruleDraftApply),
        )

        val ruleDraftFuture = JsonParser.parseString(
            """
            {
              "id": "d4",
              "kind": "book_rule",
              "payload": {"library_id": "lib-audio", "proposed_rules": {}, "apply_to_existing": false}
            }
            """.trimIndent(),
        ).asJsonObject
        assertEquals(
            listOf(
                AppLanguage.string(R.string.agent_ws_book_rule_library, "lib-audio"),
                AppLanguage.string(R.string.agent_ws_book_rule_summary, 0, 0),
                AppLanguage.string(R.string.agent_ws_book_rule_future_only),
            ),
            summarizeBookOrRuleDraft(ruleDraftFuture),
        )

        assertEquals(
            AppLanguage.string(R.string.agent_ws_notice_title_book_rule_pending),
            localizeNoticeTitle("系列识别规则草案待确认"),
        )
        assertEquals(
            AppLanguage.string(R.string.agent_ws_notice_title_book_curation_pending),
            localizeNoticeTitle("书目整理草案待确认"),
        )
        assertEquals("Custom Title", localizeNoticeTitle("Custom Title"))
        assertTrue(fixture.context.packageName.isNotBlank())
    }

    private fun testBook(
        id: String,
        title: String,
        libraryId: String = "lib-1",
        hasEbook: Boolean = false,
        hasAudiobook: Boolean = true,
        seriesName: String? = null,
        seriesIndex: Double? = null,
        narrators: List<String>? = null,
        listeningProgress: BookCarrierProgress? = null,
    ) = BookSummary(
        id = id,
        title = title,
        subtitle = null,
        authors = listOf("作者"),
        libraryId = libraryId,
        hasEbook = hasEbook,
        hasAudiobook = hasAudiobook,
        listeningProgress = listeningProgress,
        narrators = narrators,
        seriesName = seriesName,
        seriesIndex = seriesIndex,
    )

    private fun bookJson(
        id: String,
        title: String,
        seriesName: String,
        seriesIndex: Double,
        narrators: List<String>,
        completed: Boolean,
    ): String {
        val narratorsJson = narrators.joinToString(",") { "\"$it\"" }
        return """{"id":"$id","title":"$title","subtitle":null,"authors":["作者"],"library_id":"lib-1","has_ebook":false,"has_audiobook":true,"series_name":"$seriesName","series_index":$seriesIndex,"narrators":[$narratorsJson],"listening_progress":{"chapter_title":"Ch","overall_ratio":1.0,"completed":$completed,"chapter_index":1,"chapter_position_ms":0,"updated_at":100.0}}"""
    }

    private fun json(body: String, code: Int = 200) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    @Implements(value = SessionStore::class, isInAndroidSdk = false)
    class MemorySessionKey {
        @Implementation protected fun key(): SecretKey = secret

        companion object {
            private val secret: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    private class FakeBookMediaTransport : BookMediaTransport {
        override var isConnected: Boolean = true
        override var hasActiveSession: Boolean = true
        var lastMediaItems: List<MediaItem> = emptyList()
        var lastStartIndex: Int = 0
        var lastStartPositionMs: Long = 0L
        private var currentSpeed: Float = 1f
        private val listeners = mutableListOf<Player.Listener>()
        override val playbackSpeed: Float get() = currentSpeed
        override var isPlaying: Boolean = false
        override var playWhenReady: Boolean = false
        override var playbackState: Int = Player.STATE_READY
        override val playerError: PlaybackException? = null
        override val currentMediaItem: MediaItem? get() = lastMediaItems.getOrNull(lastStartIndex)
        override val currentMediaItemIndex: Int get() = lastStartIndex
        override val currentPosition: Long get() = lastStartPositionMs
        override val duration: Long get() = 60_000L

        fun emitPlaybackState(state: Int) {
            playbackState = state
            listeners.toList().forEach { it.onPlaybackStateChanged(state) }
        }

        override fun connect(onResolved: (Boolean) -> Unit) {
            isConnected = true
            hasActiveSession = true
            onResolved(true)
        }

        override fun addListener(listener: Player.Listener) {
            listeners += listener
        }

        override fun removeListener(listener: Player.Listener) {
            listeners -= listener
        }

        override fun setMediaItems(items: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
            lastMediaItems = items
            lastStartIndex = startIndex
            lastStartPositionMs = startPositionMs
        }

        override fun setPlaybackSpeed(speed: Float) {
            currentSpeed = speed
        }

        override fun prepare() = Unit

        override fun play() {
            isPlaying = true
            playWhenReady = true
        }

        override fun pause() {
            isPlaying = false
            playWhenReady = false
        }

        override fun seekTo(positionMs: Long) {
            lastStartPositionMs = positionMs
        }

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            lastStartIndex = mediaItemIndex
            lastStartPositionMs = positionMs
        }

        override fun requestSleepMinutes(onResult: (Int) -> Unit) = onResult(0)
        override fun setSleepMinutes(minutes: Int) = Unit
        override fun stopAndClear() {
            lastMediaItems = emptyList()
            lastStartIndex = 0
            lastStartPositionMs = 0L
            isPlaying = false
            playWhenReady = false
        }

        override fun release() = Unit
    }

    private class BookFixture : AutoCloseable {
        val context: Application = RuntimeEnvironment.getApplication()
        private val session = SessionStore(context)
        private val settings = AppSettings(context)
        private val cache = ClientCache(context, session, settings)
        private val client = ApplicationModule.client(session, cache)
        private val database = Room.inMemoryDatabaseBuilder(context, QueueDatabase::class.java).build()
        val repository = Repository(
            context,
            session,
            client,
            database,
            cache,
            settings,
            OfflineDownloads(context, session, client),
        )
        val server = MockWebServer()

        init {
            AppLanguage.install(context)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            session.configure(server.url("/").toString(), true)
            session.write("wildstring_session=synthetic; Path=/; Max-Age=3600")
            session.bindAccount(Account("test", "test", "listener"))
        }

        override fun close() {
            session.invalidate()
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            database.close()
            server.close()
        }
    }
}
