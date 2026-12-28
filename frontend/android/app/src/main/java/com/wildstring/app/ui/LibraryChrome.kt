@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

@Composable internal fun CatalogTopBar(
    state: MusicState,
    back: () -> Unit,
    settings: () -> Unit,
    compact: Boolean = false,
    unread: Int = 0,
    notifications: (() -> Unit)? = null,
    assistant: (() -> Unit)? = null,
    personal: (() -> Unit)? = null,
    openSearch: (() -> Unit)? = null,
    showSettings: Boolean = true,
) {
    val title: @Composable () -> Unit = {
        val albumDetail = state.collection == "albums" || state.albumFilter != null
        if (!albumDetail || LocalAndroidLayoutMode.current != AndroidLayoutMode.Pad) Text(
            if (albumDetail) stringResource(R.string.album_page_title) else catalogTitle(state),
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
    val actions: @Composable RowScope.() -> Unit = {
        openSearch?.let { open ->
            IconButton(open, Modifier.testTag("music-open-search")) {
                Icon(Icons.Default.Search, stringResource(R.string.search_music))
            }
        }
        assistant?.let { open ->
            IconButton(open, Modifier.testTag("nav-assistant")) {
                Icon(Icons.Default.AutoAwesome, stringResource(R.string.nav_assistant))
            }
        }
        notifications?.let { open -> IconButton(open, Modifier.testTag("open-notifications")) {
            BadgedBox(badge = { if (unread > 0) Badge { Text(if (unread > 99) "99+" else unread.toString()) } }) { Icon(Icons.Default.NotificationsNone, stringResource(R.string.notifications)) }
        } }
        personal?.let { open ->
            val active = state.tab == "mine"
            IconButton(open, Modifier.testTag("nav-mine").semantics { selected = active }) {
                Icon(Icons.Default.Person, stringResource(R.string.nav_mine),
                    tint = if (active) MaterialTheme.colorScheme.primary else LocalContentColor.current)
            }
        }
        if (showSettings) IconButton(settings) { Icon(Icons.Default.Settings, stringResource(R.string.settings_title)) }
    }
    val barColors = TopAppBarDefaults.topAppBarColors(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        scrolledContainerColor = androidx.compose.ui.graphics.Color.Transparent,
    )
    if (state.canGoBack || compact) TopAppBar(title, navigationIcon = {
        if (state.canGoBack) IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back_previous)) }
    }, actions = actions, colors = barColors, windowInsets = WindowInsets(0, 0, 0, 0))
    else MediumTopAppBar(title, actions = actions, colors = barColors, windowInsets = WindowInsets(0, 0, 0, 0))
}

@Composable internal fun LibraryTabs(kind: String, change: (String) -> Unit, openSearch: (() -> Unit)? = null) {
    val tabs = listOf("albums" to stringResource(R.string.albums), "tracks" to stringResource(R.string.tracks), "artists" to stringResource(R.string.artists))
    val feedback = LocalTactileFeedback.current
    val tabRow: @Composable (Modifier) -> Unit = { modifier ->
        CompositionLocalProvider(LocalRippleConfiguration provides null) {
            PrimaryTabRow(
                selectedTabIndex = tabs.indexOfFirst { it.first == kind }.coerceAtLeast(0),
                modifier = modifier,
                containerColor = if (LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone)
                    MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surface,
            ) {
                tabs.forEach { (id, label) ->
                    Tab(
                        selected = kind == id,
                        selectedContentColor = MaterialTheme.colorScheme.primary,
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = {
                            if (kind != id) feedback(TactileKind.Tap)
                            change(id)
                        },
                        text = { Text(label) },
                        modifier = Modifier.testTag("catalog-$id"),
                    )
                }
            }
        }
    }
    if (openSearch == null) {
        tabRow(Modifier.fillMaxWidth())
    } else {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                tabRow(Modifier.weight(1f))
                IconButton(openSearch, Modifier.padding(end = 8.dp).testTag("music-open-search")) {
                    Icon(Icons.Default.Search, stringResource(R.string.search_music))
                }
            }
        }
    }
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
        placeholder = { Text(stringResource(R.string.search_music)) }, singleLine = true, shape = RoundedCornerShape(10.dp),
        leadingIcon = { Icon(Icons.Default.Search, null) }, trailingIcon = {
            if (input.text.isNotEmpty()) IconButton({ input = TextFieldValue(""); search("") }) { Icon(Icons.Default.Close, stringResource(R.string.clear_search)) }
        }, colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest, unfocusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
            focusedBorderColor = MaterialTheme.colorScheme.primary, unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
            focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = {
            input = input.copy(composition = null)
            if (input.text != query) search(input.text)
            keyboard?.hide()
        }))
}

@Composable internal fun PersonalHeader(
    vm: MusicViewModel,
    openLogins: () -> Unit,
    state: MusicState,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
) {
    Row(
        modifier = modifier.padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AccountAvatar(vm, Modifier.size(if (compact) 40.dp else 48.dp))
        Text(
            state.account?.username ?: stringResource(R.string.my_music),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        TextButton(openLogins, Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Default.QrCodeScanner, null, Modifier.size(20.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.login_devices))
        }
    }
}

@Composable internal fun catalogTitle(state: MusicState): String = when {
    state.collection != null -> state.title
    state.kind == "recent" -> stringResource(R.string.recently_played)
    state.title == stringResource(R.string.recently_added_albums) || state.title == stringResource(R.string.lib_chrome_recently_added_albums) || state.title == "\u6700\u8fd1\u6dfb\u52a0\u7684\u4e13\u8f91" || state.title == "Recently added albums" -> stringResource(R.string.recently_added_albums)
    state.title == stringResource(R.string.recently_added_tracks) || state.title == stringResource(R.string.lib_chrome_recently_added_tracks) || state.title == "\u6700\u8fd1\u6dfb\u52a0\u7684\u6b4c\u66f2" || state.title == "Recently added tracks" -> stringResource(R.string.recently_added_tracks)
    else -> stringResource(when (state.tab) {
        "mine" -> R.string.nav_mine
        "podcast" -> R.string.nav_radio
        "books" -> R.string.nav_books
        "assistant" -> R.string.nav_assistant
        "library" -> R.string.nav_music
        else -> R.string.nav_discover
    })
}
