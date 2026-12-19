package com.wildstring.app

import android.graphics.Bitmap
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.wildstring.app.data.*
import com.wildstring.app.ui.*
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Renders the actual player with a disposable RSS response; no personal media is used. */
class PodcastPlayerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun capture(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 5_000)
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        directory.mkdirs()
        // Capture the rendered Compose frame directly. An open popup needs both windows.
        val image = if (compose.onAllNodes(isRoot()).fetchSemanticsNodes().size == 1) {
            compose.onRoot().captureToImage().asAndroidBitmap()
        } else checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    @Test fun localTranscriptUsesPickerAndFollowsUntilManualScroll() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val file = File.createTempFile("segments", ".json", compose.activity.cacheDir)
        var result = Uri.fromFile(File(compose.activity.cacheDir, "missing-segments.json"))
        val picker = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    assertTrue(contract is ActivityResultContracts.OpenDocument)
                    dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(result))
                }
            }
        }
        val dark = mutableStateOf(false)
        val current = mutableStateOf("episode")
        val notes = "<p>[00:12] 城市声景</p><p>[00:12] 重复的章节</p>"
        compose.runOnIdle {
            vm.repository.session.configure("http://127.0.0.1:19898/", true)
            vm.repository.session.write("wildstring_session=transcript; Path=/; Max-Age=3600")
            vm.repository.session.bindAccount(Account("transcript", "transcript"))
            vm.observeProgress(false)
            compose.activity.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                    MaterialTheme(colorScheme = if (dark.value) classicDarkColors else classicLightColors) {
                        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                key(current.value) {
                                    PodcastTranscript(vm, vm.repository.session.cacheScope(), current.value, notes, 7200000, maxWidth >= 840.dp)
                                }
                            }
                        }
                    }
                }
            }
        }
        try {
            val open = uiString(R.string.pod_transcript_open)
            compose.onAllNodesWithText("0:12").assertCountEquals(1)
            compose.onNodeWithText(open).performClick()
            compose.waitUntil(5000) { compose.onNodeWithText(uiString(R.string.pod_transcript_unreadable)).isDisplayed() }
            result = Uri.fromFile(file)
            file.writeText("""[{"start":-1}]""")
            compose.onNodeWithText(open).performClick()
            compose.waitUntil(5000) { compose.onNodeWithText(uiString(R.string.pod_transcript_invalid)).isDisplayed() }
            file.writeText((0 until 90).joinToString(",", "[", "]") { i ->
                val host = i % 2 == 0
                val sentence = if (host) "我们在路上听见了哪些平时容易忽略的声音？" else "我记得一列慢车经过桥下，站台上有人收起报纸。城市的节奏就在这些细小的声响里。"
                """{"start":${i * 60},"end":${i * 60 + 58},"speaker":"${if (host) "主持人" else "访谈嘉宾"}","text":"$sentence"}"""
            })
            compose.onNodeWithText(open).performClick()
            compose.waitUntil(5000) { compose.onNodeWithTag("transcript-line-0").isDisplayed() }
            compose.onNodeWithTag("transcript-line-0").assertIsSelected()
            compose.onNodeWithTag("transcript-line-1").performClick()
            compose.onNodeWithTag("transcript-line-1").assertIsSelected()
            assertEquals(60000L, vm.position.value)
            compose.runOnIdle { vm.seek(4210000L) }
            compose.waitUntil(5000) { compose.onNodeWithTag("transcript-line-70").isDisplayed() }
            compose.onNodeWithTag("transcript-line-70").assertIsSelected()
            capture("transcript-segments-light")
            compose.runOnIdle { dark.value = true }
            capture("transcript-segments-dark")
            compose.onNodeWithTag("transcript-lines").performTouchInput { swipeUp() }
            compose.runOnIdle { vm.seek(120000L) }
            compose.onNodeWithTag("transcript-line-2").assertIsNotDisplayed()
            compose.onNodeWithText(uiString(R.string.pod_transcript_follow)).performClick()
            compose.onNodeWithTag("transcript-line-2").assertIsDisplayed().assertIsSelected()
            compose.runOnIdle { current.value = "other" }
            compose.onNodeWithText(open).assertIsDisplayed()
            compose.runOnIdle { current.value = "episode" }
            compose.onNodeWithContentDescription(uiString(R.string.pod_transcript_close)).performClick()
            compose.onNodeWithText(open).assertIsDisplayed()
            assertNull(vm.localTranscript.value)
        } finally {
            compose.runOnIdle { vm.repository.session.invalidate() }
            file.delete()
        }
    }

    @Test fun phoneModesKeepMarginsReadingPositionAndControlsWithMotionOnOrOff() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val episode = PodcastEpisode(
            "layout-episode", "layout-show", "layout-guid", "把时间留给声音：一次长途旅行的记录",
            description = (0..34).joinToString("") { "<p>${it.toString().padStart(2, '0')}:00 在路上听见城市与远方的故事，慢慢整理沿途的观察。本期从日常生活出发，聊一聊声音、旅行，以及那些值得记住的片刻。</p>" },
            audioUrl = "https://example.invalid/synthetic.mp3", durationSeconds = 2345, pubDate = "2026-11-12",
        )
        val show = PodcastSummary("layout-show", "合成声音档案", feedUrl = "https://example.invalid/feed", author = "合成主播", followed = true)
        val track = episode.toTrack(show)
        val dark = mutableStateOf(false)
        val rules = mutableStateOf(false)
        val preference = mutableStateOf(PodcastShowQueuePreference(action = "queue_next"))
        MockWebServer().use { server ->
            val cover = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).let { bitmap ->
                val canvas = android.graphics.Canvas(bitmap)
                canvas.drawColor(android.graphics.Color.rgb(98, 110, 80))
                val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(235, 222, 194) }
                canvas.drawCircle(64f, 64f, 34f, paint)
                ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
            }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path?.endsWith("/transcript") == true -> MockResponse().setBody("""{"status":"none"}""")
                    request.path?.contains("/episodes/layout-episode") == true -> MockResponse().setHeader("Content-Type", "application/json").setBody(Gson().toJson(episode))
                    request.path?.contains("/cover") == true -> MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(cover))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val serverUrl = server.url("/").toString()
            compose.runOnIdle {
                vm.repository.session.configure(serverUrl, true)
                vm.repository.session.write("wildstring_session=layout; Path=/; Max-Age=3600")
                vm.repository.session.bindAccount(Account("layout-user", "layout-user"))
                vm.settings.bindAccount(vm.repository.session.activeServerId, "layout-user")
                vm.settings.interfaceAnimations(true)
                vm.repository.rememberPlaybackTrack(track)
                compose.activity.setContent {
                    // This fixture replaces WildStringApp, including its system bar side effect.
                    val window = compose.activity.window
                    SideEffect {
                        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                            isAppearanceLightStatusBars = !dark.value
                            isAppearanceLightNavigationBars = !dark.value
                        }
                    }
                    CompositionLocalProvider(LocalDarkAppearance provides dark.value) {
                        MaterialTheme(colorScheme = if (dark.value) classicDarkColors else classicLightColors) {
                            Surface(Modifier.fillMaxSize()) {
                                if (rules.value) Column(Modifier.safeDrawingPadding()) {
                                    PodcastFollowedMenu(preference.value, false, null,
                                        { action, _ -> preference.value = preference.value.copy(action = action) }, {}, {}, {})
                                } else BoxWithConstraints(Modifier.fillMaxSize()) {
                                    PodcastPlayerScreen(vm, MusicState(current = track, duration = track.durationMs), wide = maxWidth >= 840.dp, dragEnabled = true,
                                        onBack = {}, onDismiss = {}, onDragOffset = { _, _ -> }, onQueue = {}, onSleep = {}, onCast = {})
                                }
                            }
                        }
                    }
                }
            }
            try {
                compose.waitUntil(10_000) { runBlocking { vm.repository.cachedPodcastEpisode(episode.id) } != null }
                val wide = compose.activity.resources.displayMetrics.run { widthPixels / density >= 840f }
                for (theme in listOf(false, true)) {
                    compose.runOnIdle { dark.value = theme }
                    val suffix = if (theme) "dark" else "light"
                    if (wide) compose.onNodeWithTag("podcast-cover-tab").assertDoesNotExist()
                    else compose.onNodeWithTag("podcast-cover-tab").performClick()
                    compose.onNodeWithTag("podcast-controls-full").assertIsDisplayed()
                    compose.onNodeWithTag("podcast-rewind").assertContentDescriptionEquals(uiString(R.string.pod_player_rewind_15))
                    compose.onNodeWithTag("podcast-forward").assertContentDescriptionEquals(uiString(R.string.pod_player_forward_30))
                    for (tag in listOf("podcast-speed", "podcast-next-queue")) {
                        compose.onNodeWithTag(tag).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                    }
                    compose.onNodeWithTag("podcast-next-queue")
                        .assertContentDescriptionEquals(uiString(R.string.pod_player_queue_label)).assertHasClickAction()
                    compose.onNodeWithTag("podcast-article-tab").assertTextEquals(uiString(R.string.pod_player_tab_article))
                    compose.onNodeWithTag("podcast-transcript-tab")
                        .assertIsDisplayed().assertHasClickAction().performClick()
                    compose.onNodeWithTag("podcast-transcript-tab").assertIsSelected()
                    compose.onNodeWithTag("podcast-transcript").assertIsDisplayed()
                    compose.onNodeWithTag("podcast-episode-favorite").assertIsDisplayed()
                    compose.waitUntil(5000) { compose.onAllNodesWithText(uiString(R.string.pod_transcript_timeline)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(uiString(R.string.pod_transcript_timeline)).assertIsDisplayed()
                    capture("podcast-transcript-$suffix")
                    compose.runOnIdle {
                        vm.localTranscript.value = LocalTranscript(requireNotNull(vm.repository.session.cacheScope()), track.id,
                            List(30) { index ->
                                val host = index % 2 == 0
                                TranscriptSegment(index * 6000L, (index + 1) * 6000L, if (host) "主持人" else "访谈嘉宾",
                                    if (host) "我们在路上听见了哪些平时容易忽略的声音？" else "我记得一列慢车经过桥下，站台上有人收起报纸。城市的节奏就在这些细小的声响里。")
                            })
                    }
                    compose.onNodeWithTag("transcript-line-0").assertIsDisplayed().assertIsSelected()
                    capture("podcast-transcript-loaded-$suffix")
                    compose.onNodeWithContentDescription(uiString(R.string.pod_transcript_close)).performClick()
                    compose.onNodeWithTag("podcast-article-tab").performClick()
                    compose.onNodeWithTag("podcast-article-tab").assertIsSelected()
                    if (wide) {
                        compose.onNodeWithTag("podcast-controls-full").assertIsDisplayed()
                        compose.onNodeWithTag("podcast-article").assertIsDisplayed()
                        capture("podcast-wide-$suffix")
                        continue
                    }
                    compose.onNodeWithTag("podcast-cover-tab").performClick()
                    compose.onNodeWithTag("podcast-cover-tab").assertIsSelected()
                    capture("podcast-cover-$suffix")
                    compose.onNodeWithTag("podcast-article-tab").performClick()
                    compose.onNodeWithTag("podcast-controls-compact").assertIsDisplayed()
                    val root = compose.onNodeWithTag("podcast-player").fetchSemanticsNode().boundsInRoot
                    val article = compose.onNodeWithTag("podcast-article-surface").fetchSemanticsNode().boundsInRoot
                    assertTrue("Reading surface must retain page margins", article.left > root.left && article.right < root.right)
                    compose.onNodeWithTag("podcast-jump-section").assertDoesNotExist()
                    capture("podcast-article-$suffix")
                    compose.onNodeWithTag("podcast-article").performTouchInput { swipeUp() }
                    val scroll = compose.onNodeWithTag("podcast-article").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                    assertTrue(scroll > 0f)
                    compose.onNodeWithTag("podcast-jump-section").assertIsDisplayed()
                        .assertTextEquals(uiString(R.string.pod_player_jump_section))
                    capture("podcast-jump-$suffix")
                    compose.onNodeWithTag("podcast-cover-tab").performClick()
                    compose.onNodeWithTag("podcast-article-tab").performClick()
                    val restored = compose.onNodeWithTag("podcast-article").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                    assertEquals(scroll, restored, 1f)
                    compose.onNodeWithTag("podcast-jump-section").performClick()
                    compose.onNodeWithTag("podcast-jump-section").assertDoesNotExist()
                    val returned = compose.onNodeWithTag("podcast-article").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                    assertTrue("Return scrolls back to the first paragraph", returned < scroll)
                }
                compose.runOnIdle { vm.settings.interfaceAnimations(false) }
                if (wide) {
                    compose.onNodeWithTag("podcast-transcript-tab").performClick()
                    compose.onNodeWithTag("podcast-transcript").assertIsDisplayed()
                    compose.onNodeWithTag("podcast-controls-full").assertIsDisplayed()
                } else {
                    compose.onNodeWithTag("podcast-cover-tab").performClick()
                    compose.onNodeWithTag("podcast-controls-full").assertIsDisplayed()
                    compose.onNodeWithTag("podcast-article-tab").performClick()
                    compose.onNodeWithTag("podcast-controls-compact").assertIsDisplayed()
                }
                for (theme in listOf(false, true)) {
                    compose.runOnIdle { dark.value = theme; rules.value = true }
                    val suffix = if (theme) "dark" else "light"
                    capture("podcast-rules-collapsed-$suffix")
                    compose.onNodeWithTag("podcast-follow-menu").performClick()
                    compose.onNodeWithTag("podcast-follow-options").assertIsDisplayed()
                    capture("podcast-rules-expanded-$suffix")
                    compose.onNodeWithTag("podcast-follow-option-queue_last").performClick()
                    compose.onNodeWithTag("podcast-follow-options").assertDoesNotExist()
                }
            } finally {
                compose.runOnIdle { vm.settings.interfaceAnimations(true); vm.repository.session.invalidate() }
            }
        }
    }
}
