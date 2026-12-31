package com.wildstring.app

import android.app.Application
import android.os.Bundle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.cast.CastUiState
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.cast.DlnaDevice
import com.wildstring.app.cast.ProxySource
import com.wildstring.app.data.*
import com.wildstring.app.playback.AudioCache
import com.wildstring.app.playback.PlaybackHealth
import com.wildstring.app.playback.PlaybackResolver
import com.wildstring.app.playback.SleepTimer
import com.wildstring.app.playback.CastSessionBinding
import com.wildstring.app.playback.CastSessionPlayer
import com.wildstring.app.playback.HeartBatch
import com.wildstring.app.playback.heartBatch
import com.wildstring.app.ui.BookMediaTransport
import com.wildstring.app.ui.BookPlaybackController
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.QueueRow
import com.wildstring.app.ui.refreshBookBar
import com.wildstring.app.ui.restorePausedCastPosition
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.util.ReflectionHelpers
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore"],
    shadows = [BookPlaybackSyncConflictTest.MemorySessionKey::class],
)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class BookPlaybackSyncConflictTest {
    @Test fun deletingOneBookClearsOnlyItsCachedRows() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val database = Room.inMemoryDatabaseBuilder(context, QueueDatabase::class.java).build()
        try {
            val cache = database.books()
            cache.saveBooks(listOf(BookEntity("owner", "deleted", "{}"), BookEntity("owner", "kept", "{}")))
            cache.saveChapters(listOf(BookEbookChapterMetaEntity("owner", "deleted", 0, "Chapter", "key")))
            cache.saveAudioChapters(listOf(BookAudiobookChapterEntity("owner", "deleted", 0, "{}")))
            cache.saveProgress(BookProgressSyncEntity("owner", "deleted", "listening", "{}"))
            cache.saveAnnotation(BookAnnotationSyncEntity("owner", "deleted", "annotation", "{}"))
            cache.deleteBook("owner", "deleted")
            assertEquals(listOf("kept"), cache.books("owner").map { it.bookId })
            assertTrue(cache.chapters("owner", "deleted").isEmpty())
            assertTrue(cache.audioChapters("owner", "deleted").isEmpty())
            assertNull(cache.progress("owner", "deleted", "listening"))
            assertTrue(cache.annotations("owner", "deleted").isEmpty())
        } finally {
            database.close()
        }
    }

    @Implements(value = SessionStore::class, isInAndroidSdk = false)
    class MemorySessionKey {
        @Implementation protected fun key(): SecretKey = secret

        companion object {
            private val secret: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    private class FakeBookMediaTransport(
        override var isConnected: Boolean = true,
        override var hasActiveSession: Boolean = isConnected,
    ) : BookMediaTransport {
        var connectCount: Int = 0
        var lastMediaItems: List<MediaItem> = emptyList()
        var lastStartIndex: Int = 0
        var lastStartPositionMs: Long = 0L
        private var currentSpeed: Float = 1f
        override val playbackSpeed: Float get() = currentSpeed
        override var isPlaying: Boolean = false
        override var playWhenReady: Boolean = false
        override var playbackState: Int = Player.STATE_READY
        override var playerError: PlaybackException? = null
        override val currentMediaItem: MediaItem? get() = lastMediaItems.getOrNull(lastStartIndex)
        override val currentMediaItemIndex: Int get() = lastStartIndex
        override val currentPosition: Long get() = lastStartPositionMs
        override val duration: Long get() = 60_000L

        override fun connect(onResolved: (Boolean) -> Unit) {
            connectCount++
            isConnected = true
            hasActiveSession = true
            onResolved(true)
        }

        private var listener: Player.Listener? = null
        override fun addListener(listener: Player.Listener) { this.listener = listener }
        override fun removeListener(listener: Player.Listener) { if (this.listener === listener) this.listener = null }

        fun fail(error: PlaybackException) {
            playbackState = Player.STATE_IDLE
            isPlaying = false
            playerError = error
            checkNotNull(listener).onPlayerError(error)
        }

        override fun setMediaItems(items: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
            lastMediaItems = items
            lastStartIndex = startIndex
            lastStartPositionMs = startPositionMs
        }

        override fun setPlaybackSpeed(speed: Float) {
            currentSpeed = speed
        }

        override fun prepare() {
            playerError = null
            playbackState = Player.STATE_READY
        }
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

        override fun requestSleepMinutes(onResult: (Int) -> Unit) {
            onResult(0)
        }

        override fun setSleepMinutes(minutes: Int) = Unit
        override fun stopAndClear() {
            lastMediaItems = emptyList()
            lastStartIndex = 0
            lastStartPositionMs = 0L
            isPlaying = false
        }

        override fun release() = Unit
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun foregroundRefreshKeepsTheAudiobookPlayingWhileMusicIsCasting() = BookFixture().use { fixture ->
        runBlocking {
            fixture.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/v1/books/book-cast/audiobook" -> json(
                        """{"total_duration_ms":60000,"chapters":[{"chapter_index":0,"file_index":0,"start_file_ms":0,"end_file_ms":60000,"start_book_ms":0,"duration_ms":60000,"title":"Chapter 1"}]}""",
                    )
                    "/api/v1/books/book-cast/listening-progress" -> json(
                        """{"book_id":"book-cast","chapter_index":0,"chapter_position_ms":0,"book_position_ms":0,"playback_rate":1.0,"completed":false,"version":1,"sequence":1}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val binding = CastSessionBinding()
            val handset = withContext(Dispatchers.Main) {
                ExoPlayer.Builder(fixture.context).build().apply {
                    setMediaItem(MediaItem.Builder().setMediaId("music").setUri(fixture.server.url("/track.mp3").toString())
                        .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                            putString("track_id", "music")
                        }).build()).build())
                    binding.handsetPlayer = this
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val transport = FakeBookMediaTransport()
            var bookBarActive = false
            val book = BookPlaybackController(
                fixture.repository, scope, fixture.context,
                onPlayStarted = { binding.handsetPlayer?.pause(); bookBarActive = true },
                onSessionCleared = { bookBarActive = false },
                transport = transport,
            )
            try {
                val device = CastDevice(targetId = "node:speaker", nodeId = "node", id = "speaker")
                val cast = CastUiState(
                    activeTarget = ActiveCastTarget.Bridge(device),
                    activeState = CastPlaybackState(targetId = device.targetId, state = "playing", trackId = "music"),
                )
                val sessionPlayer = withContext(Dispatchers.Main) {
                    CastSessionPlayer(handset, binding, { false }) { null }.apply { updateCastState(cast) }
                }
                withContext(Dispatchers.Main) {
                    book.open(BookSummary("book-cast", "Audiobook", null, emptyList(), "lib-1", hasEbook = false, hasAudiobook = true), autoplay = true)
                }
                withTimeout(5_000) { book.state.first { it.playing } }
                withContext(Dispatchers.Main) {
                    assertTrue(sessionPlayer.isPlaying)
                    assertFalse(handset.playWhenReady)
                    assertTrue(bookBarActive)
                    repeat(2) { bookBarActive = refreshBookBar(bookBarActive, binding, book::pause) }
                    assertTrue(bookBarActive)
                    assertTrue(transport.isPlaying)
                    assertTrue(book.state.value.playing)

                    val heart = HeartBatch("lib-1", recommended = true)
                    val original = handset.getMediaItemAt(0)
                    handset.replaceMediaItem(0, original.buildUpon().setMediaMetadata(
                        original.mediaMetadata.buildUpon().setExtras(Bundle(original.mediaMetadata.extras).apply {
                            heart.write(this)
                        }).build(),
                    ).build())
                    handset.addMediaItem(original.buildUpon().setMediaId("appended").build())
                    assertTrue(restorePausedCastPosition(handset, original.mediaId, 1_500))
                    assertEquals(2, handset.mediaItemCount)
                    assertEquals(heart, handset.currentMediaItem.heartBatch())
                    assertEquals(1_500L, handset.currentPosition)
                    assertFalse(handset.playWhenReady)
                    assertTrue(refreshBookBar(bookBarActive, binding, book::pause))
                    assertTrue(transport.isPlaying)
                    assertTrue(book.state.value.playing)

                    handset.play()
                    handset.prepare()
                    assertFalse(refreshBookBar(bookBarActive, binding, book::pause))
                    assertFalse(transport.isPlaying)
                }
            } finally {
                withContext(Dispatchers.Main) { book.release(); handset.release() }
                scope.cancel()
            }
        }
    }

    @Test
    fun idleStartupDoesNotConnectBookPlaybackServiceUntilAudiobookOpens() = BookFixture().use { fixture ->
        fixture.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/books/book-lazy/audiobook" -> json(
                    """{"total_duration_ms":60000,"chapters":[{"chapter_index":0,"file_index":0,"start_file_ms":0,"end_file_ms":60000,"start_book_ms":0,"duration_ms":60000,"title":"Chapter 1"}]}""",
                )
                "/api/v1/books/book-lazy/listening-progress" -> json(
                    """{"book_id":"book-lazy","chapter_index":0,"chapter_position_ms":0,"book_position_ms":0,"playback_rate":1.0,"completed":false,"version":1,"sequence":1}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val fakeTransport = FakeBookMediaTransport(isConnected = false, hasActiveSession = false)
        val controller = BookPlaybackController(
            repository = fixture.repository,
            scope = scope,
            context = fixture.context,
            onPlayStarted = {},
            onSessionCleared = {},
            transport = fakeTransport,
        )
        try {
            assertEquals("Idle app launch must not start a second MediaSession service", 0, fakeTransport.connectCount)
            runBlocking {
                val summary = BookSummary(
                    id = "book-lazy",
                    title = "Lazy Book",
                    subtitle = null,
                    authors = emptyList(),
                    libraryId = "lib-1",
                    hasEbook = false,
                    hasAudiobook = true,
                )
                controller.open(summary, autoplay = false)
                withTimeout(5000) {
                    controller.state.first { !it.loading && it.book?.id == "book-lazy" }
                }
            }
            assertEquals("Opening an audiobook connects the book service lazily once", 1, fakeTransport.connectCount)
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun retryKeepsTheRequestedChapterAndPositionAfterLoadAndMediaFailures() = BookFixture().use { fixture ->
        val reject = java.util.concurrent.atomic.AtomicBoolean(true)
        fixture.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/books/retry/audiobook" -> if (reject.get()) json("{}", 503) else json(
                    """{"total_duration_ms":120000,"chapters":[
                        {"chapter_index":0,"file_index":0,"start_file_ms":0,"end_file_ms":60000,"title":"One"},
                        {"chapter_index":1,"file_index":0,"start_file_ms":60000,"end_file_ms":120000,"title":"Two"}]}""",
                )
                "/api/v1/books/retry/listening-progress" -> json("""{"version":0}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val transport = FakeBookMediaTransport()
        val controller = BookPlaybackController(fixture.repository, scope, fixture.context, {}, {}, transport)
        try {
            val book = BookSummary("retry", "Book", null, libraryId = "library", hasEbook = false, hasAudiobook = true)
            controller.open(book, targetChapterIndex = 1, targetPositionMs = 23_000L)
            runBlocking { withTimeout(5_000) { controller.state.first { it.error != null } } }
            reject.set(false)
            controller.togglePlay()
            runBlocking { withTimeout(5_000) { controller.state.first { it.playing && it.error == null } } }
            assertEquals(1, transport.lastStartIndex)
            assertEquals(23_000L, transport.lastStartPositionMs)
            runBlocking {
                withContext(Dispatchers.Main) {
                    transport.fail(PlaybackException("http://private", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
                }
                assertEquals(fixture.context.getString(R.string.pb_err_book_generic), controller.state.value.error)
                assertTrue(transport.playWhenReady)
                withContext(Dispatchers.Main) { controller.togglePlay() }
            }
            assertNull(controller.state.value.error)
            assertTrue(transport.isPlaying)
            assertEquals(1, transport.lastStartIndex)
            assertEquals(23_000L, controller.positionMs.value)
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun alignedListeningRestoresTheOriginalCheckpointOrLivePositionOnlyOnce() = BookFixture().use { fixture ->
        fixture.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/books/new/audiobook", "/api/v1/books/paired/audiobook" -> json(
                    """{"total_duration_ms":120000,"chapters":[
                        {"chapter_index":0,"file_index":0,"start_file_ms":0,"end_file_ms":60000,"title":"One"},
                        {"chapter_index":1,"file_index":0,"start_file_ms":60000,"end_file_ms":120000,"title":"Two"}]}""",
                )
                "/api/v1/books/new/listening-progress" -> json("""{"version":0}""")
                "/api/v1/books/paired/listening-progress" -> json(
                    """{"chapter_index":0,"chapter_position_ms":18000,"playback_rate":1.0,"version":1}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val transport = FakeBookMediaTransport(isConnected = false, hasActiveSession = false)
        val controller = BookPlaybackController(fixture.repository, scope, fixture.context, {}, {}, transport)
        try {
            val summary = BookSummary("paired", "Book", null, libraryId = "library", hasEbook = true, hasAudiobook = true)
            val alignment = BookAlignment(1, ChapterMatch.Ratio, 37_000L)
            controller.open(summary, alignment = alignment)
            runBlocking { withTimeout(5000) { controller.state.first { !it.loading && it.book?.id == summary.id } } }
            assertEquals(1, transport.lastStartIndex)
            assertEquals(37_000L, transport.lastStartPositionMs)
            controller.returnFromAlignment()
            assertEquals(0, transport.lastStartIndex)
            assertEquals(18_000L, transport.lastStartPositionMs)
            controller.seekTo(23_000L)
            controller.returnFromAlignment()
            assertEquals(23_000L, transport.lastStartPositionMs)
            controller.open(summary, alignment = alignment)
            assertEquals(1, transport.lastStartIndex)
            controller.returnFromAlignment()
            assertEquals(0, transport.lastStartIndex)
            assertEquals(23_000L, transport.lastStartPositionMs)
            assertNull(controller.state.value.beforeAlignment)
            // Transcript hits share the one-step return target, across chapters and while paused.
            val owner = RequestOwner(fixture.repository.session.cacheScope())
            val hit = BookTranscriptHit(1, 14.125, "A bridge")
            assertFalse(controller.seekToTranscript(RequestOwner("previous"), summary.id, hit))
            assertFalse(controller.seekToTranscript(owner, "another-book", hit))
            assertFalse(controller.seekToTranscript(owner, summary.id, hit.copy(chapter = 5)))
            assertEquals(23_000L, transport.lastStartPositionMs)
            assertTrue(controller.seekToTranscript(owner, summary.id, hit))
            assertTrue(transport.isPlaying)
            assertEquals(1, transport.lastStartIndex)
            assertEquals(14_125L, transport.lastStartPositionMs)
            controller.pause()
            assertTrue(controller.seekToTranscript(owner, summary.id, hit.copy(start = 31.6)))
            assertFalse(transport.isPlaying)
            assertEquals(31_600L, transport.lastStartPositionMs)
            controller.returnFromAlignment()
            assertFalse(transport.isPlaying)
            assertEquals(0, transport.lastStartIndex)
            assertEquals(23_000L, transport.lastStartPositionMs)
            controller.open(summary.copy(id = "new"), alignment = alignment)
            runBlocking { withTimeout(5000) { controller.state.first { !it.loading && it.book?.id == "new" } } }
            assertEquals(1, transport.lastStartIndex)
            controller.returnFromAlignment()
            assertEquals(0, transport.lastStartIndex)
            assertEquals(0L, transport.lastStartPositionMs)
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun listening409StopsFutureSavesAndUpdatesControllerConflictLive() = BookFixture().use { fixture ->
        var putCount = 0
        var serverVersion = 1
        var serverChapter = 0
        var serverPositionMs = 1000L
        var serverSpeed = 1.0f

        fixture.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v1/books/book-1/audiobook") {
                    return json(
                        """{"total_duration_ms":120000,"chapters":[""" +
                            """{"chapter_index":0,"file_index":0,"start_file_ms":0,"end_file_ms":60000,"start_book_ms":0,"duration_ms":60000,"title":"Chapter 1"},""" +
                            """{"chapter_index":1,"file_index":1,"start_file_ms":0,"end_file_ms":60000,"start_book_ms":60000,"duration_ms":60000,"title":"Chapter 2"}""" +
                            """]}""",
                    )
                }
                if (request.path != "/api/v1/books/book-1/listening-progress") {
                    return MockResponse().setResponseCode(404)
                }
                if (request.method == "GET") {
                    return json(
                        """{"book_id":"book-1","chapter_index":$serverChapter,"chapter_position_ms":$serverPositionMs,""" +
                            """"book_position_ms":${serverChapter * 60000L + serverPositionMs},"playback_rate":$serverSpeed,"completed":false,"version":$serverVersion,"sequence":1}""",
                    )
                }
                putCount++
                return json(
                    """{"detail":{"code":"book_progress_conflict","current":{"book_id":"book-1","chapter_index":$serverChapter,""" +
                        """"chapter_position_ms":$serverPositionMs,"book_position_ms":${serverChapter * 60000L + serverPositionMs},"playback_rate":$serverSpeed,"completed":false,"version":$serverVersion,"sequence":1}}}""",
                    409,
                )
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
                val summary = BookSummary(
                    id = "book-1",
                    title = "Book One",
                    subtitle = null,
                    authors = emptyList(),
                    libraryId = "lib-1",
                    hasEbook = false,
                    hasAudiobook = true,
                )
                controller.open(summary, autoplay = false)
                withTimeout(5000) {
                    controller.state.first { !it.loading && it.book?.id == "book-1" }
                }
                assertFalse(controller.state.value.syncConflict)
                val firstExtras = fakeTransport.lastMediaItems.first().mediaMetadata.extras!!
                val firstToken = firstExtras.getString("syncToken")
                assertNotNull(firstToken)
                assertEquals(1, firstExtras.getInt("baseVersion"))

                // Another device updates the server state.
                serverVersion = 2
                serverChapter = 1
                serverPositionMs = 4500L
                serverSpeed = 1.25f

                val sync = BookSync(fixture.repository, "book-1", "listening", initialVersion = 1)
                val fields = JsonObject().apply {
                    addProperty("chapter_index", 0)
                    addProperty("chapter_position_ms", 2000)
                    addProperty("playback_rate", 1.0f)
                    addProperty("completed", false)
                }
                var threw409 = false
                try {
                    sync.save(fields)
                } catch (_: retrofit2.HttpException) {
                    threw409 = true
                }
                assertTrue(threw409)
                assertTrue(sync.conflict)
                assertEquals("book-1", fixture.repository.bookSyncConflict.value)

                // Subsequent saves remain blocked without issuing extra HTTP requests.
                sync.save(fields)
                assertEquals(1, putCount)

                // Controller observes conflict state live for the active book only.
                withTimeout(5000) { controller.state.first { it.syncConflict } }
                fixture.repository.bookSyncConflict.value = "other-book"
                withTimeout(5000) { controller.state.first { !it.syncConflict } }
                fixture.repository.bookSyncConflict.value = "book-1"
                withTimeout(5000) { controller.state.first { it.syncConflict } }

                // Reloading from server clears conflict, adopts chapter/position/speed, and mints a fresh syncToken.
                controller.reloadFromServer(autoplay = false)
                withTimeout(5000) {
                    controller.state.first { !it.loading && !it.syncConflict && it.index == 1 }
                }
                assertNull(fixture.repository.bookSyncConflict.value)
                assertEquals(1, controller.state.value.index)
                assertEquals(4500L, controller.positionMs.value)
                assertEquals(1.25f, controller.state.value.speed)
                assertEquals(1, fakeTransport.lastStartIndex)
                assertEquals(4500L, fakeTransport.lastStartPositionMs)
                val reloadedExtras = fakeTransport.lastMediaItems.first().mediaMetadata.extras!!
                assertEquals(2, reloadedExtras.getInt("baseVersion"))
                assertNotEquals(firstToken, reloadedExtras.getString("syncToken"))
            }
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun offlineChaptersReplayInVisitOrderAndResumeAfterAPartialRetry() = BookFixture().use { fixture ->
        var version = 1
        var online = false
        var interruptReplay = true
        val writes = mutableListOf<Pair<Int, Int>>()
        fixture.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "GET") return json("""{"version":$version}""")
                val value = com.google.gson.Gson().fromJson(request.body.readUtf8(), JsonObject::class.java)
                val chapter = value["chapter_index"].asInt
                if (!online || (chapter == 0 && interruptReplay)) {
                    if (online) interruptReplay = false
                    return MockResponse().setResponseCode(503)
                }
                if (value["base_version"].asInt != version) return MockResponse().setResponseCode(409)
                if (request.getHeader("X-Wildstring-Handoff") != null) return MockResponse().setResponseCode(400)
                writes.add(chapter to value["chapter_position_ms"].asInt)
                value.addProperty("version", ++version)
                return json(value.toString())
            }
        }
        runBlocking {
            val sync = BookSync(fixture.repository, "offline", "listening", initialVersion = 1)
            for ((chapter, ms) in listOf(0 to 200, 2 to 900, 0 to 600)) {
                try {
                    sync.save(JsonObject().apply {
                        addProperty("chapter_index", chapter)
                        addProperty("chapter_position_ms", ms)
                    }, "paused")
                    org.junit.Assert.fail("Expected the unavailable server to reject the write")
                } catch (cause: retrofit2.HttpException) {
                    assertEquals(503, cause.code())
                }
            }
            online = true
            val partial = BookSync(fixture.repository, "offline", "listening").load()
            assertEquals(600L, partial.position)
            assertEquals(listOf(2 to 900), writes)
            online = true
            val result = BookSync(fixture.repository, "offline", "listening").load()
            assertEquals(listOf(2 to 900, 0 to 600), writes)
            assertEquals(0, result.chapter)
            assertEquals(600L, result.position)
        }
    }

    @Test
    fun offlinePendingProgressSurvivesRetryableReplayFailuresAndConflictUntilResolved() = BookFixture().use { fixture ->
        var putMode = "io"
        var serverVersion = 1
        var serverPositionMs = 1200L

        fixture.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/api/v1/books/book-offline/listening-progress") {
                    return MockResponse().setResponseCode(404)
                }
                if (request.method == "GET") {
                    return json(
                        """{"book_id":"book-offline","chapter_index":0,"chapter_position_ms":$serverPositionMs,""" +
                            """"book_position_ms":$serverPositionMs,"playback_rate":1.0,"completed":false,"version":$serverVersion,"sequence":1}""",
                    )
                }
                return when (putMode) {
                    "io" -> MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    "503" -> MockResponse().setResponseCode(503)
                    "409" -> json(
                        """{"detail":{"code":"book_progress_conflict","current":{"book_id":"book-offline","chapter_index":0,""" +
                            """"chapter_position_ms":$serverPositionMs,"book_position_ms":$serverPositionMs,"playback_rate":1.0,"completed":false,"version":$serverVersion,"sequence":1}}}""",
                        409,
                    )
                    else -> {
                        serverVersion = 2
                        serverPositionMs = 9500L
                        json(
                            """{"book_id":"book-offline","chapter_index":0,"chapter_position_ms":9500,""" +
                                """"book_position_ms":9500,"playback_rate":1.0,"completed":false,"version":2,"sequence":2}""",
                        )
                    }
                }
            }
        }

        runBlocking {
            val owner = fixture.repository.session.storageScope()!!
            val offlineSync = BookSync(fixture.repository, "book-offline", "listening", initialVersion = 1)
            val fields = JsonObject().apply {
                addProperty("chapter_index", 0)
                addProperty("chapter_position_ms", 9500L)
                addProperty("playback_rate", 1.0f)
                addProperty("completed", false)
            }
            var offlineError = false
            try {
                offlineSync.save(fields)
            } catch (_: java.io.IOException) {
                offlineError = true
            }
            assertTrue(offlineError)

            // 1. Reconnect GET succeeds, replay PUT fails with IOException -> offline checkpoint & pendingPayload preserved.
            val ioRetrySync = BookSync(fixture.repository, "book-offline", "listening")
            val afterIo = ioRetrySync.load()
            assertEquals(9500L, afterIo.position)
            val rowAfterIo = fixture.repository.database.books().progress(owner, "book-offline", "listening")!!
            assertTrue(rowAfterIo.payload.contains("\"pendingPayload\""))

            // 2. Reconnect GET succeeds, replay PUT fails with 503 -> offline checkpoint & pendingPayload preserved.
            putMode = "503"
            val http503Sync = BookSync(fixture.repository, "book-offline", "listening")
            val after503 = http503Sync.load()
            assertEquals(9500L, after503.position)
            val rowAfter503 = fixture.repository.database.books().progress(owner, "book-offline", "listening")!!
            assertTrue(rowAfter503.payload.contains("\"pendingPayload\""))

            // 3. Reconnect GET succeeds, replay PUT hits 409 -> marks conflict and preserves offline checkpoint.
            putMode = "409"
            val conflictSync = BookSync(fixture.repository, "book-offline", "listening")
            val after409 = conflictSync.load()
            assertEquals(9500L, after409.position)
            assertTrue(conflictSync.conflict)
            assertEquals("book-offline", fixture.repository.bookSyncConflict.value)
            val rowAfter409 = fixture.repository.database.books().progress(owner, "book-offline", "listening")!!
            assertTrue(rowAfter409.payload.contains("\"pendingPayload\""))

            // 4. Subsequent replay succeeds (or adopts newer server version) and clears pendingPayload.
            putMode = "ok"
            val recoverSync = BookSync(fixture.repository, "book-offline", "listening")
            val recovered = recoverSync.load()
            assertEquals(2, recovered.version)
            assertEquals(9500L, recovered.position)
            assertFalse(recoverSync.conflict)
            val rowRecovered = fixture.repository.database.books().progress(owner, "book-offline", "listening")!!
            assertFalse(rowRecovered.payload.contains("\"pendingPayload\""))

            // 5. Server advances beyond stored baseVersion -> reload adopts server state & clears pendingPayload.
            putMode = "io"
            try {
                recoverSync.save(
                    JsonObject().apply {
                        addProperty("chapter_index", 0)
                        addProperty("chapter_position_ms", 12000L)
                        addProperty("playback_rate", 1.0f)
                        addProperty("completed", false)
                    },
                )
            } catch (_: java.io.IOException) {
            }
            putMode = "409"
            assertTrue(BookSync(fixture.repository, "book-offline", "listening").load().let { it.position == 12000L })
            serverVersion = 3
            serverPositionMs = 4500L
            val serverAdopted = BookSync(fixture.repository, "book-offline", "listening").load()
            assertEquals(3, serverAdopted.version)
            assertEquals(4500L, serverAdopted.position)
            val clearedRow = fixture.repository.database.books().progress(owner, "book-offline", "listening")!!
            assertFalse(clearedRow.payload.contains("\"pendingPayload\""))
        }
    }

    @Test
    fun directBookSourceUsesFileIndexAndPrefersCompletedOfflineFile() = BookFixture().use { fixture ->
        runBlocking {
            val repository = fixture.repository
            val speaker = DlnaDevice("uuid:s", "dlna:s", "Speaker", "", "", "", "", "", 0, "", null, null)
            val summary = BookSummary("book_1", "Book", null, listOf("Author"), "lib", false, true, hasCover = true)
            val chapter = summary.castChapter(BookAudioChapter(5, 2, 70_000L, 82_000L, title = "Chapter"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val cast = CastCoordinator(fixture.context, repository, scope) {}
            try {
                val online = cast.proxySourceFor(chapter, speaker) as ProxySource.UpstreamTrack
                assertEquals(fixture.server.url("/api/v1/books/book_1/audiobook/files/2/stream").toString(), online.streamUrl)
                assertEquals(fixture.server.url("/api/v1/books/book_1/cover").toString(), online.coverUrl)
                assertEquals(repository.session.cacheScope(), online.requestOwner)
                fixture.server.enqueue(MockResponse().setBody("synthetic-audio"))
                repository.downloads.wifiOnly = false
                repository.downloads.enqueue(listOf(chapter.copy(id = checkNotNull(chapter.bookClip).fileId)))
                repository.downloads.run {}
                assertEquals("/api/v1/books/book_1/audiobook/files/2/stream", fixture.server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)?.path)
                val local = cast.proxySourceFor(chapter, speaker) as ProxySource.LocalFile
                assertEquals("synthetic-audio", local.file.readText())
            } finally {
                cast.close()
                scope.cancel()
            }
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun musicOutputsAndExternalTakeoversDetachTheBookWithoutLookingItUpAsMusic() = BookFixture().use { fixture ->
        runBlocking {
            val context = fixture.context
            val repo = fixture.repository
            val gson = networkGson()
            val commands = CopyOnWriteArrayList<CastCommandRequest>()
            val trackRequests = CopyOnWriteArrayList<String>()
            val summary = BookSummary("book_1", "Book", null, listOf("Author"), "lib", false, true, hasCover = true)
            val chapter = BookAudioChapter(0, 0, 0, 60_000L, title = "Chapter")
            val chapterId = summary.castChapter(chapter).id
            val node = CastNode(id = "node", online = true)
            val speaker = CastDevice("node:s", node.id, id = "s", capabilities = CastCapabilities(canSeek = true))
            val other = speaker.copy(targetId = "node:b", id = "b")
            val direct = DlnaDevice("uuid:d", "dlna:d", "Direct", "", "", "", "", "127.0.0.1",
                fixture.server.port, fixture.server.url("/control").toString(), null, null)
            fixture.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    if ("/tracks/book_ch_" in path) trackRequests.add(path)
                    return when {
                        path.endsWith("/audiobook") -> json(gson.toJson(BookAudioManifest(chapters = listOf(chapter))))
                        path.endsWith("/listening-progress") -> json(gson.toJson(BookCheckpoint(version = 1, position = 13_000L)))
                        path.endsWith("/cast/commands") -> {
                            commands.add(gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                            json("""{"ok":true}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            org.robolectric.Shadows.shadowOf(context).declareComponentUnbindable(
                android.content.ComponentName(context, com.wildstring.app.playback.PlaybackService::class.java),
            )
            val vm = withContext(Dispatchers.Main) {
                MusicViewModel(repo, ApplicationModule.images(context, repo.client), repo.settings, CastSessionBinding(),
                    PlaybackSharing(context, repo), PodcastProgress(context, repo), SleepTimer(),
                    AudioCache(context, repo.session, repo.settings), PlaybackHealth(),
                    PlaybackResolver(repo.session, repo.client, repo.cache, repo.downloads), context)
            }
            val transport = FakeBookMediaTransport()
            val book = vm.bookPlayback
            val cast = vm.cast
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(context).build() }
            try {
                withTimeout(15_000L) {
                    withContext(Dispatchers.Main) {
                        ReflectionHelpers.setField(book, "transport", transport)
                        book.open(summary)
                    }
                    book.state.first { it.attached }
                    withContext(Dispatchers.Main) {
                        val local = transport.currentMediaItem!!.mediaMetadata.artworkUri
                        assertEquals("/api/v1/books/book_1/cover", local?.path)
                        val session = CastSessionPlayer(player, CastSessionBinding(), { true }, repo::bookArtwork) { null }
                        val source = summary.castChapter(chapter)
                        assertTrue(source.hasCover)
                        val output = ActiveCastTarget.LocalDlna(direct)
                        session.updateCastState(CastUiState(
                            activeTarget = output,
                            activeState = CastPlaybackState(targetId = output.targetKey, state = "playing", trackId = chapterId),
                            activeQueue = com.wildstring.app.cast.CastQueue(listOf(source), 0),
                        ))
                        assertEquals("Chapter", session.mediaMetadata.title)
                        assertEquals("Book", session.mediaMetadata.albumTitle)
                        assertEquals("Author", session.mediaMetadata.artist)
                        assertEquals("DLNA artwork differs from the same chapter played locally", local, session.mediaMetadata.artworkUri)
                        assertEquals(local, session.currentMediaItem?.mediaMetadata?.artworkUri)
                        session.updateCastState(CastUiState(
                            activeTarget = output,
                            activeState = CastPlaybackState(targetId = output.targetKey, state = "playing", trackId = chapterId),
                            activeQueue = com.wildstring.app.cast.CastQueue(listOf(source.copy(hasCover = false)), 0),
                        ))
                        assertNull(session.mediaMetadata.artworkUri)
                    }
                    suspend fun attach() {
                        withContext(Dispatchers.Main) { book.selectOutput(ActiveCastTarget.Bridge(speaker)) }
                        cast.state.first { !it.busy && it.bookTrack?.id == chapterId }
                        withContext(Dispatchers.Main) { assertTrue(book.state.value.casting) }
                    }
                    suspend fun detached() {
                        val state = book.state.first { !it.casting }
                        assertFalse(state.playing)
                        assertFalse(state.buffering)
                        assertEquals(0, state.sleepMinutes)
                    }

                    attach()
                    withContext(Dispatchers.Main) {
                        val session = CastSessionPlayer(player, CastSessionBinding(), { true }, repo::bookArtwork) { null }
                        session.updateCastState(cast.state.value)
                        assertEquals(chapterId, session.currentMediaItem?.mediaId)
                        assertEquals("Chapter", session.mediaMetadata.title)
                        assertEquals("Book", session.mediaMetadata.albumTitle)
                        assertEquals("Author", session.mediaMetadata.artist)
                        assertEquals("/api/v1/books/book_1/cover", session.mediaMetadata.artworkUri?.path)
                        session.updateCastState(cast.state.value.copy(activeQueue = null))
                        assertNull(session.mediaMetadata.artworkUri)
                        assertEquals(AppLanguage.string(R.string.books_audiobook), session.mediaMetadata.title)
                        vm.selectCastBridge(other).join()
                    }
                    detached()
                    assertEquals("stop", commands.last().action)
                    assertEquals(other.targetId, cast.state.value.activeTarget?.targetKey)
                    assertNull(cast.state.value.bookTrack)

                    // A remote chapter reported without a matching local queue must not trigger track(id).
                    withContext(Dispatchers.Main) {
                        val report = CastPlaybackState(node.id, other.id, other.targetId, "playing", chapterId, 13_000L)
                        cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(other), mapOf(other.targetId to report)))
                        vm.selectCastBridge(speaker).join()
                    }
                    assertEquals(speaker.targetId, cast.state.value.activeTarget?.targetKey)
                    attach()
                    withContext(Dispatchers.Main) { vm.selectCastDirect(direct).join() }
                    detached()
                    assertTrue(cast.state.value.activeTarget is ActiveCastTarget.LocalDlna)
                    assertNull(cast.state.value.bookTrack)
                    assertTrue(trackRequests.toString(), trackRequests.isEmpty())
                    withContext(Dispatchers.Main) { cast.reset() }

                    attach()
                    withContext(Dispatchers.Main) { cast.selectLocal().join() }
                    detached()
                    attach()
                    withContext(Dispatchers.Main) { cast.reset() }
                    detached()

                    val music = Track("music", "Music", listOf("Artist"), null, 90_000L)
                    attach()
                    withContext(Dispatchers.Main) { cast.selectQueueItem(listOf(music), 0) }
                    cast.state.first { it.activeQueue?.tracks?.singleOrNull()?.id == music.id }
                    detached()

                    attach()
                    withContext(Dispatchers.Main) {
                        repo.rememberPlaybackTrack(music)
                        ReflectionHelpers.setField(vm, "controller", player)
                        ReflectionHelpers.setField(vm, "queueSnapshot", listOf(QueueRow("m", music.id, music.title, music.artist, 0)))
                        vm.selectCastBridge(speaker).join()
                    }
                    detached()
                    assertEquals(listOf(music.id), commands.last().trackIds)

                    attach()
                    withContext(Dispatchers.Main) { vm.toggle() }
                    detached()
                    cast.state.first { it.activeQueue?.tracks?.singleOrNull()?.id == music.id }
                    assertEquals("play_queue", commands.last().action)
                    assertEquals(listOf(music.id), commands.last().trackIds)
                    assertTrue(trackRequests.toString(), trackRequests.isEmpty())
                }
            } finally {
                withContext(Dispatchers.Main) {
                    vm.viewModelScope.cancel()
                    book.release()
                    cast.close()
                    player.release()
                    vm.imageLoader.shutdown()
                }
            }
        }
    }

    @Test
    fun castBookHandoffSkipHiddenSeriesAndConflictUseChapterRelativeProgress() = BookFixture().use { fixture ->
        runBlocking {
            val gson = networkGson()
            val commands = CopyOnWriteArrayList<CastCommandRequest>()
            val writes = CopyOnWriteArrayList<JsonObject>()
            val seriesRequests = CopyOnWriteArrayList<String>()
            val first = BookSummary("book_1", "First", null, listOf("Author"), "lib", false, true,
                seriesName = "Series", seriesIndex = 1.0)
            val second = first.copy(id = "book_2", title = "Second", seriesIndex = 2.0)
            val chapters = listOf(
                BookAudioChapter(0, 0, 90_000L, 150_000L, title = "First"),
                BookAudioChapter(1, 0, 150_000L, 180_000L, title = "Hidden", hidden = true),
                BookAudioChapter(2, 0, 180_000L, 240_000L, title = "Last"),
            )
            val node = CastNode(id = "node", online = true)
            val speaker = CastDevice("node:s", node.id, id = "s", capabilities = CastCapabilities(canSeek = true, canPause = true))
            val target = ActiveCastTarget.Bridge(speaker)
            fixture.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    return when {
                        path.endsWith("/audiobook") -> json(gson.toJson(BookAudioManifest(chapters = if ("book_1" in path) chapters else chapters.take(1))))
                        path.endsWith("/listening-progress") -> {
                            if (request.method == "PUT") {
                                val write = gson.fromJson(request.body.readUtf8(), JsonObject::class.java)
                                writes.add(write)
                                if ("book_2" in path && write["completed"].asBoolean) return json("{}", 409)
                            }
                            json(gson.toJson(BookCheckpoint(version = writes.size + 1, position = 13_000L, speed = 1.5f)))
                        }
                        path.endsWith("/books") -> {
                            seriesRequests.add(path)
                            json(gson.toJson(BookItems(listOf(first, second))))
                        }
                        path.endsWith("/cast/commands") -> {
                            commands.add(gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                            json("""{"ok":true}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val transport = FakeBookMediaTransport()
            val cast = CastCoordinator(fixture.context, fixture.repository, scope) {}
            val book = BookPlaybackController(fixture.repository, scope, fixture.context, {}, {}, transport, cast)
            suspend fun report(id: String, position: Long, ended: Boolean = false) = withContext(Dispatchers.Main) {
                val playback = CastPlaybackState(node.id, speaker.id, speaker.targetId, if (ended) "stopped" else "playing",
                    id, position, 60_000L, stopReason = if (ended) "ended" else null)
                cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(speaker), mapOf(speaker.targetId to playback)))
            }
            try {
                withTimeout(10_000L) {
                    withContext(Dispatchers.Main) { book.open(first, autoplay = false) }
                    book.state.first { it.attached }
                    withContext(Dispatchers.Main) { book.selectOutput(target) }
                    cast.state.first { !it.busy && it.activeState?.state == "paused" }
                    assertFalse(transport.isPlaying)
                    assertEquals(listOf("book_ch_book_1_0"), commands.first().trackIds)
                    assertEquals(13_000L, commands.first().positionMs)
                    withContext(Dispatchers.Main) { book.selectLocal() }
                    book.state.first { !it.casting && it.attached }
                    assertEquals(13_000L, transport.currentPosition)
                    assertFalse(transport.isPlaying)
                    assertEquals(1.5f, transport.playbackSpeed)
                    withContext(Dispatchers.Main) { book.togglePlay(); book.selectOutput(target) }
                    cast.state.first { !it.busy && it.activeState?.state == "playing" }
                    assertFalse(transport.isPlaying)
                    val noSeek = speaker.copy(capabilities = CastCapabilities(canPause = true))
                    withContext(Dispatchers.Main) {
                        cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(noSeek), cast.state.value.states))
                    }
                    book.state.first { !it.canSeek }
                    val beforeSkip = commands.size
                    withContext(Dispatchers.Main) { book.seekBy(30_000L) }
                    assertEquals(beforeSkip, commands.size)
                    report("book_ch_book_1_0", 13_000L)
                    book.state.first { it.canSeek }
                    withContext(Dispatchers.Main) {
                        book.setSleep(1)
                        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61))
                    }
                    book.state.first { !it.playing && it.sleepMinutes == 0 }
                    assertEquals("pause", commands.last().action)
                    withContext(Dispatchers.Main) { book.togglePlay() }
                    book.state.first { it.playing }
                    withContext(Dispatchers.Main) { book.seekBy(30_000L) }
                    book.positionMs.first { it == 43_000L }
                    assertEquals(43_000L, commands.last().positionMs)
                    report("book_ch_book_1_0", 60_000L, ended = true)
                    cast.state.first { !it.busy && it.activeState?.trackId == "book_ch_book_1_2" }
                    assertEquals(0L, commands.last().positionMs)
                    assertEquals(2, book.state.value.index)
                    report("book_ch_book_1_2", 60_000L, ended = true)
                    cast.state.first { !it.busy && it.activeState?.trackId == "book_ch_book_2_0" }
                    assertTrue(writes.any { it["completed"].asBoolean && it["chapter_index"].asInt == 2 })
                    assertEquals(1, seriesRequests.size)
                    report("book_ch_book_2_0", 60_000L, ended = true)
                    book.state.first { it.syncConflict }
                    assertEquals(1, seriesRequests.size)
                    assertTrue(writes.all { it["playback_rate"].asFloat == 1f })
                    assertTrue(writes.any { it["chapter_position_ms"].asLong == 43_000L })
                    withContext(Dispatchers.Main) {
                        book.leaveForMusic()
                        cast.selectQueueItem(listOf(Track("music", "Music", listOf("Artist"), null, 90_000L)), 0)
                    }
                    cast.state.first { it.activeQueue?.tracks?.singleOrNull()?.id == "music" }
                    assertFalse(book.state.value.playing)
                    assertFalse(book.state.value.casting)
                    withContext(Dispatchers.Main) { book.open(first) }
                    book.state.first { !it.loading && it.book?.id == first.id && it.playing }
                    assertFalse(cast.state.value.isCasting)
                    assertEquals("stop", commands.last().action)
                }
            } finally {
                withContext(Dispatchers.Main) { book.release(); cast.close() }
                scope.cancel()
            }
        }
    }

    private fun json(body: String, code: Int = 200) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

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
            session.bindAccount(Account("test", "test", "user"))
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
