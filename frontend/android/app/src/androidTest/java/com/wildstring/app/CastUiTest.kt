package com.wildstring.app

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.cast.DirectDlnaDiscovery
import com.wildstring.app.cast.DlnaDevice
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.CastCapabilities
import com.wildstring.app.data.CastCommandRequest
import com.wildstring.app.data.CastDevice
import com.wildstring.app.data.CastNode
import com.wildstring.app.data.CastPlaybackState
import com.wildstring.app.data.CastSnapshot
import com.wildstring.app.playback.PlaybackService
import com.wildstring.app.ui.MusicViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CastUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val gson = Gson()

    private fun captureScreenshot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: File(
                checkNotNull(instrumentation.targetContext.getExternalFilesDir(null)),
                "cast-shots",
            )
        output.mkdirs()
        compose.waitForIdle()
        instrumentation.uiAutomation.waitForIdle(300, 3_000)
        SystemClock.sleep(200)
        instrumentation.uiAutomation.takeScreenshot()?.let { image ->
            File(output, name).outputStream().use { stream ->
                image.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            image.recycle()
        }
    }

    @Test
    fun podcastCastPreservesEpisodeAndPosition() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        PodcastCastFixture().use { fixture ->
            try {
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) {
                    login.isCompleted && vm.state.value.connected && vm.cast.state.value.bridgeDevices.isNotEmpty() &&
                        compose.runOnIdle { vm.controller != null }
                }
                compose.runOnIdle {
                    InstrumentationRegistry.getArguments().getString("auditTheme")?.let { vm.settings.appearance(it) }
                    vm.play(fixture.tracks, index = 1, autoplay = false)
                }
                compose.waitUntil(15_000) { vm.state.value.current?.id == "podcast_ep_episode-1" && vm.position.value == 3_000L }
                compose.onNodeWithTag("mini-player-cast").assertIsDisplayed()
                compose.onNodeWithTag("mini-player-open").performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("player-cast-button").assertIsDisplayed()
                auditShot("podcast-local")
                compose.onNodeWithTag("player-cast-button").performClick()
                compose.onNodeWithTag("cast-bridge-device-speaker").performScrollTo().performClick()
                compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "playing" }
                val command = fixture.commands.first { it.action == "play_queue" }
                assertTrue(command.trackIds == fixture.tracks.map { it.id } && command.startIndex == 1 && command.positionMs == 3_000L)
                compose.onNodeWithTag("cast-sheet-close").performClick()
                compose.onNodeWithTag("podcast-speed").assertIsEnabled().assertHasClickAction().assertTextContains("1×")
                compose.onNodeWithText(uiString(R.string.cast_fixed_speed)).assertDoesNotExist()
                compose.onNodeWithTag("podcast-controls-more").performClick()
                compose.onNodeWithText(uiString(R.string.podcast_gain_title)).assertIsEnabled().performClick()
                compose.onNodeWithTag("podcast-gain-slider").assertDoesNotExist()
                captureScreenshot("podcast-cast-gain.png")
                SystemClock.sleep(2_000)
                compose.onNodeWithTag("podcast-cast-status").assertIsDisplayed().assertHasClickAction()
                    .assertHeightIsAtLeast(48.dp).assertTextContains(fixture.speaker.name, substring = true)
                compose.waitForIdle()
                auditShot("podcast-cast")
                fixture.playback = fixture.playback.copy(positionMs = 7_000)
                compose.runOnIdle { vm.viewModelScope.launch { vm.cast.refreshBridge() } }
                compose.waitUntil(10_000) { vm.cast.state.value.activeState?.positionMs == 7_000L }
                compose.onNodeWithTag("podcast-play-pause").performClick()
                compose.waitUntil(10_000) { fixture.writes.any { (id, write) ->
                    id == "episode-1" && write.event == "pause" && write.positionSeconds == 7L
                } }
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    captureScreenshot("podcast-cast-$theme.png")
                }
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    compose.waitForIdle()
                    compose.onNodeWithTag("podcast-speed").performClick()
                    compose.onNodeWithText("1.25×").assertDoesNotExist()
                    captureScreenshot("podcast-cast-speed-$theme.png")
                    SystemClock.sleep(2_000) // System Toast spans activity and theme changes.
                }
                compose.onNodeWithTag("podcast-cast-status").performClick()
                compose.onNodeWithTag("cast-option-local").performScrollTo().performClick()
                compose.waitUntil(10_000) { !vm.cast.state.value.isCasting && vm.position.value == 7_000L }
                compose.onNodeWithTag("cast-sheet-close").performClick()
                compose.runOnIdle {
                    assertTrue(vm.controller?.currentMediaItemIndex == 1)
                    assertTrue(vm.state.value.queue.map { it.trackId } == fixture.tracks.map { it.id })
                    assertFalse(vm.controller!!.playWhenReady)
                }
            } finally {
                compose.runOnIdle {
                    vm.cast.reset()
                    vm.settings.appearance("system")
                    vm.controller?.clearMediaItems()
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    internal class StallingSpeaker : Dispatcher(), AutoCloseable {
        val rejectSeek = AtomicBoolean(false)
        val rejectPlay = AtomicBoolean(false)
        val playCount = AtomicLong()
        val unfreezeOnPlay = AtomicLong()
        val targets = CopyOnWriteArrayList<String>()
        private val server = MockWebServer().also {
            it.dispatcher = this
            it.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }
        val device = DlnaDevice(
            "uuid:test", "dlna:test", "客厅音箱", "", "", "",
            server.url("/").toString(), "127.0.0.1", server.port,
            server.url("/control").toString(), null, null,
        )
        @Volatile var state = "STOPPED"
        @Volatile var time = "0:00:00"
        @Volatile var nextTime = "0:00:04"
        @Volatile var advanceAt = Long.MAX_VALUE

        override fun dispatch(request: RecordedRequest): MockResponse {
            val action = request.getHeader("SOAPACTION")!!.substringAfter('#').trimEnd('"')
            when (action) {
                "Play" -> {
                    if (rejectPlay.get()) return MockResponse().setResponseCode(500)
                    state = "PLAYING"
                    if (playCount.incrementAndGet() == unfreezeOnPlay.get()) {
                        advanceAt = SystemClock.elapsedRealtime() + 1_000L
                    }
                }
                "Pause", "Stop" -> {
                    advanceAt = Long.MAX_VALUE
                    state = "STOPPED"
                    time = "0:00:00"
                }
                "Seek" -> {
                    val target = request.body.readUtf8().substringAfter("<Target>").substringBefore("</Target>")
                    targets.add(target)
                    if (rejectSeek.get()) return MockResponse().setResponseCode(500)
                    time = target
                }
            }
            val result = when (action) {
                "GetTransportInfo" -> "<CurrentTransportState>$state</CurrentTransportState>"
                "GetPositionInfo" -> {
                    if (state == "PLAYING" && SystemClock.elapsedRealtime() >= advanceAt) time = nextTime
                    "<RelTime>$time</RelTime>"
                }
                else -> ""
            }
            return MockResponse().setBody("<Envelope><Body><${action}Response>$result</${action}Response></Body></Envelope>")
        }

        override fun close() = server.close()
    }

    @Test
    fun directPodcastResumeRetriesOnceAndKeepsTheEpisode() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Direct DLNA requires Wi-Fi or Ethernet", DirectDlnaDiscovery.findLanIpv4(context) != null)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        StallingSpeaker().use { speaker ->
            PodcastCastFixture().use { fixture ->
                try {
                    val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                    compose.waitUntil(20_000) {
                        login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null }
                    }
                    compose.runOnIdle { vm.play(fixture.tracks, index = 1, autoplay = false) }
                    compose.waitUntil(15_000) { vm.state.value.current?.id == "podcast_ep_episode-1" && vm.position.value == 3_000L }
                    compose.runOnIdle {
                        vm.cast.applyLocalDiscovery(listOf(speaker.device))
                        vm.selectCastDirect(speaker.device)
                    }
                    val toggle = compose.onNodeWithTag("podcast-play-pause")
                    compose.waitUntil(5_000) { speaker.playCount.get() == 1L }
                    compose.onNodeWithTag("mini-player-toggle").assertIsNotEnabled()
                    captureScreenshot("podcast-mini-checking.png")
                    compose.onNodeWithTag("mini-player-open").performClick()
                    toggle.assertIsNotEnabled()
                    captureScreenshot("podcast-cast-checking.png")
                    compose.waitUntil(12_000) { vm.cast.state.value.activeState?.error == "dlna_podcast_resume_stalled" && !vm.cast.state.value.busy }
                    assertTrue(speaker.playCount.get() == 2L)
                    assertTrue(fixture.writes.isEmpty())
                    assertTrue(vm.cast.state.value.activeState?.positionMs == 3_000L)
                    speaker.unfreezeOnPlay.set(speaker.playCount.get() + 1)
                    toggle.performClick()
                    // The speaker ACK and the progress PUT complete on different coroutines.
                    compose.waitUntil(10_000) {
                        vm.cast.state.value.activeState?.positionMs == 4_000L && !vm.cast.state.value.busy &&
                            fixture.writes.any { it.first == "episode-1" && it.second.event == "play" }
                    }
                    toggle.performClick()
                    compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "paused" && !vm.cast.state.value.busy }
                    speaker.nextTime = "0:00:05"
                    speaker.unfreezeOnPlay.set(speaker.playCount.get() + 2)
                    toggle.performClick()
                    compose.waitUntil(5_000) { vm.cast.state.value.waitingForDirectStart }
                    toggle.assertIsNotEnabled()
                    compose.waitUntil(12_000) { vm.cast.state.value.activeState?.positionMs == 5_000L && !vm.cast.state.value.busy }
                    assertTrue(speaker.playCount.get() == speaker.unfreezeOnPlay.get())
                    assertTrue(vm.cast.state.value.activeState?.state == "playing")
                    captureScreenshot("podcast-resume-working.png")

                    toggle.performClick()
                    compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "paused" && !vm.cast.state.value.busy }
                    compose.waitUntil(5_000) { fixture.writes.lastOrNull()?.second?.let { it.event == "pause" && it.positionSeconds == 5L } == true }
                    val writes = fixture.writes.toList()
                    val plays = speaker.playCount.get()
                    toggle.performClick()
                    compose.waitUntil(12_000) { vm.cast.state.value.activeState?.error == "dlna_podcast_resume_stalled" && !vm.cast.state.value.busy }
                    assertTrue(speaker.playCount.get() == plays + 2)
                    assertTrue(vm.cast.state.value.activeState?.positionMs == 5_000L)
                    assertTrue(vm.cast.state.value.activeState?.trackId == "podcast_ep_episode-1")
                    assertFalse(fixture.writes.any { (_, write) -> write.event == "ended" || write.positionSeconds == 0L })
                    compose.onNodeWithText(uiString(R.string.cast_resume_stalled)).assertIsDisplayed()
                    captureScreenshot("podcast-resume-stalled.png")
                    assertTrue(fixture.writes.toList() == writes)
                    speaker.nextTime = "0:00:06"
                    speaker.unfreezeOnPlay.set(speaker.playCount.get() + 1)
                    compose.onNode(hasText(uiString(R.string.retry)) and hasAnyAncestor(hasTestTag("mutation-feedback"))).performClick()
                    compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "playing" && !vm.cast.state.value.busy }
                    assertTrue(speaker.targets.last() == "0:00:05")
                    // The new speaker accepts Play but needs one recovery at the transferred bookmark.
                    compose.waitUntil(5_000) { vm.cast.state.value.activeState?.positionMs == 6_000L }
                    StallingSpeaker().use { other ->
                        val device = other.device.copy(udn = "uuid:second", normalizedId = "dlna:second")
                        other.unfreezeOnPlay.set(2)
                        other.nextTime = "0:00:07"
                        compose.runOnIdle {
                            vm.cast.applyLocalDiscovery(listOf(speaker.device, device))
                            vm.selectCastDirect(device)
                        }
                        compose.waitUntil(12_000) { vm.cast.state.value.activeState?.positionMs == 7_000L && !vm.cast.state.value.busy }
                        assertTrue(other.playCount.get() == 2L && other.targets.last() == "0:00:06")
                        compose.runOnIdle { vm.selectCastLocal() }
                        compose.waitUntil(5_000) { !vm.cast.state.value.isCasting && vm.position.value == 7_000L }
                        compose.runOnIdle { assertFalse(vm.controller!!.playWhenReady) }
                    }
                } finally {
                    compose.runOnIdle {
                        vm.cast.reset()
                        vm.repository.session.invalidate()
                    }
                }
            }
        }
    }

    @Test
    fun directBookResumeFailureKeepsTheBookmarkForPlayButtonRetry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Direct DLNA requires Wi-Fi or Ethernet", DirectDlnaDiscovery.findLanIpv4(context) != null)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        StallingSpeaker().use { speaker ->
            PodcastCastFixture(bookPositionMs = 3_000L).use { fixture ->
                try {
                    val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                    compose.waitUntil(20_000) {
                        login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null }
                    }
                    compose.runOnIdle {
                        vm.bookPlayback.open(BookSummary(
                            "cast_book", "山野录音手记", null, listOf("林晓"), "fixture-books", false, true,
                        ), autoplay = false)
                    }
                    compose.waitUntil(10_000) { vm.bookPlayback.positionMs.value == 3_000L }
                    compose.onNodeWithTag("book-mini-player-open").performClick()
                    speaker.rejectPlay.set(true)
                    compose.runOnIdle {
                        vm.cast.applyLocalDiscovery(listOf(speaker.device))
                        vm.bookPlayback.selectOutput(ActiveCastTarget.LocalDlna(speaker.device))
                    }
                    compose.waitUntil(10_000) { vm.cast.state.value.errorCode == "dlna_failed" && !vm.cast.state.value.busy }
                    val rejected = uiString(R.string.cast_speaker_start_failed)
                    val firstRetry = checkNotNull(vm.cast.state.value.retryStart)
                    compose.onNodeWithText(rejected).assertIsDisplayed()
                    compose.onNodeWithTag("player-cast-button").performClick()
                    compose.onNode(hasText(uiString(R.string.retry)) and hasAnyAncestor(hasTestTag("cast-error-banner")))
                        .performScrollTo().performClick()
                    compose.waitUntil(10_000) {
                        val failed = vm.cast.state.value
                        failed.retryStart != null && failed.retryStart !== firstRetry && !failed.busy
                    }
                    compose.onNodeWithText(rejected).assertIsDisplayed()
                    compose.onNodeWithTag("cast-sheet-close").performClick()
                    compose.onNodeWithText(rejected).assertDoesNotExist()
                    assertTrue(vm.bookPlayback.positionMs.value == 3_000L)
                    compose.runOnIdle { vm.bookPlayback.selectLocal() }
                    compose.waitUntil(5_000) { !vm.bookPlayback.state.value.casting }
                    compose.runOnIdle { vm.cast.retryStart(firstRetry) }
                    assertFalse(vm.cast.state.value.isCasting)
                    assertTrue(vm.cast.state.value.error == null && vm.cast.state.value.retryStart == null)
                    compose.waitForIdle()
                    assertTrue("Rejected Play then local return wrote ${fixture.bookPositions}", fixture.bookPositions.isEmpty())
                    speaker.rejectPlay.set(false)
                    compose.runOnIdle {
                        vm.cast.applyLocalDiscovery(listOf(speaker.device))
                        vm.bookPlayback.selectOutput(ActiveCastTarget.LocalDlna(speaker.device))
                    }
                    compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "paused" && !vm.cast.state.value.busy }
                    val feedback = hasAnyAncestor(hasTestTag("mutation-feedback"))
                    val playButton = compose.onNodeWithTag("book-audio-play-toggle")
                    val originalBounds = playButton.fetchSemanticsNode().boundsInRoot
                    val writesBeforeFailure = fixture.bookPositions.toList()
                    assertTrue("Priming the paused book wrote $writesBeforeFailure", writesBeforeFailure.isEmpty())
                    speaker.rejectSeek.set(true)
                    playButton.performClick()
                    compose.waitUntil(10_000) { vm.cast.state.value.activeState?.error == "dlna_book_seek_failed" && !vm.cast.state.value.busy }
                    compose.onNode(hasText(uiString(R.string.cast_book_seek_failed)) and feedback).assertIsDisplayed()
                    assertTrue(playButton.fetchSemanticsNode().boundsInRoot == originalBounds)
                    assertFalse(vm.bookPlayback.state.value.playing)
                    val retry = compose.onNodeWithTag("book-audio-play-toggle").fetchSemanticsNode()
                    assertTrue("Retry must be fully visible", retry.boundsInRoot.height >= retry.size.height - 1f)
                    assertTrue(vm.bookPlayback.positionMs.value == 3_000L)
                    for (theme in listOf("light", "dark")) {
                        compose.runOnIdle { vm.settings.appearance(theme) }
                        compose.waitForIdle()
                        captureScreenshot("book-direct-retry-$theme.png")
                    }
                    assertTrue(fixture.bookPositions.toList() == writesBeforeFailure)
                    speaker.rejectSeek.set(false)
                    speaker.unfreezeOnPlay.set(speaker.playCount.get() + 1)
                    compose.onNode(hasText(uiString(R.string.retry)) and feedback).performClick()
                    compose.waitUntil(10_000) { vm.bookPlayback.positionMs.value == 4_000L && vm.bookPlayback.state.value.playing && !vm.cast.state.value.busy }
                    assertTrue(speaker.targets.last() == "0:00:03")
                    assertTrue(vm.bookPlayback.positionMs.value == 4_000L && vm.cast.state.value.error == null)

                    // Both Play commands now succeed without advancing the clock.
                    compose.onNodeWithTag("book-audio-play-toggle").performClick()
                    compose.waitUntil(5_000) { !vm.bookPlayback.state.value.playing && !vm.cast.state.value.busy }
                    // The pause updates the UI before the network checkpoint completes.
                    compose.waitUntil(5_000) { fixture.bookPositions.lastOrNull() == 4_000L }
                    val before = speaker.playCount.get()
                    val saved = fixture.bookPositions.toList()
                    compose.onNodeWithTag("book-audio-play-toggle").performClick()
                    compose.waitUntil(5_000) { vm.cast.state.value.busy && speaker.playCount.get() > before }
                    compose.onNodeWithTag("book-audio-play-toggle").assertIsNotEnabled()
                    compose.waitUntil(12_000) { !vm.cast.state.value.busy && speaker.playCount.get() == before + 2 }
                    val stalled = uiString(R.string.cast_resume_stalled)
                    compose.onNode(hasText(stalled) and feedback).assertIsDisplayed()
                    assertTrue(playButton.fetchSemanticsNode().boundsInRoot == originalBounds)
                    assertTrue(vm.bookPlayback.positionMs.value == 4_000L && !vm.bookPlayback.state.value.playing)
                    for (theme in listOf("light", "dark")) {
                        compose.runOnIdle { vm.settings.appearance(theme) }
                        compose.waitForIdle()
                        captureScreenshot("book-resume-stalled-$theme.png")
                    }

                    compose.waitUntil(10_000) { compose.onAllNodesWithText(stalled).fetchSemanticsNodes().isEmpty() }
                    assertTrue(playButton.fetchSemanticsNode().boundsInRoot == originalBounds)
                    captureScreenshot("book-resume-dismissed.png")
                    assertTrue(fixture.bookPositions.toList() == saved)

                    // A fresh retry starts at 4s, then a second pause/resume requires recovery.
                    speaker.unfreezeOnPlay.set(speaker.playCount.get() + 1)
                    speaker.nextTime = "0:00:05"
                    val toggle = compose.onNodeWithTag("book-audio-play-toggle")
                    toggle.performClick()
                    compose.waitUntil(10_000) { vm.bookPlayback.state.value.playing && !vm.cast.state.value.busy }
                    // Simulate pausing exactly at the saved position.
                    speaker.advanceAt = Long.MAX_VALUE
                    speaker.time = "0:00:04"
                    toggle.performClick()
                    compose.waitUntil(5_000) { !vm.bookPlayback.state.value.playing && !vm.cast.state.value.busy }
                    speaker.unfreezeOnPlay.set(speaker.playCount.get() + 2)
                    toggle.performClick()
                    compose.waitUntil(12_000) { vm.bookPlayback.positionMs.value == 5_000L && !vm.cast.state.value.busy }
                    assertTrue(vm.bookPlayback.state.value.playing && vm.cast.state.value.error == null)
                    assertTrue(speaker.playCount.get() == speaker.unfreezeOnPlay.get() && speaker.targets.last() == "0:00:04")
                } finally {
                    compose.runOnIdle {
                        vm.bookPlayback.stopAndClose()
                        vm.cast.reset()
                        vm.settings.appearance("system")
                        vm.repository.session.invalidate()
                    }
                }
            }
        }
    }

    @Test
    fun audiobookOutputPreservesPausedPositionAndHandsPlayingChapterBack() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        PodcastCastFixture().use { fixture ->
            try {
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) {
                    login.isCompleted && vm.state.value.connected && vm.cast.state.value.bridgeDevices.isNotEmpty() &&
                        compose.runOnIdle { vm.controller != null }
                }
                compose.runOnIdle {
                    vm.settings.appearance("light")
                    vm.bookPlayback.open(BookSummary(
                        "cast_book", "山野录音手记", null, listOf("林晓"), "fixture-books", false, true,
                    ), autoplay = false)
                }
                compose.waitUntil(10_000) { vm.bookPlayback.positionMs.value == 2_000L }
                compose.onNodeWithTag("book-mini-player-open").performClick()
                compose.onNodeWithTag("player-cast-button").performClick()
                compose.onNodeWithTag("cast-bridge-device-speaker").performScrollTo().performClick()
                compose.waitUntil(10_000) { fixture.playback.state == "paused" && !vm.cast.state.value.busy }
                val command = fixture.commands.first { it.action == "play_queue" }
                assertTrue(command.trackIds == listOf("book_ch_cast_book_0") && command.positionMs == 2_000L)
                compose.onNodeWithTag("cast-sheet-close").performClick()
                compose.onNodeWithTag("book-cast-status").assertIsDisplayed().assertHasClickAction()
                    .assertHeightIsAtLeast(48.dp).assertTextContains(fixture.speaker.name, substring = true)
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    captureScreenshot("book-cast-$theme.png")
                }
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    compose.waitForIdle()
                    compose.onNodeWithTag("book-audio-speed").assertHasClickAction().assertTextContains("1×").performClick()
                    captureScreenshot("book-cast-speed-$theme.png")
                    SystemClock.sleep(2_000) // System Toast spans activity and theme changes.
                    assertTrue(vm.bookPlayback.state.value.speed == 1f)
                }
                compose.onNodeWithTag("book-audio-play-toggle").performClick()
                compose.waitUntil(10_000) { fixture.playback.state == "playing" && vm.bookPlayback.state.value.playing }
                compose.onNodeWithContentDescription(uiString(R.string.books_next_chapter)).performClick()
                compose.waitUntil(10_000) { fixture.playback.trackId == "book_ch_cast_book_1" && !vm.cast.state.value.busy }
                fixture.playback = fixture.playback.copy(positionMs = 1_000)
                compose.runOnIdle { vm.viewModelScope.launch { vm.cast.refreshBridge() } }
                compose.waitUntil(10_000) { vm.bookPlayback.positionMs.value == 1_000L }
                compose.onNodeWithTag("book-cast-status").performClick()
                compose.onNodeWithTag("cast-option-local").performScrollTo().performClick()
                compose.waitUntil(10_000) { !vm.bookPlayback.state.value.casting && vm.bookPlayback.state.value.playing }
                assertTrue(fixture.commands.last().action == "stop")
                assertTrue(vm.bookPlayback.state.value.index == 1)
                compose.onNodeWithTag("cast-sheet-close").performClick()
                compose.onNodeWithTag("book-audio-collapse").performClick()
                compose.onNodeWithTag("book-mini-player").assertIsDisplayed()
                compose.onNodeWithTag("mini-player-cast").assertIsDisplayed().performClick()
                compose.onNodeWithTag("cast-bridge-device-speaker").performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("cast-sheet-close").performClick()
            } finally {
                compose.runOnIdle {
                    vm.bookPlayback.stopAndClose()
                    vm.cast.reset()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test
    fun podcastQueueShowsTheCommittedPlaybackSource() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        PodcastCastFixture().use { fixture ->
            try {
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) {
                    login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null }
                }
                val first = fixture.tracks.first()
                // The very same episode is in the cloud queue even when following the show.
                compose.runOnIdle { vm.play(fixture.tracks, index = 0, autoplay = false) }
                compose.waitUntil(15_000) { vm.state.value.current?.id == first.id }
                compose.onNodeWithTag("mini-player-queue")
                    .assertContentDescriptionEquals(uiString(R.string.pod_player_queue_label)).performClick()
                compose.waitUntil(10_000) { vm.podcastCloud.value.queueRows.isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.q_panel_queue_title, 1)).assertIsDisplayed()
                fun checkSource(label: String, source: String) {
                    compose.onNodeWithTag("podcast-queue-source").assertIsDisplayed().assertTextContains(label)
                    for (theme in listOf("light", "dark")) {
                        compose.runOnIdle { vm.settings.appearance(theme) }
                        captureScreenshot("podcast-queue-$source-$theme.png")
                    }
                }
                checkSource(uiString(R.string.pod_player_following_show, checkNotNull(first.album)), "show")
                compose.onNode(hasText(first.title) and hasAnyAncestor(hasTestTag("podcast-player-queue"))).performClick()
                compose.waitUntil(10_000) { compose.runOnIdle { vm.followsPodcastQueue } }
                compose.runOnIdle { vm.controller?.pause() }
                checkSource(uiString(R.string.pod_player_following_queue), "cloud")
                compose.onNodeWithText(uiString(R.string.q_panel_auto_continue)).assertDoesNotExist()
                assertTrue("Preview and queue playback must not write the cloud queue", fixture.queueWrites == 0)
            } finally {
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.controller?.clearMediaItems()
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test
    fun bridgeCastOutputAndNodeManagementWorkEndToEnd() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        compose.runOnIdle {
            vm.settings.appearance("dark")
            vm.settings.orientation("sensor")
            vm.cast.selectLocal()
            if (vm.state.value.connected || vm.repository.session.endpoint != null) {
                vm.repository.session.invalidate()
                vm.controller?.stop()
                vm.controller?.clearMediaItems()
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(uiString(R.string.server_address)).fetchSemanticsNodes().isNotEmpty()
        }

        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        val coverBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(24, 90, 210))
            val canvas = Canvas(this)
            val paint = Paint().apply { isAntiAlias = true; color = Color.rgb(245, 220, 160) }
            canvas.drawCircle(36f, 24f, 14f, paint)
        }
        val cover = ByteArrayOutputStream().also { coverBitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        coverBitmap.recycle()

        val initialNode = CastNode(
            id = "node-1",
            name = "客厅路由",
            tokenPrefix = "wsc_live",
            online = true,
            lanIp = "192.168.21.1",
            version = "0.1.0",
            protocols = listOf("dlna", "airplay2"),
            capabilities = listOf("play_queue", "seek", "pause", "set_volume", "mute"),
        )
        val nodes = CopyOnWriteArrayList(listOf(initialNode))
        val devices = CopyOnWriteArrayList(
            listOf(
                CastDevice(
                    targetId = "node-1:dlna:uuid-xiaoai-7972",
                    nodeId = "node-1",
                    nodeName = "客厅路由",
                    id = "dlna:uuid-xiaoai-7972",
                    protocol = "dlna",
                    name = "小爱音箱-7972",
                    manufacturer = "Xiaomi",
                    model = "LX06",
                    host = "192.168.21.50",
                    port = 53517,
                    capabilities = CastCapabilities(
                        canSeek = true,
                        canPause = true,
                        canSetVolume = true,
                        canMute = true,
                        canNextUri = false,
                        codecs = listOf("mp3", "aac", "flac"),
                    ),
                ),
                CastDevice(
                    targetId = "node-1:airplay2:edifier-s260",
                    nodeId = "node-1",
                    nodeName = "客厅路由",
                    id = "airplay2:edifier-s260",
                    protocol = "airplay2",
                    name = "EDIFIER S260",
                    manufacturer = "EDIFIER",
                    model = "S260",
                    host = "192.168.21.123",
                    port = 7000,
                    capabilities = CastCapabilities(
                        canSeek = false,
                        canPause = true,
                        canSetVolume = true,
                        canMute = false,
                        canNextUri = false,
                        codecs = listOf("alac", "aac"),
                    ),
                ),
            ),
        )
        val states = ConcurrentHashMap<String, CastPlaybackState>()
        val castCommands = CopyOnWriteArrayList<CastCommandRequest>()
        val requests = CopyOnWriteArrayList<String>()
        val nextCommandId = AtomicLong(1L)
        val trackJson = """{"id":"fixture-track","title":"接口测试歌曲","artists":["接口测试艺人"],"album":"接口测试专辑","duration_ms":12000,"has_cover":true,"loved":false,"format":"mp3","status":"available"}"""
        val secondTrackJson = trackJson.replace("fixture-track", "fixture-track-2").replace("接口测试歌曲", "接口测试第二首")
        val externalTrackJson = trackJson.replace("fixture-track", "external-track").replace("接口测试歌曲", "External cast track")

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    val method = request.method ?: "GET"
                    requests += "$method $path"
                    val authenticated = request.getHeader("Cookie")?.contains("wildstring_session=instrumentation") == true
                    fun json(body: String, code: Int = 200) = MockResponse()
                        .setResponseCode(code)
                        .setHeader("Content-Type", "application/json")
                        .setBody(body)

                    if (path.endsWith("/auth/status")) return json("""{"configured":true,"authenticated":$authenticated}""")
                    if (path.endsWith("/auth/login")) {
                        return json("""{"username":"admin"}""")
                            .setHeader("Set-Cookie", "wildstring_session=instrumentation; Path=/; Max-Age=3600; HttpOnly")
                    }
                    if (!authenticated) return json("""{"detail":"authentication_required"}""", 401)
                    if (path.endsWith("/auth/logout")) {
                        return MockResponse().setResponseCode(204).setHeader("Set-Cookie", "wildstring_session=; Max-Age=0; Path=/")
                    }
                    if (path.endsWith("/stream")) return audioStreamFixture(request, audio, "audio/mpeg", "\"fixture-v1\"")
                    if (path.endsWith("/cover")) return MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(cover))
                    if (path.endsWith("/lyrics")) return json("""{"kind":"synced","source":"sidecar_lrc","lines":[{"time_ms":0,"text":"来自测试接口的歌词"}]}""")
                    if (path.endsWith("/listening")) return json("""{"accepted_ms":5000}""")
                    if (path.endsWith("/recommendations/home")) return json("""{"albums":[{"id":"fixture-album","title":"接口测试专辑","artists":["接口测试艺人"],"track_count":2,"cover_track_id":null}]}""")
                    if (path.endsWith("/recommendations/daily")) return json("""{"items":[]}""")
                    if (path.endsWith("/albums")) {
                        return json("""{"items":[{"id":"fixture-album","title":"接口测试专辑","artists":["接口测试艺人"],"track_count":2,"cover_track_id":null}],"total":1,"limit":50,"offset":0}""")
                    }
                    if (path.endsWith("/tracks")) return json("""{"items":[$trackJson,$secondTrackJson],"total":2,"limit":50,"offset":0}""")
                    if (path.endsWith("/fixture-track")) return json(trackJson)
                    if (path.endsWith("/fixture-track-2")) return json(secondTrackJson)
                    if (path.endsWith("/external-track")) return json(externalTrackJson)
                    if (path == "/api/v1/tracks/external-track/favorite") return json("{}")

                    if (path.endsWith("/api/v1/cast/nodes")) {
                        if (method == "GET") {
                            return json(gson.toJson(mapOf("items" to nodes.toList())))
                        }
                        if (method == "POST") {
                            val bodyText = request.body.readUtf8()
                            val name = JsonParser.parseString(bodyText).asJsonObject.get("name").asString
                            val created = CastNode(
                                id = "node-created-1",
                                name = name,
                                tokenPrefix = "wsc_test",
                                online = false,
                                protocols = listOf("dlna", "airplay2"),
                            )
                            nodes.add(created)
                            return json(
                                gson.toJson(
                                    mapOf(
                                        "node" to created,
                                        "token" to "wsc_test_created_token_987654321",
                                    ),
                                ),
                                code = 201,
                            )
                        }
                    }
                    if (path.contains("/api/v1/cast/nodes/") && method == "DELETE") {
                        val nodeId = path.substringAfterLast("/")
                        nodes.removeAll { it.id == nodeId }
                        devices.removeAll { it.nodeId == nodeId }
                        return MockResponse().setResponseCode(204)
                    }
                    if (path.endsWith("/api/v1/cast/devices")) {
                        return json(gson.toJson(CastSnapshot(nodes.toList(), devices.toList(), states.toMap())))
                    }
                    if (path.endsWith("/api/v1/cast/commands") && method == "POST") {
                        val cmd = gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        castCommands.add(cmd)
                        val initialSeekFailed = cmd.action == "play_queue" && castCommands.count { it.action == "play_queue" } == 1
                        val key = "${cmd.nodeId}:${cmd.deviceId}"
                        val prev = states[key] ?: CastPlaybackState(
                            nodeId = cmd.nodeId,
                            deviceId = cmd.deviceId,
                            targetId = key,
                            volume = 25,
                            muted = false,
                        )
                        val next = when (cmd.action) {
                            "play_queue" -> prev.copy(
                                state = "playing",
                                trackId = cmd.trackIds?.getOrNull(cmd.startIndex ?: 0) ?: prev.trackId ?: "fixture-track",
                                positionMs = if (initialSeekFailed) 0L else cmd.positionMs ?: 0L,
                                durationMs = 12000L,
                                volume = prev.volume ?: 25,
                                muted = prev.muted ?: false,
                            )
                            "pause" -> prev.copy(state = "paused")
                            "resume" -> prev.copy(state = "playing")
                            "stop" -> prev.copy(state = "stopped")
                            "seek" -> prev.copy(positionMs = cmd.positionMs ?: prev.positionMs)
                            "set_volume" -> prev.copy(volume = cmd.volume ?: prev.volume)
                            "set_mute" -> prev.copy(muted = cmd.muted ?: prev.muted)
                            else -> prev
                        }
                        states[key] = next
                        if (initialSeekFailed) return json("""{"detail":"dlna_initial_seek_failed"}""", 502)
                        return json("""{"ok":true,"command_id":${nextCommandId.getAndIncrement()}}""")
                    }
                    if (path.endsWith("/api/v1/events")) {
                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(": connected\n\n")
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
            server.start()

            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val animations = vm.settings.state.value.interfaceAnimations
            var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
            try {
                // 1. Login and start playback of fixture track.
                compose.onNodeWithText(uiString(R.string.server_address)).performTextReplacement(server.url("/").toString())
                compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("admin")
                compose.onAllNodes(hasSetTextAction())[2].performTextInput("test-only-password")
                compose.activityRule.scenario.onActivity { activity ->
                    WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                        .hide(WindowInsetsCompat.Type.ime())
                }
                compose.onNode(isToggleable()).apply {
                    if (fetchSemanticsNode().config[SemanticsProperties.ToggleableState] != ToggleableState.On) {
                        performSemanticsAction(SemanticsActions.OnClick) { it() }
                    }
                    assertIsOn()
                }
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText(uiString(R.string.connect_sign_in)) and isEnabled())
                        .fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(uiString(R.string.connect_sign_in))
                    .performSemanticsAction(SemanticsActions.OnClick) { it() }

                val album = hasText("接口测试专辑") and hasAnyAncestor(hasTestTag("discovery-albums"))
                compose.waitUntil(30_000) { compose.onAllNodes(album).fetchSemanticsNodes().isNotEmpty() }
                compose.runOnIdle {
                    // Keep the cover still while synchronizing Compose with a finite real-time audio fixture.
                    vm.settings.interfaceAnimations(false)
                    vm.settings.appearance(InstrumentationRegistry.getArguments().getString("auditTheme") ?: "dark")
                }
                compose.onNode(album).performClick()
                val song = hasTestTag("catalog-item-0") and hasText("接口测试歌曲")
                compose.waitUntil(15_000) { compose.onAllNodes(song).fetchSemanticsNodes().isNotEmpty() }
                // The center of the wide row can be an artist or album link on Pad.
                compose.onNode(song).performSemanticsAction(SemanticsActions.OnClick) { it() }
                compose.waitUntil(20_000) { requests.any { it.contains("/stream") } }
                compose.waitUntil(15_000) { vm.state.value.queue.size == 2 }

                controllerFuture = compose.runOnUiThread {
                    MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
                        .buildAsync()
                }
                val player = controllerFuture.get(15, TimeUnit.SECONDS)
                compose.waitUntil(20_000) {
                    compose.runOnUiThread {
                        check(player.playerError == null) { "Fixture playback failed: ${player.playerError?.errorCodeName}" }
                        player.playbackState == Player.STATE_READY && player.currentPosition > 250
                    }
                }
                compose.runOnUiThread { player.pause() }

                // Wait for Bridge nodes/devices snapshot to populate.
                compose.waitUntil(15_000) { vm.cast.state.value.hasAvailableTargets }

                // 2. Collapse full player to MiniPlayer and verify MiniPlayer Cast button -> Output sheet.
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("mini-player-cast").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("mini-player-cast").assertIsDisplayed().performClick()

                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("cast-output-sheet").fetchSemanticsNodes().isNotEmpty() ||
                        compose.onAllNodesWithTag("cast-output-panel").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("cast-option-local").assertIsDisplayed()
                compose.onNodeWithText("客厅路由").assertIsDisplayed()
                compose.onNodeWithTag("cast-bridge-device-dlna:uuid-xiaoai-7972").performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("cast-bridge-device-airplay2:edifier-s260").performScrollTo().assertIsDisplayed()

                // 3. Select Bridge DLNA device, verify play_queue dispatched and remote volume slider works.
                compose.onNodeWithTag("cast-bridge-device-dlna:uuid-xiaoai-7972").performClick()
                compose.waitUntil(10_000) {
                    castCommands.any { it.action == "play_queue" && it.deviceId == "dlna:uuid-xiaoai-7972" }
                }
                compose.waitUntil(10_000) {
                    vm.cast.state.value.errorCode == "dlna_initial_seek_failed" && vm.cast.state.value.activeState?.state == "playing"
                }
                compose.onNodeWithText(uiString(R.string.cast_initial_seek_failed)).performScrollTo().assertIsDisplayed()
                compose.runOnIdle { vm.settings.appearance("dark") }
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("cast-volume-slider").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("cast-mute-button").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                compose.onNodeWithTag("cast-volume-slider").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                captureScreenshot("cast-phone-dark-output-sheet.png")
                compose.runOnIdle { vm.settings.appearance("light") }
                captureScreenshot("cast-phone-light-output-sheet.png")

                compose.onNodeWithTag("cast-volume-readout").assertIsDisplayed()
                compose.onNodeWithTag("cast-volume-slider").performTouchInput {
                    val y = centerY
                    down(Offset(width * 0.25f, y))
                    moveTo(Offset(width * 0.42f, y), delayMillis = 80)
                    up()
                }
                compose.waitUntil(10_000) {
                    castCommands.any { it.action == "set_volume" }
                }
                // 4. Close sheet, verify MiniPlayer cast subtitle and Full Player cast chip.
                compose.onNodeWithTag("cast-sheet-close").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("mini-player-cast-status", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("mini-player-cast-status", useUnmergedTree = true)
                    .assertTextContains("小爱音箱-7972", substring = true)

                compose.onNodeWithTag("mini-player-open").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("player-cast-chip").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("player-cast-chip").assertIsDisplayed()
                captureScreenshot("cast-phone-light-player.png")

                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val manager = instrumentation.targetContext.getSystemService(android.media.session.MediaSessionManager::class.java)
                var systemController: android.media.session.MediaController? = null
                compose.waitUntil(10_000) {
                    instrumentation.uiAutomation.adoptShellPermissionIdentity(android.Manifest.permission.MEDIA_CONTENT_CONTROL)
                    try {
                        systemController = manager.getActiveSessions(null).singleOrNull {
                            it.packageName == instrumentation.targetContext.packageName
                        }
                    } finally {
                        instrumentation.uiAutomation.dropShellPermissionIdentity()
                    }
                    systemController != null
                }
                val transport = checkNotNull(systemController).transportControls
                compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "playing" }
                transport.pause()
                compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "paused" }
                transport.play()
                compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "playing" }
                transport.seekTo(3_000)
                compose.waitUntil(10_000) { castCommands.any { it.action == "seek" && it.positionMs == 3_000L } }
                transport.skipToNext()
                compose.waitUntil(10_000) { castCommands.any { it.action == "next" } }
                transport.skipToPrevious()
                compose.waitUntil(10_000) { castCommands.any { it.action == "previous" } }
                compose.runOnIdle {
                    val available = player.availableCommands
                    assertTrue(available.contains(Player.COMMAND_SEEK_TO_MEDIA_ITEM))
                    assertFalse(available.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
                    player.seekTo(1, 1_500L)
                }
                compose.waitUntil(10_000) { castCommands.any { it.action == "play_queue" && it.startIndex == 1 && it.positionMs == 1_500L } }
                compose.onNodeWithContentDescription(uiString(R.string.play_queue)).performClick()
                val firstRow = vm.state.value.queue.first()
                compose.onNodeWithTag("queue-row-${firstRow.entryId}").performTouchInput { click(center) }
                compose.waitUntil(10_000) { castCommands.count { it.action == "play_queue" && it.startIndex == 0 } == 2 }
                compose.onNodeWithContentDescription(uiString(R.string.queue_close)).performClick()

                val targetId = devices.first().targetId
                val previous = checkNotNull(states[targetId])
                states[targetId] = previous.copy(trackId = "external-track", queueIndex = null, positionMs = 4_000)
                compose.runOnIdle { vm.viewModelScope.launch { vm.cast.refreshBridge() } }
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText("External cast track").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithContentDescription(uiString(R.string.favorite_add)).performClick()
                compose.waitUntil(10_000) {
                    requests.any { it.endsWith("/tracks/external-track/favorite") } &&
                        "external-track" !in vm.state.value.pendingFavorites &&
                        vm.cast.state.value.remoteTrack?.loved == true
                }
                assertTrue(vm.state.value.queue.none { it.trackId == "external-track" })
                captureScreenshot("cast-phone-light-external-player.png")
                compose.runOnIdle { vm.settings.appearance("dark") }
                captureScreenshot("cast-phone-dark-external-player.png")
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithText("External cast track").assertIsDisplayed()
                captureScreenshot("cast-phone-dark-external-mini.png")
                compose.runOnIdle { vm.settings.appearance("light") }
                captureScreenshot("cast-phone-light-external-mini.png")
                compose.onNodeWithTag("mini-player-open").performClick()
                states[targetId] = previous
                compose.runOnIdle { vm.viewModelScope.launch { vm.cast.refreshBridge() } }
                compose.waitUntil(10_000) { vm.cast.state.value.activeState?.trackId == previous.trackId }

                transport.stop()
                compose.waitUntil(10_000) { vm.cast.state.value.activeState?.state == "stopped" }

                // Return playback output to Local Device.
                compose.onNodeWithTag("player-cast-chip").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("cast-option-local").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("cast-option-local").performScrollTo().performClick()
                compose.waitUntil(10_000) {
                    !vm.cast.state.value.isCasting && castCommands.count { it.action == "stop" } == 2
                }
                compose.onNodeWithTag("cast-sheet-close").performClick()

                // 5. Open Settings -> Playback -> Cast Nodes, create & revoke a node, capture screenshots.
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasContentDescription(uiString(R.string.settings_title)))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
                compose.onNodeWithTag("setting-category-playback").performScrollTo().performClick()
                compose.onNodeWithTag("setting-cast-nodes").performScrollTo().performClick()

                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("cast-nodes-dialog").fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithTag("cast-node-row-客厅路由").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("cast-node-name-input").performClick().performTextReplacement("Living Room's \$Speaker")
                compose.onNodeWithTag("cast-node-create-button").performClick()

                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("cast-token-reveal").fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithTag("cast-node-row-Living Room's \$Speaker").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("cast-created-token", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithTag("cast-pair-command", useUnmergedTree = true).assertIsDisplayed()
                    .assertTextContains("--name 'Living Room'\\''s \$Speaker' --interface br-lan --config /etc/wildstring-cast/config.toml", substring = true)

                compose.runOnIdle { vm.settings.appearance("dark") }
                compose.onNodeWithText(uiString(R.string.cast_copy_token)).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                compose.onNodeWithText(uiString(R.string.cast_copy_pair_command)).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                captureScreenshot("cast-phone-dark-settings-nodes.png")

                compose.runOnIdle { vm.settings.appearance("light") }
                captureScreenshot("cast-phone-light-settings-nodes.png")

                // Revoke created node cleanly.
                compose.onAllNodesWithText(uiString(R.string.cast_revoke_node)).onLast().performScrollTo().performClick()
                compose.onNodeWithText(uiString(R.string.cast_confirm_revoke)).performScrollTo().performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("cast-node-row-Living Room's \$Speaker").fetchSemanticsNodes().isEmpty()
                }
                assertFalse(nodes.any { it.name == "Living Room's \$Speaker" })
                assertTrue(vm.cast.state.value.nodes.none { it.name == "Living Room's \$Speaker" })
            } finally {
                compose.runOnIdle {
                    vm.cast.selectLocal()
                    vm.settings.interfaceAnimations(animations)
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                    vm.controller?.stop()
                    vm.controller?.clearMediaItems()
                }
                controllerFuture?.let { future ->
                    runCatching { compose.runOnIdle { MediaController.releaseFuture(future) } }
                }
            }
        }
    }
}
