package com.wildstring.app.ui

import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.rememberNavigationEventState
import androidx.navigation3.scene.rememberSceneState
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.compose.NavigationBackHandler
import com.wildstring.app.ui.designsystem.WildStringMotion
import com.wildstring.app.ui.designsystem.WildStringMotion.pushPage

/** Paint before the destination applies its own width limit, insets or loading state. */
@Composable
internal fun PageCanvas(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.background,
    content: @Composable () -> Unit,
) {
    // Preserve the destination constraints supplied by NavDisplay, including split panes.
    Box(modifier.fillMaxSize().background(containerColor), propagateMinConstraints = true) { content() }
}

@Composable
internal fun pageDirection() = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1

/** Give each tab its own saveable entry decorator. Removing a tab from the visible path
 * must not pop its details or discard its list positions. */
@Composable
internal fun LibraryNavDisplay(
    navigation: LibraryNavigation,
    motion: Boolean,
    onBack: () -> Unit,
    podcastPage: @Composable (LibraryPage.Podcasts) -> Unit,
    shelf: @Composable (LibraryPage.Shelf) -> Unit,
    catalog: @Composable (LibraryPage.Catalog) -> Unit,
) {
    val showPodcasts by rememberUpdatedState(podcastPage)
    val showShelf by rememberUpdatedState(shelf)
    val showCatalog by rememberUpdatedState(catalog)
    val provider = entryProvider<LibraryPage> {
        entry<LibraryPage.Podcasts>(clazzContentKey = { it.id }) { showPodcasts(it) }
        entry<LibraryPage.Shelf>(clazzContentKey = { it.id }) { showShelf(it) }
        entry<LibraryPage.Catalog>(clazzContentKey = { it.id }) { showCatalog(it) }
    }
    val entries = navigation.stacks.mapValues { (_, stack) ->
        rememberDecoratedNavEntries(
            backStack = stack,
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
            entryProvider = provider,
        )
    }
    val start = entries.getValue("search")
    val path = if (navigation.selected == "search") start else start + entries.getValue(navigation.selected)
    // Change the display identity, not the decorated entries. Selecting a peer
    // must never turn the start tab's back path into a push/pop animation.
    key(navigation.selected) {
        PageDisplay(path, motion, navigation.layers.last() == LibraryLayer.Browser, onBack)
    }
}

/** The rail and bottom bar stay outside the catalog transition. The assistant and settings
 * take the entire window. Media overlays share the existing player transition and its drag. */
@Composable
internal fun LibraryScreenDisplay(
    navigation: LibraryNavigation,
    motion: Boolean,
    onBack: () -> Unit,
    settings: @Composable (LibraryLayer.Settings) -> Unit,
    assistant: @Composable () -> Unit,
    browser: @Composable () -> Unit,
    assistantOnRail: Boolean = false,
    workbench: @Composable () -> Unit = {},
) {
    val showSettings by rememberUpdatedState(settings)
    val showWorkbench by rememberUpdatedState(workbench)
    val showAssistant by rememberUpdatedState(assistant)
    val showBrowser by rememberUpdatedState(browser)
    // The chat draft and its history position live across explicit exits and reopens.
    val chat = rememberSaveableStateHolder()
    val entries = rememberDecoratedNavEntries(
        backStack = navigation.layers.filterIsInstance<LibraryLayer.Screen>(),
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
        entryProvider = entryProvider {
            entry(LibraryLayer.Browser, contentKey = "browser") { showBrowser() }
            entry(LibraryLayer.Workbench, contentKey = "workbench") { showWorkbench() }
            entry(LibraryLayer.Assistant, contentKey = "assistant") {
                chat.SaveableStateProvider("workspace") { showAssistant() }
            }
            entry<LibraryLayer.Settings>(clazzContentKey = { "settings" }) { showSettings(it) }
        },
    )
    val settingsStrategy = remember(navigation) {
        SceneStrategy<LibraryLayer.Screen> { path ->
            if (path.last().contentKey == "settings") SettingsScene(path, navigation) else null
        }
    }
    // A rail shortcut opens without a push. Keep this choice for the whole visit:
    // resizing an open chat must not mount a second provider for the workspace.
    val shortcut = navigation.layers.firstOrNull { it == LibraryLayer.Assistant || it == LibraryLayer.Workbench }
    val railShortcut = remember(shortcut) { shortcut?.takeIf { assistantOnRail } }
    key(railShortcut) {
        PageDisplay(entries, motion, navigation.layers.last() is LibraryLayer.Screen, onBack, listOf(settingsStrategy))
    }
}

/** NavDisplay starts its outgoing animation one frame after the pop. Include the source
 * in the settings scene so it is already at its final position in that first frame.
 * Once settings covers it, remove the source from composition, focus and semantics. */
private data class SettingsScene(
    val path: List<NavEntry<LibraryLayer.Screen>>,
    val navigation: LibraryNavigation,
) : Scene<LibraryLayer.Screen> {
    override val key = path.last().contentKey
    override val entries = path.takeLast(2)
    override val previousEntries = path.dropLast(1)
    override val content: @Composable () -> Unit = {
        val scope = LocalNavAnimatedContentScope.current
        val direction = pageDirection()
        PageCanvas(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            if (navigation.screen !is LibraryLayer.Settings || scope.transition.currentState != EnterExitState.Visible) {
                CompositionLocalProvider(LocalPlayerTransition provides null) { previousEntries.last().Content() }
            }
            val foreground = with(scope) {
                Modifier.fillMaxSize().animateEnterExit(
                    enter = WildStringMotion.pageIn(direction),
                    exit = WildStringMotion.pageOut(direction),
                )
            }
            Box(foreground) { path.last().Content() }
        }
    }
}

@Composable
internal fun <T : Any> PageDisplay(
    entries: List<NavEntry<T>>,
    motion: Boolean,
    foreground: Boolean,
    onBack: () -> Unit,
    strategies: List<SceneStrategy<T>> = emptyList(),
    containerColor: Color = MaterialTheme.colorScheme.background,
) {
    val surfaceColor by rememberUpdatedState(containerColor)
    val canvasDecorator = remember {
        NavEntryDecorator<T> { entry ->
            val colors = MaterialTheme.colorScheme
            val color = if (entry.contentKey == "settings") colors.surfaceContainerLow else surfaceColor
            PageCanvas(containerColor = color) { entry.Content() }
        }
    }
    val pages = rememberDecoratedNavEntries(entries = entries, entryDecorators = listOf(canvasDecorator))
    val scene = rememberSceneState(pages, sceneStrategies = strategies, onBack = onBack)
    val events = rememberNavigationEventState(scene)
    NavigationBackHandler(
        state = events,
        isBackEnabled = foreground && scene.previousScenes.isNotEmpty(),
        onBackCompleted = onBack,
    )
    val direction = pageDirection()
    // SettingsScene draws its own moving child to keep its return destination stationary.
    fun pop(key: Any) = if (!motion || key == "settings") WildStringMotion.instantPage()
        else WildStringMotion.popPage(direction)
    // With motion disabled mount the new scene immediately, including its semantics.
    key(if (motion) null else scene.currentScene.key) {
        NavDisplay(
            sceneState = scene,
            navigationEventState = events,
            modifier = Modifier.fillMaxSize().clipToBounds(),
            transitionSpec = {
                if (!motion || targetState.key == "settings") WildStringMotion.instantPage()
                else pushPage(direction)
            },
            popTransitionSpec = { pop(initialState.key) },
            predictivePopTransitionSpec = { pop(initialState.key) },
        )
    }
}
