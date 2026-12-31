package com.wildstring.app

import android.content.res.Configuration
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.MusicViewModel
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@SdkSuppress(minSdkVersion = 30)
class PodcastSpeechTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun await(tag: String): SemanticsNodeInteraction {
        val node = compose.onNodeWithTag(tag)
        compose.waitUntil(10_000) { node.isDisplayed() }
        return node
    }

    private fun tap(tag: String) {
        val node = await(tag)
        val touch = node.fetchSemanticsNode().touchBoundsInRoot
        val minimum = with(compose.density) { 48.dp.roundToPx() }
        assertTrue("$tag touch area $touch", touch.height >= minimum && touch.width >= minimum)
        node.performTouchInput { click() }
    }

    private fun captureSettled(name: String) {
        if (!InstrumentationRegistry.getArguments().containsKey("auditTheme")) return
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(800, 5_000)
        auditShot(name)
    }

    @Test fun editorQueuesAndCancelsFromMoreAndLosesTheActionOnForbidden() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        PodcastCastFixture().use { fixture ->
            var status = "none"
            val requests = CopyOnWriteArrayList<String>()
            fun response() = MockResponse().setBody(
                """{"status":"$status","episode_id":"episode-0","transcription_available":true,"can_transcribe":true}""")
            fixture.speech = { req ->
                when {
                    req.path!!.endsWith("/transcript") -> response()
                    req.path!!.endsWith("/transcribe") -> {
                        requests.add(req.method!!)
                        if (requests.size == 3) MockResponse().setResponseCode(403) else {
                            status = if (req.method == "POST") "queued" else "none"
                            response()
                        }
                    }
                    else -> null
                }
            }
            try {
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null } }
                compose.runOnIdle {
                    vm.settings.appearance(InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light")
                    vm.settings.interfaceAnimations(false)
                    vm.playPodcastEpisode(fixture.episodes.first(), fixture.show, 0)
                    vm.navigation.openPlayer()
                }
                await("transcription-more")
                compose.runOnIdle { vm.controller?.pause() }
                compose.onNodeWithTag("podcast-transcript").assertDoesNotExist()
                for ((i, label) in listOf(R.string.pod_speech_start, R.string.pod_speech_queued, R.string.pod_speech_start).withIndex()) {
                    tap("transcription-more")
                    compose.waitUntil(5_000) { compose.onNodeWithText(uiString(label)).isDisplayed() }
                    if (i == 0) captureSettled("transcription-menu")
                    tap("episode-transcribe")
                    compose.waitUntil(5_000) { requests.size == i + 1 }
                }
                compose.waitUntil(5_000) { !compose.onNodeWithTag("transcription-more").isDisplayed() }
                assertEquals(listOf("POST", "DELETE", "POST"), requests.toList())
            } finally {
                compose.runOnIdle {
                    vm.controller?.pause()
                    vm.controller?.clearMediaItems()
                    vm.settings.interfaceAnimations(true)
                    vm.settings.appearance("system")
                }
            }
        }
    }

    @Test fun confirmedSpeechKeepsQueryAndSeeksAcrossEpisodes() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val args = InstrumentationRegistry.getArguments()
        val wide = compose.activity.resources.displayMetrics.run { widthPixels / density >= 840f }
        val panel = if (wide) "speech-side" else "speech-sheet"
        val addresses = CopyOnWriteArrayList<String>()
        PodcastCastFixture().use { fixture ->
            fixture.speech = { request ->
                addresses.add(request.path!!)
                val url = request.requestUrl!!
                when {
                    url.encodedPath.endsWith("/transcript") -> MockResponse().setBody("""
                        {"episode_id":"episode-0","status":"ready","transcript":{"segments":[
                        {"start":0,"end":3,"speaker":"Lin","person_id":"p1","text":"听见这座城市。"},
                        {"start":3,"end":5,"speaker":"Lin","text":"这段是未确认的同名发言。"}]}}
                    """)
                    url.encodedPath.endsWith("/people/search") -> MockResponse().setBody("""
                        {"has_more":false,"items":[{"name":"Lin","person_id":"p1","podcast_id":"studio","podcast_title":"声音档案",
                        "episode_id":"episode-1","episode_title":"林间的回声","text":"在山间回望城市 ${url.queryParameter("q").orEmpty()}","start":6.25,"end":9.0}]}
                    """)
                    else -> null
                }
            }
            val activity = compose.activity
            val original = vm.settings.state.value.orientation
            try {
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null } }
                compose.runOnIdle {
                    vm.settings.appearance(args.getString("auditTheme") ?: "light")
                    vm.settings.interfaceAnimations(false)
                    vm.openPodcast(fixture.show.id)
                }
                tap("speech-find")
                await(panel)
                await("speech-name").performTextInput("Lin")
                compose.onNodeWithTag("speech-name").performImeAction()
                await("speech-play-episode-1-6250")
                assertTrue(addresses.any { it.contains("name=Lin") && "person_id=" !in it })
                tap("speech-close")
                compose.runOnIdle {
                    vm.playPodcastEpisode(fixture.episodes.first(), fixture.show, 0)
                    vm.navigation.openPlayer()
                }
                await("podcast-transcript-tab").performTouchInput { click() }
                await("speech-speaker-0")
                compose.runOnIdle { vm.controller?.pause() }
                compose.onNodeWithTag("speech-speaker-1").assertDoesNotExist()
                val transcriptWidth = await("transcript-lines").fetchSemanticsNode().boundsInRoot.width
                tap("speech-speaker-0")
                await(panel)
                if (wide) {
                    val left = await("transcript-lines").fetchSemanticsNode().boundsInRoot
                    val right = await(panel).fetchSemanticsNode().boundsInRoot
                    assertTrue("Transcript and search must not overlap", left.right <= right.left)
                    await("transcript-line-1").performTouchInput { click() }
                    await(panel)
                }
                val field = await("speech-keyword")
                field.performTouchInput { click() }
                field.assertIsFocused()
                if (args.containsKey("auditTheme")) {
                    compose.waitUntil(7_000) {
                        compose.runOnIdle { WindowInspector.getGlobalWindowViews().any {
                            it.hasWindowFocus() && (it.rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0) >
                                with(compose.density) { 100.dp.roundToPx() }
                        } }
                    }
                    await("speech-play-episode-1-6250").assertIsDisplayed()
                    captureSettled("speech-keyboard")
                    if (!wide) {
                        val width = compose.onNodeWithTag("transcript-lines").fetchSemanticsNode().boundsInRoot.width
                        assertEquals("IME must not turn a portrait player into two columns", transcriptWidth, width, 1f)
                    }
                }
                field.performTextInput("city")
                field.performImeAction()
                await("speech-play-episode-1-6250")
                assertTrue(addresses.any { "q=city" in it && "person_id=p1" in it && "name=" !in it })
                compose.waitUntil(5_000) { compose.onNodeWithText("在山间回望城市 city").isDisplayed() }
                captureSettled("speech-results")
                val landscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                compose.runOnIdle { if (landscape) vm.settings.orientation("portrait") else vm.playerLandscape.value = true }
                compose.waitUntil(10_000) {
                    (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) != landscape
                }
                await("speech-sheet")
                await("speech-keyword").assertTextContains("city")
                await("speech-play-episode-1-6250")
                captureSettled("speech-rotated")
                compose.runOnIdle { if (landscape) vm.settings.orientation(original) else vm.playerLandscape.value = false }
                compose.waitUntil(10_000) {
                    (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) == landscape
                }
                await(panel)
                await("speech-keyword").assertTextContains("city")
                tap("speech-play-episode-1-6250")
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        vm.state.value.current?.podcastEpisodeId == "episode-1" &&
                            vm.controller?.let { it.isPlaying && it.currentPosition in 6250..8999 } == true
                    }
                }
                assertTrue(addresses.any { it.endsWith("/episodes/episode-1") })
                assertFalse(addresses.any { it.endsWith("/people") || "/speakers" in it })
            } finally {
                compose.runOnIdle {
                    vm.settings.orientation(original)
                    vm.playerLandscape.value = false
                    vm.controller?.pause()
                    vm.controller?.clearMediaItems()
                    vm.settings.interfaceAnimations(true)
                    vm.settings.appearance("system")
                }
            }
        }
    }
}
