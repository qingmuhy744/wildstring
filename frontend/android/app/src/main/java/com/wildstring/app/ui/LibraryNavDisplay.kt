package com.wildstring.app.ui

import androidx.compose.animation.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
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

/** Give each tab its own saveable entry decorator. Removing a tab from the visible path
 * must not pop its details or discard its list positions. */
@Composable
internal fun LibraryNavDisplay(
    navigation: LibraryNavigation,
    motion: Boolean,
    onBack: () -> Unit,
    radio: @Composable (LibraryPage.Radio) -> Unit,
    shelf: @Composable (LibraryPage.Shelf) -> Unit,
    catalog: @Composable (LibraryPage.Catalog) -> Unit,
) {
    val showRadio by rememberUpdatedState(radio)
    val showShelf by rememberUpdatedState(shelf)
    val showCatalog by rememberUpdatedState(catalog)
    val provider = entryProvider<LibraryPage> {
        entry<LibraryPage.Radio>(clazzContentKey = { it.id }) { showRadio(it) }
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
    PageDisplay(path, motion, navigation.layers.last() == LibraryLayer.Browser, onBack)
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
) {
    val showSettings by rememberUpdatedState(settings)
    val showAssistant by rememberUpdatedState(assistant)
    val showBrowser by rememberUpdatedState(browser)
    // The chat draft and its history position live across explicit exits and reopens.
    val chat = rememberSaveableStateHolder()
    val entries = rememberDecoratedNavEntries(
        backStack = navigation.layers.filterIsInstance<LibraryLayer.Screen>(),
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
        entryProvider = entryProvider {
            entry(LibraryLayer.Browser, contentKey = "browser") { showBrowser() }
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
    PageDisplay(entries, motion, navigation.layers.last() is LibraryLayer.Screen, onBack, listOf(settingsStrategy))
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
        val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
        val distance = with(LocalDensity.current) { 20.dp.roundToPx() } * direction
        val spatial = MaterialTheme.motionScheme.fastSpatialSpec<IntOffset>()
        val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
        Box(Modifier.fillMaxSize()) {
            if (navigation.screen !is LibraryLayer.Settings || scope.transition.currentState != EnterExitState.Visible) {
                CompositionLocalProvider(LocalPlayerTransition provides null) { previousEntries.last().Content() }
            }
            val foreground = with(scope) {
                Modifier.fillMaxSize().animateEnterExit(
                    enter = slideInHorizontally(spatial) { distance } + fadeIn(effects),
                    exit = slideOutHorizontally(spatial) { distance } + fadeOut(effects),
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
) {
    val scene = rememberSceneState(entries, sceneStrategies = strategies, onBack = onBack)
    val events = rememberNavigationEventState(scene)
    NavigationBackHandler(
        state = events,
        isBackEnabled = foreground && scene.previousScenes.isNotEmpty(),
        onBackCompleted = onBack,
    )
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val distance = with(LocalDensity.current) { 20.dp.roundToPx() } * direction
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    fun pop(key: Any) = EnterTransition.None togetherWith when {
        !motion || key == "settings" -> ExitTransition.None
        key == "assistant" -> slideOutHorizontally(WildStringMotion.pageExit) { direction * it }
        else -> slideOutHorizontally(spatial) { distance } + fadeOut(effects)
    }
    // With motion disabled mount the new scene immediately, including its semantics.
    key(if (motion) null else scene.currentScene.key) {
        NavDisplay(
            sceneState = scene,
            navigationEventState = events,
            modifier = Modifier.fillMaxSize().clipToBounds(),
            transitionSpec = {
                val enter = when {
                    !motion || targetState.key == "settings" -> EnterTransition.None
                    targetState.key == "assistant" -> slideInHorizontally(WildStringMotion.pageEnter) { direction * it }
                    else -> slideInHorizontally(spatial) { distance } + fadeIn(effects)
                }
                enter togetherWith ExitTransition.KeepUntilTransitionsFinished
            },
            popTransitionSpec = { pop(initialState.key) },
            predictivePopTransitionSpec = { pop(initialState.key) },
        )
    }
}
