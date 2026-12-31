package com.wildstring.app

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import com.wildstring.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class, qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NavigationTransitionMatrixTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val clock get() = compose.mainClock
    private val canvas = Color(0xffe8ebdc)
    private val settingsCanvas = Color(0xffd7e2ef)

    private fun render(content: @Composable () -> Unit) {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = canvas, surfaceContainerLow = settingsCanvas)) {
                Box(Modifier.width(1024.dp).height(120.dp).background(Color.Red).testTag("viewport")) { content() }
            }
        }
        compose.waitForIdle()
        clock.autoAdvance = false
    }

    @Test fun peerTabsReplaceEveryOtherTabOnTheFirstFrame() {
        val nav = LibraryNavigation()
        val tabs = nav.stacks.keys
        assertEquals(listOf("search", "library", "podcast", "books"), tabs.toList())
        val body: @Composable (LibraryPage) -> Unit = { Box(Modifier.fillMaxSize().testTag(it.query.tab)) }
        render { LibraryNavDisplay(nav, true, nav::pop, body, body, body) }
        for (from in tabs) for (to in tabs - from) {
            compose.runOnIdle { nav.select(from) }
            clock.advanceTimeBy(600)
            compose.runOnIdle {
                nav.select(to)
                Snapshot.sendApplyNotifications()
            }
            for (frames in listOf(1, 6, 30)) {
                repeat(frames) { clock.advanceTimeByFrame() }
                compose.onNodeWithTag(to).assertIsDisplayed()
                compose.onNodeWithTag(from).assertDoesNotExist()
            }
        }
    }

    @Composable private fun Source() {
        Box(Modifier.fillMaxSize().background(Color.Magenta).testTag("parent"))
    }

    // The content intentionally owns only a narrow column. An unpainted scene or
    // even a perfectly opaque column with a fading parent will expose the magenta layer.
    @Composable private fun Destination() {
        Box(Modifier.fillMaxSize().testTag("child"), contentAlignment = Alignment.Center) {
            Box(Modifier.widthIn(max = 760.dp).fillMaxSize().background(Color.Blue))
        }
    }

    private fun verifyPushAndPop(surface: Color, push: () -> Unit, pop: () -> Unit) {
        val view = compose.onNodeWithTag("viewport")
        val width = view.fetchSemanticsNode().size.width
        assertTrue(width > with(compose.density) { 760.dp.roundToPx() })
        var moving = false
        fun frame() {
            val child = compose.onAllNodesWithTag("child").fetchSemanticsNodes().singleOrNull() ?: return
            val left = child.positionInRoot.x.toInt() - view.fetchSemanticsNode().positionInRoot.x.toInt()
            moving = moving || left in 1 until width
            assertEquals(width, child.size.width)
            val pixels = view.captureToImage().toPixelMap()
            for ((x, expected) in listOf(8 to surface, width / 2 to Color.Blue, width - 8 to surface)) {
                if (left + x !in 0 until width) continue
                val actual = pixels[left + x, pixels.height / 2]
                assertEquals("frame=${clock.currentTime} x=$x offset=$left: $actual", expected.toArgb(), actual.toArgb())
            }
        }
        compose.runOnIdle(push)
        for (ticks in listOf(1, 1, 6, 30)) {
            repeat(ticks) { clock.advanceTimeByFrame() }
            frame()
        }
        compose.onNodeWithTag("child").assertIsDisplayed()
        assertTrue("No intermediate push frame sampled", moving)
        moving = false
        compose.runOnIdle(pop)
        for (ticks in listOf(1, 1, 6, 30)) {
            repeat(ticks) { clock.advanceTimeByFrame() }
            frame()
        }
        assertTrue("No intermediate pop frame sampled", moving)
        compose.onNodeWithTag("parent").assertIsDisplayed()
        compose.onNodeWithTag("child").assertDoesNotExist()
    }

    @Test fun catalogDetailHasOpaqueMargins() {
        val nav = LibraryNavigation().apply { select("library") }
        val root = nav.page
        render {
            LibraryNavDisplay(nav, true, nav::pop, {}, {}) { if (it == root) Source() else Destination() }
        }
        verifyPushAndPop(canvas, { nav.open(root.query.copy(collection = "albums")) }, nav::pop)
    }

    @Test fun profileRevealsTheSelectedTabOnlyAsItSlidesAway() {
        val nav = LibraryNavigation().apply { select("library") }
        val root = nav.page
        render {
            LibraryNavDisplay(nav, true, nav::pop, {}, {}) { if (it == root) Source() else Destination() }
        }
        verifyPushAndPop(canvas, nav::openPersonalPage, nav::pop)
    }

    @Test fun podcastDetailHasOpaqueMargins() {
        var show by mutableStateOf(false)
        val root = NavEntry("subscriptions") { Source() }
        val child = NavEntry("show") { Destination() }
        val pane = Color(0xfffff7eb)
        render { PageDisplay(if (show) listOf(root, child) else listOf(root), true, true, { show = false }, containerColor = pane) }
        verifyPushAndPop(pane, { show = true }, { show = false })
    }

    @Test fun settingsSectionHasOpaqueMargins() {
        var detail by mutableStateOf(false)
        render { SettingsTransition(detail, true, { it }) { if (it) Destination() else Source() } }
        verifyPushAndPop(settingsCanvas, { detail = true }, { detail = false })
    }

    @Test fun settingsWindowHasOpaqueMargins() {
        val nav = LibraryNavigation()
        render { LibraryScreenDisplay(nav, true, nav::pop, { Destination() }, {}, { Source() }) }
        verifyPushAndPop(settingsCanvas, { nav.layers.add(LibraryLayer.Settings()) }, nav::pop)
    }

    @Test fun resizingAnOpenChatRetainsTheSessionAndDraft() {
        val nav = LibraryNavigation().apply { layers.add(LibraryLayer.Assistant) }
        var rail by mutableStateOf(false)
        var mounts = 0
        lateinit var draft: MutableState<String>
        render {
            LibraryScreenDisplay(nav, true, nav::pop, {}, {
                val session = remember { ++mounts }
                draft = rememberSaveable { mutableStateOf("") }
                Box(Modifier.testTag("chat-$session-${draft.value}"))
            }, { Source() }, assistantOnRail = rail)
        }
        compose.runOnIdle { draft.value = "unsent" }
        for (wide in listOf(true, false)) {
            compose.runOnIdle { rail = wide }
            clock.advanceTimeByFrame()
            compose.onNodeWithTag("chat-1-unsent").assertExists()
        }
    }

    @Test fun assistantWindowHasOpaqueMargins() {
        val nav = LibraryNavigation()
        render { LibraryScreenDisplay(nav, true, nav::pop, {}, { Destination() }, { Source() }) }
        verifyPushAndPop(canvas, { nav.layers.add(LibraryLayer.Assistant) }, nav::pop)
    }

    @Test fun catalogResetDuringTransitionDoesNotReuseSaveableStateKey() {
        val nav = LibraryNavigation().apply { reset() }
        var tick by mutableIntStateOf(0)
        render {
            LibraryNavDisplay(nav, motion = true, onBack = nav::pop, podcastPage = {}, shelf = {}) { page ->
                Box(Modifier.fillMaxSize().testTag("page-${page.id}")) {
                    Box(Modifier.testTag("tick-$tick"))
                }
            }
        }
        compose.onNodeWithTag("page-5").assertIsDisplayed()
        compose.runOnIdle {
            nav.resetCatalog(nav.page.query)
            Snapshot.sendApplyNotifications()
        }
        repeat(30) { frame ->
            if (frame == 2) {
                compose.runOnIdle {
                    tick++
                    Snapshot.sendApplyNotifications()
                }
            }
            clock.advanceTimeByFrame()
        }
        compose.onNodeWithTag("page-9").assertIsDisplayed()
        compose.onNodeWithTag("page-5").assertDoesNotExist()
    }

    @Test fun replacingPodcastShowInPlaceDoesNotReuseSaveableStateKey() {
        val panes = NavBackStack<PodcastPane>(PodcastPane.Subscriptions, PodcastPane.Show("show-a"))
        render {
            val provider = entryProvider<PodcastPane> {
                entry(PodcastPane.Subscriptions, contentKey = PodcastPane.Subscriptions.contentKey) { Source() }
                entry<PodcastPane.Show>(clazzContentKey = { it.contentKey }) { show ->
                    Box(Modifier.fillMaxSize().testTag(show.contentKey))
                }
                entry<PodcastPane.Publisher>(clazzContentKey = { it.contentKey }) { pub ->
                    Box(Modifier.fillMaxSize().testTag(pub.contentKey))
                }
            }
            val entries = rememberDecoratedNavEntries(
                entries = panes.map(provider),
                entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
            )
            PageDisplay(entries, motion = true, foreground = true, onBack = {})
        }
        compose.onNodeWithTag("podcast:show-a").assertIsDisplayed()
        compose.runOnIdle {
            panes[panes.lastIndex] = PodcastPane.Show("show-b")
            Snapshot.sendApplyNotifications()
        }
        repeat(30) { clock.advanceTimeByFrame() }
        compose.onNodeWithTag("podcast:show-b").assertIsDisplayed()
        compose.onNodeWithTag("podcast:show-a").assertDoesNotExist()
    }

    @Test fun evictingDeepCatalogEntryDoesNotReuseSaveableStateKey() {
        val nav = LibraryNavigation().apply { select("library") }
        repeat(20) { index ->
            nav.open(nav.page.query.copy(collection = "albums", collectionId = "album-$index"))
        }
        assertEquals(20, nav.depth)
        render {
            LibraryNavDisplay(nav, motion = true, onBack = nav::pop, podcastPage = {}, shelf = {}) { page ->
                Box(Modifier.fillMaxSize().testTag("page-${page.id}"))
            }
        }
        var latestId = 0L
        compose.runOnIdle {
            nav.open(nav.page.query.copy(collection = "albums", collectionId = "album-20"))
            latestId = nav.page.id
            Snapshot.sendApplyNotifications()
        }
        repeat(30) { clock.advanceTimeByFrame() }
        compose.onNodeWithTag("page-$latestId").assertIsDisplayed()
    }
}
