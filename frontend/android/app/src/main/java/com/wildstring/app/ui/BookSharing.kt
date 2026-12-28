package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.launch

@Composable
internal fun UploadTargetDialog(
    libraries: List<SharingSpace>, close: () -> Unit, select: (SharingSpace) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val target = libraries.firstOrNull { it.id == selected }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.pick_target)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                libraries.forEach { library ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("target-${library.id}")
                            .selectable(selected == library.id, role = Role.RadioButton) { selected = library.id },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected == library.id, null)
                        Text(library.name)
                    }
                }
                if (target != null) Text(
                    stringResource(if (target.needsConfirmation) R.string.confirm_upload else R.string.direct_upload, target.name),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton({ target?.let(select) }, enabled = target != null) { Text(stringResource(R.string.select_file)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun BookTrashDialog(repository: Repository, library: SharingSpace, restored: () -> Unit, close: () -> Unit) {
    val owner = RequestOwner(repository.session.cacheScope())
    val scope = rememberCoroutineScope()
    val action = remember { FeatureAction() }
    var books by remember { mutableStateOf<List<TrashedBook>?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        action.run { books = repository.api().bookTrash(owner).items.filter { it.libraryId == library.id } }
    }
    AlertDialog(
        onDismissRequest = { if (!action.busy) close() },
        title = { Text(stringResource(R.string.sharing_trash)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(library.name, style = MaterialTheme.typography.titleMedium)
                if (action.message != DONE_STATUS) ActionStatus(action)
                if (books == null && !action.busy) TextButton({ attempt++ }) { Text(stringResource(R.string.books_retry)) }
                if (books?.isEmpty() == true) Text(stringResource(R.string.sharing_trash_empty))
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(books.orEmpty(), key = { it.id }) { book ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(book.title, Modifier.weight(1f))
                            TextButton({
                                scope.launch {
                                    action.run {
                                        repository.api().restoreBook(book.id, owner)
                                        books = books?.filterNot { it.id == book.id }
                                        restored()
                                    }
                                }
                            }, enabled = !action.busy) { Text(stringResource(R.string.sharing_restore)) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(close, enabled = !action.busy) { Text(stringResource(R.string.books_close)) } },
    )
}
