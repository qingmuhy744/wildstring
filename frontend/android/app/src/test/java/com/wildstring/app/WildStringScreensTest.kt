package com.wildstring.app

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.QueueRow
import com.wildstring.app.ui.WildStringApp
import com.wildstring.app.update.AppUpdater
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.rules.ErrorCollector
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore", "com.wildstring.app.playback.AudioCache"],
    shadows = [BookPlaybackSyncConflictTest.MemorySessionKey::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WildStringScreensTest {
    @get:Rule val differences = ErrorCollector()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test @Config(qualifiers = "zh-rCN-w432dp-h768dp-port-400dpi")
    fun phone() = screens("phone")

    @Test @Config(qualifiers = "zh-rCN-w1280dp-h800dp-land-xhdpi")
    fun pad() = screens("pad")

    @OptIn(com.github.takahirom.roborazzi.ExperimentalRoborazziApi::class)
    private fun screens(device: String) {
        val library = ScreenLibrary()
        val vm = compose.runOnUiThread {
            val activity = compose.activity
            activity.enableEdgeToEdge()
            library.createViewModel(activity)
        }
        compose.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val state = vm.state.value
            state.home != null && state.librariesSupported && !state.loading && state.sharing.data != null
        }
        compose.runOnUiThread {
            vm.settings.interfaceAnimations(false)
            // There is no Media3 service in the JVM. Supply its paused queue and keep the playhead fixed.
            val state = ReflectionHelpers.getField<MutableStateFlow<MusicState>>(vm, "mutable")
            val track = library.tracks.first()
            val queue = library.tracks.mapIndexed { index, item -> QueueRow(item.id, item.id, item.title, item.artist, index) }
            state.value = state.value.copy(
                current = track, duration = track.durationMs, entryId = track.id, queue = queue, mutationMessage = null,
            )
            vm.seek(library.home.positionMs)
        }
        val updater = AppUpdater(compose.activity.application)
        compose.setContent { WildStringApp(vm, updater) }

        // Act through accessibility so a platform press ripple cannot outlive the test clock.
        fun open(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)

        fun capture(screen: String, ready: SemanticsMatcher) {
            compose.waitUntil(15_000) { compose.onAllNodes(ready, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            for (theme in listOf("light", "dark")) {
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.onNodeWithTag("appearance-$theme").assertIsDisplayed()
                // Material navigation icons animate their tint across selection and theme changes.
                compose.mainClock.advanceTimeBy(512L)
                compose.waitForIdle()
                // Report all changed screens in one run, even when the shared palette changes.
                differences.checkSucceeds {
                    val file = "src/test/snapshots/$device-$theme-$screen.png"
                    // A phone sheet lives in a separate window. Capture it together with its backdrop.
                    if (device == "phone" && screen == "speech") captureScreenRoboImage(file)
                    else compose.onRoot().captureRoboImage(file)
                }
            }
        }

        compose.onNodeWithTag(if (device == "pad") "navigation-rail" else "bottom-navigation").assertIsDisplayed()
        capture("home", hasTestTag("home-daily-${library.tracks.first().id}"))
        open("nav-library")
        capture("music", hasTestTag("alphabet-rail"))
        open("catalog-playlists")
        capture("playlists", hasText(library.playlists.first().name))
        compose.onNodeWithTag("catalog-item-0").assertTextContains(library.playlists.first().name)
        open("nav-books")
        val card = "book-card-${library.books.first().id}"
        capture("bookshelf", hasTestTag(card))
        if (device == "phone") open("books-open-search")
        compose.onNodeWithTag("books-search").performTextReplacement(library.books.first().title)
        // Finish editing before capture so the blinking caret is outside the comparison.
        compose.onNodeWithTag("books-search").performImeAction()
        compose.waitUntil(15_000) { !compose.onNodeWithTag("book-card-book-1").isDisplayed() }
        capture("bookshelf-sparse", hasTestTag(card))
        if (device == "phone") open("books-close-search") else compose.onNodeWithTag("books-search").performTextClearance()
        compose.waitUntil(15_000) { compose.onNodeWithTag("book-card-book-1").isDisplayed() }
        open(card)
        // The directory and its reading history load independently.
        capture("book-detail", hasText(AppLanguage.string(R.string.chapter_unread)))
        open("nav-podcast")
        compose.waitUntil(15_000) { compose.runOnIdle {
            vm.podcastBrowser.state.value.listLoaded && vm.podcastCloud.value.preferences != null
        } }
        val show = "podcast-show-${library.shows.first().id}"
        if (device == "pad") open(show)
        capture("podcast", hasTestTag(if (device == "pad") "podcast-episode-${library.episodes.first().id}" else show))
        if (device == "phone") open(show)
        compose.waitUntil(10_000) { compose.onNodeWithTag("speech-find").isDisplayed() }
        open("speech-find")
        compose.onNodeWithTag("speech-name").performTextInput("林川")
        compose.onNodeWithTag("speech-keyword").performTextInput("城市")
        compose.onNodeWithTag("speech-keyword").performImeAction()
        if (device == "pad") {
            val panel = compose.onNodeWithTag("speech-side").assertIsDisplayed().assertWidthIsAtLeast(336.dp)
            val results = panel.fetchSemanticsNode().boundsInRoot
            val showPane = compose.onNodeWithTag("podcast-episodes").fetchSemanticsNode().boundsInRoot
            check(showPane.right <= results.left)
        } else {
            compose.onNodeWithTag("speech-sheet").assertIsDisplayed().assertHeightIsAtLeast(320.dp)
        }
        capture("speech", hasTestTag("speech-play-episode-0-868000"))
        open("speech-close")
        if (device == "phone") compose.runOnIdle { vm.back() }
        compose.waitUntil(10_000) { compose.onNodeWithTag("nav-profile").isDisplayed() }
        open("nav-profile")
        capture("profile", hasText(AppLanguage.string(R.string.statistics_hours_minutes, 2, 32)))
        compose.onNodeWithText(AppLanguage.string(R.string.login_devices)).assertDoesNotExist()
        compose.onNodeWithTag("catalog-item-0").assertDoesNotExist()
        open("mini-player-open")
        capture("player", hasTestTag("artwork-atmosphere"))
        compose.runOnIdle { vm.back() }
        compose.onNodeWithTag("nav-workbench").assertDoesNotExist()
        compose.runOnIdle {
            val state = ReflectionHelpers.getField<MutableStateFlow<MusicState>>(vm, "mutable")
            state.value = state.value.copy(libraries = state.value.libraries.map { it.copy(role = LibraryRole.Manager) })
        }
        if (device == "pad") {
            open("nav-workbench")
            capture("workbench", hasTestTag("workbench-apply"))
            val list = compose.onNodeWithTag("workbench-draft-coast").fetchSemanticsNode().boundsInRoot
            val action = compose.onNodeWithTag("workbench-apply").fetchSemanticsNode().boundsInRoot
            check(list.right < action.left)
        } else compose.onNodeWithTag("nav-workbench").assertDoesNotExist()
    }
}
