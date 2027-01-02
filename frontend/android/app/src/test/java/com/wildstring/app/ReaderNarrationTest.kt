package com.wildstring.app

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.wildstring.app.data.Api
import com.wildstring.app.data.BookBlock
import com.wildstring.app.data.ParagraphAudio
import com.wildstring.app.data.ReaderCompute
import com.wildstring.app.data.ReaderEngine
import com.wildstring.app.data.ReaderVoice
import com.wildstring.app.data.ReadingPreferences
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.ui.BookVoiceSettings
import com.wildstring.app.ui.NarrationPlayer
import com.wildstring.app.ui.ParagraphSleep
import com.wildstring.app.ui.ReaderNarration
import java.io.File
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class ReaderNarrationTest {
    @get:Rule val temporary = TemporaryFolder()

    private class FakePlayer(private val listener: Player.Listener) : NarrationPlayer {
        @Volatile override var playbackState: Int = Player.STATE_IDLE
        val played = Collections.synchronizedList(mutableListOf<ParagraphAudio>())
        val playedReady = AtomicInteger(0)
        @Volatile var playLatch = CountDownLatch(1)

        override fun setMedia(audio: ParagraphAudio) {
            played += audio
        }

        override fun setSpeed(speed: Float) {}

        override fun prepare() {
            playbackState = Player.STATE_READY
        }

        override fun play() {
            listener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            playedReady.incrementAndGet()
            playLatch.countDown()
        }

        override fun pause() {
            listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        }

        override fun stop() {
            playbackState = Player.STATE_IDLE
        }

        override fun release() {}

        fun endCurrent() {
            playLatch = CountDownLatch(1)
            playbackState = Player.STATE_ENDED
            listener.onPlaybackStateChanged(Player.STATE_ENDED)
        }
    }

    private fun fixture(
        mode: ReaderEngine,
        chapters: Map<Int, List<BookBlock>>,
        remoteSpeech: ((Int) -> Unit)? = null,
        localSpeech: suspend (String, ReaderVoice) -> File,
    ): Pair<CoroutineScope, ReaderNarration> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("narration-test-${System.nanoTime()}", Context.MODE_PRIVATE)
        val api = Proxy.newProxyInstance(Api::class.java.classLoader, arrayOf(Api::class.java)) { _, method, args ->
            when (method.name) {
                "readingPreferences" -> ReadingPreferences().json()
                "saveReadingPreferences" -> JsonObject()
                "paragraphSpeech" -> {
                    val req = args[2] as com.wildstring.app.data.SpeechRequest
                    remoteSpeech?.invoke(req.block)
                    JsonObject().apply {
                        addProperty("status", "ready")
                        addProperty("cache_key", "ck-${req.block}")
                    }
                }
                "paragraphAudio" -> byteArrayOf(1, 2, 3, 4).toResponseBody("audio/wav".toMediaType())
                else -> error("Unexpected ${method.name}")
            }
        } as Api
        val compute = ReaderCompute(
            api = { api },
            book = "b1",
            owner = RequestOwner("scope"),
            speech = localSpeech,
            translate = { _, _ -> "" },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = BookVoiceSettings(compute, prefs, "b1", mode, scope)
        val narration = ReaderNarration(
            context = context,
            scope = scope,
            compute = compute,
            settings = settings,
            order = chapters.keys.sorted(),
            chapter = { chapters[it].orEmpty() },
            playerFactory = { listener -> FakePlayer(listener) },
        )
        return scope to narration
    }

    private fun block(index: Int, text: String) = BookBlock(index = index, tag = "p", text = text, imageKey = null)

    @Test fun paragraphCommandsSkipImagesAndEmptyBlocksAcrossChapters() = runBlocking {
        val calls = java.util.concurrent.LinkedBlockingQueue<Int>()
        val chapters = mapOf(
            0 to listOf(block(0, "first"), block(1, " ")),
            1 to listOf(block(0, "image").copy(imageKey = "cover")),
            3 to listOf(block(2, "last")),
        )
        val (scope, reader) = fixture(ReaderEngine.Worker, chapters, { calls.add(it) }) { _, _ ->
            error("Unexpected local call")
        }
        try {
            reader.start(0, 0)
            for (index in listOf(0, 2, 0)) {
                assertEquals(index, calls.poll(5, TimeUnit.SECONDS))
                withTimeout(5000) { while (!reader.playing || reader.loading) delay(5) }
                assertEquals(if (index == 0) 0 else 3, reader.current?.spine)
                if (index == 0 && reader.following) {
                    reader.following = false
                    reader.skip(previous = false)
                } else if (index == 2) reader.skip(previous = true)
            }
            reader.pause()
            assertTrue(!reader.active)
            reader.toggle(0, 0)
            assertTrue(reader.playing)
            assertTrue(calls.isEmpty())
        } finally {
            reader.close()
            scope.cancel()
        }
    }

    @Test fun backgroundSynthesisSurvivesReaderScopeAndPausesBeforeAudioArrives() = runBlocking {
        val synthesizing = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val (sessionScope, reader) = fixture(ReaderEngine.Local, mapOf(0 to listOf(block(0, "first")))) { _, _ ->
            synthesizing.countDown()
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.countDown() }
        }
        try {
            val pageScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            kotlinx.coroutines.withContext(pageScope.coroutineContext) { reader.start(0, 0) }
            assertTrue(synthesizing.await(5, TimeUnit.SECONDS))
            pageScope.cancel()
            assertTrue(reader.active && reader.loading)
            reader.pause()
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertTrue(!reader.active)
            assertEquals(0, reader.current?.block?.index)
        } finally {
            reader.close()
            sessionScope.cancel()
        }
    }

    @Test fun localModePrefetchesNextTwoBlocksAndReusesCache() = runBlocking {
        val calls = ConcurrentHashMap<String, AtomicInteger>()
        val cache = ConcurrentHashMap<String, File>()
        val prefetchedTwo = CountDownLatch(1)
        val chapters = mapOf(
            0 to listOf(block(0, "p0"), block(1, "p1"), block(2, "p2"), block(3, "p3")),
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("narration-prefetch", Context.MODE_PRIVATE)
        val api = Proxy.newProxyInstance(Api::class.java.classLoader, arrayOf(Api::class.java)) { _, _, _ ->
            error("Unexpected remote call")
        } as Api
        val compute = ReaderCompute({ api }, "b1", RequestOwner("scope"), { text, _ ->
            cache[text]?.let { return@ReaderCompute it }
            calls.computeIfAbsent(text) { AtomicInteger(0) }.incrementAndGet()
            val file = temporary.newFile("$text.wav")
            cache[text] = file
            if (text == "p2") prefetchedTwo.countDown()
            file
        }, { _, _ -> "" })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = BookVoiceSettings(compute, prefs, "b1", ReaderEngine.Local, scope)
        var activePlayer: FakePlayer? = null
        val narration = ReaderNarration(
            context, scope, compute, settings, listOf(0),
            playerFactory = { listener -> FakePlayer(listener).also { activePlayer = it } },
            chapter = { chapters[it].orEmpty() },
        )
        try {
            narration.start(0, 0)
            assertTrue(prefetchedTwo.await(5, TimeUnit.SECONDS))
            assertEquals(1, calls["p0"]?.get())
            assertEquals(1, calls["p1"]?.get())
            assertEquals(1, calls["p2"]?.get())
            activePlayer?.endCurrent()
            assertTrue(activePlayer?.playLatch?.await(5, TimeUnit.SECONDS) == true)
            assertEquals("p1.wav", (activePlayer?.played?.last() as ParagraphAudio.Local).file.name)
            // Cache hit keeps synthesis count at 1 for p1.
            assertEquals(1, calls["p1"]?.get())
        } finally {
            narration.close()
            scope.cancel()
        }
    }

    @Test fun localModeJoinsInFlightPrefetchWithoutCancellingOrRestarting() = runBlocking {
        val p1Started = CountDownLatch(1)
        val releaseP1 = CountDownLatch(1)
        val p1Calls = AtomicInteger(0)
        val p1Cancelled = AtomicInteger(0)
        val chapters = mapOf(0 to listOf(block(0, "p0"), block(1, "p1")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("narration-join", Context.MODE_PRIVATE)
        val api = Proxy.newProxyInstance(Api::class.java.classLoader, arrayOf(Api::class.java)) { _, _, _ ->
            error("Unexpected remote call")
        } as Api
        val compute = ReaderCompute({ api }, "b1", RequestOwner("scope"), { text, _ ->
            if (text == "p1") {
                p1Calls.incrementAndGet()
                p1Started.countDown()
                try {
                    while (!releaseP1.await(10, TimeUnit.MILLISECONDS)) {
                        kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.let {
                            if (!it.isActive) {
                                p1Cancelled.incrementAndGet()
                                throw kotlinx.coroutines.CancellationException()
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    p1Cancelled.incrementAndGet()
                    throw e
                }
            }
            temporary.newFile("$text-${System.nanoTime()}.wav")
        }, { _, _ -> "" })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = BookVoiceSettings(compute, prefs, "b1", ReaderEngine.Local, scope)
        var activePlayer: FakePlayer? = null
        val narration = ReaderNarration(
            context, scope, compute, settings, listOf(0),
            playerFactory = { listener -> FakePlayer(listener).also { activePlayer = it } },
            chapter = { chapters[it].orEmpty() },
        )
        try {
            narration.start(0, 0)
            assertTrue(p1Started.await(5, TimeUnit.SECONDS))
            activePlayer?.endCurrent()
            delay(50)
            assertEquals(1, p1Calls.get())
            assertEquals(0, p1Cancelled.get())
            releaseP1.countDown()
            assertTrue(activePlayer?.playLatch?.await(5, TimeUnit.SECONDS) == true)
            assertEquals(1, p1Calls.get())
            assertEquals(0, p1Cancelled.get())
            assertEquals(1, narration.current?.block?.index)
        } finally {
            releaseP1.countDown()
            narration.close()
            scope.cancel()
        }
    }

    @Test fun localModeJumpCancelsStalePrefetchAndPrefetchesAcrossChapters() = runBlocking {
        val p1Started = CountDownLatch(1)
        val p1Cancelled = CountDownLatch(1)
        val crossChapterPrefetched = CountDownLatch(1)
        val chapters = mapOf(
            0 to listOf(block(0, "p0"), block(1, "p1")),
            1 to listOf(block(0, "c1-p0"), block(1, "c1-p1")),
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("narration-jump", Context.MODE_PRIVATE)
        val api = Proxy.newProxyInstance(Api::class.java.classLoader, arrayOf(Api::class.java)) { _, _, _ ->
            error("Unexpected remote call")
        } as Api
        val compute = ReaderCompute({ api }, "b1", RequestOwner("scope"), { text, _ ->
            if (text == "p1") {
                p1Started.countDown()
                try {
                    delay(10_000)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    p1Cancelled.countDown()
                    throw e
                }
            }
            if (text == "c1-p1") crossChapterPrefetched.countDown()
            temporary.newFile("$text-${System.nanoTime()}.wav")
        }, { _, _ -> "" })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = BookVoiceSettings(compute, prefs, "b1", ReaderEngine.Local, scope)
        val narration = ReaderNarration(
            context, scope, compute, settings, listOf(0, 1),
            playerFactory = { listener -> FakePlayer(listener) },
            chapter = { chapters[it].orEmpty() },
        )
        try {
            narration.start(0, 0)
            assertTrue(p1Started.await(5, TimeUnit.SECONDS))
            narration.start(1, 0)
            assertTrue(p1Cancelled.await(5, TimeUnit.SECONDS))
            assertTrue(crossChapterPrefetched.await(5, TimeUnit.SECONDS))
            assertEquals(1, narration.current?.spine)
        } finally {
            narration.close()
            scope.cancel()
        }
    }

    @Test fun sleepEndCancelsPrefetchAndWorkerModeDoesNotPrefetchClientSide() = runBlocking {
        val localCalls = AtomicInteger(0)
        val remoteCalls = Collections.synchronizedList(mutableListOf<Int>())
        val p1Started = CountDownLatch(1)
        val p1Cancelled = CountDownLatch(1)
        val chapters = mapOf(0 to listOf(block(0, "p0"), block(1, "p1"), block(2, "p2")))
        val (scope, localNarration) = fixture(ReaderEngine.Local, chapters) { text, _ ->
            localCalls.incrementAndGet()
            if (text == "p1") {
                p1Started.countDown()
                try {
                    delay(10_000)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    p1Cancelled.countDown()
                    throw e
                }
            }
            temporary.newFile("$text-${System.nanoTime()}.wav")
        }
        try {
            localNarration.start(0, 0)
            assertTrue(p1Started.await(5, TimeUnit.SECONDS))
            localNarration.sleep = ParagraphSleep(0, SystemClock.elapsedRealtime())
            assertTrue(p1Cancelled.await(5, TimeUnit.SECONDS))
        } finally {
            localNarration.close()
            scope.cancel()
        }

        val (workerScope, workerNarration) = fixture(
            ReaderEngine.Worker, chapters, remoteSpeech = { remoteCalls += it },
        ) { _, _ -> error("Worker mode must not call local speech") }
        try {
            workerNarration.start(0, 0)
            withTimeout(5_000) {
                while (remoteCalls.isEmpty() || workerNarration.loading) delay(10)
            }
            delay(100)
            assertEquals(listOf(0), remoteCalls.toList())
        } finally {
            workerNarration.close()
            workerScope.cancel()
        }
    }
}
