@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.wildstring.app

import android.app.Application
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.cast.CastQueue
import com.wildstring.app.cast.CastUiState
import com.wildstring.app.cast.DirectDlnaDiscovery
import com.wildstring.app.cast.DlnaDevice
import com.wildstring.app.data.*
import com.wildstring.app.playback.AbsolutePlayer
import com.wildstring.app.playback.CastPodcastCheckpoint
import com.wildstring.app.playback.CastSessionBinding
import com.wildstring.app.playback.CastSessionPlayer
import com.wildstring.app.playback.PlaybackResolver
import com.wildstring.app.playback.SleepTimer
import com.wildstring.app.playback.castPodcastCheckpoints
import com.wildstring.app.ui.PodcastQueueController
import com.wildstring.app.ui.PodcastQueueRow
import com.wildstring.app.ui.handleCastSleepTransition
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore"],
    shadows = [PodcastProgressNetworkTest.MemorySessionKey::class],
)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class CastPodcastRegressionTest {

    @Test
    fun handoffAndAutoAdvanceDoNotRestartOrPromptUnderRestartAndAskModes() = RegressionFixture().use { fixture ->
        runBlocking {
            val mode = AtomicReference("restart")
            val bookmarks = ConcurrentHashMap(
                mapOf(
                    "ep-a" to EpisodeProgress("ep-a", version = 2, sessionId = "other-a", deviceId = "tablet", sequence = 1, positionSeconds = 900, durationSeconds = 1800),
                    "ep-b" to EpisodeProgress("ep-b", version = 4, sessionId = "other-b", deviceId = "tablet", sequence = 1, positionSeconds = 900, durationSeconds = 1800),
                ),
            )
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"${mode.get()}"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA, deviceB))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(bookmarks.getValue(id)))
                        val update = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to update
                        val current = bookmarks.getValue(id)
                        val updated = EpisodeProgress(id, current.version + 1, update.sessionId, update.deviceId, update.sequence, update.positionSeconds, update.durationSeconds)
                        bookmarks[id] = updated
                        json(fixture.gson.toJson(updated))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val epA = episodeTrack("ep-a", "Episode A", 1_800_000L)
            val epB = episodeTrack("ep-b", "Episode B", 1_800_000L)
            val queue = listOf(epA, epB)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            progress.setPromptHosted(true)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                for (resumeMode in listOf("restart", "ask")) {
                    mode.set(resumeMode)
                    progress.refreshMode()
                    withTimeout(5_000) { progress.mode.first { it == resumeMode } }

                    // Phone -> Speaker handoff preserves 900s without restarting or prompting.
                    cast.selectBridgeDevice(deviceA, queue, 0, 0L, listOf("e-a", "e-b")).join()
                    val handoffCmd = withTimeout(5_000) { commands.receive() }
                    assertEquals("play_queue", handoffCmd.action)
                    assertEquals(900_000L, handoffCmd.positionMs)
                    assertNull(progress.prompt.value)

                    // Speaker A -> Speaker B handoff also preserves bookmark without restarting or prompting.
                    cast.selectBridgeDevice(deviceB, queue, 0, 0L, listOf("e-a", "e-b")).join()
                    assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                    val switchCmd = withTimeout(5_000) { commands.receive() }
                    assertEquals("play_queue", switchCmd.action)
                    assertEquals(deviceB.id, switchCmd.deviceId)
                    assertEquals(900_000L, switchCmd.positionMs)
                    assertNull(progress.prompt.value)

                    // Idle/stopped active_resume (setPlaying(true)) also preserves bookmark without restarting or prompting.
                    cast.applyBridgeSnapshot(
                        CastSnapshot(
                            listOf(node),
                            listOf(deviceA, deviceB),
                            mapOf(deviceB.targetId to CastPlaybackState(node.id, deviceB.id, deviceB.targetId, "playing", epA.id, 900_000L, 1_800_000L, queueIndex = 0)),
                        ),
                    )
                    cast.applyBridgeSnapshot(
                        CastSnapshot(
                            listOf(node),
                            listOf(deviceA, deviceB),
                            mapOf(deviceB.targetId to CastPlaybackState(node.id, deviceB.id, deviceB.targetId, "stopped", epA.id, 0L, 1_800_000L, queueIndex = null)),
                        ),
                    )
                    cast.setPlaying(true, queue, 0, 0L, listOf("e-a", "e-b"))
                    val idleResumeCmd = withTimeout(5_000) { commands.receive() }
                    assertEquals("play_queue", idleResumeCmd.action)
                    assertEquals(0, idleResumeCmd.startIndex)
                    assertEquals(900_000L, idleResumeCmd.positionMs)
                    assertNull(progress.prompt.value)
                    withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }

                    // Automatic advance A -> B preserves B's 900s bookmark without restarting or prompting.
                    cast.step(1, automatic = true)
                    val autoCmd = withTimeout(5_000) { commands.receive() }
                    assertEquals("play_queue", autoCmd.action)
                    assertEquals(1, autoCmd.startIndex)
                    assertEquals(900_000L, autoCmd.positionMs)
                    assertNull(progress.prompt.value)
                    withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }

                    // Return to local cleanly for the next mode iteration.
                    cast.selectLocal().join()
                    assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                }

                // User select still applies restart and ask modes.
                mode.set("restart")
                progress.refreshMode()
                withTimeout(5_000) { progress.mode.first { it == "restart" } }
                cast.selectBridgeDevice(deviceA, queue, 0, 0L).join()
                withTimeout(5_000) { commands.receive() }
                assertTrue(cast.selectQueueItem(queue, 1))
                val restartCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(0L, restartCmd.positionMs)
                withTimeout(5_000) { while (writes.none { it.first == "ep-b" && it.second.intent == "restart" }) delay(20) }

                mode.set("ask")
                progress.refreshMode()
                withTimeout(5_000) { progress.mode.first { it == "ask" } }
                assertTrue(cast.selectQueueItem(queue, 0))
                val prompt = withTimeout(5_000) { progress.prompt.first { it != null } }!!
                assertEquals(900_000L, prompt.remoteMs)
                progress.answer(false)
                val askRestartCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(0L, askRestartCmd.positionMs)
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun programmaticSeekAndCastRestoreDoNotPoisonResumeSeekMs() = RegressionFixture().use { fixture ->
        runBlocking {
            val remoteState = AtomicReference(
                EpisodeProgress("ep-resume", version = 5, sessionId = "other-device-session", deviceId = "tablet", sequence = 2, positionSeconds = 480, durationSeconds = 1800),
            )
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path.endsWith("/progress") -> {
                        if (request.method == "GET") json(fixture.gson.toJson(remoteState.get()))
                        else {
                            val update = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                            val cur = remoteState.get()
                            val next = EpisodeProgress("ep-resume", cur.version + 1, update.sessionId, update.deviceId, update.sequence, update.positionSeconds, update.durationSeconds)
                            remoteState.set(next)
                            json(fixture.gson.toJson(next))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            withContext(Dispatchers.Main) {
                val engine = ExoPlayer.Builder(fixture.context).build()
                val absolute = AbsolutePlayer(engine, PlaybackResolver(fixture.session, fixture.client, fixture.cache, fixture.downloads))
                var restoredEntry: String? = null
                var suppressedDuringDiscontinuity = false
                absolute.onProgrammaticRestore = { entryId -> restoredEntry = entryId }
                absolute.addListener(object : Player.Listener {
                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK && absolute.suppressUserSeek) {
                            suppressedDuringDiscontinuity = true
                        }
                    }
                })
                try {
                    val item = MediaItem.Builder()
                        .setMediaId("entry-ep")
                        .setUri("https://example.invalid/ep.mp3")
                        .setMediaMetadata(
                            MediaMetadata.Builder().setExtras(Bundle().apply {
                                putString("track_id", "podcast_ep_ep-resume")
                            }).build(),
                        ).build()
                    absolute.setMediaItem(item)
                    absolute.prepare()
                    absolute.seekProgrammatically(0, 240_000L, restoreEntryId = "entry-ep")
                    assertFalse(absolute.suppressUserSeek)
                    assertEquals("entry-ep", restoredEntry)
                    assertTrue(suppressedDuringDiscontinuity)
                } finally {
                    absolute.release()
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            // With resumeSeekMs kept null, active resume pulls server's 480s rather than stale 240s.
            val resumed = progress.prepare(
                id = "ep-resume",
                title = "Resume Ep",
                durationMs = 1_800_000L,
                requestedMs = null,
                fallbackMs = 240_000L,
                start = PodcastStart.RESUME,
            )
            assertEquals(PodcastPreparation.Play(480_000L), resumed)

            // Only an explicit user seek supplies requestedMs and overrides remote.
            val userSeek = progress.prepare(
                id = "ep-resume",
                title = "Resume Ep",
                durationMs = 1_800_000L,
                requestedMs = 120_000L,
                fallbackMs = 240_000L,
                start = PodcastStart.RESUME,
            )
            assertEquals(PodcastPreparation.Play(120_000L), userSeek)
        }
    }

    @Test
    fun failedOrCancelledEpisodeSwitchPreservesSessionAAndStartedWithoutSeekActivatesB() = RegressionFixture().use { fixture ->
        runBlocking {
            val statusB = AtomicInteger(403)
            val castError = AtomicReference<String?>(null)
            val mode = AtomicReference("auto")
            val bookmarks = ConcurrentHashMap(
                mapOf(
                    "ep-a" to EpisodeProgress("ep-a", version = 1, sessionId = "old-a", deviceId = "tablet", sequence = 1, positionSeconds = 100, durationSeconds = 1800),
                    "ep-b" to EpisodeProgress("ep-b", version = 1, sessionId = "old-b", deviceId = "tablet", sequence = 1, positionSeconds = 300, durationSeconds = 1800),
                ),
            )
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"${mode.get()}"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        val err = castError.get()
                        if (err != null && cmd.action in listOf("play_queue", "resume")) json("""{"detail":"$err"}""", 502)
                        else json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-b" && statusB.get() != 200) return@respond MockResponse().setResponseCode(statusB.get())
                            return@respond json(fixture.gson.toJson(bookmarks.getValue(id)))
                        }
                        val update = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to update
                        val current = bookmarks.getValue(id)
                        val next = EpisodeProgress(id, current.version + 1, update.sessionId, update.deviceId, update.sequence, update.positionSeconds, update.durationSeconds, update.event == "ended")
                        bookmarks[id] = next
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val epA = episodeTrack("ep-a", "A", 1_800_000L)
            val epB = episodeTrack("ep-b", "B", 1_800_000L)
            val queue = listOf(epA, epB)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            progress.setPromptHosted(true)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                cast.selectBridgeDevice(deviceA, queue, 0, 0L).join()
                withTimeout(5_000) { commands.receive() }
                val sessionA = checkNotNull(progress.sessionId("ep-a"))
                assertEquals(sessionA, cast.state.value.podcastSessionId)
                withTimeout(5_000) { while (writes.none { it.first == "ep-a" && it.second.event == "play" }) delay(20) }

                // 1. B GET returns 403 -> Session A stays completely intact.
                assertTrue(cast.selectQueueItem(queue, 1))
                withTimeout(5_000) { while (progress.message.value == null) delay(20) }
                assertEquals(sessionA, progress.sessionId("ep-a"))
                assertEquals(sessionA, cast.state.value.podcastSessionId)
                assertEquals(0, cast.state.value.activeQueue?.index)
                assertFalse(progress.owns("ep-b"))

                // 2. B ask prompt cancelled -> Session A stays intact.
                statusB.set(200)
                mode.set("ask")
                progress.refreshMode()
                withTimeout(5_000) { progress.mode.first { it == "ask" } }
                assertTrue(cast.selectQueueItem(queue, 1))
                withTimeout(5_000) { progress.prompt.first { it != null } }
                progress.answer(null)
                delay(150)
                assertEquals(sessionA, progress.sessionId("ep-a"))
                assertEquals(sessionA, cast.state.value.podcastSessionId)
                assertEquals(0, cast.state.value.activeQueue?.index)

                // 3. B play_queue fails (502) -> Session A stays intact & A pause/ended still report.
                mode.set("auto")
                progress.refreshMode()
                withTimeout(5_000) { progress.mode.first { it == "auto" } }
                castError.set("cast_command_failed")
                assertTrue(cast.selectQueueItem(queue, 1))
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.errorCode == "command_failed" } }
                assertEquals(sessionA, progress.sessionId("ep-a"))
                assertEquals(sessionA, cast.state.value.podcastSessionId)
                assertEquals(0, cast.state.value.activeQueue?.index)
                assertFalse(progress.owns("ep-b"))
                assertTrue(writes.none { it.first == "ep-b" })
                assertTrue(progress.finish("ep-a", 1_800_000L, 1_800_000L))
                assertTrue(bookmarks.getValue("ep-a").completed)

                // Re-activate A, then switch to B with dlna_initial_seek_failed -> speaker plays B so Session B activates.
                castError.set(null)
                assertTrue(cast.selectQueueItem(queue, 0))
                withTimeout(5_000) { commands.receive() }
                castError.set("dlna_initial_seek_failed")
                assertTrue(cast.selectQueueItem(queue, 1))
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                val sessionB = checkNotNull(progress.sessionId("ep-b"))
                assertEquals(sessionB, cast.state.value.podcastSessionId)
                assertEquals("dlna_initial_seek_failed", cast.state.value.errorCode)

                // Show the renderer's real position, but do not treat its restart as a rewind.
                fun report(ms: Long, state: String): CastUiState {
                    val playback = CastPlaybackState(node.id, deviceA.id, deviceA.targetId, state, epB.id, ms, 1_800_000L, queueIndex = 1)
                    cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to playback)))
                    return cast.state.value
                }
                val early = report(2_000L, "playing")
                val paused = report(12_000L, "paused")
                assertEquals(2_000L, early.activeState?.positionMs)
                assertEquals(300_000L, paused.recoveryState?.positionMs)
                cast.setPlaying(true, queue, 1, 12_000L)
                val retry = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", retry.action)
                assertEquals(300_000L, retry.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy } }
                val caughtUp = report(301_000L, "playing")
                val checkpoints = flowOf(early, paused, caughtUp).castPodcastCheckpoints().toList()
                assertEquals(listOf(301_000L), checkpoints.map { it.positionMs })
                assertEquals(progress.sessionId("ep-b"), checkpoints.single().sessionId)

                report(301_000L, "paused")
                // The isolated coordinator has no PlaybackService collecting its pause.
                // Wait for the current bookmark before exercising the resume command.
                progress.checkpoint("ep-b", 301_000L, 1_800_000L, "pause", force = true)
                withTimeout(5_000) { while (bookmarks.getValue("ep-b").positionSeconds != 301L) delay(20) }
                castError.set("dlna_initial_seek_timeout")
                cast.setPlaying(true, queue, 1, 301_000L)
                assertEquals("resume", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy } }
                assertEquals(301_000L, report(3_000L, "playing").recoveryState?.positionMs)
                cast.seek(0L)
                assertEquals("seek", withTimeout(5_000) { commands.receive() }.action)
                val rewound = withTimeout(5_000) { cast.state.first { !it.busy && it.explicitSeekMs == 0L } }
                assertNull(rewound.unreachedPodcastBookmarkMs)
                assertEquals(0L, rewound.recoveryState?.positionMs)
                assertEquals("seek", flowOf(rewound).castPodcastCheckpoints().toList().single().event)
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun conflictTakeoverUpdatesCastPodcastSessionIdSoSubsequentEndedSyncs() = RegressionFixture().use { fixture ->
        runBlocking {
            val serverState = AtomicReference(
                EpisodeProgress("ep-a", version = 1, sessionId = "old", deviceId = "tablet", sequence = 1, positionSeconds = 120, durationSeconds = 1800),
            )
            val puts = AtomicInteger()
            val writes = CopyOnWriteArrayList<PodcastProgressUpdate>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> json("""{"ok":true}""")
                    path.endsWith("/progress") -> {
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(serverState.get()))
                        val update = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += update
                        val count = puts.incrementAndGet()
                        if (count == 2) {
                            val hijacked = EpisodeProgress("ep-a", 9, "other-session", "other-device", 1, 200, 1800)
                            serverState.set(hijacked)
                            return@respond json("""{"detail":{"code":"podcast_progress_conflict","current":${fixture.gson.toJson(hijacked)}}}""", 409)
                        }
                        val next = EpisodeProgress("ep-a", serverState.get().version + 1, update.sessionId, update.deviceId, update.sequence, update.positionSeconds, update.durationSeconds, update.event == "ended")
                        serverState.set(next)
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val epA = episodeTrack("ep-a", "A", 1_800_000L)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                cast.selectBridgeDevice(deviceA, listOf(epA), 0, 0L).join()
                val oldSession = checkNotNull(cast.state.value.podcastSessionId)
                withTimeout(5_000) { while (puts.get() < 1) delay(20) }

                // Trigger 409 conflict while casting.
                progress.checkpoint("ep-a", 150_000L, 1_800_000L, "progress", force = true)
                withTimeout(5_000) { progress.conflict.first { it } }

                // User taps "Use local progress" -> new session ID must sync immediately to CastCoordinator.
                progress.useLocalProgress()
                withTimeout(5_000) { progress.conflict.first { !it } }
                val newSession = checkNotNull(progress.sessionId("ep-a"))
                assertNotEquals(oldSession, newSession)
                assertEquals(newSession, cast.state.value.podcastSessionId)

                // Subsequent cast state updates (including natural end) match newSession and sync completion.
                val playing = CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", epA.id, 1_600_000L, 1_800_000L, queueIndex = 0)
                val ended = playing.copy(state = "stopped", stopReason = "ended", positionMs = 1_800_000L, queueIndex = null)
                val emitted = flowOf(
                    cast.state.value.copy(activeState = playing),
                    cast.state.value.copy(activeState = ended),
                ).castPodcastCheckpoints().toList()
                assertEquals(listOf("progress", "ended"), emitted.map { it.event })
                assertTrue(emitted.all { it.sessionId == newSession })
                assertTrue(progress.finish("ep-a", 1_800_000L, 1_800_000L))
                assertTrue(serverState.get().completed)
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun unconfirmedCastDropNearTailEmitsForcedProgressInsteadOfStop() = RegressionFixture().use { fixture ->
        runBlocking {
            val ep = episodeTrack("ep-tail", "Tail", 1_800_000L)
            val playing = CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", ep.id, 1_750_000L, 1_800_000L, queueIndex = 0)
            val base = CastUiState(
                activeTarget = ActiveCastTarget.Bridge(deviceA),
                activeState = playing,
                activeQueue = CastQueue(listOf(ep), 0),
                podcastSessionId = "sid-tail",
            )
            val checkpoints = flowOf(
                base,
                base.copy(activeState = playing.copy(state = "stopped", positionMs = 1_750_000L, stopReason = null)),
                base.copy(activeState = playing.copy(positionMs = 1_755_000L)),
                base.copy(activeState = playing.copy(state = "error", positionMs = 1_755_000L, error = "stream_drop", stopReason = null)),
                base.copy(activeState = playing.copy(state = "paused", positionMs = 1_760_000L)),
                base.copy(activeState = playing.copy(state = "stopped", stopReason = "ended", positionMs = 1_800_000L, queueIndex = null)),
            ).castPodcastCheckpoints().toList()

            assertEquals(listOf("progress", "progress", "progress", "progress", "pause", "ended"), checkpoints.map { it.event })
            assertEquals(listOf(false, true, false, true, true, true), checkpoints.map { it.force })
            assertEquals(1_750_000L, checkpoints[1].positionMs)
            assertEquals(1_755_000L, checkpoints[3].positionMs)

            // Verify backend tail rule: forced "progress" at 1750/1800s does NOT mark completed.
            val serverState = AtomicReference(EpisodeProgress("ep-tail"))
            val writes = CopyOnWriteArrayList<PodcastProgressUpdate>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path.endsWith("/progress") -> {
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(serverState.get()))
                        val update = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += update
                        val finishedInTail = update.event in listOf("pause", "stop", "ended") && update.positionSeconds >= update.durationSeconds - 90
                        val next = EpisodeProgress("ep-tail", serverState.get().version + 1, update.sessionId, update.deviceId, update.sequence, update.positionSeconds, update.durationSeconds, finishedInTail)
                        serverState.set(next)
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val progress = PodcastProgress(fixture.context, fixture.repository)
            progress.prepare("ep-tail", "Tail", 1_800_000L)
            withTimeout(5_000) { while (writes.isEmpty()) delay(20) }
            val drop = checkpoints[1]
            progress.checkpoint("ep-tail", drop.positionMs, drop.durationMs, drop.event, force = drop.force)
            withTimeout(5_000) { while (writes.size < 2) delay(20) }
            assertEquals("progress", writes.last().event)
            assertEquals(1750L, writes.last().positionSeconds)
            assertFalse(serverState.get().completed)
        }
    }

    @Test
    fun mixedQueueMusicToPodcastAutoAndManualTransitionsResolveBookmarkAndBindOnAck() = RegressionFixture().use { fixture ->
        runBlocking {
            val music = Track("music-m", "Music M", listOf("Artist"), "Album", 180_000L)
            val music2 = music.copy(id = "music-m2", title = "Music M2")
            val podB = episodeTrack("ep-b", "Podcast B", 1_800_000L)
            val bookmarkB = EpisodeProgress("ep-b", version = 3, sessionId = "other-b", deviceId = "tablet", sequence = 1, positionSeconds = 420, durationSeconds = 1800)
            val writes = CopyOnWriteArrayList<PodcastProgressUpdate>()
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val holdPlayQueue = AtomicReference<CompletableDeferred<Unit>?>(null)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"restart"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "play_queue") holdPlayQueue.get()?.let { runBlocking { it.await() } }
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(bookmarkB))
                        val update = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += update
                        json(fixture.gson.toJson(EpisodeProgress("ep-b", 4, update.sessionId, update.deviceId, update.sequence, update.positionSeconds, update.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            withTimeout(5_000) { progress.mode.first { it == "restart" } }
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                // Start mixed queue [M, B] at M and confirm speaker started M.
                cast.selectBridgeDevice(deviceA, listOf(music, podB), 0, 0L, listOf("e-m", "e-b")).join()
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                assertNull(cast.state.value.podcastSessionId)
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", music.id, 5_000L, 180_000L, queueIndex = 0)),
                    ),
                )

                // Natural end of M triggers auto_advance -> preserves B's 420s bookmark (not restarted to 0!), binds B only on ACK.
                val gate = CompletableDeferred<Unit>()
                holdPlayQueue.set(gate)
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", music.id, 180_000L, 180_000L, stopReason = "ended")),
                    ),
                )
                val autoCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", autoCmd.action)
                assertEquals(1, autoCmd.startIndex)
                assertEquals(420_000L, autoCmd.positionMs)
                assertFalse(progress.owns("ep-b"))
                assertNull(cast.state.value.podcastSessionId)

                gate.complete(Unit)
                holdPlayQueue.set(null)
                withTimeout(5_000) { cast.state.first { !it.busy && it.podcastSessionId != null } }
                assertEquals(progress.sessionId("ep-b"), cast.state.value.podcastSessionId)
                withTimeout(5_000) { while (writes.isEmpty()) delay(20) }
                assertEquals(420L, writes.last().positionSeconds)
                assertEquals("resume", writes.last().intent)

                // Manual step(1) from M to B uses user_select (restart mode -> 0s) and binds B only on ACK.
                cast.selectQueueItem(listOf(music, podB), 0, 0L, listOf("e-m", "e-b"))
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                cast.step(1)
                val manualCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", manualCmd.action)
                assertEquals(1, manualCmd.startIndex)
                assertEquals(0L, manualCmd.positionMs)
                withTimeout(5_000) { while (writes.none { it.intent == "restart" }) delay(20) }

                // Pure Music -> Music keeps "next" unchanged and does not trigger play_queue on natural end.
                cast.selectQueueItem(listOf(music, music2), 0, 0L, listOf("e-m1", "e-m2"))
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.size == 2 } }
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", music.id, 5_000L, 180_000L, queueIndex = 0)),
                    ),
                )
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", music.id, 180_000L, 180_000L, stopReason = "ended")),
                    ),
                )
                assertNull(withTimeoutOrNull(200) { commands.receive() })
                cast.step(1)
                assertEquals("next", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy } }
                Unit
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun liveQueueDeletionSkipsDeletedBAndPlaysC() = RegressionFixture().use { fixture ->
        runBlocking {
            val epA = episodeTrack("ep-a", "A", 1_200_000L)
            val epB = episodeTrack("ep-b", "B", 1_200_000L)
            val epC = episodeTrack("ep-c", "C", 1_200_000L)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val liveQueue = AtomicReference(CastQueue(listOf(epA, epB, epC), 0, listOf("id-a", "id-b", "id-c")))
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, if (id == "ep-c") 150 else 0, 1200)))
                        } else {
                            val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                            json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(
                context = fixture.context,
                repository = fixture.repository,
                scope = this,
                podcastProgress = progress,
                liveQueueProvider = { liveQueue.get() },
            ) {}
            try {
                val initial = liveQueue.get()
                cast.selectBridgeDevice(deviceA, initial.tracks, 0, 0L, initial.entryIds).join()
                val firstCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(listOf(epA.id, epB.id, epC.id), firstCmd.trackIds)

                // User deletes B while casting A.
                liveQueue.set(CastQueue(listOf(epA, epC), 0, listOf("id-a", "id-c")))

                // Automatic advance must jump directly to C (skipping deleted B).
                cast.step(1, automatic = true)
                val autoCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(listOf(epA.id, epC.id), autoCmd.trackIds)
                assertEquals(1, autoCmd.startIndex)
                assertEquals(150_000L, autoCmd.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }

                // Reset back to A and verify manual step(1) also goes straight to C.
                assertTrue(cast.selectQueueItem(listOf(epA, epC), 0, 0L, listOf("id-a", "id-c")))
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                cast.step(1)
                val manualCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(listOf(epA.id, epC.id), manualCmd.trackIds)
                assertEquals(1, manualCmd.startIndex)
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun podcastQueueControllerInPlaceSyncKeepsCurrentItemWithoutRestart() = RegressionFixture().use { fixture ->
        runBlocking {
            val show = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed")
            val epA = PodcastEpisode("ep-a", show.id, "ga", "Ep A", audioUrl = "https://example.invalid/a.mp3", durationSeconds = 1200)
            val epB = PodcastEpisode("ep-b", show.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-a" to epA, "ep-b" to epB, "ep-c" to epC)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-a", "manual"), PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                ),
            )
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show.id}" -> json(fixture.gson.toJson(PodcastDetail(show, listOf(epA, epB, epC))))
                    path.startsWith("/api/v1/podcasts/episodes/") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            withContext(Dispatchers.Main) {
                val player = ExoPlayer.Builder(fixture.context).build()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                var startPlaybackCalls = 0
                var initialEntryId = ""
                val controller = PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = scope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, index, _, _, items ->
                        startPlaybackCalls++
                        initialEntryId = items[index].mediaId
                        player.setMediaItems(items, index, 0L)
                        player.prepare()
                    },
                    requireOwner = {},
                    positions = { emptyMap() },
                )
                try {
                    controller.playFromQueue("ep-a").join()
                    assertEquals(1, startPlaybackCalls)
                    assertEquals(3, player.mediaItemCount)

                    controller.removeQueued("ep-b").join()
                    // In-place sync must NOT invoke full startPlayback replacement and must keep A's exact mediaId.
                    assertEquals(1, startPlaybackCalls)
                    assertEquals(2, player.mediaItemCount)
                    assertEquals(0, player.currentMediaItemIndex)
                    assertEquals(initialEntryId, player.currentMediaItem?.mediaId)
                    assertEquals(
                        listOf("podcast_ep_ep-a", "podcast_ep_ep-c"),
                        (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id") },
                    )
                } finally {
                    scope.cancel()
                    player.release()
                }
            }
        }
    }

    @Test
    fun delayedMusicWindowContinuesOnceFromTheLastEntrySentToTheSpeaker() = RegressionFixture().use { fixture ->
        runBlocking {
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val tracks = List(5) { Track("t-$it", "Track $it", listOf("Artist"), null, 180_000L) }
            val ids = List(5) { "entry-$it" }
            var live = CastQueue(tracks.take(3), 2, ids.take(3))
            val cast = CastCoordinator(fixture.context, fixture.repository, this, liveQueueProvider = { live }) {}
            try {
                cast.selectBridgeDevice(deviceA, live.tracks, live.index, 0L, live.entryIds).join()
                assertEquals(2, withTimeout(5000) { commands.receive() }.startIndex)
                val playing = CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", "t-2", 5_000L, 180_000L, queueIndex = 2)
                fun report(state: CastPlaybackState) = cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to state)))
                report(playing)
                report(playing.copy(state = "stopped", stopReason = "ended"))
                assertTrue(commands.tryReceive().isFailure)
                live = CastQueue(tracks.drop(2), 0, ids.drop(2))
                repeat(2) { cast.maybeAdvanceMixedMusicEnd() }
                val next = withTimeout(5000) { commands.receive() }
                assertEquals("play_queue", next.action)
                assertEquals("t-3", next.trackIds?.get(next.startIndex!!))
                withTimeout(5000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                assertTrue(commands.tryReceive().isFailure)
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun fullQueueCrosses100ItemCommandWindowBoundary() = RegressionFixture().use { fixture ->
        runBlocking {
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val tracks = (0 until 120).map { i -> Track("t-$i", "Track $i", listOf("Artist"), null, 180_000L) }
            val entries = (0 until 120).map { i -> "entry-$i" }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.selectBridgeDevice(deviceA, tracks, 0, 0L, entries).join()
                val initCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(100, initCmd.trackIds?.size)
                assertEquals("t-0", initCmd.trackIds?.first())
                assertEquals("t-99", initCmd.trackIds?.last())
                assertEquals(0, initCmd.startIndex)
                assertEquals(120, cast.state.value.activeQueue?.tracks?.size)

                // Confirm initial t-0 playback, then speaker reports playing index 99 (last item of initial 100-track window).
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", "t-0", 1_000L, 180_000L, queueIndex = 0)),
                    ),
                )
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", "t-99", 5_000L, 180_000L, queueIndex = 99)),
                    ),
                )
                assertEquals(99, cast.state.value.activeQueue?.index)

                // Crossing 99 -> 100 shifts the 100-track Bridge command window cleanly while retaining all 120 tracks.
                cast.step(1)
                val forwardCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", forwardCmd.action)
                assertEquals(100, forwardCmd.trackIds?.size)
                assertEquals("t-100", forwardCmd.trackIds?.get(forwardCmd.startIndex!!))
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 100 } }
                assertEquals(120, cast.state.value.activeQueue?.tracks?.size)

                // Stepping back 100 -> 99 works cleanly inside shifted window.
                cast.step(-1)
                assertEquals("previous", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 99 } }

                // Jump to index 119 -> window [20..119], then step back into index 19 -> shifts window back to [0..99].
                assertTrue(cast.selectQueueItem(tracks, 119, 0L, entries))
                val tailCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("t-20", tailCmd.trackIds?.first())
                assertEquals(99, tailCmd.startIndex)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 119 } }

                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", "t-119", 1_000L, 180_000L, queueIndex = 99)),
                    ),
                )
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", "t-20", 5_000L, 180_000L, queueIndex = 0)),
                    ),
                )
                assertEquals(20, cast.state.value.activeQueue?.index)
                cast.step(-1)
                val crossBackCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", crossBackCmd.action)
                assertEquals("t-19", crossBackCmd.trackIds?.get(crossBackCmd.startIndex!!))
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun autoAdvanceSkipsRemotelyCompletedEpisodeBAndStartsC() = RegressionFixture().use { fixture ->
        runBlocking {
            val epA = episodeTrack("ep-a", "A", 1_200_000L)
            val epB = episodeTrack("ep-b", "B", 1_200_000L)
            val epC = episodeTrack("ep-c", "C", 1_200_000L)
            val reads = CopyOnWriteArrayList<String>()
            val writes = CopyOnWriteArrayList<String>()
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            reads += id
                            val progress = when (id) {
                                "ep-b" -> EpisodeProgress("ep-b", 5, "other", "tablet", 2, 1200, 1200, completed = true)
                                "ep-c" -> EpisodeProgress("ep-c", 2, "other", "tablet", 1, 240, 1200, completed = false)
                                else -> EpisodeProgress("ep-a", 1, "other", "tablet", 1, 0, 1200, completed = false)
                            }
                            json(fixture.gson.toJson(progress))
                        } else {
                            writes += id
                            val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                            json(fixture.gson.toJson(EpisodeProgress(id, 6, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                cast.selectBridgeDevice(deviceA, listOf(epA, epB, epC), 0, 0L, listOf("id-a", "id-b", "id-c")).join()
                withTimeout(5_000) { commands.receive() }

                cast.step(1, automatic = true)
                val cmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", cmd.action)
                assertEquals(2, cmd.startIndex)
                assertEquals(240_000L, cmd.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 2 } }
                assertTrue("ep-b" in reads)
                assertFalse("Skipping completed B must not write progress for B", "ep-b" in writes)
                assertEquals(progress.sessionId("ep-c"), cast.state.value.podcastSessionId)
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun pausedSeekToZeroSavesImmediatelyAndFailedSeekClearsPausedSeekMs() = RegressionFixture().use { fixture ->
        runBlocking {
            val epA = episodeTrack("ep-a", "A", 1_800_000L)
            val seekStatus = AtomicInteger(502)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<PodcastProgressUpdate>()
            val serverProgress = AtomicReference(
                EpisodeProgress("ep-a", version = 2, sessionId = "other", deviceId = "tablet", sequence = 1, positionSeconds = 45, durationSeconds = 1800),
            )
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "seek" && seekStatus.get() != 200) {
                            json("""{"detail":"seek_failed"}""", seekStatus.get())
                        } else {
                            json("""{"ok":true}""")
                        }
                    }
                    path.endsWith("/progress") -> {
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(serverProgress.get()))
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += u
                        val next = EpisodeProgress("ep-a", serverProgress.get().version + 1, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)
                        serverProgress.set(next)
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            val emittedCheckpoints = CopyOnWriteArrayList<CastPodcastCheckpoint>()
            val checkpointCollector = launch {
                cast.state.castPodcastCheckpoints().collect { emittedCheckpoints += it }
            }
            try {
                cast.selectBridgeDevice(deviceA, listOf(epA), 0, 0L).join()
                withTimeout(5_000) { commands.receive() }
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", epA.id, 45_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "paused", epA.id, 45_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                withTimeout(5_000) { while (emittedCheckpoints.none { it.event == "pause" && it.positionMs == 45_000L }) delay(20) }

                // 1. Failed seek to 20s must NOT save 20s and must clear pausedSeekMs so resume uses 45s.
                cast.seek(20_000L)
                assertEquals("seek", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.errorCode == "command_failed" } }
                assertEquals(45_000L, cast.state.value.activeState?.positionMs)
                assertEquals(45_000L, cast.state.value.recoveryState?.positionMs)
                assertNull(cast.state.value.explicitSeekMs)
                assertTrue(writes.none { it.event == "seek" })

                cast.setPlaying(true, listOf(epA), 0, 0L)
                assertEquals("resume", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy } }

                // Re-pause at 45s, then succeed seek(0L).
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", epA.id, 45_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "paused", epA.id, 45_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                seekStatus.set(200)
                cast.seek(0L)
                val zeroCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("seek", zeroCmd.action)
                assertEquals(0L, zeroCmd.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy && it.explicitSeekMs == 0L } }
                assertEquals(0L, cast.state.value.activeState?.positionMs)
                assertEquals(0L, cast.state.value.recoveryState?.positionMs)
                withTimeout(5_000) { while (writes.none { it.event == "seek" && it.positionSeconds == 0L }) delay(20) }
                withTimeout(5_000) { while (emittedCheckpoints.none { it.event == "seek" && it.positionMs == 0L }) delay(20) }

                // Exiting cast after speaker reports stopped at 0 retains 0L (never stale 45s).
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", epA.id, 0L, 1_800_000L, queueIndex = null)),
                    ),
                )
                withTimeout(5_000) {
                    while (emittedCheckpoints.lastOrNull()?.let { it.event == "progress" && it.positionMs == 0L } != true) {
                        delay(20)
                    }
                }
                var restoredPosition: Long? = null
                cast.selectLocal { _, pos -> restoredPosition = pos }.join()
                assertEquals(0L, restoredPosition)
                assertEquals(0L, serverProgress.get().positionSeconds)
                assertEquals("progress", emittedCheckpoints.last().event)
                assertEquals(0L, emittedCheckpoints.last().positionMs)

                // Unrequested initial 0L (explicitSeekMs == null) is still filtered.
                val unrequested = flowOf(
                    CastUiState(
                        activeTarget = ActiveCastTarget.Bridge(deviceA),
                        activeState = CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "paused", epA.id, 0L, 1_800_000L, queueIndex = 0),
                        activeQueue = CastQueue(listOf(epA), 0),
                        podcastSessionId = "sid",
                        explicitSeekMs = null,
                    ),
                ).castPodcastCheckpoints().toList()
                assertTrue(unrequested.isEmpty())
            } finally {
                checkpointCollector.cancel()
                cast.close()
            }
        }
    }

    @Test
    fun castSleepTimerDistinguishesManualAndAutomaticTransitions() = RegressionFixture().use { fixture ->
        runBlocking {
            val m1 = Track("m1", "M1", listOf("Artist"), null, 180_000L)
            val m2 = Track("m2", "M2", listOf("Artist"), null, 180_000L)
            val m3 = Track("m3", "M3", listOf("Artist"), null, 180_000L)
            val podB = episodeTrack("ep-b", "Pod B", 1_800_000L)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val sleep = SleepTimer()
            val cast = CastCoordinator(
                context = fixture.context,
                repository = fixture.repository,
                scope = this,
                onShouldStopAfterTrack = { endedEntryId ->
                    val stop = sleep.state.value.entryId != null && sleep.state.value.entryId == endedEntryId
                    if (stop) sleep.cancel()
                    stop
                },
            ) {}
            try {
                cast.selectBridgeDevice(deviceA, listOf(m1, m2, m3), 0, 0L, listOf("e1", "e2", "e3")).join()
                withTimeout(5_000) { commands.receive() }
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", m1.id, 10_000L, 180_000L, queueIndex = 0))),
                )

                // 1. Manual step M1 -> M2 marks lastTransitionAutomatic = false and must NOT pause for sleep timer.
                sleep.endOfTrack("e1")
                cast.step(1)
                assertEquals("next", withTimeout(5_000) { commands.receive() }.action)
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", m2.id, 0L, 180_000L, queueIndex = 1))),
                )
                assertFalse(cast.state.value.lastTransitionAutomatic)
                var pauseCalls = 0
                handleCastSleepTransition(sleep, "e1", "e2", cast.state.value.lastTransitionAutomatic) { pauseCalls++ }
                assertEquals(0, pauseCalls)
                assertNull(sleep.state.value.entryId)

                // 2. Natural auto-advance M2 -> M3 marks lastTransitionAutomatic = true and DOES pause for sleep timer.
                sleep.endOfTrack("e2")
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", m3.id, 0L, 180_000L, queueIndex = 2))),
                )
                assertTrue(cast.state.value.lastTransitionAutomatic)
                handleCastSleepTransition(sleep, "e2", "e3", cast.state.value.lastTransitionAutomatic) { pauseCalls++ }
                assertEquals(1, pauseCalls)
                assertNull(sleep.state.value.entryId)

                // 3. Mixed Music -> Podcast boundary honors sleep timer "end of track" and stops before Podcast B.
                cast.selectQueueItem(listOf(m1, podB), 0, 0L, listOf("em", "eb"))
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", m1.id, 10_000L, 180_000L, queueIndex = 0))),
                )
                sleep.endOfTrack("em")
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", m1.id, 180_000L, 180_000L, stopReason = "ended"))),
                )
                assertNull(withTimeoutOrNull(200) { commands.receive() })
                assertNull(sleep.state.value.entryId)
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun staleTakeoverGetAfterSwitchingToEpisodeBDoesNotOverwriteSessionB() = RegressionFixture().use { fixture ->
        runBlocking {
            val bookmarks = ConcurrentHashMap(
                mapOf(
                    "ep-a" to EpisodeProgress("ep-a", version = 1, sessionId = "old-a", deviceId = "tablet", sequence = 1, positionSeconds = 120, durationSeconds = 1800),
                    "ep-b" to EpisodeProgress("ep-b", version = 1, sessionId = "old-b", deviceId = "tablet", sequence = 1, positionSeconds = 240, durationSeconds = 1800),
                ),
            )
            val putsA = AtomicInteger()
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            val gateGetA = AtomicReference<CompletableDeferred<Unit>?>(null)
            val enteredGetA = AtomicReference<CompletableDeferred<Unit>?>(null)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> json("""{"ok":true}""")
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-a") {
                                enteredGetA.get()?.complete(Unit)
                                gateGetA.get()?.let { runBlocking { it.await() } }
                            }
                            return@respond json(fixture.gson.toJson(bookmarks.getValue(id)))
                        }
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to u
                        if (id == "ep-a" && putsA.incrementAndGet() == 2) {
                            val hijacked = EpisodeProgress("ep-a", 9, "other-session", "other-device", 1, 200, 1800)
                            bookmarks["ep-a"] = hijacked
                            return@respond json("""{"detail":{"code":"podcast_progress_conflict","current":${fixture.gson.toJson(hijacked)}}}""", 409)
                        }
                        val cur = bookmarks.getValue(id)
                        val next = EpisodeProgress(id, cur.version + 1, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds, u.event == "ended")
                        bookmarks[id] = next
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val epA = episodeTrack("ep-a", "A", 1_800_000L)
            val epB = episodeTrack("ep-b", "B", 1_800_000L)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                cast.selectBridgeDevice(deviceA, listOf(epA, epB), 0, 0L, listOf("id-a", "id-b")).join()
                withTimeout(5_000) { while (putsA.get() < 1) delay(20) }

                progress.checkpoint("ep-a", 150_000L, 1_800_000L, "progress", force = true)
                withTimeout(5_000) { progress.conflict.first { it } }

                // Hold GET A during useLocalProgress(), switch to B and let B claim active session, then release GET A.
                val getAStarted = CompletableDeferred<Unit>()
                val getAGate = CompletableDeferred<Unit>()
                enteredGetA.set(getAStarted)
                gateGetA.set(getAGate)
                progress.useLocalProgress()
                withTimeout(5_000) { getAStarted.await() }

                assertTrue(cast.selectQueueItem(listOf(epA, epB), 1, 0L, listOf("id-a", "id-b")))
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                val sessionB = checkNotNull(progress.sessionId("ep-b"))
                assertEquals(sessionB, cast.state.value.podcastSessionId)

                val writesBeforeRelease = writes.count { it.first == "ep-a" }
                getAGate.complete(Unit)
                delay(200)

                assertEquals(sessionB, progress.sessionId("ep-b"))
                assertFalse(progress.owns("ep-a"))
                assertEquals(sessionB, cast.state.value.podcastSessionId)
                assertFalse(progress.conflict.value)
                assertEquals(writesBeforeRelease, writes.count { it.first == "ep-a" })

                // B's subsequent progress and finish still succeed without being dropped.
                assertTrue(progress.finish("ep-b", 1_800_000L, 1_800_000L))
                assertTrue(bookmarks.getValue("ep-b").completed)
            } finally {
                gateGetA.get()?.complete(Unit)
                cast.close()
            }
        }
    }

    @Test
    fun deletingTrailingPodcastInMixedQueueDoesNotDegradeToBareNext() = RegressionFixture().use { fixture ->
        runBlocking {
            val musicM = Track("music-m", "Music M", listOf("Artist"), "Album", 180_000L)
            val musicM2 = musicM.copy(id = "music-m2", title = "Music M2")
            val podA = episodeTrack("ep-a", "Podcast A", 1_800_000L)
            val podB = episodeTrack("ep-b", "Podcast B", 1_800_000L)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val liveQueue = AtomicReference(CastQueue(listOf(musicM, podB), 0, listOf("em", "eb")))
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(
                context = fixture.context,
                repository = fixture.repository,
                scope = this,
                podcastProgress = progress,
                liveQueueProvider = { liveQueue.get() },
            ) {}
            try {
                // [Music M, Podcast B] playing M -> delete B -> step(1) must not emit bare "next".
                cast.selectBridgeDevice(deviceA, listOf(musicM, podB), 0, 0L, listOf("em", "eb")).join()
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                liveQueue.set(CastQueue(listOf(musicM), 0, listOf("em")))
                cast.step(1)
                assertNull(withTimeoutOrNull(300) { commands.receive() })

                // [Podcast A, Music M] playing M -> delete A -> step(-1) must not emit bare "previous".
                liveQueue.set(CastQueue(listOf(podA, musicM), 1, listOf("ea", "em")))
                assertTrue(cast.selectQueueItem(listOf(podA, musicM), 1, 0L, listOf("ea", "em")))
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.size == 2 } }
                liveQueue.set(CastQueue(listOf(musicM), 0, listOf("em")))
                cast.step(-1)
                assertNull(withTimeoutOrNull(300) { commands.receive() })

                // [Music M, Music M2] playing M -> delete M2 -> step(1) must not emit bare "next".
                liveQueue.set(CastQueue(listOf(musicM, musicM2), 0, listOf("em1", "em2")))
                assertTrue(cast.selectQueueItem(listOf(musicM, musicM2), 0, 0L, listOf("em1", "em2")))
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.size == 2 } }
                liveQueue.set(CastQueue(listOf(musicM), 0, listOf("em1")))
                cast.step(1)
                assertNull(withTimeoutOrNull(300) { commands.receive() })
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun inFlightAutoAdvanceRevalidatesLiveQueueAndContextSwitchesOnlyOnAck() = RegressionFixture().use { fixture ->
        runBlocking {
            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val show2 = PodcastSummary("show-2", "Show 2", feedUrl = "https://example.invalid/feed2")
            val epA = PodcastEpisode("ep-a", show1.id, "ga", "Ep A", audioUrl = "https://example.invalid/a.mp3", durationSeconds = 1200)
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show1.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val epShow = PodcastEpisode("ep-show", show2.id, "gs", "Ep Show", audioUrl = "https://example.invalid/s.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-a" to epA, "ep-b" to epB, "ep-c" to epC, "ep-show" to epShow)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-a", "manual"), PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                ),
            )
            val mode = AtomicReference("auto")
            val statusShow = AtomicInteger(403)
            val gateGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val enteredGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<String>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"${mode.get()}"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epA, epB, epC))))
                    path == "/api/v1/podcasts/${show2.id}" -> json(fixture.gson.toJson(PodcastDetail(show2, listOf(epShow))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-show" && statusShow.get() != 200) return@respond MockResponse().setResponseCode(statusShow.get())
                            if (id == "ep-b") {
                                enteredGetB.get()?.complete(Unit)
                                gateGetB.get()?.let { runBlocking { it.await() } }
                            }
                            val pos = when (id) {
                                "ep-c" -> 150L
                                "ep-show" -> 120L
                                else -> 0L
                            }
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, pos, 1200)))
                        }
                        writes += id
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            // Part 1: In-flight auto-advance re-validates liveQueue before play_queue dispatch and skips deleted B.
            val progress = PodcastProgress(fixture.context, fixture.repository).apply { setPromptHosted(true) }
            val liveQueue = AtomicReference(
                CastQueue(listOf(epA.toTrack(show1), epB.toTrack(show1), epC.toTrack(show1)), 0, listOf("id-a", "id-b", "id-c")),
            )
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress, liveQueueProvider = { liveQueue.get() }) {}
            try {
                cast.selectBridgeDevice(deviceA, liveQueue.get().tracks, 0, 0L, liveQueue.get().entryIds).join()
                withTimeout(5_000) { commands.receive() }

                val getBStarted = CompletableDeferred<Unit>()
                val getBGate = CompletableDeferred<Unit>()
                enteredGetB.set(getBStarted)
                gateGetB.set(getBGate)
                cast.step(1, automatic = true)
                withTimeout(5_000) { getBStarted.await() }

                // Delete B while GET B is in-flight; even without explicit revision bump, B must not be dispatched.
                liveQueue.set(CastQueue(listOf(epA.toTrack(show1), epC.toTrack(show1)), 0, listOf("id-a", "id-c")))
                getBGate.complete(Unit)

                val nextCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-c"), nextCmd.trackIds)
                assertEquals(1, nextCmd.startIndex)
                assertEquals(150_000L, nextCmd.positionMs)
                assertFalse("ep-b" in writes)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }

                // When only A and B existed and B is deleted mid-GET, auto-advance stops cleanly without "completed" notice.
                progress.clearMessage()
                liveQueue.set(CastQueue(listOf(epA.toTrack(show1), epB.toTrack(show1)), 0, listOf("id-a", "id-b")))
                assertTrue(cast.selectQueueItem(liveQueue.get().tracks, 0, 0L, liveQueue.get().entryIds))
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                val getB2Started = CompletableDeferred<Unit>()
                val getB2Gate = CompletableDeferred<Unit>()
                enteredGetB.set(getB2Started)
                gateGetB.set(getB2Gate)
                cast.step(1, automatic = true)
                withTimeout(5_000) { getB2Started.await() }
                liveQueue.set(CastQueue(listOf(epA.toTrack(show1)), 0, listOf("id-a")))
                getB2Gate.complete(Unit)
                assertNull(withTimeoutOrNull(300) { commands.receive() })
                assertNull(progress.message.value)
                enteredGetB.set(null)
                gateGetB.set(null)
            } finally {
                gateGetB.get()?.complete(Unit)
                cast.close()
            }

            // Part 2: PodcastQueueController keeps QUEUE context until ACK succeeds (surviving 403 and cancelled ask prompt).
            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            val mainCast = CastCoordinator(fixture.context, fixture.repository, controllerScope, progress) {}
            val queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    startPlaybackWithContext = { tracks, index, pos, _, items, _, onCommitted ->
                        mainCast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                            },
                        )
                    },
                    onQueueMutated = { mainCast.onQueueEdited() },
                )
            }
            try {
                withTimeout(5_000) { mainCast.selectBridgeDevice(deviceA, emptyList(), 0, 0L).join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playFromQueue("ep-a") }.join() }
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) {
                    while (withContext(Dispatchers.Main) { player.mediaItemCount } != 3) delay(20)
                }
                withTimeout(5_000) { mainCast.state.first { !it.busy } }
                val sessionA = checkNotNull(progress.sessionId("ep-a"))
                withTimeout(5_000) { progress.positions.first { it["ep-a"]?.sessionId == sessionA } }
                withContext(Dispatchers.Main) { progress.clearMessage() }
                assertTrue(withContext(Dispatchers.Main) { queueController.followsQueue() })

                // Failed show play (403) must keep QUEUE context intact.
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }.join() }
                withTimeout(5_000) { progress.message.first { it != null } }
                withTimeout(5_000) { mainCast.state.first { !it.busy } }
                assertTrue(withContext(Dispatchers.Main) { queueController.followsQueue() })

                // Cancelled ask prompt must also keep QUEUE context intact.
                statusShow.set(200)
                mode.set("ask")
                progress.refreshMode()
                withTimeout(5_000) { progress.mode.first { it == "ask" } }
                val askJob = withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }
                withTimeout(5_000) { progress.prompt.first { it != null } }
                progress.answer(null)
                withTimeout(5_000) { askJob.join() }
                withTimeout(5_000) { while (progress.prompt.value != null) delay(20) }
                withTimeout(5_000) { mainCast.state.first { !it.busy } }
                assertTrue(withContext(Dispatchers.Main) { queueController.followsQueue() })

                // Queue edit still syncs the old QUEUE playback line and bumps cast.queueEditRevision without bumping queueRevision.
                val revisionBeforeEdit = mainCast.queueRevision
                val editRevisionBefore = mainCast.queueEditRevision
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                assertTrue(mainCast.queueEditRevision > editRevisionBefore)
                assertEquals(revisionBeforeEdit, mainCast.queueRevision)
                val (countAfterRemove, idsAfterRemove) = withContext(Dispatchers.Main) {
                    player.mediaItemCount to (0 until player.mediaItemCount).map {
                        player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id")
                    }
                }
                assertEquals(2, countAfterRemove)
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-c"), idsAfterRemove)

                // Only after ACK succeeds does context switch to SHOW.
                mode.set("auto")
                progress.refreshMode()
                withTimeout(5_000) { progress.mode.first { it == "auto" } }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }.join() }
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) {
                    while (withContext(Dispatchers.Main) { queueController.followsQueue() }) delay(20)
                }
                withTimeout(5_000) { mainCast.state.first { !it.busy } }
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
            } finally {
                withContext(Dispatchers.Main) {
                    mainCast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    @Test
    fun backgroundFlushSuccessPreservesPlaybackProblemWhileClearingSyncProblem() = RegressionFixture().use { fixture ->
        runBlocking {
            val serverVersion = AtomicInteger(1)
            val putEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val putGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/episodes/ep-a/progress" -> {
                        if (request.method == "GET") {
                            return@respond json(fixture.gson.toJson(EpisodeProgress("ep-a", 1, "other", "tablet", 1, 0L, 1200)))
                        }
                        putEntered.get()?.complete(Unit)
                        putGate.get()?.let { runBlocking { it.await() } }
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        json(
                            fixture.gson.toJson(
                                EpisodeProgress(
                                    "ep-a",
                                    serverVersion.incrementAndGet().toLong(),
                                    u.sessionId,
                                    u.deviceId,
                                    u.sequence,
                                    u.positionSeconds,
                                    u.durationSeconds,
                                ),
                            ),
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val localeManager = checkNotNull(fixture.context.getSystemService(android.app.LocaleManager::class.java))
            val previousLocales = localeManager.applicationLocales
            val epA = episodeTrack("ep-a", "Ep A", 1_200_000L)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                val firstPutEntered = CompletableDeferred<Unit>()
                val firstPutGate = CompletableDeferred<Unit>()
                putEntered.set(firstPutEntered)
                putGate.set(firstPutGate)

                cast.selectBridgeDevice(deviceA, listOf(epA), 0, 0L).join()
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                val sessionA = checkNotNull(progress.sessionId("ep-a"))
                withTimeout(5_000) { firstPutEntered.await() }

                withContext(Dispatchers.Main) { progress.playbackProblem() }
                assertEquals(AppLanguage.string(R.string.pod_prog_load_failed_retry), progress.message.value)

                putEntered.set(null)
                putGate.set(null)
                firstPutGate.complete(Unit)

                withTimeout(5_000) { progress.positions.first { it["ep-a"]?.sessionId == sessionA } }
                withContext(Dispatchers.Main) {}
                assertEquals(AppLanguage.string(R.string.pod_prog_load_failed_retry), progress.message.value)

                val secondPutEntered = CompletableDeferred<Unit>()
                val secondPutGate = CompletableDeferred<Unit>()
                putEntered.set(secondPutEntered)
                putGate.set(secondPutGate)

                progress.checkpoint("ep-a", 15_000L, 1_200_000L, "pause", force = true)
                withTimeout(5_000) { secondPutEntered.await() }

                withContext(Dispatchers.Main) { progress.completed() }
                assertEquals(AppLanguage.string(R.string.podcast_already_completed), progress.message.value)

                putEntered.set(null)
                putGate.set(null)
                secondPutGate.complete(Unit)

                withTimeout(5_000) { progress.positions.first { it["ep-a"]?.positionSeconds == 15L } }
                withContext(Dispatchers.Main) {}
                assertEquals(AppLanguage.string(R.string.podcast_already_completed), progress.message.value)

                localeManager.applicationLocales = android.os.LocaleList.forLanguageTags("zh")
                withContext(Dispatchers.Main) { progress.syncProblem() }
                val zhSyncMessage = AppLanguage.string(R.string.pod_prog_sync_failed_check_network)
                assertEquals(zhSyncMessage, progress.message.value)
                assertEquals(zhSyncMessage, progress.pageNotice.value?.message)

                withContext(Dispatchers.Main) { progress.clearPageNotice() }
                localeManager.applicationLocales = android.os.LocaleList.forLanguageTags("en")
                val enSyncMessage = AppLanguage.string(R.string.pod_prog_sync_failed_check_network)
                assertNotEquals(zhSyncMessage, enSyncMessage)
                assertEquals(zhSyncMessage, progress.message.value)
                assertNull(progress.pageNotice.value)

                progress.checkpoint("ep-a", 30_000L, 1_200_000L, "pause", force = true)
                withTimeout(5_000) { progress.positions.first { it["ep-a"]?.positionSeconds == 30L } }
                withContext(Dispatchers.Main) {}
                withTimeout(5_000) { progress.message.first { it == null } }
                withTimeout(5_000) { progress.pageNotice.first { it == null } }
                assertNull(progress.message.value)
                assertNull(progress.pageNotice.value)
            } finally {
                localeManager.applicationLocales = previousLocales
                putGate.get()?.complete(Unit)
                cast.close()
            }
        }
    }

    @Test
    fun explicitPausedSeekToZeroSurvivesSpeakerHandoffWithoutRevertingToStaleMetadata() = RegressionFixture().use { fixture ->
        runBlocking {
            val epA = PodcastEpisode(
                "ep-a",
                "show",
                "ga",
                "A",
                audioUrl = "https://example.invalid/a.mp3",
                durationSeconds = 1800,
                positionSeconds = 45,
            ).toTrack(PodcastSummary("show", "Show", feedUrl = "https://example.invalid/feed"))
            assertEquals(45_000L, epA.podcast?.resumePositionMs)

            val serverProgress = AtomicReference(
                EpisodeProgress("ep-a", version = 2, sessionId = "other", deviceId = "tablet", sequence = 1, positionSeconds = 45, durationSeconds = 1800),
            )
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<PodcastProgressUpdate>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA, deviceB))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(serverProgress.get()))
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += u
                        val next = EpisodeProgress("ep-a", serverProgress.get().version + 1, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)
                        serverProgress.set(next)
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                cast.selectBridgeDevice(deviceA, listOf(epA), 0, 0L, listOf("id-a")).join()
                assertEquals(45_000L, withTimeout(5_000) { commands.receive() }.positionMs)
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA, deviceB),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", epA.id, 45_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                assertEquals("playing", cast.state.value.activeState?.state)
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA, deviceB),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "paused", epA.id, 45_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                assertEquals("paused", cast.state.value.activeState?.state)

                // Seek explicitly to 0s while paused and let the server accept 0s.
                cast.seek(0L)
                assertEquals("seek", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.explicitSeekMs == 0L } }
                withTimeout(5_000) { while (serverProgress.get().positionSeconds != 0L) delay(20) }

                // Hand off to Speaker B: must start at 0s and never revert to stale 45s metadata.
                cast.selectBridgeDevice(deviceB, listOf(epA), 0, 0L, listOf("id-a")).join()
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                val switchCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", switchCmd.action)
                assertEquals(deviceB.id, switchCmd.deviceId)
                assertEquals(0L, switchCmd.positionMs)

                // Also when speaker reports stopped @ 0L after seek(0L) before switching back to Speaker A, stay at 0L.
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA, deviceB),
                        mapOf(deviceB.targetId to CastPlaybackState(node.id, deviceB.id, deviceB.targetId, "playing", epA.id, 45_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                assertEquals("playing", cast.state.value.activeState?.state)
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA, deviceB),
                        mapOf(deviceB.targetId to CastPlaybackState(node.id, deviceB.id, deviceB.targetId, "paused", epA.id, 45_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                assertEquals("paused", cast.state.value.activeState?.state)
                cast.seek(0L)
                assertEquals("seek", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.explicitSeekMs == 0L } }
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA, deviceB),
                        mapOf(deviceB.targetId to CastPlaybackState(node.id, deviceB.id, deviceB.targetId, "stopped", epA.id, 0L, 1_800_000L, queueIndex = null)),
                    ),
                )
                cast.selectBridgeDevice(deviceA, listOf(epA), 0, 0L, listOf("id-a")).join()
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                val backCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(0L, backCmd.positionMs)
            } finally {
                cast.close()
            }
        }
    }

    @Test
    fun explicitMediaSessionStopSubmitsStopEventWhileUnconfirmedDropSubmitsForcedProgress() = RegressionFixture().use { fixture ->
        runBlocking {
            val ep1 = episodeTrack("ep-tail-1", "Tail 1", 1_800_000L)
            val ep2 = episodeTrack("ep-tail-2", "Tail 2", 1_800_000L)
            val serverStates = ConcurrentHashMap(
                mapOf(
                    "ep-tail-1" to EpisodeProgress("ep-tail-1", durationSeconds = 1800),
                    "ep-tail-2" to EpisodeProgress("ep-tail-2", durationSeconds = 1800),
                ),
            )
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val stopStatus = AtomicInteger(200)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "stop" && stopStatus.get() != 200) MockResponse().setResponseCode(stopStatus.get())
                        else json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(serverStates.getValue(id)))
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        val cur = serverStates.getValue(id)
                        val tailAllowance = ((u.durationSeconds * 5) / 100).coerceIn(30L, 120L)
                        val completed = cur.completed || (u.event in listOf("pause", "stop", "ended") && u.positionSeconds >= u.durationSeconds - tailAllowance)
                        val next = EpisodeProgress(id, cur.version + 1, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds, completed)
                        serverStates[id] = next
                        writes += id to u
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            val binding = CastSessionBinding().apply { coordinator.value = cast }
            val tracks = listOf(ep1, ep2)
            val local = withContext(Dispatchers.Main) {
                ExoPlayer.Builder(fixture.context).build().apply {
                    setMediaItems(tracks.map { t ->
                        MediaItem.Builder().setMediaId(t.id).setUri("https://example.invalid/${t.id}")
                            .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                                putString("track_id", t.id)
                            }).build()).build()
                    })
                }
            }
            val sessionPlayer = withContext(Dispatchers.Main) {
                CastSessionPlayer(local, binding, { true }) { id -> tracks.firstOrNull { it.id == id } }
            }
            val observed = CopyOnWriteArrayList<CastPodcastCheckpoint>()
            val collector = launch {
                cast.state.castPodcastCheckpoints().collect { report ->
                    observed += report
                    if (report.sessionId != null && progress.sessionId(report.episodeId) == report.sessionId) {
                        progress.checkpoint(report.episodeId, report.positionMs, report.durationMs, report.event, force = report.force)
                    }
                }
            }
            try {
                // 1. Explicit Stop via CastSessionPlayer at 1750s/1800s -> emits event="stop" and triggers tail completion.
                cast.selectBridgeDevice(deviceA, tracks, 0, 0L, listOf("id-1", "id-2")).join()
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", ep1.id, 1_750_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                withTimeout(5_000) { while (writes.none { it.first == "ep-tail-1" && it.second.event == "play" }) delay(20) }
                withTimeout(5_000) {
                    while (observed.none { it.episodeId == "ep-tail-1" && it.positionMs == 1_750_000L && it.event == "progress" }) delay(20)
                }
                withContext(Dispatchers.Main) { sessionPlayer.stop() }
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { while (writes.none { it.first == "ep-tail-1" && it.second.event == "stop" && it.second.positionSeconds == 1750L }) delay(20) }
                assertTrue(serverStates.getValue("ep-tail-1").completed)

                // 2. Subsequent unconfirmed drop on ep-tail-2 must NOT inherit explicitStop -> submits event="progress" (completed stays false).
                assertTrue(cast.selectQueueItem(tracks, 1, 0L, listOf("id-1", "id-2")))
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", ep2.id, 1_750_000L, 1_800_000L, queueIndex = 1)),
                    ),
                )
                withTimeout(5_000) { while (writes.none { it.first == "ep-tail-2" && it.second.event == "play" }) delay(20) }
                withTimeout(5_000) {
                    while (observed.none { it.episodeId == "ep-tail-2" && it.positionMs == 1_750_000L && it.event == "progress" }) delay(20)
                }
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", ep2.id, 1_750_000L, 1_800_000L, stopReason = null)),
                    ),
                )
                withTimeout(5_000) { while (writes.none { it.first == "ep-tail-2" && it.second.event == "progress" && it.second.positionSeconds == 1750L }) delay(20) }
                assertTrue(writes.none { it.first == "ep-tail-2" && it.second.event == "stop" })
                assertFalse(serverStates.getValue("ep-tail-2").completed)

                // 3. Failed stop (502) followed by speaker stopped drop also emits event="progress" (never event="stop").
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", ep2.id, 1_760_000L, 1_800_000L, queueIndex = 1)),
                    ),
                )
                withTimeout(5_000) {
                    while (observed.none { it.episodeId == "ep-tail-2" && it.positionMs == 1_760_000L && it.event == "progress" }) delay(20)
                }
                stopStatus.set(502)
                withContext(Dispatchers.Main) { sessionPlayer.stop() }
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.errorCode == "command_failed" } }
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", ep2.id, 1_760_000L, 1_800_000L, stopReason = null)),
                    ),
                )
                withTimeout(5_000) { while (writes.none { it.first == "ep-tail-2" && it.second.event == "progress" && it.second.positionSeconds == 1760L }) delay(20) }
                assertTrue(writes.none { it.first == "ep-tail-2" && it.second.event == "stop" })
                assertFalse(serverStates.getValue("ep-tail-2").completed)
            } finally {
                collector.cancel()
                cast.close()
                withContext(Dispatchers.Main) { local.release() }
            }
        }
    }

    @Test
    fun mediaSessionStopConfirmationHandlesAllEventOrders() = RegressionFixture().use { fixture ->
        runBlocking {
            val epA = episodeTrack("ep-order-a", "Order A", 1_800_000L)
            val epB502 = episodeTrack("ep-order-b502", "Order B 502", 1_800_000L)
            val epB504 = episodeTrack("ep-order-b504", "Order B 504", 1_800_000L)
            val epC = episodeTrack("ep-order-c", "Order C", 1_800_000L)
            val tracks = listOf(epA, epB502, epB504, epC)
            val serverStates = ConcurrentHashMap(
                tracks.associate { t ->
                    val id = t.podcastEpisodeId!!
                    id to EpisodeProgress(id, durationSeconds = 1800)
                },
            )
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val stopStatus = AtomicInteger(200)
            val stopEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val stopGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "stop") {
                            stopEntered.get()?.complete(Unit)
                            stopGate.get()?.let { runBlocking { it.await() } }
                        }
                        if (cmd.action == "stop" && stopStatus.get() != 200) MockResponse().setResponseCode(stopStatus.get())
                        else json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(serverStates.getValue(id)))
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        val cur = serverStates.getValue(id)
                        val tailAllowance = ((u.durationSeconds * 5) / 100).coerceIn(30L, 120L)
                        val completed = cur.completed || (u.event in listOf("pause", "stop", "ended") && u.positionSeconds >= u.durationSeconds - tailAllowance)
                        val next = EpisodeProgress(id, cur.version + 1, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds, completed)
                        serverStates[id] = next
                        writes += id to u
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            val binding = CastSessionBinding().apply { coordinator.value = cast }
            val local = withContext(Dispatchers.Main) {
                ExoPlayer.Builder(fixture.context).build().apply {
                    setMediaItems(tracks.map { t ->
                        MediaItem.Builder().setMediaId(t.id).setUri("https://example.invalid/${t.id}")
                            .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                                putString("track_id", t.id)
                            }).build()).build()
                    })
                }
            }
            val sessionPlayer = withContext(Dispatchers.Main) {
                CastSessionPlayer(local, binding, { true }) { id -> tracks.firstOrNull { it.id == id } }
            }
            val observed = CopyOnWriteArrayList<CastPodcastCheckpoint>()
            val collector = launch {
                cast.state.castPodcastCheckpoints().collect { report ->
                    observed += report
                    if (report.sessionId != null && progress.sessionId(report.episodeId) == report.sessionId) {
                        progress.checkpoint(report.episodeId, report.positionMs, report.durationMs, report.event, force = report.force)
                    }
                }
            }
            try {
                // (a) Stop fails 502 FIRST, then speaker sends unconfirmed stopped drop -> forced progress, NOT completed.
                cast.selectBridgeDevice(deviceA, tracks, 0, 0L, listOf("id-a", "id-b1", "id-b2", "id-c")).join()
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", epA.id, 1_750_000L, 1_800_000L, queueIndex = 0))),
                )
                withTimeout(5_000) { while (writes.none { it.first == "ep-order-a" && it.second.event == "play" }) delay(20) }
                withTimeout(5_000) {
                    while (observed.none { it.episodeId == "ep-order-a" && it.positionMs == 1_750_000L && it.event == "progress" }) delay(20)
                }
                stopStatus.set(502)
                withContext(Dispatchers.Main) { sessionPlayer.stop() }
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && !it.stopPending && it.errorCode == "command_failed" } }
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", epA.id, 1_750_000L, 1_800_000L, stopReason = null))),
                )
                withTimeout(5_000) { while (writes.none { it.first == "ep-order-a" && it.second.event == "progress" && it.second.positionSeconds == 1750L }) delay(20) }
                assertTrue(writes.none { it.first == "ep-order-a" && it.second.event == "stop" })
                assertFalse(serverStates.getValue("ep-order-a").completed)

                // (b) Speaker sends stopped drop FIRST before Stop ACK returns 502 or 504 -> deferred, then emits forced progress (never stop).
                for ((idx, status) in listOf(1 to 502, 2 to 504)) {
                    val track = tracks[idx]
                    val epId = track.podcastEpisodeId!!
                    stopStatus.set(status)
                    assertTrue(cast.selectQueueItem(tracks, idx, 0L, listOf("id-a", "id-b1", "id-b2", "id-c")))
                    assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                    withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == idx } }
                    cast.applyBridgeSnapshot(
                        CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", track.id, 1_750_000L, 1_800_000L, queueIndex = idx))),
                    )
                    withTimeout(5_000) { while (writes.none { it.first == epId && it.second.event == "play" }) delay(20) }
                    withTimeout(5_000) {
                        while (observed.none { it.episodeId == epId && it.positionMs == 1_750_000L && it.event == "progress" }) delay(20)
                    }

                    val entered = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<Unit>()
                    stopEntered.set(entered)
                    stopGate.set(gate)
                    withContext(Dispatchers.Main) { sessionPlayer.stop() }
                    assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                    withTimeout(5_000) { entered.await() }

                    // Unconfirmed stopped arrives BEFORE Stop ACK -> must defer and NOT write stop or progress yet.
                    cast.applyBridgeSnapshot(
                        CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", track.id, 1_750_000L, 1_800_000L, stopReason = null))),
                    )
                    delay(150)
                    assertTrue(cast.state.value.stopPending)
                    assertFalse(cast.state.value.explicitStop)
                    assertTrue(writes.none { it.first == epId && it.second.event != "play" })

                    // Stop returns 502/504 -> emits forced progress (never event="stop").
                    gate.complete(Unit)
                    withTimeout(5_000) { cast.state.first { !it.stopPending && !it.busy } }
                    withTimeout(5_000) { while (writes.none { it.first == epId && it.second.event == "progress" && it.second.positionSeconds == 1750L }) delay(20) }
                    assertTrue(writes.none { it.first == epId && it.second.event == "stop" })
                    assertFalse(serverStates.getValue(epId).completed)
                }

                // (c) Speaker sends stopped drop FIRST before Stop returns APPLIED ACK -> submits event="stop" and marks completed.
                stopStatus.set(200)
                assertTrue(cast.selectQueueItem(tracks, 3, 0L, listOf("id-a", "id-b1", "id-b2", "id-c")))
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 3 } }
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", epC.id, 1_750_000L, 1_800_000L, queueIndex = 3))),
                )
                withTimeout(5_000) { while (writes.none { it.first == "ep-order-c" && it.second.event == "play" }) delay(20) }
                withTimeout(5_000) {
                    while (observed.none { it.episodeId == "ep-order-c" && it.positionMs == 1_750_000L && it.event == "progress" }) delay(20)
                }

                val enteredC = CompletableDeferred<Unit>()
                val gateC = CompletableDeferred<Unit>()
                stopEntered.set(enteredC)
                stopGate.set(gateC)
                withContext(Dispatchers.Main) { sessionPlayer.stop() }
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { enteredC.await() }

                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(deviceA), mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", epC.id, 1_750_000L, 1_800_000L, stopReason = null))),
                )
                delay(150)
                assertTrue(writes.none { it.first == "ep-order-c" && it.second.event != "play" })

                gateC.complete(Unit)
                withTimeout(5_000) { while (writes.none { it.first == "ep-order-c" && it.second.event == "stop" && it.second.positionSeconds == 1750L }) delay(20) }
                assertTrue(serverStates.getValue("ep-order-c").completed)
            } finally {
                stopGate.get()?.complete(Unit)
                collector.cancel()
                cast.close()
                withContext(Dispatchers.Main) { local.release() }
            }
        }
    }

    @Test
    fun mediaSessionStopPreemptsInFlightPlayQueueAndDiscardsLateAck() = RegressionFixture().use { fixture ->
        runBlocking {
            val airplayDevice = deviceA.copy(targetId = "node:airplay2:speaker-a", id = "airplay2:speaker-a", name = "AirPlay A")
            val epA = episodeTrack("ep-preempt-a", "Preempt A", 1_800_000L)
            val epB = episodeTrack("ep-preempt-b", "Preempt B", 1_800_000L)
            val tracks = listOf(epA, epB)
            val serverStates = ConcurrentHashMap(
                mapOf(
                    "ep-preempt-a" to EpisodeProgress("ep-preempt-a", version = 1, positionSeconds = 120, durationSeconds = 1800),
                    "ep-preempt-b" to EpisodeProgress("ep-preempt-b", version = 1, positionSeconds = 240, durationSeconds = 1800),
                ),
            )
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val playEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(airplayDevice))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "play_queue") {
                            playEntered.get()?.complete(Unit)
                            playGate.get()?.let { runBlocking { it.await() } }
                        }
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(serverStates.getValue(id)))
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to u
                        val next = EpisodeProgress(id, serverStates.getValue(id).version + 1, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)
                        serverStates[id] = next
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            val binding = CastSessionBinding().apply { coordinator.value = cast }
            val local = withContext(Dispatchers.Main) {
                ExoPlayer.Builder(fixture.context).build().apply {
                    setMediaItems(tracks.map { t ->
                        MediaItem.Builder().setMediaId(t.id).setUri("https://example.invalid/${t.id}")
                            .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                                putString("track_id", t.id)
                            }).build()).build()
                    })
                }
            }
            val sessionPlayer = withContext(Dispatchers.Main) {
                CastSessionPlayer(local, binding, { true }) { id -> tracks.firstOrNull { it.id == id } }
            }
            try {
                // 1. Start A on AirPlay device and confirm playing.
                cast.selectBridgeDevice(airplayDevice, tracks, 0, 0L, listOf("id-a", "id-b")).join()
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                val sessionA = checkNotNull(progress.sessionId("ep-preempt-a"))
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(airplayDevice), mapOf(airplayDevice.targetId to CastPlaybackState(node.id, airplayDevice.id, airplayDevice.targetId, "playing", epA.id, 120_000L, 1_800_000L, queueIndex = 0))),
                )

                // 2. Start B with play_queue ACK held -> Stop via MediaSession must arrive BEFORE play_queue ACK returns!
                val enteredB = CompletableDeferred<Unit>()
                val gateB = CompletableDeferred<Unit>()
                playEntered.set(enteredB)
                playGate.set(gateB)
                var committedB = 0
                assertTrue(cast.selectQueueItem(tracks, 1, 0L, listOf("id-a", "id-b")) { committedB++ })
                withTimeout(5_000) { enteredB.await() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)

                withContext(Dispatchers.Main) { sessionPlayer.stop() }
                val stopCmd = withTimeout(1_000) { commands.receive() }
                assertEquals("stop", stopCmd.action)
                withTimeout(5_000) { cast.state.first { !it.stopPending && it.activeState?.state == "stopped" } }

                // Release late play_queue ACK -> must be discarded cleanly without commitPrepared / onCommitted / playing.
                gateB.complete(Unit)
                playEntered.set(null)
                playGate.set(null)
                delay(200)
                assertEquals(0, committedB)
                assertFalse(progress.owns("ep-preempt-b"))
                assertTrue(writes.none { it.first == "ep-preempt-b" })
                assertEquals(sessionA, cast.state.value.podcastSessionId)
                assertEquals("stopped", cast.state.value.activeState?.state)
                assertNotEquals(epB.id, cast.state.value.activeState?.trackId)

                // 3. Local handoff (selectLocal) also preempts an in-flight play_queue and discards its late ACK.
                assertTrue(cast.selectQueueItem(tracks, 0, 0L, listOf("id-a", "id-b")))
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                cast.applyBridgeSnapshot(
                    CastSnapshot(listOf(node), listOf(airplayDevice), mapOf(airplayDevice.targetId to CastPlaybackState(node.id, airplayDevice.id, airplayDevice.targetId, "playing", epA.id, 130_000L, 1_800_000L, queueIndex = 0))),
                )

                val enteredB2 = CompletableDeferred<Unit>()
                val gateB2 = CompletableDeferred<Unit>()
                playEntered.set(enteredB2)
                playGate.set(gateB2)
                var committedB2 = 0
                assertTrue(cast.selectQueueItem(tracks, 1, 0L, listOf("id-a", "id-b")) { committedB2++ })
                withTimeout(5_000) { enteredB2.await() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)

                val leaving = cast.selectLocal { _, _ -> }
                assertEquals("stop", withTimeout(1_000) { commands.receive() }.action)
                withTimeout(5_000) { leaving.join() }
                assertFalse(cast.state.value.isCasting)

                gateB2.complete(Unit)
                delay(200)
                assertEquals(0, committedB2)
                assertFalse(progress.owns("ep-preempt-b"))
                assertTrue(writes.none { it.first == "ep-preempt-b" })
                assertFalse(cast.state.value.isCasting)
                assertNull(cast.state.value.activeState)
            } finally {
                playGate.get()?.complete(Unit)
                cast.close()
                withContext(Dispatchers.Main) { local.release() }
            }
        }
    }

    @Test
    fun realQueueRemovalCallbackSkipsBInAutoAdvanceAndCancelsShowToQueue() = RegressionFixture().use { fixture ->
        runBlocking {
            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val show2 = PodcastSummary("show-2", "Show 2", feedUrl = "https://example.invalid/feed2")
            val epA = PodcastEpisode("ep-a", show1.id, "ga", "Ep A", audioUrl = "https://example.invalid/a.mp3", durationSeconds = 1200)
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show1.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val epShow = PodcastEpisode("ep-show", show2.id, "gs", "Ep Show", audioUrl = "https://example.invalid/s.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-a" to epA, "ep-b" to epB, "ep-c" to epC, "ep-show" to epShow)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-a", "manual"), PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                ),
            )
            val enteredGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val gateGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epA, epB, epC))))
                    path == "/api/v1/podcasts/${show2.id}" -> json(fixture.gson.toJson(PodcastDetail(show2, listOf(epShow))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-b") {
                                enteredGetB.get()?.complete(Unit)
                                gateGetB.get()?.let { runBlocking { it.await() } }
                            }
                            val pos = if (id == "ep-c") 150L else 0L
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, pos, 1200)))
                        }
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to u
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            var queueSnapshotRows = emptyList<Pair<String, String>>()
            fun rebuildSnapshot() {
                queueSnapshotRows = (0 until player.mediaItemCount).map { i ->
                    val item = player.getMediaItemAt(i)
                    item.mediaId to item.mediaMetadata.extras?.getString("track_id").orEmpty()
                }
            }
            lateinit var cast: CastCoordinator
            lateinit var queueController: PodcastQueueController
            cast = CastCoordinator(
                context = fixture.context,
                repository = fixture.repository,
                scope = controllerScope,
                podcastProgress = progress,
                liveQueueProvider = {
                    val tracks = queueSnapshotRows.map { (_, tid) -> fixture.repository.knownTracks[tid] }
                    CastQueue.fromLocal(tracks, player.currentMediaItemIndex, queueSnapshotRows.map { it.first })
                },
            ) {}
            queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    activeEpisodeId = { cast.state.value.displayedTrack(null)?.podcastEpisodeId },
                    startPlaybackWithContext = { tracks, index, pos, _, items, followsQueue, onCommitted ->
                        tracks.forEach { fixture.repository.rememberPlaybackTrack(it) }
                        val targetEpId = tracks.getOrNull(index)?.podcastEpisodeId
                        val entryStillPresent: (() -> Boolean)? = if (followsQueue && targetEpId != null) {
                            { queueController.isEpisodeQueued(targetEpId) }
                        } else null
                        cast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            entryStillPresent = entryStillPresent,
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                                rebuildSnapshot()
                            },
                        )
                    },
                    onQueueMutated = {
                        rebuildSnapshot()
                        cast.onQueueEdited()
                    },
                )
            }
            try {
                // Scenario 1: [A, B, C] -> A finishes & removed from server queue -> auto-advance enters GET B ->
                // real removeQueued("ep-b") fires onQueueMutated() -> skips B and starts C.
                withTimeout(5_000) { cast.selectBridgeDevice(deviceA, emptyList(), 0, 0L).join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playFromQueue("ep-a") }.join() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                assertTrue(withContext(Dispatchers.Main) { queueController.followsQueue() })

                // Simulate A already removed from cloud queue while handset/speaker finishes A and starts auto-advance.
                serverQueue.set(
                    PodcastQueueSnapshot(
                        version = 2,
                        items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                    ),
                )
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }

                val getBStarted = CompletableDeferred<Unit>()
                val getBGate = CompletableDeferred<Unit>()
                enteredGetB.set(getBStarted)
                gateGetB.set(getBGate)
                withContext(Dispatchers.Main) { cast.step(1, automatic = true) }
                withTimeout(5_000) { getBStarted.await() }

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                getBGate.complete(Unit)

                val nextCmd = withTimeout(5_000) { commands.receive() }
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-c"), nextCmd.trackIds)
                assertEquals(1, nextCmd.startIndex)
                assertEquals(150_000L, nextCmd.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                assertTrue(writes.none { it.first == "ep-b" })
                assertTrue(progress.owns("ep-c"))
                assertEquals(progress.sessionId("ep-c"), cast.state.value.podcastSessionId)
                val playerIds = withContext(Dispatchers.Main) {
                    (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id") }
                }
                assertFalse("podcast_ep_ep-b" in playerIds)
                assertTrue("podcast_ep_ep-c" in playerIds)

                // Scenario 2: SHOW -> QUEUE transition -> while GET B is in-flight, real removeQueued("ep-b")
                // cancels the switch to B even though followsQueue() is still false.
                enteredGetB.set(null)
                gateGetB.set(null)
                writes.clear()
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }.join() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.firstOrNull()?.id == "podcast_ep_ep-show" } }
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
                assertTrue(progress.owns("ep-show"))

                serverQueue.set(
                    PodcastQueueSnapshot(
                        version = 10,
                        items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                    ),
                )
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }

                val getB2Started = CompletableDeferred<Unit>()
                val getB2Gate = CompletableDeferred<Unit>()
                enteredGetB.set(getB2Started)
                gateGetB.set(getB2Gate)
                withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
                withTimeout(5_000) { getB2Started.await() }
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                getB2Gate.complete(Unit)

                assertNull(withTimeoutOrNull(300) { commands.receive() })
                assertFalse(progress.owns("ep-b"))
                assertTrue(writes.none { it.first == "ep-b" })
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
                assertTrue(progress.owns("ep-show"))
            } finally {
                gateGetB.get()?.complete(Unit)
                withContext(Dispatchers.Main) {
                    cast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    @Test
    fun showToQueueDeleteDuringPlayQueueFailureReleasesBusyWithoutCommittingB() = RegressionFixture().use { fixture ->
        runBlocking {
            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val show2 = PodcastSummary("show-2", "Show 2", feedUrl = "https://example.invalid/feed2")
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show1.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val epShow = PodcastEpisode("ep-show", show2.id, "gs", "Ep Show", audioUrl = "https://example.invalid/s.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-b" to epB, "ep-c" to epC, "ep-show" to epShow)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                ),
            )
            val playEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playStatus = AtomicInteger(200)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "play_queue") {
                            playEntered.get()?.complete(Unit)
                            playGate.get()?.let { runBlocking { it.await() } }
                            if (playStatus.get() != 200) {
                                return@respond json("""{"detail":"cast_command_failed"}""", playStatus.get())
                            }
                        }
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epB, epC))))
                    path == "/api/v1/podcasts/${show2.id}" -> json(fixture.gson.toJson(PodcastDetail(show2, listOf(epShow))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, 120, 1200)))
                        }
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to u
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            val cast = CastCoordinator(fixture.context, fixture.repository, controllerScope, progress) {}
            lateinit var queueController: PodcastQueueController
            queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    activeEpisodeId = { cast.state.value.displayedTrack(null)?.podcastEpisodeId },
                    startPlaybackWithContext = { tracks, index, pos, _, items, followsQueue, onCommitted ->
                        tracks.forEach { fixture.repository.rememberPlaybackTrack(it) }
                        val targetEpId = tracks.getOrNull(index)?.podcastEpisodeId
                        val entryStillPresent: (() -> Boolean)? = if (followsQueue && targetEpId != null) {
                            { queueController.isEpisodeQueued(targetEpId) }
                        } else null
                        cast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            entryStillPresent = entryStillPresent,
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                            },
                        )
                    },
                    onQueueMutated = { cast.onQueueEdited() },
                )
            }
            try {
                withTimeout(5_000) { cast.selectBridgeDevice(deviceA, emptyList(), 0, 0L).join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }.join() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.firstOrNull()?.id == "podcast_ep_ep-show" } }
                val sessionShow = checkNotNull(progress.sessionId("ep-show"))
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }
                val enteredB = CompletableDeferred<Unit>()
                val gateB = CompletableDeferred<Unit>()
                playStatus.set(502)
                playEntered.set(enteredB)
                playGate.set(gateB)
                withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
                withTimeout(5_000) { enteredB.await() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                assertTrue(cast.state.value.busy)

                // Remove B while play_queue(B) is in flight (entryStillPresent == false), then fail with 502.
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                assertFalse(queueController.isEpisodeQueued("ep-b"))
                gateB.complete(Unit)

                withTimeout(5_000) { cast.state.first { !it.busy } }
                assertFalse(cast.state.value.busy)
                assertFalse(progress.owns("ep-b"))
                assertTrue(writes.none { it.first == "ep-b" })
                assertEquals(sessionShow, progress.sessionId("ep-show"))
                assertEquals(sessionShow, cast.state.value.podcastSessionId)
                assertEquals("podcast_ep_ep-show", cast.state.value.activeQueue?.tracks?.firstOrNull()?.id)
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
                assertNull(withTimeoutOrNull(200) { commands.receive() })
            } finally {
                playGate.get()?.complete(Unit)
                withContext(Dispatchers.Main) {
                    cast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    @Test
    fun showToQueueDeleteDuringPlayQueueAckStopsSpeakerWithoutCommittingB() = RegressionFixture().use { fixture ->
        runBlocking {
            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val show2 = PodcastSummary("show-2", "Show 2", feedUrl = "https://example.invalid/feed2")
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show1.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val epShow = PodcastEpisode("ep-show", show2.id, "gs", "Ep Show", audioUrl = "https://example.invalid/s.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-b" to epB, "ep-c" to epC, "ep-show" to epShow)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                ),
            )
            val playEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playStatus = AtomicInteger(200)
            val playBody = AtomicReference("""{"ok":true}""")
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "play_queue") {
                            playEntered.get()?.complete(Unit)
                            playGate.get()?.let { runBlocking { it.await() } }
                            return@respond json(playBody.get(), playStatus.get())
                        }
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epB, epC))))
                    path == "/api/v1/podcasts/${show2.id}" -> json(fixture.gson.toJson(PodcastDetail(show2, listOf(epShow))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            val pos = if (id == "ep-c") 150L else 120L
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, pos, 1200)))
                        }
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to u
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            val cast = CastCoordinator(fixture.context, fixture.repository, controllerScope, progress) {}
            lateinit var queueController: PodcastQueueController
            queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    activeEpisodeId = { cast.state.value.displayedTrack(null)?.podcastEpisodeId },
                    startPlaybackWithContext = { tracks, index, pos, _, items, followsQueue, onCommitted ->
                        tracks.forEach { fixture.repository.rememberPlaybackTrack(it) }
                        val targetEpId = tracks.getOrNull(index)?.podcastEpisodeId
                        val entryStillPresent: (() -> Boolean)? = if (followsQueue && targetEpId != null) {
                            { queueController.isEpisodeQueued(targetEpId) }
                        } else null
                        cast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            entryStillPresent = entryStillPresent,
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                            },
                        )
                    },
                    onQueueMutated = { cast.onQueueEdited() },
                )
            }
            try {
                withTimeout(5_000) { cast.selectBridgeDevice(deviceA, emptyList(), 0, 0L).join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }.join() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.firstOrNull()?.id == "podcast_ep_ep-show" } }
                val sessionShow = checkNotNull(progress.sessionId("ep-show"))
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }

                // 1. Delete B while play_queue(B) is in flight, then device returns 200 {"ok":true} -> must stop B without committing B.
                val entered1 = CompletableDeferred<Unit>()
                val gate1 = CompletableDeferred<Unit>()
                playStatus.set(200)
                playBody.set("""{"ok":true}""")
                playEntered.set(entered1)
                playGate.set(gate1)
                withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
                withTimeout(5_000) { entered1.await() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                assertTrue(cast.state.value.busy)

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                assertFalse(queueController.isEpisodeQueued("ep-b"))
                gate1.complete(Unit)

                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy } }
                assertFalse(cast.state.value.busy)
                assertFalse(progress.owns("ep-b"))
                assertTrue(writes.none { it.first == "ep-b" })
                assertEquals(sessionShow, progress.sessionId("ep-show"))
                assertEquals(sessionShow, cast.state.value.podcastSessionId)
                assertEquals("podcast_ep_ep-show", cast.state.value.activeQueue?.tracks?.firstOrNull()?.id)
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })

                // 2. Same race when device returns STARTED_WITHOUT_SEEK (502 dlna_initial_seek_failed) -> must also stop B without setting error.
                serverQueue.set(
                    PodcastQueueSnapshot(
                        version = serverQueue.get().version + 1,
                        items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                    ),
                )
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }
                val entered2 = CompletableDeferred<Unit>()
                val gate2 = CompletableDeferred<Unit>()
                playStatus.set(502)
                playBody.set("""{"detail":"dlna_initial_seek_failed"}""")
                playEntered.set(entered2)
                playGate.set(gate2)
                withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
                withTimeout(5_000) { entered2.await() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                gate2.complete(Unit)

                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy } }
                assertNull(cast.state.value.errorCode)
                assertFalse(progress.owns("ep-b"))
                assertTrue(writes.none { it.first == "ep-b" })
                assertEquals(sessionShow, progress.sessionId("ep-show"))
                assertEquals(sessionShow, cast.state.value.podcastSessionId)
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })

                // 3. Delete B while play_queue(B) is in flight AND user switches to C before ACK -> must NOT send compensating stop after newer switch!
                serverQueue.set(
                    PodcastQueueSnapshot(
                        version = serverQueue.get().version + 1,
                        items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                    ),
                )
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }
                val entered3 = CompletableDeferred<Unit>()
                val gate3 = CompletableDeferred<Unit>()
                playStatus.set(200)
                playBody.set("""{"ok":true}""")
                playEntered.set(entered3)
                playGate.set(gate3)
                withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
                withTimeout(5_000) { entered3.await() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playFromQueue("ep-c") }.join() }
                playEntered.set(null)
                playGate.set(null)
                gate3.complete(Unit)

                val switchCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", switchCmd.action)
                assertEquals(listOf("podcast_ep_ep-c"), switchCmd.trackIds)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.firstOrNull()?.id == "podcast_ep_ep-c" } }
                assertTrue(progress.owns("ep-c"))
                assertEquals(progress.sessionId("ep-c"), cast.state.value.podcastSessionId)
                assertTrue(withContext(Dispatchers.Main) { queueController.followsQueue() })
                assertFalse(progress.owns("ep-b"))
                assertTrue(writes.none { it.first == "ep-b" })
                assertNull(withTimeoutOrNull(200) { commands.receive() })

                // 4. Delete B while play_queue(B) is in flight AND user selects local before ACK -> must NOT send extra compensating stop.
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }.join() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.firstOrNull()?.id == "podcast_ep_ep-show" } }
                serverQueue.set(
                    PodcastQueueSnapshot(
                        version = serverQueue.get().version + 1,
                        items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                    ),
                )
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }
                val entered4 = CompletableDeferred<Unit>()
                val gate4 = CompletableDeferred<Unit>()
                playEntered.set(entered4)
                playGate.set(gate4)
                withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
                withTimeout(5_000) { entered4.await() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                val leaving = cast.selectLocal { _, _ -> }
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { leaving.join() }
                assertFalse(cast.state.value.isCasting)

                playEntered.set(null)
                playGate.set(null)
                gate4.complete(Unit)
                assertNull(withTimeoutOrNull(250) { commands.receive() })
                assertFalse(cast.state.value.isCasting)
                assertFalse(progress.owns("ep-b"))
                assertTrue(writes.none { it.first == "ep-b" })
            } finally {
                playGate.get()?.complete(Unit)
                withContext(Dispatchers.Main) {
                    cast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    @Test
    fun deletedBPreemptedByCBookmark403StopsSpeakerAndPreservesShowSession() =
        runPreemptedSwitchFixture { env ->
            env.startShowAndRefreshQueue()
            env.startGatedPlayB()
            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.removeQueued("ep-b") }.join() }
            assertFalse(env.queueController.isEpisodeQueued("ep-b"))

            env.progressStatusC.set(403)
            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.playFromQueue("ep-c") }.join() }
            env.releasePlayB()

            assertEquals("stop", withTimeout(5_000) { env.commands.receive() }.action)
            withTimeout(5_000) { env.cast.state.first { !it.busy } }
            assertNull(withTimeoutOrNull(250) { env.commands.receive() })
            env.assertShowSessionIntactWithoutB()
        }

    @Test
    fun deletedBPreemptedByCAskCancelledStopsSpeakerWithoutCommittingB() =
        runPreemptedSwitchFixture { env ->
            env.progress.setPromptHosted(true)
            env.startShowAndRefreshQueue()
            env.startGatedPlayB()

            env.resumeMode.set("ask")
            env.progress.refreshMode()
            withTimeout(5_000) { env.progress.mode.first { it == "ask" } }

            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.removeQueued("ep-b") }.join() }
            assertFalse(env.queueController.isEpisodeQueued("ep-b"))
            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.playFromQueue("ep-c") }.join() }
            env.releasePlayB()

            withTimeout(5_000) { env.progress.prompt.first { it != null } }
            env.progress.answer(null)

            assertEquals("stop", withTimeout(5_000) { env.commands.receive() }.action)
            withTimeout(5_000) { env.cast.state.first { !it.busy } }
            assertNull(withTimeoutOrNull(250) { env.commands.receive() })
            env.assertShowSessionIntactWithoutB()
        }

    @Test
    fun validBPreemptedByCFailing403OrPlayQueue404CommitsBWithoutStop() =
        runPreemptedSwitchFixture { env ->
            // 1. Valid B + C GET /progress returns 403 -> must commit B without sending stop.
            env.startShowAndRefreshQueue()
            env.startGatedPlayB()
            env.progressStatusC.set(403)
            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.playFromQueue("ep-c") }.join() }
            env.releasePlayB()
            env.assertBCommittedWithoutStop()

            // 2. Valid B + C play_queue returns 404 -> must commit B without sending stop.
            env.progressStatusC.set(200)
            env.writes.clear()
            env.returnToShow()
            env.startGatedPlayB()
            env.playStatusForC.set(404)
            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.playFromQueue("ep-c") }.join() }
            env.releasePlayB()
            val cmdC = withTimeout(5_000) { env.commands.receive() }
            assertEquals("play_queue", cmdC.action)
            assertEquals("podcast_ep_ep-c", cmdC.trackIds?.getOrNull(cmdC.startIndex ?: -1))
            env.assertBCommittedWithoutStop()

            // 3. Valid B returning STARTED_WITHOUT_SEEK (dlna_initial_seek_failed) + C GET 403 -> commits B with warning & no stop.
            env.playStatusForC.set(200)
            env.progressStatusC.set(200)
            env.writes.clear()
            env.returnToShow()
            env.startGatedPlayB(status = 502, body = """{"detail":"dlna_initial_seek_failed"}""")
            env.progressStatusC.set(403)
            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.playFromQueue("ep-c") }.join() }
            env.releasePlayB()
            env.assertBCommittedWithoutStop(expectedErrorCode = "dlna_initial_seek_failed")
        }

    @Test
    fun directDlnaDeletedBPreemptedByCBookmark403StopsSpeakerWithoutCommittingB() = RegressionFixture().use { fixture ->
        runBlocking {
            configureWifiLanIpv4(fixture.context, "192.168.1.42")
            assertEquals("192.168.1.42", DirectDlnaDiscovery.findLanIpv4(fixture.context))

            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val show2 = PodcastSummary("show-2", "Show 2", feedUrl = "https://example.invalid/feed2")
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show1.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val epShow = PodcastEpisode("ep-show", show2.id, "gs", "Ep Show", audioUrl = "https://example.invalid/s.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-b" to epB, "ep-c" to epC, "ep-show" to epShow)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                ),
            )
            val progressStatusC = AtomicInteger(200)
            val playEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val dlnaStops = Channel<String>(Channel.UNLIMITED)
            val dlnaPlays = Channel<String>(Channel.UNLIMITED)
            val positionReads = java.util.concurrent.atomic.AtomicInteger()
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/dlna/transport" -> {
                        val soapAction = request.getHeader("SOAPACTION")?.substringAfter('#')?.trimEnd('"').orEmpty()
                        when (soapAction) {
                            "GetTransportInfo" -> MockResponse().setBody(
                                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:GetTransportInfoResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><CurrentTransportState>PLAYING</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed></u:GetTransportInfoResponse></s:Body></s:Envelope>",
                            )
                            "GetPositionInfo" -> MockResponse().setBody(
                                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:GetPositionInfoResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><Track>1</Track><TrackDuration>0:20:00</TrackDuration><RelTime>0:00:${10 + positionReads.getAndIncrement()}</RelTime><TrackURI>http://127.0.0.1/stream</TrackURI></u:GetPositionInfoResponse></s:Body></s:Envelope>",
                            )
                            "Play" -> {
                                dlnaPlays.trySend(soapAction)
                                playEntered.get()?.complete(Unit)
                                playGate.get()?.let { runBlocking { it.await() } }
                                MockResponse().setBody(
                                    "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:PlayResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"/></s:Body></s:Envelope>",
                                )
                            }
                            "Stop" -> {
                                dlnaStops.trySend(soapAction)
                                MockResponse().setBody(
                                    "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:StopResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"/></s:Body></s:Envelope>",
                                )
                            }
                            else -> MockResponse().setBody(
                                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:${soapAction}Response xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"/></s:Body></s:Envelope>",
                            )
                        }
                    }
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epB, epC))))
                    path == "/api/v1/podcasts/${show2.id}" -> json(fixture.gson.toJson(PodcastDetail(show2, listOf(epShow))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-c" && progressStatusC.get() != 200) {
                                return@respond MockResponse().setResponseCode(progressStatusC.get())
                            }
                            val pos = if (id == "ep-c") 150L else 120L
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, pos, 1200)))
                        }
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to u
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val dlnaDevice = DlnaDevice(
                udn = "uuid:direct-speaker",
                normalizedId = "dlna:direct-speaker",
                friendlyName = "Direct Speaker",
                manufacturer = "Test",
                modelName = "Test",
                modelDescription = "",
                location = fixture.server.url("/dlna/desc.xml").toString(),
                host = "127.0.0.1",
                port = fixture.server.port,
                avTransportControlUrl = fixture.server.url("/dlna/transport").toString(),
                renderingControlUrl = null,
                connectionManagerUrl = null,
            )
            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            val cast = CastCoordinator(fixture.context, fixture.repository, controllerScope, progress) {}
            lateinit var queueController: PodcastQueueController
            queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    activeEpisodeId = { cast.state.value.displayedTrack(null)?.podcastEpisodeId },
                    startPlaybackWithContext = { tracks, index, pos, _, items, followsQueue, onCommitted ->
                        tracks.forEach { fixture.repository.rememberPlaybackTrack(it) }
                        val targetEpId = tracks.getOrNull(index)?.podcastEpisodeId
                        val entryStillPresent: (() -> Boolean)? = if (followsQueue && targetEpId != null) {
                            { queueController.isEpisodeQueued(targetEpId) }
                        } else null
                        cast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            entryStillPresent = entryStillPresent,
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                            },
                        )
                    },
                    onQueueMutated = { cast.onQueueEdited() },
                )
            }
            try {
                cast.applyLocalDiscovery(listOf(dlnaDevice))
                withTimeout(5_000) { cast.selectDirectDevice(dlnaDevice, emptyList(), 0, 0L).join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }.join() }
                assertEquals("Play", withTimeout(5_000) { dlnaPlays.receive() })
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.firstOrNull()?.id == "podcast_ep_ep-show" } }
                val sessionShow = checkNotNull(progress.sessionId("ep-show"))
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }

                val entered = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                playEntered.set(entered)
                playGate.set(gate)
                withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
                withTimeout(5_000) { entered.await() }
                assertEquals("Play", withTimeout(5_000) { dlnaPlays.receive() })
                assertTrue(cast.state.value.busy)

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                assertFalse(queueController.isEpisodeQueued("ep-b"))
                progressStatusC.set(403)
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playFromQueue("ep-c") }.join() }
                playEntered.set(null)
                playGate.set(null)
                gate.complete(Unit)

                assertEquals("Stop", withTimeout(5_000) { dlnaStops.receive() })
                withTimeout(5_000) { cast.state.first { !it.busy } }
                assertNull(withTimeoutOrNull(250) { dlnaStops.receive() })
                assertFalse(progress.owns("ep-b"))
                assertTrue(writes.none { it.first == "ep-b" })
                assertEquals(sessionShow, progress.sessionId("ep-show"))
                assertEquals(sessionShow, cast.state.value.podcastSessionId)
                assertEquals("podcast_ep_ep-show", cast.state.value.activeQueue?.tracks?.firstOrNull()?.id)
                assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
            } finally {
                playGate.get()?.complete(Unit)
                withContext(Dispatchers.Main) {
                    cast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    private class PreemptedSwitchEnv(
        val progress: PodcastProgress,
        val cast: CastCoordinator,
        val queueController: PodcastQueueController,
        val commands: Channel<CastCommandRequest>,
        val writes: CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>,
        val resumeMode: AtomicReference<String>,
        val progressStatusC: AtomicInteger,
        val playStatusForC: AtomicInteger,
        private val epShow: PodcastEpisode,
        private val show2: PodcastSummary,
        private val playEntered: AtomicReference<CompletableDeferred<Unit>?>,
        private val playGate: AtomicReference<CompletableDeferred<Unit>?>,
        private val playStatusB: AtomicInteger,
        private val playBodyB: AtomicReference<String>,
        private val pendingGate: AtomicReference<CompletableDeferred<Unit>?>,
        private val sessionShowRef: AtomicReference<String>,
    ) {
        suspend fun startShowAndRefreshQueue() {
            withTimeout(5_000) { cast.selectBridgeDevice(deviceA, emptyList(), 0, 0L).join() }
            returnToShow()
            withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }
        }

        suspend fun returnToShow() {
            withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playEpisode(epShow, show2, null) }.join() }
            assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
            withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.tracks?.firstOrNull()?.id == "podcast_ep_ep-show" } }
            sessionShowRef.set(checkNotNull(progress.sessionId("ep-show")))
            assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
        }

        suspend fun startGatedPlayB(status: Int = 200, body: String = """{"ok":true}""") {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            playStatusB.set(status)
            playBodyB.set(body)
            playEntered.set(entered)
            playGate.set(gate)
            pendingGate.set(gate)
            withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
            withTimeout(5_000) { entered.await() }
            assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
            assertTrue(cast.state.value.busy)
        }

        fun releasePlayB() {
            val gate = pendingGate.getAndSet(null)
            playEntered.set(null)
            playGate.set(null)
            gate?.complete(Unit)
        }

        suspend fun assertShowSessionIntactWithoutB() {
            val sessionShow = sessionShowRef.get()
            assertFalse(cast.state.value.busy)
            assertFalse(progress.owns("ep-b"))
            assertTrue(writes.none { it.first == "ep-b" })
            assertEquals(sessionShow, progress.sessionId("ep-show"))
            assertEquals(sessionShow, cast.state.value.podcastSessionId)
            assertEquals("podcast_ep_ep-show", cast.state.value.activeQueue?.tracks?.firstOrNull()?.id)
            assertFalse(withContext(Dispatchers.Main) { queueController.followsQueue() })
        }

        suspend fun assertBCommittedWithoutStop(expectedErrorCode: String? = null) {
            withTimeout(5_000) {
                cast.state.first { !it.busy && it.activeQueue?.let { q -> q.tracks.getOrNull(q.index)?.id } == "podcast_ep_ep-b" }
            }
            assertNull(withTimeoutOrNull(250) { commands.receive() })
            assertTrue(progress.owns("ep-b"))
            assertEquals(progress.sessionId("ep-b"), cast.state.value.podcastSessionId)
            assertEquals("podcast_ep_ep-b", cast.state.value.activeQueue?.let { it.tracks[it.index].id })
            assertTrue(withContext(Dispatchers.Main) { queueController.followsQueue() })
            if (expectedErrorCode != null) assertEquals(expectedErrorCode, cast.state.value.errorCode)
            withTimeout(5_000) { while (writes.none { it.first == "ep-b" }) delay(20) }
        }
    }

    private fun runPreemptedSwitchFixture(block: suspend (PreemptedSwitchEnv) -> Unit) = RegressionFixture().use { fixture ->
        runBlocking {
            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val show2 = PodcastSummary("show-2", "Show 2", feedUrl = "https://example.invalid/feed2")
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show1.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val epShow = PodcastEpisode("ep-show", show2.id, "gs", "Ep Show", audioUrl = "https://example.invalid/s.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-b" to epB, "ep-c" to epC, "ep-show" to epShow)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                ),
            )
            val resumeMode = AtomicReference("auto")
            val progressStatusC = AtomicInteger(200)
            val playEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val pendingGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playStatusB = AtomicInteger(200)
            val playBodyB = AtomicReference("""{"ok":true}""")
            val playStatusForC = AtomicInteger(200)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"${resumeMode.get()}"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "play_queue") {
                            val targetId = cmd.trackIds?.getOrNull(cmd.startIndex ?: -1)
                            if (targetId == "podcast_ep_ep-b") {
                                playEntered.get()?.complete(Unit)
                                playGate.get()?.let { runBlocking { it.await() } }
                                return@respond json(playBodyB.get(), playStatusB.get())
                            }
                            if (targetId == "podcast_ep_ep-c" && playStatusForC.get() != 200) {
                                return@respond json("""{"detail":"cast_device_not_found"}""", playStatusForC.get())
                            }
                        }
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epB, epC))))
                    path == "/api/v1/podcasts/${show2.id}" -> json(fixture.gson.toJson(PodcastDetail(show2, listOf(epShow))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-c" && progressStatusC.get() != 200) {
                                return@respond MockResponse().setResponseCode(progressStatusC.get())
                            }
                            val pos = if (id == "ep-c") 150L else 120L
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, pos, 1200)))
                        }
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to u
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            val cast = CastCoordinator(fixture.context, fixture.repository, controllerScope, progress) {}
            lateinit var queueController: PodcastQueueController
            queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    activeEpisodeId = { cast.state.value.displayedTrack(null)?.podcastEpisodeId },
                    startPlaybackWithContext = { tracks, index, pos, _, items, followsQueue, onCommitted ->
                        tracks.forEach { fixture.repository.rememberPlaybackTrack(it) }
                        val targetEpId = tracks.getOrNull(index)?.podcastEpisodeId
                        val entryStillPresent: (() -> Boolean)? = if (followsQueue && targetEpId != null) {
                            { queueController.isEpisodeQueued(targetEpId) }
                        } else null
                        cast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            entryStillPresent = entryStillPresent,
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                            },
                        )
                    },
                    onQueueMutated = { cast.onQueueEdited() },
                )
            }
            try {
                block(
                    PreemptedSwitchEnv(
                        progress = progress,
                        cast = cast,
                        queueController = queueController,
                        commands = commands,
                        writes = writes,
                        resumeMode = resumeMode,
                        progressStatusC = progressStatusC,
                        playStatusForC = playStatusForC,
                        epShow = epShow,
                        show2 = show2,
                        playEntered = playEntered,
                        playGate = playGate,
                        playStatusB = playStatusB,
                        playBodyB = playBodyB,
                        pendingGate = pendingGate,
                        sessionShowRef = AtomicReference(""),
                    ),
                )
            } finally {
                playGate.get()?.complete(Unit)
                pendingGate.get()?.complete(Unit)
                withContext(Dispatchers.Main) {
                    cast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    private fun configureWifiLanIpv4(context: android.content.Context, ip: String) {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)!!
        val network = checkNotNull(cm.activeNetwork)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().apply {
            org.robolectric.Shadows.shadowOf(this).addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
            org.robolectric.Shadows.shadowOf(this).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        val linkAddr = android.net.LinkAddress::class.java
            .getDeclaredConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .newInstance(InetAddress.getByName(ip), 24)
        val linkProps = android.net.LinkProperties().apply { setLinkAddresses(listOf(linkAddr)) }
        org.robolectric.Shadows.shadowOf(cm).apply {
            setNetworkCapabilities(network, caps)
            setLinkProperties(network, linkProps)
        }
    }

    @Test
    fun pendingClearQueuePreservesEntriesAddedOrRestoredViaOnQueueEdited() = RegressionFixture().use { fixture ->
        runBlocking {
            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val epA = PodcastEpisode("ep-a", show1.id, "ga", "Ep A", audioUrl = "https://example.invalid/a.mp3", durationSeconds = 1200)
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show1.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val epD = PodcastEpisode("ep-d", show1.id, "gd", "Ep D", audioUrl = "https://example.invalid/d.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-a" to epA, "ep-b" to epB, "ep-c" to epC, "ep-d" to epD)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(
                        PodcastQueueItem("ep-a", "manual"),
                        PodcastQueueItem("ep-b", "manual"),
                        PodcastQueueItem("ep-c", "manual"),
                    ),
                ),
            )
            val stopEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val stopGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "stop") {
                            stopEntered.get()?.complete(Unit)
                            stopGate.get()?.let { runBlocking { it.await() } }
                        }
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epA, epB, epC, epD))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, 0, 1200)))
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            val cast = CastCoordinator(fixture.context, fixture.repository, controllerScope, progress) {}
            lateinit var queueController: PodcastQueueController
            queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    activeEpisodeId = { cast.state.value.displayedTrack(null)?.podcastEpisodeId },
                    startPlaybackWithContext = { tracks, index, pos, _, items, _, onCommitted ->
                        tracks.forEach { fixture.repository.rememberPlaybackTrack(it) }
                        cast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                            },
                        )
                    },
                    onQueueMutated = { cast.onQueueEdited() },
                )
            }
            try {
                withTimeout(5_000) { cast.selectBridgeDevice(deviceA, emptyList(), 0, 0L).join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playFromQueue("ep-a") }.join() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.removeQueued("ep-b") }.join() }
                assertEquals(2, withContext(Dispatchers.Main) { player.mediaItemCount })

                // 1. Undo/restore B while clearQueue awaits Stop ACK -> restoreQueued fires onQueueEdited(), so clear is aborted.
                var clears = 0
                val entered1 = CompletableDeferred<Unit>()
                val gate1 = CompletableDeferred<Unit>()
                stopEntered.set(entered1)
                stopGate.set(gate1)
                val clearing1 = cast.clearQueue {
                    clears++
                    controllerScope.launch(Dispatchers.Main.immediate) { player.clearMediaItems() }
                }
                withTimeout(5_000) { entered1.await() }
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)

                withTimeout(5_000) {
                    withContext(Dispatchers.Main) {
                        queueController.restoreQueued(PodcastQueueRow("ep-b", show1.id, epB.title, show1.title), 1)
                    }.join()
                }
                gate1.complete(Unit)
                withTimeout(5_000) { clearing1.join() }

                assertEquals(0, clears)
                assertFalse(cast.state.value.queueCleared)
                assertFalse(cast.state.value.busy)
                assertTrue(queueController.isEpisodeQueued("ep-b"))
                val idsAfterRestore = withContext(Dispatchers.Main) {
                    (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id") }
                }
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-b", "podcast_ep_ep-c"), idsAfterRestore)

                // 2. Enqueue new episode D while clearQueue awaits Stop ACK -> enqueue fires onQueueEdited(), so D is preserved.
                val entered2 = CompletableDeferred<Unit>()
                val gate2 = CompletableDeferred<Unit>()
                stopEntered.set(entered2)
                stopGate.set(gate2)
                val clearing2 = cast.clearQueue {
                    clears++
                    controllerScope.launch(Dispatchers.Main.immediate) { player.clearMediaItems() }
                }
                withTimeout(5_000) { entered2.await() }
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)

                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.enqueue(epD, next = false) }.join() }
                gate2.complete(Unit)
                withTimeout(5_000) { clearing2.join() }

                assertEquals(0, clears)
                assertFalse(cast.state.value.queueCleared)
                assertFalse(cast.state.value.busy)
                assertTrue(queueController.isEpisodeQueued("ep-d"))
                val idsAfterEnqueue = withContext(Dispatchers.Main) {
                    (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id") }
                }
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-b", "podcast_ep_ep-c", "podcast_ep_ep-d"), idsAfterEnqueue)
            } finally {
                stopGate.get()?.complete(Unit)
                withContext(Dispatchers.Main) {
                    cast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    @Test
    fun autoAdvanceReordersFromABCtoACBDuringGetBAndPlaysC() = RegressionFixture().use { fixture ->
        runBlocking {
            val epA = episodeTrack("ep-a", "A", 1_200_000L)
            val epB = episodeTrack("ep-b", "B", 1_200_000L)
            val epC = episodeTrack("ep-c", "C", 1_200_000L)
            val enteredGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val gateGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<String>()
            val liveQueue = AtomicReference(CastQueue(listOf(epA, epB, epC), 0, listOf("id-a", "id-b", "id-c")))
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-b") {
                                enteredGetB.get()?.complete(Unit)
                                gateGetB.get()?.let { runBlocking { it.await() } }
                            }
                            val pos = if (id == "ep-c") 150L else 0L
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, pos, 1200)))
                        }
                        writes += id
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(
                context = fixture.context,
                repository = fixture.repository,
                scope = this,
                podcastProgress = progress,
                liveQueueProvider = { liveQueue.get() },
            ) {}
            try {
                cast.selectBridgeDevice(deviceA, liveQueue.get().tracks, 0, 0L, liveQueue.get().entryIds).join()
                withTimeout(5_000) { commands.receive() }

                // 1. Reorder [A, B, C] -> [A, C, B] while GET B is in-flight (without calling onQueueEdited()).
                val getB1Entered = CompletableDeferred<Unit>()
                val getB1Gate = CompletableDeferred<Unit>()
                enteredGetB.set(getB1Entered)
                gateGetB.set(getB1Gate)
                cast.step(1, automatic = true)
                withTimeout(5_000) { getB1Entered.await() }

                liveQueue.set(CastQueue(listOf(epA, epC, epB), 0, listOf("id-a", "id-c", "id-b")))
                getB1Gate.complete(Unit)

                val cmd1 = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", cmd1.action)
                assertEquals(listOf(epA.id, epC.id, epB.id), cmd1.trackIds)
                assertEquals(1, cmd1.startIndex)
                assertEquals(150_000L, cmd1.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                assertEquals(progress.sessionId("ep-c"), cast.state.value.podcastSessionId)
                assertFalse("ep-b" in writes)

                // 2. Reorder [A, B, C] -> [A, C, B] via onQueueEdited() while GET B is in-flight -> cancels B and switches to C.
                writes.clear()
                liveQueue.set(CastQueue(listOf(epA, epB, epC), 0, listOf("id-a", "id-b", "id-c")))
                assertTrue(cast.selectQueueItem(liveQueue.get().tracks, 0, 0L, liveQueue.get().entryIds))
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }

                val getB2Entered = CompletableDeferred<Unit>()
                val getB2Gate = CompletableDeferred<Unit>()
                enteredGetB.set(getB2Entered)
                gateGetB.set(getB2Gate)
                cast.step(1, automatic = true)
                withTimeout(5_000) { getB2Entered.await() }

                liveQueue.set(CastQueue(listOf(epA, epC, epB), 0, listOf("id-a", "id-c", "id-b")))
                cast.onQueueEdited()
                val cmd2 = withTimeout(5_000) { commands.receive() }
                getB2Gate.complete(Unit)
                assertEquals("play_queue", cmd2.action)
                assertEquals(listOf(epA.id, epC.id, epB.id), cmd2.trackIds)
                assertEquals(1, cmd2.startIndex)
                assertEquals(150_000L, cmd2.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                assertFalse("ep-b" in writes)
            } finally {
                gateGetB.get()?.complete(Unit)
                cast.close()
            }
        }
    }

    @Test
    fun manualStepDeletesBDuringGetBAndNeverDispatchesPlayQueueB() = RegressionFixture().use { fixture ->
        runBlocking {
            val epA = episodeTrack("ep-a", "A", 1_200_000L)
            val epB = episodeTrack("ep-b", "B", 1_200_000L)
            val epC = episodeTrack("ep-c", "C", 1_200_000L)
            val enteredGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val gateGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<String>()
            val liveQueue = AtomicReference(CastQueue(listOf(epA, epB, epC), 0, listOf("id-a", "id-b", "id-c")))
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-b") {
                                enteredGetB.get()?.complete(Unit)
                                gateGetB.get()?.let { runBlocking { it.await() } }
                            }
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, 90, 1200)))
                        }
                        writes += id
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(
                context = fixture.context,
                repository = fixture.repository,
                scope = this,
                podcastProgress = progress,
                liveQueueProvider = { liveQueue.get() },
            ) {}
            try {
                cast.selectBridgeDevice(deviceA, liveQueue.get().tracks, 0, 0L, liveQueue.get().entryIds).join()
                withTimeout(5_000) { commands.receive() }
                val sessionA = checkNotNull(progress.sessionId("ep-a"))

                // 1. Delete B while manual step(1) GET B is in-flight (without calling onQueueEdited()).
                val getB1Entered = CompletableDeferred<Unit>()
                val getB1Gate = CompletableDeferred<Unit>()
                enteredGetB.set(getB1Entered)
                gateGetB.set(getB1Gate)
                cast.step(1)
                withTimeout(5_000) { getB1Entered.await() }

                liveQueue.set(CastQueue(listOf(epA, epC), 0, listOf("id-a", "id-c")))
                getB1Gate.complete(Unit)

                assertNull(withTimeoutOrNull(300) { commands.receive() })
                assertFalse(cast.state.value.busy)
                assertFalse(progress.owns("ep-b"))
                assertTrue("ep-b" !in writes)
                assertEquals(sessionA, progress.sessionId("ep-a"))
                assertEquals(sessionA, cast.state.value.podcastSessionId)

                // 2. Delete B while manual step(1) GET B is in-flight AND fire onQueueEdited().
                liveQueue.set(CastQueue(listOf(epA, epB, epC), 0, listOf("id-a", "id-b", "id-c")))
                assertTrue(cast.selectQueueItem(liveQueue.get().tracks, 0, 0L, liveQueue.get().entryIds))
                withTimeout(5_000) { commands.receive() }
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                val sessionA2 = checkNotNull(progress.sessionId("ep-a"))

                val getB2Entered = CompletableDeferred<Unit>()
                val getB2Gate = CompletableDeferred<Unit>()
                enteredGetB.set(getB2Entered)
                gateGetB.set(getB2Gate)
                cast.step(1)
                withTimeout(5_000) { getB2Entered.await() }

                liveQueue.set(CastQueue(listOf(epA, epC), 0, listOf("id-a", "id-c")))
                cast.onQueueEdited()
                getB2Gate.complete(Unit)

                assertNull(withTimeoutOrNull(300) { commands.receive() })
                assertFalse(cast.state.value.busy)
                assertFalse(progress.owns("ep-b"))
                assertTrue("ep-b" !in writes)
                assertEquals(sessionA2, progress.sessionId("ep-a"))
                assertEquals(sessionA2, cast.state.value.podcastSessionId)
            } finally {
                gateGetB.get()?.complete(Unit)
                cast.close()
            }
        }
    }

    @Test
    fun realReorderPendingUpdatesLiveQueueBeforePutReturnsAndAdvancesToC() = RegressionFixture().use { fixture ->
        runBlocking {
            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val epA = PodcastEpisode("ep-a", show1.id, "ga", "Ep A", audioUrl = "https://example.invalid/a.mp3", durationSeconds = 1200)
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epC = PodcastEpisode("ep-c", show1.id, "gc", "Ep C", audioUrl = "https://example.invalid/c.mp3", durationSeconds = 1200)
            val episodes = mapOf("ep-a" to epA, "ep-b" to epB, "ep-c" to epC)
            val rowA = PodcastQueueRow("ep-a", show1.id, epA.title, show1.title)
            val rowB = PodcastQueueRow("ep-b", show1.id, epB.title, show1.title)
            val rowC = PodcastQueueRow("ep-c", show1.id, epC.title, show1.title)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-a", "manual"), PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                ),
            )
            val enteredGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val gateGetB = AtomicReference<CompletableDeferred<Unit>?>(null)
            val enteredGetC = AtomicReference<CompletableDeferred<Unit>?>(null)
            val gateGetC = AtomicReference<CompletableDeferred<Unit>?>(null)
            val putEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val putGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val putStatus = AtomicInteger(200)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val writes = CopyOnWriteArrayList<String>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            putEntered.get()?.complete(Unit)
                            putGate.get()?.let { runBlocking { it.await() } }
                            if (putStatus.get() == 409) {
                                return@respond json(
                                    fixture.gson.toJson(
                                        PodcastQueueConflictEnvelope(
                                            PodcastQueueConflictDetail("podcast_queue_conflict", serverQueue.get()),
                                        ),
                                    ),
                                    409,
                                )
                            }
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epA, epB, epC))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            if (id == "ep-b") {
                                enteredGetB.get()?.complete(Unit)
                                gateGetB.get()?.let { runBlocking { it.await() } }
                            } else if (id == "ep-c") {
                                enteredGetC.get()?.complete(Unit)
                                gateGetC.get()?.let { runBlocking { it.await() } }
                            }
                            val pos = when (id) {
                                "ep-b" -> 90L
                                "ep-c" -> 150L
                                else -> 0L
                            }
                            return@respond json(fixture.gson.toJson(EpisodeProgress(id, 1, "other", "tablet", 1, pos, 1200)))
                        }
                        writes += id
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        json(fixture.gson.toJson(EpisodeProgress(id, 2, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            var queueSnapshotRows = emptyList<Pair<String, String>>()
            fun rebuildSnapshot() {
                queueSnapshotRows = (0 until player.mediaItemCount).map { i ->
                    val item = player.getMediaItemAt(i)
                    item.mediaId to item.mediaMetadata.extras?.getString("track_id").orEmpty()
                }
            }
            lateinit var cast: CastCoordinator
            lateinit var queueController: PodcastQueueController
            cast = CastCoordinator(
                context = fixture.context,
                repository = fixture.repository,
                scope = controllerScope,
                podcastProgress = progress,
                liveQueueProvider = {
                    val tracks = queueSnapshotRows.map { (_, tid) -> fixture.repository.knownTracks[tid] }
                    CastQueue.fromLocal(tracks, player.currentMediaItemIndex, queueSnapshotRows.map { it.first })
                },
            ) {}
            queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    activeEpisodeId = { cast.state.value.displayedTrack(null)?.podcastEpisodeId },
                    startPlaybackWithContext = { tracks, index, pos, _, items, followsQueue, onCommitted ->
                        tracks.forEach { fixture.repository.rememberPlaybackTrack(it) }
                        val targetEpId = tracks.getOrNull(index)?.podcastEpisodeId
                        val entryStillPresent: (() -> Boolean)? = if (followsQueue && targetEpId != null) {
                            { queueController.isEpisodeQueued(targetEpId) }
                        } else null
                        cast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            entryStillPresent = entryStillPresent,
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                                rebuildSnapshot()
                            },
                        )
                    },
                    onQueueMutated = {
                        rebuildSnapshot()
                        cast.onQueueEdited()
                    },
                )
            }
            try {
                // 1. Real reorderPending([A, C, B]) while GET B is in-flight and replacePodcastQueue PUT is blocked:
                // live player & queueSnapshot must update before PUT resolves so auto-advance drops B and plays C.
                withTimeout(5_000) { cast.selectBridgeDevice(deviceA, emptyList(), 0, 0L).join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playFromQueue("ep-a") }.join() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
                assertTrue(withContext(Dispatchers.Main) { queueController.followsQueue() })

                val getBEntered = CompletableDeferred<Unit>()
                val getBGate = CompletableDeferred<Unit>()
                enteredGetB.set(getBEntered)
                gateGetB.set(getBGate)
                withContext(Dispatchers.Main) { cast.step(1, automatic = true) }
                withTimeout(5_000) { getBEntered.await() }

                val putStarted = CompletableDeferred<Unit>()
                val putDeferred = CompletableDeferred<Unit>()
                putEntered.set(putStarted)
                putGate.set(putDeferred)
                val reorderJob = withContext(Dispatchers.Main) { queueController.reorderPending(listOf(rowA, rowC, rowB)) }
                withTimeout(5_000) { putStarted.await() }

                val liveOrderBeforePut = withContext(Dispatchers.Main) {
                    (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id") }
                }
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-c", "podcast_ep_ep-b"), liveOrderBeforePut)

                getBGate.complete(Unit)

                val nextCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", nextCmd.action)
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-c", "podcast_ep_ep-b"), nextCmd.trackIds)
                assertEquals(1, nextCmd.startIndex)
                assertEquals(150_000L, nextCmd.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                assertFalse(putDeferred.isCompleted)
                assertTrue(writes.none { it == "ep-b" })
                assertTrue(progress.owns("ep-c"))
                assertEquals(progress.sessionId("ep-c"), cast.state.value.podcastSessionId)

                putDeferred.complete(Unit)
                withTimeout(5_000) { reorderJob.join() }
                assertFalse(cast.state.value.busy)
                assertNull(withTimeoutOrNull(250) { commands.receive() })
                val liveOrderAfterPut = withContext(Dispatchers.Main) {
                    (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id") }
                }
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-c", "podcast_ep_ep-b"), liveOrderAfterPut)

                // 2. 409 conflict rollback via resolveConflict(USE_SERVER) restores [A, B, C] synchronously and redirects auto-advance to B.
                enteredGetB.set(null)
                gateGetB.set(null)
                putEntered.set(null)
                putGate.set(null)
                writes.clear()
                serverQueue.set(
                    PodcastQueueSnapshot(
                        version = 10,
                        items = listOf(PodcastQueueItem("ep-a", "manual"), PodcastQueueItem("ep-b", "manual"), PodcastQueueItem("ep-c", "manual")),
                    ),
                )
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playFromQueue("ep-a") }.join() }
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }

                putStatus.set(409)
                withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.reorderPending(listOf(rowA, rowC, rowB)) }.join() }
                assertNotNull(queueController.state.value.conflict)
                val reorderedOrder = withContext(Dispatchers.Main) {
                    (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id") }
                }
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-c", "podcast_ep_ep-b"), reorderedOrder)

                val getCEntered = CompletableDeferred<Unit>()
                val getCGate = CompletableDeferred<Unit>()
                enteredGetC.set(getCEntered)
                gateGetC.set(getCGate)
                withContext(Dispatchers.Main) { cast.step(1, automatic = true) }
                withTimeout(5_000) { getCEntered.await() }

                withTimeout(5_000) {
                    withContext(Dispatchers.Main) { queueController.resolveConflict(PodcastQueueConflictChoice.USE_SERVER) }.join()
                }
                getCGate.complete(Unit)

                val rollbackCmd = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", rollbackCmd.action)
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-b", "podcast_ep_ep-c"), rollbackCmd.trackIds)
                assertEquals(1, rollbackCmd.startIndex)
                assertEquals(90_000L, rollbackCmd.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 1 } }
                val rolledBackOrder = withContext(Dispatchers.Main) {
                    (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getString("track_id") }
                }
                assertEquals(listOf("podcast_ep_ep-a", "podcast_ep_ep-b", "podcast_ep_ep-c"), rolledBackOrder)
                assertTrue(progress.owns("ep-b"))
                assertTrue(writes.none { it == "ep-c" })
            } finally {
                gateGetB.get()?.complete(Unit)
                gateGetC.get()?.complete(Unit)
                putGate.get()?.complete(Unit)
                withContext(Dispatchers.Main) {
                    cast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    @Test
    fun pendingStopObservedStoppedThenNodeOfflineAndStopFailureFlushesForcedProgressOnce() = RegressionFixture().use { fixture ->
        runBlocking {
            val ep = episodeTrack("ep-offline-stop", "Offline Stop", 1_800_000L)
            val serverState = AtomicReference(EpisodeProgress("ep-offline-stop", durationSeconds = 1800))
            val writes = CopyOnWriteArrayList<PodcastProgressUpdate>()
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val stopEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val stopGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(cmd)
                        if (cmd.action == "stop") {
                            stopEntered.get()?.complete(Unit)
                            stopGate.get()?.let { runBlocking { it.await() } }
                            return@respond MockResponse().setResponseCode(502)
                        }
                        json("""{"ok":true}""")
                    }
                    path.endsWith("/progress") -> {
                        if (request.method == "GET") return@respond json(fixture.gson.toJson(serverState.get()))
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += u
                        val cur = serverState.get()
                        val tailAllowance = ((u.durationSeconds * 5) / 100).coerceIn(30L, 120L)
                        val completed = cur.completed || (u.event in listOf("pause", "stop", "ended") && u.positionSeconds >= u.durationSeconds - tailAllowance)
                        val next = EpisodeProgress("ep-offline-stop", cur.version + 1, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds, completed)
                        serverState.set(next)
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            val binding = CastSessionBinding().apply { coordinator.value = cast }
            val local = withContext(Dispatchers.Main) {
                ExoPlayer.Builder(fixture.context).build().apply {
                    setMediaItem(
                        MediaItem.Builder().setMediaId("id-offline").setUri("https://example.invalid/ep")
                            .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                                putString("track_id", ep.id)
                            }).build()).build(),
                    )
                }
            }
            val sessionPlayer = withContext(Dispatchers.Main) {
                CastSessionPlayer(local, binding, { true }) { id -> ep.takeIf { it.id == id } }
            }
            val emittedCheckpoints = CopyOnWriteArrayList<CastPodcastCheckpoint>()
            val collector = launch {
                cast.state.castPodcastCheckpoints().collect { report ->
                    emittedCheckpoints += report
                    if (report.sessionId != null && progress.sessionId(report.episodeId) == report.sessionId) {
                        progress.checkpoint(report.episodeId, report.positionMs, report.durationMs, report.event, force = report.force)
                    }
                }
            }
            try {
                cast.selectBridgeDevice(deviceA, listOf(ep), 0, 0L, listOf("id-offline")).join()
                assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", ep.id, 1_740_000L, 1_800_000L, queueIndex = 0)),
                    ),
                )
                withTimeout(5_000) { while (emittedCheckpoints.none { it.positionMs == 1_740_000L }) delay(20) }
                withTimeout(5_000) { while (writes.none { it.event == "play" }) delay(20) }

                // 1. Trigger stop (pending, held to return 502).
                val entered = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                stopEntered.set(entered)
                stopGate.set(gate)
                withContext(Dispatchers.Main) { sessionPlayer.stop() }
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
                withTimeout(5_000) { entered.await() }

                // 2. Speaker emits non-ended stopped at 1750s while stopPending is true.
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", ep.id, 1_750_000L, 1_800_000L, stopReason = null)),
                    ),
                )
                delay(120)
                assertTrue(cast.state.value.stopPending)
                assertFalse(cast.state.value.explicitStop)
                assertTrue(writes.none { it.event == "stop" || it.positionSeconds == 1750L })

                // 3. Node goes offline (activeState becomes null), then Stop returns 502.
                cast.applyBridgeSnapshot(CastSnapshot(listOf(node.copy(online = false)), emptyList()))
                gate.complete(Unit)

                withTimeout(5_000) { cast.state.first { !it.busy && !it.stopPending } }
                withTimeout(5_000) {
                    while (writes.none { it.event == "progress" && it.positionSeconds == 1750L }) delay(20)
                }

                // Reconnect snapshot reporting stopped @ 1750s must not duplicate the flushed checkpoint.
                cast.applyBridgeSnapshot(
                    CastSnapshot(
                        listOf(node),
                        listOf(deviceA),
                        mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "stopped", ep.id, 1_750_000L, 1_800_000L, stopReason = null)),
                    ),
                )
                delay(150)

                assertEquals(1, emittedCheckpoints.count { it.event == "progress" && it.force && it.positionMs == 1_750_000L })
                assertEquals(0, emittedCheckpoints.count { it.event == "stop" })
                assertEquals(1, writes.count { it.event == "progress" && it.positionSeconds == 1750L })
                assertEquals(0, writes.count { it.event == "stop" })
                assertFalse(serverState.get().completed)
                assertFalse(cast.state.value.busy)
                assertFalse(cast.state.value.stopPending)
                assertFalse(cast.state.value.explicitStop)
            } finally {
                stopGate.get()?.complete(Unit)
                collector.cancel()
                cast.close()
                withContext(Dispatchers.Main) { local.release() }
            }
        }
    }

    private class PausedSeekSwitchEnv(
        val progress: PodcastProgress,
        val cast: CastCoordinator,
        val queueController: PodcastQueueController,
        val epATrack: Track,
        val epBTrack: Track,
        val commands: Channel<CastCommandRequest>,
        val receivedCommands: CopyOnWriteArrayList<CastCommandRequest>,
        val writes: CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>,
        val serverProgress: ConcurrentHashMap<String, EpisodeProgress>,
        val emittedCheckpoints: CopyOnWriteArrayList<CastPodcastCheckpoint>,
        private val playEntered: AtomicReference<CompletableDeferred<Unit>?>,
        private val playGate: AtomicReference<CompletableDeferred<Unit>?>,
        private val pendingGate: AtomicReference<CompletableDeferred<Unit>?>,
    ) {
        suspend fun startPausedA(): String {
            withTimeout(5_000) { cast.selectBridgeDevice(deviceA, emptyList(), 0, 0L).join() }
            withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.refresh() }.join() }
            withTimeout(5_000) { withContext(Dispatchers.Main) { queueController.playFromQueue("ep-a") }.join() }
            assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
            withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue?.index == 0 } }
            cast.applyBridgeSnapshot(
                CastSnapshot(
                    listOf(node),
                    listOf(deviceA),
                    mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", epATrack.id, 60_000L, 1_200_000L, queueIndex = 0)),
                ),
            )
            cast.applyBridgeSnapshot(
                CastSnapshot(
                    listOf(node),
                    listOf(deviceA),
                    mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "paused", epATrack.id, 60_000L, 1_200_000L, queueIndex = 0)),
                ),
            )
            withTimeout(5_000) { cast.state.first { it.activeState?.let { s -> s.state == "paused" && s.trackId == epATrack.id } == true } }
            withTimeout(5_000) { while (writes.none { it.first == "ep-a" && it.second.event == "pause" && it.second.positionSeconds == 60L }) delay(20) }
            return checkNotNull(progress.sessionId("ep-a"))
        }

        suspend fun startGatedPlayB() {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            playEntered.set(entered)
            playGate.set(gate)
            pendingGate.set(gate)
            withContext(Dispatchers.Main) { queueController.playFromQueue("ep-b") }
            withTimeout(5_000) { entered.await() }
            assertEquals("play_queue", withTimeout(5_000) { commands.receive() }.action)
            assertTrue(cast.state.value.busy)
        }

        fun releasePlayB() {
            val gate = pendingGate.getAndSet(null)
            playEntered.set(null)
            playGate.set(null)
            gate?.complete(Unit)
        }
    }

    private fun runPausedSeekSwitchFixture(
        epBInitialPositionSeconds: Long = 120L,
        block: suspend (PausedSeekSwitchEnv) -> Unit,
    ) = RegressionFixture().use { fixture ->
        runBlocking {
            val show1 = PodcastSummary("show-1", "Show 1", feedUrl = "https://example.invalid/feed1")
            val epA = PodcastEpisode("ep-a", show1.id, "ga", "Ep A", audioUrl = "https://example.invalid/a.mp3", durationSeconds = 1200)
            val epB = PodcastEpisode("ep-b", show1.id, "gb", "Ep B", audioUrl = "https://example.invalid/b.mp3", durationSeconds = 1200)
            val epATrack = epA.toTrack(show1)
            val epBTrack = epB.toTrack(show1)
            val episodes = mapOf("ep-a" to epA, "ep-b" to epB)
            val serverQueue = AtomicReference(
                PodcastQueueSnapshot(
                    version = 1,
                    items = listOf(PodcastQueueItem("ep-a", "manual"), PodcastQueueItem("ep-b", "manual")),
                ),
            )
            val serverProgress = ConcurrentHashMap<String, EpisodeProgress>(
                mapOf(
                    "ep-a" to EpisodeProgress("ep-a", 1, "other", "tablet", 1, 0, 1200),
                    "ep-b" to EpisodeProgress("ep-b", 1, "other", "tablet", 1, epBInitialPositionSeconds, 1200),
                ),
            )
            val playEntered = AtomicReference<CompletableDeferred<Unit>?>(null)
            val playGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val pendingGate = AtomicReference<CompletableDeferred<Unit>?>(null)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val receivedCommands = CopyOnWriteArrayList<CastCommandRequest>()
            val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
            fixture.respond { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/v1/podcasts/resume-mode" -> json("""{"resume_mode":"auto"}""")
                    path == "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(deviceA))))
                    path == "/api/v1/cast/commands" -> {
                        val cmd = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        receivedCommands += cmd
                        commands.trySend(cmd)
                        if (cmd.action == "play_queue") {
                            val targetId = cmd.trackIds?.getOrNull(cmd.startIndex ?: -1)
                            if (targetId == epBTrack.id) {
                                playEntered.get()?.complete(Unit)
                                playGate.get()?.let { runBlocking { it.await() } }
                            }
                        }
                        json("""{"ok":true}""")
                    }
                    path == "/api/v1/podcasts/queue" -> {
                        if (request.method == "PUT") {
                            val body = com.google.gson.JsonParser.parseString(request.body.readUtf8()).asJsonObject
                            val items = body.getAsJsonArray("items").map {
                                PodcastQueueItem(it.asJsonObject.get("episode_id").asString, it.asJsonObject.get("origin").asString)
                            }
                            serverQueue.set(PodcastQueueSnapshot(serverQueue.get().version + 1, items = items))
                        }
                        json(fixture.gson.toJson(serverQueue.get()))
                    }
                    path == "/api/v1/podcasts/queue/preferences" -> json(fixture.gson.toJson(PodcastQueuePreferences()))
                    path == "/api/v1/podcasts/${show1.id}" -> json(fixture.gson.toJson(PodcastDetail(show1, listOf(epA, epB))))
                    path.startsWith("/api/v1/podcasts/episodes/") && !path.endsWith("/progress") -> {
                        val id = path.substringAfterLast('/')
                        episodes[id]?.let { json(fixture.gson.toJson(it)) } ?: MockResponse().setResponseCode(404)
                    }
                    path.endsWith("/progress") -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/')
                        if (request.method == "GET") {
                            return@respond json(fixture.gson.toJson(serverProgress[id] ?: EpisodeProgress(id, 1, "other", "tablet", 1, 0, 1200)))
                        }
                        val u = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                        writes += id to u
                        val next = serverProgress.compute(id) { _, cur ->
                            val version = (cur?.version ?: 0L) + 1L
                            EpisodeProgress(id, version, u.sessionId, u.deviceId, u.sequence, u.positionSeconds, u.durationSeconds)
                        }!!
                        json(fixture.gson.toJson(next))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val player = withContext(Dispatchers.Main) { ExoPlayer.Builder(fixture.context).build() }
            val cast = CastCoordinator(fixture.context, fixture.repository, controllerScope, progress) {}
            lateinit var queueController: PodcastQueueController
            queueController = withContext(Dispatchers.Main) {
                PodcastQueueController(
                    repository = fixture.repository,
                    settings = AppSettings(fixture.context),
                    context = fixture.context,
                    scope = controllerScope,
                    deviceId = { "dev" },
                    player = { player },
                    prepareAdvance = {},
                    startPlayback = { _, _, _, _, _ -> },
                    requireOwner = {},
                    positions = { emptyMap() },
                    activeEpisodeId = { cast.state.value.displayedTrack(null)?.podcastEpisodeId },
                    startPlaybackWithContext = { tracks, index, pos, _, items, followsQueue, onCommitted ->
                        tracks.forEach { fixture.repository.rememberPlaybackTrack(it) }
                        val targetEpId = tracks.getOrNull(index)?.podcastEpisodeId
                        val entryStillPresent: (() -> Boolean)? = if (followsQueue && targetEpId != null) {
                            { queueController.isEpisodeQueued(targetEpId) }
                        } else null
                        cast.selectQueueItem(
                            queue = tracks,
                            index = index,
                            positionMs = pos ?: 0L,
                            entryIds = items.map { it.mediaId },
                            entryStillPresent = entryStillPresent,
                            onCommitted = {
                                onCommitted()
                                player.setMediaItems(items, index, pos ?: 0L)
                                player.prepare()
                            },
                        )
                    },
                    onQueueMutated = { cast.onQueueEdited() },
                )
            }
            val emittedCheckpoints = CopyOnWriteArrayList<CastPodcastCheckpoint>()
            val collector = launch {
                cast.state.castPodcastCheckpoints().collect { report ->
                    emittedCheckpoints += report
                    if (report.sessionId != null && progress.sessionId(report.episodeId) == report.sessionId) {
                        progress.checkpoint(report.episodeId, report.positionMs, report.durationMs, report.event, force = report.force)
                    }
                }
            }
            try {
                block(
                    PausedSeekSwitchEnv(
                        progress = progress,
                        cast = cast,
                        queueController = queueController,
                        epATrack = epATrack,
                        epBTrack = epBTrack,
                        commands = commands,
                        receivedCommands = receivedCommands,
                        writes = writes,
                        serverProgress = serverProgress,
                        emittedCheckpoints = emittedCheckpoints,
                        playEntered = playEntered,
                        playGate = playGate,
                        pendingGate = pendingGate,
                    ),
                )
            } finally {
                playGate.get()?.complete(Unit)
                pendingGate.get()?.complete(Unit)
                collector.cancel()
                withContext(Dispatchers.Main) {
                    cast.close()
                    controllerScope.cancel()
                    player.release()
                }
            }
        }
    }

    @Test
    fun pausedPodcastSeekDuringInFlightQueueSwitchReconcilesBWhenSnapshotArrivesLater() =
        runPausedSeekSwitchFixture { env ->
            env.startPausedA()
            env.startGatedPlayB()

            withContext(Dispatchers.Main) { env.cast.seek(300_000L) }
            env.releasePlayB()

            assertNull(withTimeoutOrNull(300) { env.commands.receive() })
            withTimeout(5_000) {
                env.cast.state.first { !it.busy && it.activeQueue?.let { q -> q.tracks.getOrNull(q.index)?.id } == env.epBTrack.id }
            }
            assertTrue(env.progress.owns("ep-b"))
            val sessionB = checkNotNull(env.progress.sessionId("ep-b"))
            assertEquals(sessionB, env.cast.state.value.podcastSessionId)
            assertEquals(env.epBTrack.id, env.cast.state.value.activeQueue?.let { it.tracks[it.index].id })
            assertTrue(withContext(Dispatchers.Main) { env.queueController.followsQueue() })
            assertTrue(env.receivedCommands.none { it.action == "seek" })
            assertTrue(env.writes.none { it.first == "ep-a" && it.second.event == "seek" })
            assertTrue(env.writes.none { it.second.positionSeconds == 300L })

            withTimeout(5_000) { while (env.writes.none { it.first == "ep-b" && it.second.event == "play" }) delay(20) }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
            env.cast.applyBridgeSnapshot(
                CastSnapshot(
                    listOf(node),
                    listOf(deviceA),
                    mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", env.epBTrack.id, 150_000L, 1_200_000L, queueIndex = 1)),
                ),
            )
            withTimeout(5_000) {
                while (env.writes.none { it.first == "ep-b" && it.second.event == "progress" && it.second.positionSeconds == 150L && it.second.sessionId == sessionB }) {
                    delay(20)
                }
            }

            env.cast.applyBridgeSnapshot(
                CastSnapshot(
                    listOf(node),
                    listOf(deviceA),
                    mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "paused", env.epBTrack.id, 150_000L, 1_200_000L, queueIndex = 1)),
                ),
            )
            withTimeout(5_000) { env.cast.state.first { it.activeState?.let { s -> s.state == "paused" && s.trackId == env.epBTrack.id } == true } }
            withTimeout(5_000) { while (env.writes.none { it.first == "ep-b" && it.second.event == "pause" && it.second.positionSeconds == 150L }) delay(20) }

            withContext(Dispatchers.Main) { env.cast.setPlaying(true, listOf(env.epATrack, env.epBTrack), 1, 150_000L) }
            val resumeCmd = withTimeout(5_000) { env.commands.receive() }
            assertEquals("resume", resumeCmd.action)
            withTimeout(5_000) { env.cast.state.first { !it.busy } }
            assertTrue(env.receivedCommands.none { it.action == "seek" })
            assertTrue(env.writes.none { it.first == "ep-a" && it.second.event == "seek" })
        }

    @Test
    fun pausedPodcastSeekDuringInFlightQueueSwitchReconcilesBWhenSnapshotArrivesEarly() =
        runPausedSeekSwitchFixture { env ->
            env.startPausedA()
            env.startGatedPlayB()

            withContext(Dispatchers.Main) { env.cast.seek(300_000L) }
            env.cast.applyBridgeSnapshot(
                CastSnapshot(
                    listOf(node),
                    listOf(deviceA),
                    mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", env.epBTrack.id, 135_000L, 1_200_000L, queueIndex = 1)),
                ),
            )
            env.releasePlayB()

            assertNull(withTimeoutOrNull(300) { env.commands.receive() })
            withTimeout(5_000) {
                env.cast.state.first { !it.busy && it.podcastSessionId != null && it.podcastSessionId == env.progress.sessionId("ep-b") }
            }
            assertTrue(env.progress.owns("ep-b"))
            val sessionB = checkNotNull(env.progress.sessionId("ep-b"))
            assertEquals(sessionB, env.cast.state.value.podcastSessionId)
            assertEquals(env.epBTrack.id, env.cast.state.value.activeQueue?.let { it.tracks[it.index].id })
            assertEquals(env.epBTrack.id, env.cast.state.value.activeState?.trackId)
            assertEquals("playing", env.cast.state.value.activeState?.state)
            assertTrue(env.receivedCommands.none { it.action == "seek" })
            assertTrue(env.writes.none { it.first == "ep-a" && it.second.event == "seek" })
            assertTrue(env.writes.none { it.second.positionSeconds == 300L })

            withTimeout(5_000) { while (env.writes.none { it.first == "ep-b" && it.second.event == "play" }) delay(20) }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
            env.cast.applyBridgeSnapshot(
                CastSnapshot(
                    listOf(node),
                    listOf(deviceA),
                    mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", env.epBTrack.id, 165_000L, 1_200_000L, queueIndex = 1)),
                ),
            )
            withTimeout(5_000) {
                while (env.writes.none { it.first == "ep-b" && it.second.event == "progress" && it.second.positionSeconds == 165L && it.second.sessionId == sessionB }) {
                    delay(20)
                }
            }
        }

    @Test
    fun pausedPodcastSeekAfterDeletingInFlightBSendsSingleCompensatoryStop() =
        runPausedSeekSwitchFixture { env ->
            val sessionA = env.startPausedA()
            env.startGatedPlayB()

            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.removeQueued("ep-b") }.join() }
            assertFalse(env.queueController.isEpisodeQueued("ep-b"))

            withContext(Dispatchers.Main) { env.cast.seek(300_000L) }
            env.releasePlayB()

            assertEquals("stop", withTimeout(5_000) { env.commands.receive() }.action)
            withTimeout(5_000) { env.cast.state.first { !it.busy } }
            assertNull(withTimeoutOrNull(300) { env.commands.receive() })
            assertEquals(1, env.receivedCommands.count { it.action == "stop" })
            assertTrue(env.receivedCommands.none { it.action == "seek" })
            assertTrue(env.writes.none { it.first == "ep-a" && it.second.event == "seek" })
            assertTrue(env.writes.none { it.second.positionSeconds == 300L })
            assertFalse(env.progress.owns("ep-b"))
            assertTrue(env.writes.none { it.first == "ep-b" })
            assertEquals(sessionA, env.progress.sessionId("ep-a"))
            assertEquals(sessionA, env.cast.state.value.podcastSessionId)
        }

    @Test
    fun explicitSeekToZeroBeforeFirstDeviceStateReportPreservesZeroAcrossFirstSse() =
        runPausedSeekSwitchFixture(epBInitialPositionSeconds = 180L) { env ->
            env.startPausedA()
            env.writes.clear()
            env.emittedCheckpoints.clear()

            withTimeout(5_000) { withContext(Dispatchers.Main) { env.queueController.playFromQueue("ep-b") }.join() }
            val playCmd = withTimeout(5_000) { env.commands.receive() }
            assertEquals("play_queue", playCmd.action)
            assertEquals(1, playCmd.startIndex)
            assertEquals(180_000L, playCmd.positionMs)
            assertEquals(env.epBTrack.id, playCmd.trackIds?.getOrNull(playCmd.startIndex ?: -1))

            withTimeout(5_000) {
                env.cast.state.first { !it.busy && it.activeQueue?.let { q -> q.tracks.getOrNull(q.index)?.id } == env.epBTrack.id }
            }
            assertNull(env.cast.state.value.activeState)
            val sessionB = checkNotNull(env.progress.sessionId("ep-b"))
            assertEquals(sessionB, env.cast.state.value.podcastSessionId)
            withTimeout(5_000) {
                while (env.writes.none { it.first == "ep-b" && it.second.event == "play" && it.second.positionSeconds == 180L }) {
                    delay(20)
                }
            }
            assertEquals(180L, env.serverProgress["ep-b"]?.positionSeconds)

            withContext(Dispatchers.Main) { env.cast.seek(0L) }
            val seekCmd = withTimeout(5_000) { env.commands.receive() }
            assertEquals("seek", seekCmd.action)
            assertEquals(0L, seekCmd.positionMs)
            withTimeout(5_000) { env.cast.state.first { !it.busy } }

            assertNull(env.cast.state.value.activeState)
            assertEquals(0L, env.cast.state.value.explicitSeekMs)
            assertEquals("podcast_ep_ep-b", env.cast.state.value.confirmedZeroTrackId)
            withTimeout(5_000) {
                while (env.writes.none { it.first == "ep-b" && it.second.event == "seek" && it.second.positionSeconds == 0L && it.second.sessionId == sessionB }) {
                    delay(20)
                }
            }
            assertTrue(env.writes.none { it.first == "ep-a" })
            assertEquals(0L, env.serverProgress["ep-b"]?.positionSeconds)

            env.cast.applyBridgeSnapshot(
                CastSnapshot(
                    listOf(node),
                    listOf(deviceA),
                    mapOf(deviceA.targetId to CastPlaybackState(node.id, deviceA.id, deviceA.targetId, "playing", env.epBTrack.id, 0L, 1_200_000L, queueIndex = 1)),
                ),
            )

            withTimeout(5_000) { env.cast.state.first { it.activeState?.let { s -> s.trackId == env.epBTrack.id && s.state == "playing" } == true } }
            assertEquals(0L, env.cast.state.value.activeState?.positionMs)
            assertEquals(0L, env.cast.state.value.recoveryState?.positionMs)
            assertEquals(0L, env.cast.state.value.explicitSeekMs)
            assertEquals("podcast_ep_ep-b", env.cast.state.value.confirmedZeroTrackId)
            withTimeout(5_000) {
                while (env.emittedCheckpoints.none { it.episodeId == "ep-b" && it.positionMs == 0L && it.event == "seek" && it.sessionId == sessionB && it.force }) {
                    delay(20)
                }
            }
            assertEquals(0L, env.serverProgress["ep-b"]?.positionSeconds)
            assertTrue(env.writes.none { it.first == "ep-a" })

            var restoredPosition: Long? = null
            env.cast.selectLocal { _, pos -> restoredPosition = pos }.join()
            assertEquals("stop", withTimeout(5_000) { env.commands.receive() }.action)
            assertEquals(0L, restoredPosition)
        }

    private fun episodeTrack(id: String, title: String, durationMs: Long): Track =
        PodcastEpisode(id, "show", "guid-$id", title, audioUrl = "https://example.invalid/$id.mp3", durationSeconds = (durationMs / 1000).toInt())
            .toTrack(PodcastSummary("show", "Show", feedUrl = "https://example.invalid/feed"))

    private class RegressionFixture : AutoCloseable {
        val context = RuntimeEnvironment.getApplication()
        val gson = networkGson()
        val session = SessionStore(context)
        private val settings = AppSettings(context)
        val cache = ClientCache(context, session, settings)
        val client = ApplicationModule.client(session, cache)
        private val database = Room.inMemoryDatabaseBuilder(context, QueueDatabase::class.java).build()
        val downloads = OfflineDownloads(context, session, client)
        val repository = Repository(context, session, client, database, cache, settings, downloads)
        val server = MockWebServer()

        init {
            AppLanguage.install(context)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            session.configure(server.url("/").toString(), true)
            session.write("wildstring_session=synthetic; Path=/; Max-Age=3600")
            session.bindAccount(Account("audit", "audit", "owner"))
        }

        fun respond(response: (RecordedRequest) -> MockResponse) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = response(request)
            }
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

    private companion object {
        val node = CastNode(id = "node", name = "Node", online = true)
        val deviceA = CastDevice(
            targetId = "node:speaker-a",
            nodeId = "node",
            id = "speaker-a",
            name = "Speaker A",
            capabilities = CastCapabilities(canSeek = true, canPause = true),
        )
        val deviceB = CastDevice(
            targetId = "node:speaker-b",
            nodeId = "node",
            id = "speaker-b",
            name = "Speaker B",
            capabilities = CastCapabilities(canSeek = true, canPause = true),
        )
        fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code)
            .setHeader("Content-Type", "application/json").setBody(body)
    }
}
