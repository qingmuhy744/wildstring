package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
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

@Composable
internal fun PhoneShelfMenu(
    onUpload: (() -> Unit)?,
    onMembers: (() -> Unit)?,
    uploadEnabled: Boolean,
    onAssistant: (() -> Unit)?,
    unread: Int,
    onNotifications: () -> Unit,
    onPersonal: () -> Unit,
    onSettings: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val unreadLabel = stringResource(R.string.settings_unread, unread)
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag("books-more").semantics {
                if (unread > 0) stateDescription = unreadLabel
            },
        ) {
            BadgedBox(badge = { if (unread > 0) Badge() }) {
                Icon(Icons.Default.MoreVert, stringResource(R.string.more_options))
            }
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.widthIn(min = 200.dp)) {
            @Composable
            fun item(tag: String, label: Int, icon: ImageVector, action: () -> Unit, enabled: Boolean = true) {
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    leadingIcon = { Icon(icon, null) },
                    modifier = Modifier.testTag(tag),
                    enabled = enabled,
                    onClick = { expanded = false; action() },
                )
            }
            if (onUpload != null) {
                item("books-upload-button", R.string.books_upload, Icons.Default.UploadFile, onUpload, uploadEnabled)
            }
            if (onMembers != null) item("books-members", R.string.books_add_permissions, Icons.Default.ManageAccounts, onMembers)
            if (onUpload != null || onMembers != null) HorizontalDivider()
            if (onAssistant != null) item("nav-assistant", R.string.nav_assistant, Icons.Default.AutoAwesome, onAssistant)
            DropdownMenuItem(
                text = { Text(stringResource(R.string.notifications)) },
                leadingIcon = { Icon(Icons.Default.NotificationsNone, null) },
                trailingIcon = {
                    if (unread > 0) Badge { Text(if (unread > 99) "99+" else unread.toString()) }
                },
                modifier = Modifier.testTag("open-notifications"),
                onClick = { expanded = false; onNotifications() },
            )
            item("nav-mine", R.string.nav_mine, Icons.Default.Person, onPersonal)
            item("books-settings", R.string.settings_title, Icons.Default.Settings, onSettings)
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
        Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp).testTag("books-search-bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(onClose, Modifier.testTag("books-close-search")) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.shelf_close_search))
        }
        OutlinedTextField(
            state = search,
            modifier = Modifier.weight(1f).height(48.dp).testTag("books-search").focusRequester(requester).focusOnFind(find),
            placeholder = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            lineLimits = TextFieldLineLimits.SingleLine,
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = colors.surfaceContainerHigh,
                focusedContainerColor = colors.surfaceContainerHigh,
                unfocusedBorderColor = Color.Transparent,
                focusedBorderColor = colors.primary,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = { focus.clearFocus() },
        )
        IconButton({ search.clearText(); requester.requestFocus() }) {
            Icon(Icons.Default.Close, stringResource(R.string.clear_search))
        }
    }
}

@Composable
internal fun PadShelfSearch(search: TextFieldState, notes: Boolean, onUpload: (() -> Unit)?, uploadEnabled: Boolean, find: MutableState<Boolean>, onMembers: (() -> Unit)? = null, onTrash: (() -> Unit)? = null) {
    val focus = LocalFocusManager.current
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            state = search,
            modifier = Modifier.weight(1f).height(56.dp).testTag("books-search").focusOnFind(find),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            placeholder = { Text(stringResource(if (notes) R.string.shelf_find_notes else R.string.books_find), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = { focus.clearFocus() },
            shape = RoundedCornerShape(10.dp),
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = {
                if (search.text.isNotEmpty()) {
                    IconButton({ search.clearText() }) {
                        Icon(Icons.Default.Close, stringResource(R.string.clear_search))
                    }
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                unfocusedBorderColor = Color.Transparent,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
            ),
        )
        if (onTrash != null) {
            IconButton(onTrash, Modifier.testTag("books-trash")) {
                Icon(Icons.Default.RestoreFromTrash, stringResource(R.string.sharing_trash))
            }
        }
        if (onMembers != null) {
            IconButton(onMembers, Modifier.testTag("books-members")) {
                Icon(Icons.Default.ManageAccounts, stringResource(R.string.books_add_permissions))
            }
        }
        if (onUpload != null) {
            FilledTonalButton(
                enabled = uploadEnabled,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.height(56.dp).testTag("books-upload-button"),
                contentPadding = PaddingValues(horizontal = 14.dp),
                onClick = onUpload,
            ) {
                Icon(Icons.Default.UploadFile, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.books_upload), maxLines = 1, softWrap = false)
            }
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
