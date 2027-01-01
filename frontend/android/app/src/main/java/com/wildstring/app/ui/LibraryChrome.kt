@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.searchFieldColors
import com.wildstring.app.ui.designsystem.SearchButton
import com.wildstring.app.ui.designsystem.PageHeader
import com.wildstring.app.ui.designsystem.SegmentedControl
import com.wildstring.app.ui.designsystem.ControlStrip

@Composable internal fun ProfileButton(vm: MusicViewModel, open: () -> Unit) {
    val label = stringResource(R.string.nav_profile)
    IconButton(open, Modifier.testTag("nav-profile").semantics { contentDescription = label }) {
        AccountAvatar(vm, Modifier.size(32.dp).clearAndSetSemantics {})
    }
}

@Composable internal fun CatalogTopBar(
    vm: MusicViewModel,
    state: MusicState,
    back: () -> Unit,
    settings: () -> Unit,
    unread: Int = 0,
    notifications: (() -> Unit)? = null,
    assistant: (() -> Unit)? = null,
    personal: (() -> Unit)? = null,
    openSearch: (() -> Unit)? = null,
    showSettings: Boolean = true,
    homeSearch: (@Composable RowScope.() -> Unit)? = null,
) {
    val home = state.tab == "search" && !state.canGoBack
    val title: @Composable () -> Unit = {
        val albumDetail = state.collection == "albums" || state.albumFilter != null
        if (!albumDetail || LocalAndroidLayoutMode.current != AndroidLayoutMode.Pad) Text(
            if (albumDetail) stringResource(R.string.album_page_title) else catalogTitle(state),
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val search: @Composable RowScope.() -> Unit = {
        openSearch?.let { open ->
            if (pad) Surface(
                onClick = open, modifier = Modifier.weight(2f).height(WildStringSizes.formControl).testTag("music-open-search"),
                shape = WildStringShapes.control, color = MaterialTheme.colorScheme.surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Default.Search, null)
                    Text(stringResource(R.string.search_music), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else SearchButton(stringResource(R.string.search_music), Modifier.testTag("music-open-search"), open)
        }
    }
    val actions: @Composable RowScope.() -> Unit = {
        assistant?.let { open ->
            IconButton(open, Modifier.testTag("nav-assistant")) {
                Icon(Icons.Default.AutoAwesome, stringResource(R.string.nav_assistant))
            }
        }
        notifications?.let { open -> IconButton(open, Modifier.testTag("open-notifications")) {
            BadgedBox(badge = { if (unread > 0) Badge { Text(if (unread > 99) "99+" else unread.toString()) } }) { Icon(Icons.Default.NotificationsNone, stringResource(R.string.notifications)) }
        } }
        personal?.let { ProfileButton(vm, it) }
        val scan = state.musicScanTarget()
        if (scan != null) LibraryMoreMenu(vm, scan, onSettings = settings.takeIf { showSettings })
        else if (showSettings) IconButton(settings) { Icon(Icons.Default.Settings, stringResource(R.string.settings_title)) }
        if (home && state.account != null) HomeQrLoginButton(vm, state)
    }
    val barColors = TopAppBarDefaults.topAppBarColors(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        scrolledContainerColor = androidx.compose.ui.graphics.Color.Transparent,
        actionIconContentColor = MaterialTheme.colorScheme.onSurface,
    )
    if (state.canGoBack) TopAppBar(title, navigationIcon = {
        IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back_previous)) }
    }, actions = actions, colors = barColors, windowInsets = WindowInsets(0, 0, 0, 0))
    else Box(Modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
        if (homeSearch != null) {
            Row(Modifier.widthIn(max = WildStringSizes.discoveryMaxWidth).fillMaxWidth().padding(horizontal = WildStringSpacing.discoveryGutter),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                homeSearch()
                actions()
            }
        } else {
            val header = Modifier.padding(start = if (home) WildStringSpacing.discoveryGutter else WildStringSpacing.section, end = WildStringSpacing.related)
            PageHeader(catalogTitle(state), header, search) { Row(content = actions) }
        }
    }
}

@Composable internal fun LibraryTabs(kind: String, change: (String) -> Unit) {
    val tabs = listOf(
        "albums" to stringResource(R.string.albums), "artists" to stringResource(R.string.artists),
        "tracks" to stringResource(R.string.tracks), "playlists" to stringResource(R.string.playlists),
    )
    val feedback = LocalTactileFeedback.current
    ControlStrip(Modifier.padding(horizontal = 16.dp), mode = {
        SegmentedControl(tabs, kind, { "catalog-$it" }, { id ->
            if (kind != id) feedback(TactileKind.Tap)
            change(id)
        })
    })
}

@Composable internal fun CatalogSearch(query: String, modifier: Modifier = Modifier, horizontalPadding: androidx.compose.ui.unit.Dp = 16.dp, search: (String) -> Unit) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var input by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(query)) }
    // Query results may replace the catalogue, but must not replace an IME's composing buffer.
    LaunchedEffect(query) {
        if (input.text != query && input.composition == null) input = TextFieldValue(query, TextRange(query.length))
    }
    OutlinedTextField(input, { value ->
        input = value
        if (value.composition == null && value.text != query) search(value.text)
    }, modifier = modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = 4.dp).testTag("catalog-search"),
        placeholder = { Text(stringResource(R.string.search_music)) }, singleLine = true, shape = WildStringShapes.control,
        leadingIcon = { Icon(Icons.Default.Search, null) }, trailingIcon = {
            if (input.text.isNotEmpty()) IconButton({ input = TextFieldValue(""); search("") }) { Icon(Icons.Default.Close, stringResource(R.string.clear_search)) }
        }, colors = searchFieldColors(
            container = MaterialTheme.colorScheme.surface,
            focusedContainer = MaterialTheme.colorScheme.surface,
        ),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = {
            input = input.copy(composition = null)
            if (input.text != query) search(input.text)
            keyboard?.hide()
        }))
}

@Composable internal fun catalogTitle(state: MusicState): String = when {
    state.collection != null -> state.title
    state.kind == "recent" -> stringResource(R.string.recently_played)
    state.title == stringResource(R.string.recently_added_albums) || state.title == stringResource(R.string.lib_chrome_recently_added_albums) || state.title == "\u6700\u8fd1\u52a0\u5165\u7684\u4e13\u8f91" || state.title == "Recently added albums" -> stringResource(R.string.recently_added_albums)
    state.title == stringResource(R.string.recently_added_tracks) || state.title == stringResource(R.string.lib_chrome_recently_added_tracks) || state.title == "\u6700\u8fd1\u6dfb\u52a0\u7684\u6b4c\u66f2" || state.title == "Recently added tracks" -> stringResource(R.string.recently_added_tracks)
    else -> stringResource(when (state.tab) {
        "profile" -> R.string.nav_profile
        "podcast" -> R.string.nav_podcast
        "books" -> R.string.nav_books
        "assistant" -> R.string.nav_assistant
        "library" -> R.string.nav_music
        else -> R.string.nav_home
    })
}
