package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.LibraryScan
import com.wildstring.app.data.ScanKind
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.searchFieldColors
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.SearchButton
import com.wildstring.app.ui.designsystem.PageHeader
import kotlinx.coroutines.isActive

@Composable
internal fun LibraryMoreMenu(
    vm: MusicViewModel,
    scan: LibraryScan?,
    onAssistant: (() -> Unit)? = null,
    unread: Int = 0,
    onNotifications: (() -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
) {
    if (scan == null && onSettings == null) return
    val music = scan?.kind == ScanKind.Music
    val tag = if (music) "music" else "books"
    val progress = scan?.takeIf { it in vm.runningScans }?.let { stringResource(R.string.library_scanning, it.name) }
    var expanded by remember(scan) { mutableStateOf(false) }
    // The server may finish after this library leaves the screen.
    val pageScope = key(scan) { rememberCoroutineScope() }
    val feedback = LocalTactileFeedback.current
    val unreadLabel = stringResource(R.string.settings_unread, unread)
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag("$tag-more").semantics {
                if (unread > 0) stateDescription = unreadLabel
            },
        ) {
            BadgedBox(badge = { if (unread > 0) Badge() }) {
                val icon = when {
                    progress != null -> Icons.Default.HourglassEmpty
                    scan != null -> Icons.Default.MoreHoriz
                    else -> Icons.Default.MoreVert
                }
                Icon(icon, progress ?: stringResource(R.string.more_options))
            }
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.widthIn(min = 200.dp)) {
            @Composable
            fun item(tag: String, label: String, icon: ImageVector, action: () -> Unit, enabled: Boolean = true) {
                DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = { Icon(icon, null) },
                    modifier = Modifier.testTag(tag),
                    enabled = enabled,
                    onClick = { expanded = false; action() },
                )
            }
            if (scan != null) {
                val label = progress ?: stringResource(if (music) R.string.library_scan_music else R.string.library_scan_books, scan.name)
                item("$tag-library-scan", label, Icons.Default.Sync, {
                    feedback(TactileKind.Tap)
                    vm.scanLibrary(scan) { pageScope.isActive }
                }, enabled = progress == null)
            }
            if (onAssistant != null) item("nav-assistant", stringResource(R.string.nav_assistant), Icons.Default.AutoAwesome, onAssistant)
            if (onNotifications != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.notifications)) },
                leadingIcon = { Icon(Icons.Default.NotificationsNone, null) },
                trailingIcon = {
                    if (unread > 0) Badge { Text(if (unread > 99) "99+" else unread.toString()) }
                },
                modifier = Modifier.testTag("open-notifications"),
                onClick = { expanded = false; onNotifications() },
            )
            if (onSettings != null) item("$tag-settings", stringResource(R.string.settings_title), Icons.Default.Settings, onSettings)
        }
    }
}

@Composable
internal fun PhoneShelfSearch(search: TextFieldState, notes: Boolean, onClose: () -> Unit, find: MutableState<Boolean>) {
    val requester = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val hint = stringResource(if (notes) R.string.shelf_find_notes else R.string.books_find)
    // Keep the keyboard closed when returning from a search result.
    LaunchedEffect(Unit) { if (!find.value && search.text.isEmpty()) requester.requestFocus() }
    Row(
        Modifier.fillMaxWidth().height(WildStringSizes.phoneToolbar).padding(horizontal = 4.dp).testTag("books-search-bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(onClose, Modifier.testTag("books-close-search")) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.shelf_close_search))
        }
        OutlinedTextField(
            state = search,
            modifier = Modifier.weight(1f).height(WildStringSizes.touchTarget).testTag("books-search").focusRequester(requester).focusOnFind(find),
            placeholder = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            lineLimits = TextFieldLineLimits.SingleLine,
            shape = WildStringShapes.control,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            colors = searchFieldColors(container = colors.surfaceContainerHigh),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = { focus.clearFocus() },
        )
        IconButton({ search.clearText(); requester.requestFocus() }) {
            Icon(Icons.Default.Close, stringResource(R.string.clear_search))
        }
    }
}

@Composable
internal fun ShelfSearchField(
    search: TextFieldState,
    notes: Boolean,
    find: MutableState<Boolean>,
    modifier: Modifier = Modifier,
) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        state = search,
        modifier = modifier.height(WildStringSizes.formControl).testTag("books-search").focusOnFind(find),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        placeholder = { Text(stringResource(if (notes) R.string.shelf_find_notes else R.string.books_find), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = { focus.clearFocus() },
        shape = WildStringShapes.control,
        leadingIcon = { Icon(Icons.Default.Search, null) },
        trailingIcon = {
            if (search.text.isNotEmpty()) {
                IconButton({ search.clearText() }) {
                    Icon(Icons.Default.Close, stringResource(R.string.clear_search))
                }
            }
        },
        colors = searchFieldColors(),
    )
}

@Composable
internal fun ShelfHeader(
    vm: MusicViewModel,
    search: TextFieldState,
    notes: Boolean,
    find: MutableState<Boolean>,
    onSearch: () -> Unit,
    onUpload: (() -> Unit)?,
    uploadEnabled: Boolean,
    menu: @Composable () -> Unit,
) {
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    PageHeader(stringResource(R.string.nav_books),
        modifier = Modifier.padding(start = 16.dp, end = if (phone) 4.dp else 16.dp).testTag("books-header"),
        search = {
            if (phone) SearchButton(stringResource(R.string.books_search), Modifier.testTag("books-open-search"), onSearch)
            else ShelfSearchField(search, notes, find, Modifier.weight(2f))
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onUpload != null) {
                if (phone) FilledTonalIconButton(onUpload, Modifier.testTag("books-upload-button"),
                    enabled = uploadEnabled, colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )) {
                    Icon(Icons.Default.UploadFile, stringResource(R.string.books_upload))
                } else FilledTonalButton(
                    onClick = onUpload, enabled = uploadEnabled, colors = tonalActionColors(),
                    shape = WildStringShapes.control, contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.height(WildStringSizes.formControl).testTag("books-upload-button"),
                ) {
                    Icon(Icons.Default.UploadFile, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.books_upload), maxLines = 1, softWrap = false)
                }
            }
            if (phone) ProfileButton(vm, vm::openPersonalPage)
            menu()
        }
    }
}

@Composable
internal fun HandwritingSearchHint(query: String, models: HandwritingModelManager, openModels: (String) -> Unit) {
    val language = if (query.any { Character.isIdeographic(it.code) } || query.none { it.isLetter() }) "zh-Hans" else "en-US"
    val name = stringResource(if (language == "zh-Hans") R.string.ink_language_cn else R.string.ink_language_en)
    val packs by models.states.collectAsStateWithLifecycle()
    val state = packs[language]
    LaunchedEffect(language) {
        if (models.state(language) == ModelPackState.Unknown) models.refresh(language)
    }
    Text(
        when (state) {
            ModelPackState.Downloaded -> stringResource(R.string.shelf_ink_check)
            ModelPackState.Downloading -> stringResource(R.string.shelf_ink_downloading, name)
            else -> stringResource(R.string.shelf_ink_hint)
        },
        modifier = Modifier.widthIn(max = 360.dp).padding(horizontal = 16.dp),
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
    if (state == ModelPackState.NotDownloaded || state is ModelPackState.Failed) {
        val focus = LocalFocusManager.current
        TextButton(
            onClick = { focus.clearFocus(); openModels(language) },
            modifier = Modifier.testTag("books-note-models"),
        ) {
            Text(stringResource(R.string.shelf_ink_get_model, name), color = MaterialTheme.colorScheme.primary)
        }
    }
}
