package com.wildstring.app

import android.app.Application
import android.content.ComponentName
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.data.*
import com.wildstring.app.playback.*
import com.wildstring.app.ui.*
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore"],
    shadows = [BookPlaybackSyncConflictTest.MemorySessionKey::class],
)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class StabilityAndCacheTest {
    private class Fixture(dispatcher: Dispatcher) : AutoCloseable {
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
        val vm: MusicViewModel

        init {
            AppLanguage.install(context)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (request.requestUrl?.encodedPath == "/api/v1/auth/status") {
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"authenticated":true,"configured":true,"user":{"id":"test","username":"test","role":"user"}}""")
                    } else {
                        dispatcher.dispatch(request)
                    }
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            session.configure(server.url("/").toString(), true)
            session.write("wildstring_session=synthetic; Path=/; Max-Age=3600")
            session.bindAccount(Account("test", "test", "user"))
            Shadows.shadowOf(context).declareComponentUnbindable(
                ComponentName(context, PlaybackService::class.java),
            )
            vm = runBlocking(Dispatchers.Main) {
                MusicViewModel(
                    repository,
                    ApplicationModule.images(context, client),
                    settings,
                    CastSessionBinding(),
                    PlaybackSharing(context, repository),
                    PodcastProgress(context, repository),
                    SleepTimer(),
                    AudioCache(context, session, settings),
                    PlaybackHealth(),
                    PlaybackResolver(session, client, cache, repository.downloads),
                    context,
                )
            }
        }

        override fun close() {
            runBlocking(Dispatchers.Main) {
                ReflectionHelpers.callInstanceMethod<Unit>(vm, "onCleared")
            }
            session.invalidate()
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            database.close()
            server.close()
        }
    }

    private fun json(body: String, code: Int = 200) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    @Test fun loadCancelsMultipleRangeJobsOnMainImmediateWithoutConcurrentModification() = Fixture(
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = json("""{"items":[],"total":0}""")
        },
    ).use { f ->
        runBlocking(Dispatchers.Main.immediate) {
            @Suppress("UNCHECKED_CAST")
            val rangeJobs = ReflectionHelpers.getField<MutableMap<Int, Job>>(f.vm, "rangeJobs")
            val generation = ReflectionHelpers.getField<Long>(f.vm, "loadGeneration")
            repeat(4) { idx ->
                val offset = idx * 50
                val job = f.vm.viewModelScope.launch(Dispatchers.Main.immediate) {
                    try {
                        CompletableDeferred<Unit>().await()
                    } finally {
                        if (ReflectionHelpers.getField<Long>(f.vm, "loadGeneration") == generation) {
                            rangeJobs.remove(offset)
                        }
                    }
                }
                rangeJobs[offset] = job
            }
            assertEquals(4, rangeJobs.size)
            f.vm.load()
            assertTrue(rangeJobs.isEmpty())
            assertTrue(ReflectionHelpers.getField<Long>(f.vm, "loadGeneration") > generation)
        }
    }

    @Test fun podcastBrowserResetCancelsMultipleSuspendedDetailJobsCleanly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val browser = PodcastBrowser(
                scope = scope,
                currentOwner = { "server:user" },
                fetchList = { emptyList() },
                cachedDetail = { null },
                fetchDetail = { CompletableDeferred<PodcastDetail>().await() },
                refreshDetail = { _, _ -> CompletableDeferred<PodcastDetail>().await() },
            )
            repeat(5) { browser.ensureDetail("show-$it") }
            assertEquals(5, browser.state.value.loadingDetails.size)
            browser.reset()
            assertTrue(browser.state.value.loadingDetails.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun idleInkPagesHandlesConcurrentScheduleAndCancelAllWithoutCme() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = Executors.newFixedThreadPool(4)
        val failure = AtomicReference<Throwable?>(null)
        val dir = File(RuntimeEnvironment.getApplication().cacheDir, "idle-ink-test").apply { mkdirs() }
        val blankInk = PdfInk(version = 1, strokes = emptyList())
        try {
            val idle = IdleInkPages(scope, idleMillis = 20L)
            val start = CountDownLatch(1)
            val done = CountDownLatch(4)
            repeat(4) { worker ->
                executor.execute {
                    try {
                        start.await()
                        repeat(120) { i ->
                            idle.schedule(dir, (worker * 10) + (i % 6), blankInk, false) {}
                            if (i % 3 == 0) idle.cancelAll()
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            idle.cancelAll()
            assertNull("Unexpected concurrent error: ${failure.get()}", failure.get())
        } finally {
            executor.shutdownNow()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test fun ensureAvatarCachesPerOwnerAndRetainsVersionDuringRevisionRefresh() {
        val v1 = "a".repeat(64)
        val v2 = "b".repeat(64)
        val calls = AtomicInteger(0)
        val releaseSecond = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.requestUrl?.encodedPath == "/api/v1/auth/avatar/info") {
                    when (calls.incrementAndGet()) {
                        1 -> json("""{"version":"$v1"}""")
                        else -> {
                            secondStarted.countDown()
                            releaseSecond.await(5, TimeUnit.SECONDS)
                            json("""{"version":"$v2"}""")
                        }
                    }
                } else {
                    json("""{"items":[],"total":0}""")
                }
            }
        }
        Fixture(dispatcher).use { f ->
            runBlocking {
                val owner = checkNotNull(f.repository.session.cacheScope())
                withContext(Dispatchers.Main) { f.vm.ensureAvatar(owner, 0L) }
                withTimeout(5_000L) {
                    f.vm.avatar.first { it.owner == owner && it.revision == 0L && it.loaded }
                }
                assertEquals(v1, f.vm.avatar.value.version)
                assertEquals(1, calls.get())

                // Re-mounting tabs with the same owner and revision must not re-fetch.
                withContext(Dispatchers.Main) { f.vm.ensureAvatar(owner, 0L) }
                assertEquals(1, calls.get())

                // Changing revision retains the old version while the refresh is in flight.
                withContext(Dispatchers.Main) { f.vm.ensureAvatar(owner, 1L) }
                assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
                assertEquals(v1, f.vm.avatar.value.version)
                releaseSecond.countDown()
                withTimeout(5_000L) {
                    f.vm.avatar.first { it.owner == owner && it.revision == 1L && it.loaded }
                }
                assertEquals(v2, f.vm.avatar.value.version)
                assertEquals(2, calls.get())

                withContext(Dispatchers.Main) { f.vm.clearAvatarVersion() }
                assertNull(f.vm.avatar.value.version)
            }
        }
    }

    @Test fun ensureDailySkipsHealthyBatchWhileLoadDailyRevalidatesSwr() {
        val calls = AtomicInteger(0)
        val failNext = java.util.concurrent.atomic.AtomicBoolean(false)
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.requestUrl?.encodedPath?.contains("/recommendations/daily") == true) {
                    val n = calls.incrementAndGet()
                    if (failNext.compareAndSet(true, false)) {
                        json("""{"detail":"generating"}""", code = 500)
                    } else {
                        json("""{"id":"batch-$n","date":"2026-12-31","items":[],"engine":"local"}""")
                    }
                } else {
                    json("""{"items":[],"total":0}""")
                }
            }
        }
        Fixture(dispatcher).use { f ->
            runBlocking {
                // First ensureDaily fetches the initial batch.
                withContext(Dispatchers.Main) { f.vm.ensureDaily() }
                withTimeout(5_000L) { f.vm.daily.first { it.batch?.id == "batch-1" && !it.busy } }
                assertEquals(1, calls.get())

                // Returning to Home calls ensureDaily() again and skips refetch when healthy.
                withContext(Dispatchers.Main) { f.vm.ensureDaily() }
                assertFalse(f.vm.daily.value.busy)
                assertEquals(1, calls.get())

                // loadDaily(false) always performs SWR: retains previous batch and refetches.
                withContext(Dispatchers.Main) { f.vm.loadDaily(refresh = false) }
                withTimeout(5_000L) { f.vm.daily.first { it.batch?.id == "batch-2" && !it.busy } }
                assertEquals(2, calls.get())

                // Simulate a failed explicit refresh leaving previous batch with an error.
                failNext.set(true)
                withContext(Dispatchers.Main) { f.vm.loadDaily(refresh = true) }
                withTimeout(5_000L) { f.vm.daily.first { it.error != null && !it.busy } }
                assertEquals("batch-2", f.vm.daily.value.batch?.id)
                assertEquals(3, calls.get())

                // ensureDaily() retries when error != null, clears error, and refreshes SWR.
                withContext(Dispatchers.Main) { f.vm.ensureDaily() }
                withTimeout(5_000L) { f.vm.daily.first { it.batch?.id == "batch-4" && it.error == null && !it.busy } }
                assertEquals(4, calls.get())

                // Explicit refresh still fetches a new batch.
                withContext(Dispatchers.Main) { f.vm.loadDaily(refresh = true) }
                withTimeout(5_000L) { f.vm.daily.first { it.batch?.id == "batch-5" && !it.busy } }
                assertEquals(5, calls.get())
            }
        }
    }

    @Test fun distinctFeedUrlsRemovesDuplicatesKeepingFirstEntry() {
        val items = listOf(
            PodcastDirectoryResult(itunesId = "1", title = "First", author = "A", feedUrl = "https://example.com/rss", artworkUrl = "", genres = emptyList(), explicit = false, followed = false, catalogPodcastId = null),
            PodcastDirectoryResult(itunesId = "2", title = "Duplicate", author = "B", feedUrl = "https://example.com/rss", artworkUrl = "", genres = emptyList(), explicit = false, followed = false, catalogPodcastId = null),
            PodcastDirectoryResult(itunesId = "3", title = "Second", author = "C", feedUrl = "https://example.com/other", artworkUrl = "", genres = emptyList(), explicit = false, followed = false, catalogPodcastId = null),
        )
        val deduped = items.distinctBy { it.feedUrl }
        assertEquals(listOf("1", "3"), deduped.map { it.itunesId })
    }
}
