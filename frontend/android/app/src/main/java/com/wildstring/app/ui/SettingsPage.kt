@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.ui.graphics.Color
import com.wildstring.app.ui.designsystem.WildStringMotion
import com.wildstring.app.ui.designsystem.WildStringMotion.pushPage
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.wildstring.app.R
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.designsystem.TwoPaneSplitShell

/** Reveal the parent at its final position. Only the foreground page travels. */
@Composable
internal fun <T> SettingsTransition(
    target: T,
    motion: Boolean,
    isDetail: (T) -> Boolean,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable (T) -> Unit,
) {
    val direction = pageDirection()
    AnimatedContent(target, modifier = modifier, transitionSpec = {
        val opening = isDetail(targetState)
        val transform = when {
            !motion || opening == isDetail(initialState) -> WildStringMotion.instantPage()
            opening -> pushPage(direction)
            else -> WildStringMotion.popPage(direction)
        }
        transform.targetContentZIndex = if (opening) 1f else -1f
        transform.using(null)
    }, label = "settings-navigation") { page ->
        if (motion || page == target) PageCanvas(containerColor = containerColor) { content(page) }
    }
}

/** A destination with one scroll owner. The toolbar never participates in content dragging. */
@Composable internal fun SettingsPage(
    back: () -> Unit,
    bottomBar: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    backEnabled: Boolean = true,
    handleSystemBack: Boolean = true,
    section: SettingsSection? = null,
    motion: Boolean = false,
    sidebarScrollState: ScrollState = rememberScrollState(),
    sidebar: (@Composable () -> Unit)? = null,
    title: String = stringResource(R.string.settings_title),
    content: @Composable ColumnScope.(SettingsSection?) -> Unit,
) {
    BackHandler(enabled = backEnabled && handleSystemBack, onBack = back)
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
                Text(if (sidebar == null && section != null) stringResource(section.title) else title,
                    fontWeight = FontWeight.SemiBold)
            }, navigationIcon = {
                IconButton({ if (backEnabled) back() }, Modifier.testTag("settings-back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
            }, windowInsets = WindowInsets(0, 0, 0, 0),
                colors = TopAppBarDefaults.topAppBarColors(containerColor = surface))
        }) { padding ->
        val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val uncoveredNavigation = (navigationBottom - padding.calculateBottomPadding()).coerceAtLeast(0.dp)
        TwoPaneSplitShell(if (sidebar != null) 260.dp else null,
            Modifier.fillMaxSize().padding(padding).then(if (sidebar != null) Modifier.testTag("settings-two-pane") else Modifier), sidebar = {
            if (sidebar != null) Column(
                Modifier.fillMaxSize().testTag("settings-categories")
                    .verticalScroll(sidebarScrollState, overscrollEffect = null)
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp + uncoveredNavigation),
            ) { sidebar() }
        }) {
            SettingsTransition(section, motion, isDetail = { it != null },
                containerColor = surface,
                modifier = Modifier.fillMaxSize().clipToBounds()) { displayed ->
                pages.SaveableStateProvider(displayed?.name ?: "home") {
                    Box(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState(), overscrollEffect = null),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Column(
                            Modifier.widthIn(max = 720.dp).fillMaxWidth()
                                .testTag("settings-scroll")
                                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp + uncoveredNavigation),
                            verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) { content(displayed) }
                    }
                }
            }
        }
    }
}
