package com.wildstring.app

import com.wildstring.app.diagnostics.DiagnosticLog

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import com.wildstring.app.data.AppSettings
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.PodcastDownloadQueueDialog
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real app destinations and language recreation, using only a disposable local server. */
class SettingsExperienceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private class Fixture : AutoCloseable {
        val server = MockWebServer()
        val queuePolls = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var language = "en"
        private fun account() = """{"id":"settings-user","username":"settings-test","profile":"owner","language":"$language","enabled":true,"version":1}"""
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    return when {
                        path.endsWith("/auth/login") -> json(account()).setHeader("Set-Cookie", "wildstring_session=settings-test; Path=/; Max-Age=3600; HttpOnly")
                        path.endsWith("/agent/access") -> json("""{"enabled":true}""")
                        path.endsWith("/agent/connections") -> json("""{"items":[{"id":"test","name":"测试","model":"test","enabled":true}],"total":1}""")
                        path.endsWith("/auth/status") -> json("""{"configured":true,"authenticated":true,"user":${account()},"version":"0.8.2","build":{"build_number":91,"commit_sha":"0123456789abcdef0123456789abcdef01234567","commit_time":"2026-11-07T02:00:00Z","dirty":true}}""")
                        path.endsWith("/auth/preferences") -> {
                            language = JsonParser.parseString(request.body.readUtf8()).asJsonObject.get("language").asString
                            json(account())
                        }
                        path.endsWith("/podcasts/downloads/mine") -> {
                            queuePolls.incrementAndGet()
                            json("{}")
                        }
                        path.endsWith("/playback/state") -> json("""{"version":1,"device_id":"peer","track_ids":["one","two"],"index":0,"position_ms":1000,"mode":"sequential","playback_state":"paused"}""")
                        path.endsWith("/auth/logout") -> MockResponse().setResponseCode(204)
                        path.endsWith("/recommendations/home") -> json("""{"albums":[{"id":"settings-album","title":"中文专辑名","artists":["测试艺人"],"track_count":1}],"books":[],"episodes":[]}""")
                        path.endsWith("/recommendations/daily") -> json("""{"items":[]}""")
                        path.endsWith("/albums") -> json("""{"items":[{"id":"settings-album","title":"中文专辑名","artists":["测试艺人"],"track_count":1}],"total":1,"limit":50,"offset":0}""")
                        path.endsWith("/tracks") || path.endsWith("/playlists") -> json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                        path.endsWith("/libraries") -> json("""{"items":[{"id":"library-1","name":"Library A"},{"id":"library-2","name":"Library B"}]}""")
                        path.endsWith("/lastfm") -> json("""{"configured":false,"connected":false,"scrobble":false,"now_playing":false,"version":0}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }
        override fun close() = server.close()
    }

    private fun connect(fixture: Fixture): MusicViewModel {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        runBlocking { vm.connect(fixture.server.url("/").toString(), "settings-test", "public-test-password", true).join() }
        compose.waitUntil(15_000) { vm.state.value.connected && !vm.state.value.loading && !vm.state.value.home?.albums.isNullOrEmpty() }
        val home = if (fixture.language == "zh") "主页" else "Home"
        compose.waitUntil(10_000) { compose.onAllNodesWithText(home).fetchSemanticsNodes().isNotEmpty() }
        return vm
    }

    private fun settings() {
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.settings_title)).performClick()
        compose.onNodeWithTag("setting-category-account").assertIsDisplayed()
    }

    private fun category(name: String) {
        compose.onNodeWithTag("setting-category-$name").performScrollTo().performClick()
    }

    private fun returnToCategories() {
        if (!compose.onNodeWithTag("settings-two-pane").isDisplayed()) {
            compose.onNodeWithTag("settings-back").performClick()
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val root = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.waitForIdle(500, 5_000)
        // System bars can present a later frame than the Compose content after a theme change.
        android.os.SystemClock.sleep(600)
        val screenshot = automation.takeScreenshot() ?: return
        File(root).mkdirs()
        File(root, name).outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        screenshot.recycle()
    }

    @Test fun backRevealsStationaryNavigationAndKeepsTheSettingsBarInPlace() {
        Fixture().use { fixture ->
            val clock = compose.mainClock
            fun x(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.positionInRoot?.x
            val scale = android.provider.Settings.Global.ANIMATOR_DURATION_SCALE
            val original = android.provider.Settings.Global.getFloat(compose.activity.contentResolver, scale, 1f)
            fun systemMotion(value: Float) {
                val command = "settings put global $scale $value"
                ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).use { it.readBytes() }
                compose.waitUntil(5_000) { android.animation.ValueAnimator.areAnimatorsEnabled() == (value > 0f) }
            }
            val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
            try {
                systemMotion(0f)
                connect(fixture)
                systemMotion(1f)
                compose.runOnIdle { vm.settings.interfaceAnimations(true) }
                val nav = if (x("navigation-rail") != null) "rail-settings" else "nav-library"
                val home = checkNotNull(x(nav))
                settings()
                val split = x("settings-two-pane") != null
                category("playback")
                capture("settings-playback.png")
                val problems = mutableListOf<String>()
                if (!split) {
                    clock.autoAdvance = false
                    compose.onNodeWithTag("settings-back").performClick()
                    val back = mutableListOf<Float>()
                    val detail = mutableListOf<Float>()
                    repeat(22) {
                        clock.advanceTimeByFrame()
                        back += checkNotNull(x("settings-back"))
                        x("setting-quality")?.let { detail += it }
                    }
                    problems += MotionAssertions.staysPut("settings back button", back)
                    if (detail.size < 4 || detail.last() - detail.first() < MotionAssertions.MIN_TRAVEL_PX) {
                        problems += "Detail disappeared without transitioning: $detail"
                    }
                    problems += MotionAssertions.continuousCurve("return to categories", detail)
                    clock.autoAdvance = true
                    compose.onNodeWithTag("setting-category-playback").assertIsDisplayed()
                }
                clock.autoAdvance = false
                compose.onNodeWithTag("settings-back").performClick()
                val page = mutableListOf<Float>()
                val button = mutableListOf<Float>()
                val navigation = mutableListOf<Float>()
                repeat(22) {
                    clock.advanceTimeByFrame()
                    x("settings-page")?.let { page += it }
                    x("settings-back")?.let { button += it }
                    x(nav)?.let { navigation += it }
                }
                val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
                if (output != null) File(output, "settings-frames.txt").writeText(
                    "Page $page\nBack $button\nNavigation $navigation\n",
                )
                if (page.size < 4 || page.last() - page.first() < MotionAssertions.MIN_TRAVEL_PX) {
                    problems += "Settings disappeared without transitioning: $page"
                }
                problems += MotionAssertions.continuousCurve("settings exit", page)
                problems += MotionAssertions.movesTogether("settings and its back button", page, button)
                assertEquals("Navigation should be available throughout Back", 22, navigation.size)
                problems += MotionAssertions.staysPut("catalog navigation", listOf(home) + navigation)
                assertTrue("Page $page, button $button, navigation $navigation: $problems", problems.isEmpty())
                compose.onNodeWithTag("settings-page").assertDoesNotExist()
                assertEquals(home, checkNotNull(x(nav)), 1f)
                clock.autoAdvance = true
                capture("catalog-return.png")

                for (system in listOf(false, true)) {
                    systemMotion(if (system) 0f else 1f)
                    compose.runOnIdle { vm.settings.interfaceAnimations(system) }
                    settings()
                    clock.autoAdvance = false
                    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                    clock.advanceTimeByFrame()
                    compose.onNodeWithTag("settings-page").assertDoesNotExist()
                    assertEquals(home, checkNotNull(x(nav)), 1f)
                    clock.autoAdvance = true
                }
            } finally {
                clock.autoAdvance = true
                systemMotion(original)
                compose.runOnIdle { vm.settings.interfaceAnimations(true) }
                runBlocking { vm.logout().join() }
            }
        }
    }

    @Test fun handoffChoiceRevealsManualQueueAndKeepsBothActionsReachable() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                compose.runOnIdle { vm.settings.appearance("light"); vm.syncMode("ask") }
                settings()
                category("playback")
                compose.onNodeWithText(compose.activity.getString(R.string.handoff_ask_option)).performScrollTo().assertIsDisplayed()
                capture("handoff-settings.png")
                compose.onNodeWithText(compose.activity.getString(R.string.settings_music_handoff)).performScrollTo().performClick()
                compose.onNodeWithTag("handoff-ask").assertIsSelected()
                compose.onNodeWithTag("handoff-load").assertDoesNotExist()
                capture("handoff-choices.png")
                compose.onNodeWithTag("handoff-off").performClick()
                compose.onNodeWithTag("handoff-off").assertIsSelected()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("handoff-load").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("handoff-upload").performScrollTo().assertIsNotEnabled()
                compose.onNodeWithTag("handoff-load").assertIsDisplayed().assertIsEnabled()
                capture("handoff-manual.png")
                compose.runOnIdle { vm.settings.appearance("dark") }
                capture("handoff-manual-dark.png")
                compose.onNodeWithTag("handoff-manual").performClick()
                compose.onNodeWithTag("handoff-load").assertDoesNotExist()
            } finally {
                compose.runOnIdle { vm.syncMode("ask"); vm.settings.appearance("system") }
                runBlocking { vm.logout().join() }
            }
        }
    }

    @Test fun downloadPollingStopsAndResumesWithTheScreen() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                compose.runOnIdle {
                    compose.activity.setContent { MaterialTheme { PodcastDownloadQueueDialog(vm) {} } }
                }
                compose.onNodeWithTag("podcast-download-queue-dialog").assertIsDisplayed()
                compose.waitUntil(10_000) { fixture.queuePolls.get() > 0 }
                val scenario = compose.activityRule.scenario
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                val stoppedAt = fixture.queuePolls.get()
                compose.mainClock.advanceTimeBy(4_500)
                assertEquals(stoppedAt, fixture.queuePolls.get())
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                compose.waitUntil(10_000) { fixture.queuePolls.get() > stoppedAt }
            } finally { runBlocking { vm.logout().join() } }
        }
    }

    @Test fun readerModelsOpenFromSettingsAndKeepTheDeviceDefault() {
        Fixture().use { fixture ->
            fixture.language = "zh"
            val vm = connect(fixture)
            val original = vm.readerModels.defaultEngine.value
            try {
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.waitUntil(5_000) { compose.onNodeWithTag("appearance-$theme").isDisplayed() }
                settings()
                val entry = compose.onNodeWithTag("setting-category-readermodels")
                entry.performScrollTo().assertIsDisplayed()
                auditShot("settings-models-entry", settle = true)
                entry.performClick()
                val auto = compose.onNodeWithTag("reader-engine-auto")
                auto.performClick().assertIsSelected()
                compose.onNodeWithTag("reader-model-speech").assertExists()
                compose.onNodeWithTag("reader-model-translation").assertExists()
                auditShot("settings-models", settle = true)
                val local = compose.onNodeWithTag("reader-engine-local")
                local.performClick().assertIsSelected()
                if (compose.onNodeWithTag("settings-two-pane").isDisplayed()) {
                    entry.assertIsSelected()
                    category("account")
                } else {
                    androidx.test.espresso.Espresso.pressBack()
                }
                category("readermodels")
                local.assertIsSelected()
            } finally {
                compose.runOnIdle {
                    vm.readerModels.setDefaultEngine(original)
                    vm.settings.appearance("system")
                }
                runBlocking { vm.logout().join() }
            }
        }
    }

    @Test fun developerLogRequiresOptInAndDiscardsWhenDisabled() {
        Fixture().use { fixture ->
            fixture.language = "zh"
            val vm = connect(fixture)
            try {
                val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.waitUntil(5000) { compose.onNodeWithTag("appearance-$theme").isDisplayed() }
                settings()
                capture("settings-landing.png")
                category("about")
                val options = compose.onNodeWithTag("setting-developer-options")
                options.performScrollTo().assertTextContains(uiString(R.string.diagnostics_idle))
                capture("developer-entry.png")
                options.performClick()
                val logging = compose.onNodeWithTag("debug-log")
                logging.assertIsOff()
                compose.onNodeWithTag("preview-log").assertDoesNotExist()
                capture("diagnostics-off.png")
                logging.performClick()
                compose.onNodeWithTag("debug-detail").assertIsOff().performClick().assertIsOn()
                capture("diagnostics-on.png")
                compose.onNodeWithTag("preview-log").performScrollTo().performClick()
                val report = compose.onNodeWithTag("diagnostics-report")
                report.assertTextContains("diagnostics started", substring = true)
                report.assertTextContains("diagnostics detail_on", substring = true)
                assertFalse(DiagnosticLog.report().contains("settings-test"))
                capture("diagnostics-preview.png")
                compose.onNodeWithTag("copy-log").performClick()
                compose.onNodeWithText(uiString(R.string.copied)).assertExists()
                androidx.test.espresso.Espresso.pressBack()
                logging.assertIsOn()
                androidx.test.espresso.Espresso.pressBack()
                options.assertTextContains(uiString(R.string.diagnostics_active)).performClick()
                logging.performClick().assertIsOff()
                assertTrue(DiagnosticLog.report().isEmpty())
                assertEquals(0L, DiagnosticLog.detailUntil.value)
                logging.performClick()
                compose.onNodeWithTag("clear-log").performScrollTo().performClick()
                assertTrue(DiagnosticLog.report().isEmpty())
                logging.performClick().assertIsOff()
            } finally {
                compose.runOnIdle { vm.settings.appearance("system") }
                DiagnosticLog.enable(false)
                runBlocking { vm.logout().join() }
            }
        }
    }

    @Test fun aboutShowsAndCopiesBuildIdentity() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                settings()
                category("about")
                compose.onNodeWithText("${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}" + if (BuildConfig.BUILD_DIRTY) " dirty" else "").performScrollTo().assertIsDisplayed()
                capture("settings-about-client.png")
                compose.onNodeWithText("0.8.2+91 dirty").performScrollTo().assertIsDisplayed()
                compose.onNodeWithText("Commit time (UTC): 2026-11-07T02:00:00Z").performScrollTo().assertIsDisplayed()
                val serverSha = "0123456789abcdef0123456789abcdef01234567"
                compose.onNodeWithTag("about-hash-Server").performScrollTo().assertHasClickAction().assertHeightIsAtLeast(48.dp)
                compose.onNodeWithText(serverSha).assertIsDisplayed()
                capture("settings-about-server.png")
                val label = hasText(uiString(R.string.about_commit_hash)) and hasAnyAncestor(hasTestTag("about-hash-Server"))
                compose.onNode(label, useUnmergedTree = true).performTouchInput { click() }
                compose.onNodeWithText("Commit hash copied").assertIsDisplayed()
                val clipboard = compose.activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                assertEquals(serverSha, clipboard.primaryClip?.getItemAt(0)?.text.toString())
                capture("settings-about-copied.png")
                if (BuildConfig.GIT_SHA.isNotBlank()) {
                    compose.onNodeWithText(BuildConfig.GIT_SHA, useUnmergedTree = true).performScrollTo().performTouchInput { click() }
                    assertEquals(BuildConfig.GIT_SHA, clipboard.primaryClip?.getItemAt(0)?.text.toString())
                }
            } finally { runBlocking { vm.logout().join() } }
        }
    }

    @Test fun assistantSettingsStayInPreferencesAndChatUsesItsOwnDestination() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                settings()
                category("assistant")
                compose.onNodeWithTag("setting-inbox").assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.settings_research)).assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.settings_notifications)).assertIsDisplayed()
                compose.onNodeWithTag("agent-chat-input").assertDoesNotExist()
                compose.onNodeWithTag("agent-tab-drafts").assertDoesNotExist()
                for (theme in listOf("light", "dark")) {
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    capture("settings-assistant-$theme.png")
                }
                compose.runOnIdle { vm.settings.appearance("system") }
                returnToCategories()
                compose.onNodeWithTag("settings-back").performClick()
                compose.onNodeWithTag("nav-assistant").performClick()
                compose.onNodeWithTag("agent-chat-input").assertIsDisplayed()
                compose.onNodeWithTag("settings-page").assertDoesNotExist()
            } finally { runBlocking { vm.logout().join() } }
        }
    }

    @Test fun categoriesKeepCapacityControlsInChildPagesAndRestoreAfterRecreation() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                settings()
                listOf("account", "playback", "podcast", "appearance", "storage", "assistant", "about").forEach {
                    compose.onNodeWithTag("setting-category-$it").performScrollTo().assertIsDisplayed()
                }
                compose.onNodeWithTag("setting-audio-cache").assertDoesNotExist()
                capture("settings-categories-en.png")
                category("storage")
                compose.onNodeWithTag("setting-audio-cache").performScrollTo().performClick()
                compose.onNodeWithTag("setting-option-audio-cache-32768").performScrollTo().assertIsDisplayed()
                capture("settings-cache-capacities-en.png")
                compose.onNodeWithTag("setting-option-audio-cache-32768").performClick()
                compose.runOnIdle { assertEquals(32768, vm.settings.state.value.audioMb) }
                compose.activityRule.scenario.recreate()
                compose.onNodeWithTag("setting-audio-cache").assertIsDisplayed().performClick()
                compose.onNodeWithTag("setting-option-audio-cache-32768").performScrollTo().assertIsSelected()
                compose.onNodeWithTag("setting-option-audio-cache-2048").performScrollTo().performClick()
                val reopened = AppSettings(InstrumentationRegistry.getInstrumentation().targetContext)
                reopened.bindAccount(vm.repository.session.activeServerId, vm.state.value.account!!.id)
                assertEquals(2048, reopened.state.value.audioMb)
                returnToCategories()
                compose.onNodeWithTag("setting-category-storage").assertIsDisplayed()
                category("playback")
                compose.onNodeWithTag("setting-audio-cache").assertDoesNotExist()
                val twoPane = compose.onNodeWithTag("settings-two-pane").isDisplayed()
                compose.waitForKeyWindow(compose.onNodeWithTag("settings-back"))
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                if (!twoPane) {
                    compose.onNodeWithTag("setting-category-playback").assertIsDisplayed()
                    compose.onNodeWithTag("settings-back").performClick()
                }
                compose.onNodeWithTag("discovery-page").assertIsDisplayed()
            } finally { runBlocking { vm.logout().join() } }
        }
    }

    @Test fun tabletCategoriesKeepSelectionAcrossWindowSizes() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            fun shell(command: String) {
                ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).use { it.readBytes() }
            }
            try {
                settings()
                category("playback")
                shell("wm size 1600x1000")
                shell("wm density 160")
                compose.waitUntil(20_000) { compose.onAllNodesWithTag("settings-two-pane").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("setting-category-playback").assertIsSelected()
                compose.onNodeWithTag("setting-quality").assertIsDisplayed()
                category("appearance")
                compose.onNodeWithTag("setting-theme-light").performClick()
                compose.onNodeWithTag("setting-theme-light").assertIsSelected()
                capture("settings-tablet-appearance-light.png")
                compose.onNodeWithTag("setting-theme-dark").performClick()
                compose.onNodeWithTag("setting-theme-dark").assertIsSelected()
                capture("settings-tablet-appearance-dark.png")
                compose.onNodeWithTag("setting-theme-light").performClick()
                category("storage")
                compose.onNodeWithTag("setting-category-storage").assertIsSelected()
                capture("settings-tablet-landscape-light.png")
                compose.onNodeWithTag("setting-audio-cache").performScrollTo().performClick()
                compose.onNodeWithTag("setting-option-audio-cache-2048").performScrollTo().performClick()
                compose.runOnIdle { assertEquals(2048, vm.settings.state.value.audioMb) }
                compose.runOnIdle { vm.settings.appearance("dark") }
                capture("settings-tablet-landscape-dark.png")
                compose.runOnIdle { vm.settings.appearance("light") }
                shell("wm size 800x1200")
                compose.waitUntil(20_000) { compose.onAllNodesWithTag("settings-two-pane").fetchSemanticsNodes().isEmpty() }
                compose.onNodeWithTag("setting-audio-cache").performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("settings-back").performClick()
                compose.onNodeWithTag("setting-category-storage").assertIsDisplayed()
                shell("wm size 1000x1600")
                compose.waitUntil(20_000) { compose.onAllNodesWithTag("settings-two-pane").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("setting-category-account").assertIsSelected()
                capture("settings-tablet-portrait-light.png")
                compose.runOnIdle { vm.settings.appearance("dark") }
                capture("settings-tablet-portrait-dark.png")
            } finally {
                shell("wm size reset")
                shell("wm density reset")
                compose.runOnIdle { vm.settings.appearance("system") }
                runBlocking { vm.logout().join() }
            }
        }
    }

    @Test fun languageSelectionRecreatesTheAppAndLocalizesDiscoveryAndSettings() {
        Fixture().use { fixture ->
            val vm = connect(fixture)
            try {
                compose.onNodeWithText("Recently added albums").assertIsDisplayed()
                compose.onNodeWithText("Daily mix").assertIsDisplayed()
                compose.onNodeWithText("中文专辑名").assertIsDisplayed()
                compose.onNodeWithText("最近加入的专辑").assertDoesNotExist()
                capture("discovery-localized-en.png")
                settings()
                category("account")
                compose.onNodeWithText("Custom profile picture").performScrollTo().assertIsDisplayed()
                compose.onNodeWithText("Connect Last.fm").performScrollTo().assertIsDisplayed()
                capture("settings-account-en.png")
                returnToCategories()
                category("about")
                compose.onNodeWithText("Check for updates").assertIsDisplayed()
                returnToCategories()
                category("appearance")
                capture("settings-appearance.png")
                compose.onNodeWithTag("interface-animations").assertIsDisplayed().performClick()
                compose.runOnIdle { assertFalse(vm.settings.state.value.interfaceAnimations) }
                compose.onNodeWithTag("interface-animations").performClick()
                compose.runOnIdle { assertTrue(vm.settings.state.value.interfaceAnimations) }
                compose.onNodeWithTag("setting-language").performScrollTo().performClick()
                compose.onNodeWithTag("setting-option-language-zh").performClick()
                compose.waitUntil(10_000) {
                    fixture.language == "zh" && runCatching {
                        compose.onAllNodesWithText("外观与语言").fetchSemanticsNodes().isNotEmpty()
                    }.getOrDefault(false)
                }
                compose.onNodeWithText("语言").assertIsDisplayed()
                returnToCategories()
                compose.onNodeWithText("缓存与下载").assertIsDisplayed()
                capture("settings-categories-zh.png")
                compose.onNodeWithTag("settings-back").performClick()
                compose.onNodeWithText("最近加入的专辑").assertIsDisplayed()
                compose.onNodeWithText("每日音乐").assertIsDisplayed()
                compose.onNodeWithText("中文专辑名").assertIsDisplayed()
                compose.onNodeWithText("Home").assertDoesNotExist()
                capture("discovery-localized-zh.png")
                compose.runOnIdle { vm.settings.appearance("dark") }
                compose.onNodeWithTag("appearance-dark").assertExists()
                capture("discovery-dark-zh.png")
                compose.runOnIdle { vm.settings.appearance("system") }
                settings()
                category("storage")
                compose.onNodeWithTag("setting-audio-cache").performClick()
                compose.onNodeWithText("取消").assertIsDisplayed()
                compose.onNodeWithTag("setting-option-audio-cache-8192").performScrollTo().performClick()
                assertEquals(8192, vm.settings.state.value.audioMb)
                capture("settings-cache-zh.png")
            } finally { runBlocking { vm.logout().join() } }
        }
    }
}
