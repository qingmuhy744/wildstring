package com.wildstring.app

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.wildstring.app.data.*
import com.wildstring.app.ui.LibraryLayer
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.SharingState
import com.wildstring.app.ui.WildStringApp
import com.wildstring.app.update.AppUpdater
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37], qualifiers = "zh-rCN-w1280dp-h800dp-land-xhdpi",
    application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore", "com.wildstring.app.playback.AudioCache"],
    shadows = [BookPlaybackSyncConflictTest.MemorySessionKey::class],
)
class WorkbenchResizeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun workbenchKeepsSelectionAndRenameAcrossResize() {
        val library = ScreenLibrary()
        val show = library.shows.first().copy(canEdit = true)
        fun access(role: LibraryRole) = Sharing(listOf(
            SharingSpace("podcast", "podcast", "播客", role, displayed = true, requireConfirmation = false)
        ))
        library.response = { path, _ ->
            when (path) {
                "sharing" -> access(LibraryRole.Editor)
                "agent/drafts" -> mapOf("total" to 2, "items" to listOf("first", "second").map {
                    jsonBody("id" to it, "title" to it, "status" to "applied", "kind" to "metadata", "version" to 2)
                })
                "podcasts" -> listOf(show)
                "podcasts/show-0" -> PodcastDetail(show, library.episodes.take(1))
                "podcasts/episodes/episode-0/speakers" -> EpisodeSpeakers(4, listOf("host", "guest").map {
                    EpisodeSpeaker(it, it, null, false, null, emptyList())
                }, emptyList())
                else -> null
            }
        }
        val vm = compose.runOnUiThread { library.createViewModel(compose.activity) }
        compose.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.home != null && !vm.state.value.loading && vm.state.value.sharing.data != null
        }
        compose.runOnUiThread {
            vm.settings.interfaceAnimations(false)
            vm.settings.appearance("light")
        }
        val updater = AppUpdater(compose.activity.application)
        val width = mutableStateOf(1280.dp)
        compose.setContent {
            val window = LocalWindowInfo.current
            val density = LocalDensity.current
            val resized = remember(window, density) {
                object : WindowInfo by window {
                    override val containerSize get() = IntSize(with(density) { width.value.roundToPx() }, window.containerSize.height)
                }
            }
            CompositionLocalProvider(LocalWindowInfo provides resized) {
                Box { Box(Modifier.width(width.value)) { WildStringApp(vm, updater) } }
            }
        }
        fun tap(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
        fun narrow() {
            compose.runOnIdle { width.value = 800.dp }
            compose.onNodeWithTag("appearance-light").assertWidthIsEqualTo(800.dp)
            compose.runOnIdle { check(vm.navigation.layers.last() == LibraryLayer.Workbench) }
            compose.onNodeWithTag("nav-workbench").assertDoesNotExist()
            compose.onNodeWithTag("workbench-list").assertDoesNotExist()
            compose.onNodeWithTag("workbench-detail").assertIsDisplayed()
        }
        tap("nav-workbench")
        compose.waitUntil(10_000) { compose.onNodeWithTag("workbench-empty").isDisplayed() }
        tap("workbench-history")
        tap("workbench-draft-second")
        narrow()
        compose.onNodeWithText("second").assertIsDisplayed()
        tap("workbench-back-to-list")
        compose.onNodeWithTag("workbench-history").assertIsSelected()
        compose.onNodeWithTag("workbench-draft-second").assertIsSelected()
        compose.onNodeWithTag("workbench-detail").assertDoesNotExist()
        compose.runOnIdle { width.value = 1280.dp }
        tap("workbench-speakers")
        val guest = compose.onNodeWithTag("workbench-speaker-guest")
        compose.waitUntil(10_000) { guest.isDisplayed() }
        tap("workbench-speaker-guest")
        val name = compose.onNodeWithTag("workbench-name")
        name.performTextReplacement("Robin")
        narrow()
        name.assertTextContains("Robin")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        guest.assertIsSelected()
        tap("workbench-speaker-guest")
        name.assertTextContains("Robin")
        compose.onNodeWithTag("workbench-save").assertIsEnabled()
        compose.runOnIdle { width.value = 1280.dp }
        guest.assertIsSelected()
        name.assertTextContains("Robin")
        compose.runOnIdle {
            val state = ReflectionHelpers.getField<MutableStateFlow<MusicState>>(vm, "mutable")
            state.value = state.value.copy(sharing = SharingState(access(LibraryRole.Viewer)))
        }
        compose.onNodeWithTag("workbench").assertDoesNotExist()
        compose.runOnIdle { check(LibraryLayer.Workbench !in vm.navigation.layers) }
    }
}
