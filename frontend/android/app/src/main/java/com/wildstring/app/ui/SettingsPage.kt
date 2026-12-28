@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.wildstring.app.R
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Reveal the parent at its final position. Only the foreground page travels. */
@Composable
internal fun <T> SettingsTransition(
    target: T,
    motion: Boolean,
    isDetail: (T) -> Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit,
) {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val distance = with(LocalDensity.current) { 20.dp.roundToPx() } * direction
    AnimatedContent(target, modifier = modifier, transitionSpec = {
        val opening = isDetail(targetState)
        val duration = if (opening) 200 else 160
        val transform = when {
            !motion -> EnterTransition.None togetherWith ExitTransition.None
            opening -> {
                val slide = if (isDetail(initialState)) EnterTransition.None
                    else slideInHorizontally(tween(duration, easing = LinearOutSlowInEasing)) { distance }
                (fadeIn(tween(duration, easing = LinearOutSlowInEasing)) + slide) togetherWith
                    ExitTransition.KeepUntilTransitionsFinished
            }
            else -> EnterTransition.None togetherWith
                (fadeOut(tween(duration, easing = LinearOutSlowInEasing)) +
                    slideOutHorizontally(tween(duration, easing = LinearOutSlowInEasing)) { distance })
        }
        transform.targetContentZIndex = if (opening) 1f else -1f
        transform.using(null)
    }, label = "settings-navigation") { page ->
        if (motion || page == target) content(page)
    }
}

/** A destination with one scroll owner. The toolbar never participates in content dragging. */
@Composable internal fun SettingsPage(
    back: () -> Unit,
    bottomBar: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    backEnabled: Boolean = true,
    section: SettingsSection? = null,
    motion: Boolean = false,
    sidebarScrollState: ScrollState = rememberScrollState(),
    sidebar: (@Composable () -> Unit)? = null,
    title: String = stringResource(R.string.settings_title),
    content: @Composable ColumnScope.(SettingsSection?) -> Unit,
) {
    BackHandler(enabled = backEnabled, onBack = back)
    val pages = rememberSaveableStateHolder()
    val surface = MaterialTheme.colorScheme.surfaceContainerLow
    Scaffold(modifier = Modifier.fillMaxSize().testTag("settings-page"),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = surface,
        snackbarHost = snackbarHost,
        bottomBar = {
            bottomBar()
        },
        topBar = {
            TopAppBar(title = {
                if (sidebar != null) Text(title)
                else SettingsTransition(section, motion, isDetail = { it != null }) { page ->
                    Text(page?.let { stringResource(it.title) } ?: title, Modifier.fillMaxWidth().background(surface))
                }
            }, navigationIcon = {
                IconButton({ if (backEnabled) back() }, Modifier.testTag("settings-back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
            }, windowInsets = WindowInsets(0, 0, 0, 0),
                colors = TopAppBarDefaults.topAppBarColors(containerColor = surface))
        }) { padding ->
        val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val uncoveredNavigation = (navigationBottom - padding.calculateBottomPadding()).coerceAtLeast(0.dp)
        Row(Modifier.fillMaxSize().padding(padding).padding(bottom = uncoveredNavigation).then(if (sidebar != null) Modifier.testTag("settings-two-pane") else Modifier)) {
            if (sidebar != null) Column(
                Modifier.width(260.dp).fillMaxHeight().testTag("settings-categories")
                    .verticalScroll(sidebarScrollState, overscrollEffect = null)
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            ) { sidebar() }
            SettingsTransition(section, motion, isDetail = { it != null },
                modifier = Modifier.weight(1f).fillMaxHeight().clipToBounds()) { displayed ->
                pages.SaveableStateProvider(displayed?.name ?: "home") {
                    Box(
                        Modifier.fillMaxSize().background(surface).verticalScroll(rememberScrollState(), overscrollEffect = null),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Column(
                            Modifier.widthIn(max = 720.dp).fillMaxWidth()
                                .testTag("settings-scroll")
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) { content(displayed) }
                    }
                }
            }
        }
    }
}
