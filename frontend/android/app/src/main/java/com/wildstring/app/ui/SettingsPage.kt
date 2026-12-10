@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.wildstring.app.R
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** A destination with one scroll owner. The toolbar never participates in content dragging. */
@Composable internal fun SettingsPage(
    back: () -> Unit,
    bottomBar: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    scrollState: ScrollState = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) },
    sidebarScrollState: ScrollState = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) },
    sidebar: (@Composable () -> Unit)? = null,
    title: String = stringResource(R.string.settings_title),
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(onBack = back)
    Scaffold(modifier = Modifier.fillMaxSize().testTag("settings-page"),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        snackbarHost = snackbarHost,
        bottomBar = {
            bottomBar()
        },
        topBar = {
            TopAppBar(title = { Text(title) }, navigationIcon = {
                IconButton(back, Modifier.testTag("settings-back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
            }, windowInsets = WindowInsets(0, 0, 0, 0),
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow))
        }) { padding ->
        val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val uncoveredNavigation = (navigationBottom - padding.calculateBottomPadding()).coerceAtLeast(0.dp)
        Row(Modifier.fillMaxSize().padding(padding).padding(bottom = uncoveredNavigation).then(if (sidebar != null) Modifier.testTag("settings-two-pane") else Modifier)) {
            if (sidebar != null) Column(
                Modifier.width(260.dp).fillMaxHeight().testTag("settings-categories")
                    .verticalScroll(sidebarScrollState, overscrollEffect = null)
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            ) { sidebar() }
            Box(
                Modifier.weight(1f).fillMaxHeight().verticalScroll(scrollState, overscrollEffect = null),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    Modifier.widthIn(max = 720.dp).fillMaxWidth()
                        .testTag("settings-scroll")
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                    content = content,
                )
            }
        }
    }
}
