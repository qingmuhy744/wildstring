package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.launch

@Composable
internal fun BookDestinationDialog(
    vm: MusicViewModel, libraries: List<BookLibrary>, book: BookSummary? = null,
    onPick: (BookLibrary?) -> Unit = {}, close: () -> Unit,
) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val scope = rememberCoroutineScope()
    val action = remember(owner) { FeatureAction() }
    var selected by rememberSaveable(owner, book?.id) { mutableStateOf<String?>(null) }
    var fields by rememberSaveable(owner, book?.id) { mutableStateOf(listOf<String>()) }
    val targets = libraries.sharedBookTargets()
    val target = targets.find { it.id == selected }
    val privateUpload = book == null && selected == null
    val review = target?.mode == "collaboration"
    AlertDialog(
        onDismissRequest = { if (!action.busy) close() },
        title = { Text(stringResource(if (book == null) R.string.books_upload else R.string.sharing_book)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (book != null) {
                    Text(book.title, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.sharing_book_notice))
                    if (targets.isEmpty()) Text(stringResource(R.string.sharing_no_book_library))
                }
                Column(Modifier.selectableGroup()) {
                    @Composable
                    fun choice(library: BookLibrary?) {
                        val checked = selected == library?.id
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("book-target-${library?.id ?: "personal"}")
                                .selectable(checked, !action.busy, Role.RadioButton) { selected = library?.id },
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            RadioButton(checked, null, enabled = !action.busy)
                            Text(library?.name ?: stringResource(R.string.sharing_personal_book))
                        }
                    }
                    if (book == null) choice(null)
                    targets.forEach { choice(it) }
                }
                if (target != null) {
                    if (book == null) {
                        Text(stringResource(if (review) R.string.sharing_book_upload_review else R.string.books_share_ebook_visibility))
                    } else if (review) Text(stringResource(R.string.sharing_book_review))
                    if (book != null) {
                        val available = listOf(
                            Triple("authors", R.string.books_field_authors, book.authors.joinToString(" · ")),
                            Triple("tags", R.string.books_field_tags, book.tags.orEmpty().joinToString(" · ")),
                            Triple("description", R.string.books_field_description, book.description),
                            Triple("publisher", R.string.books_field_publisher, book.publisher),
                            Triple("language", R.string.books_field_language, book.language),
                            Triple("series_name", R.string.books_field_series_name, book.seriesName),
                            Triple("published_year", R.string.books_field_published_year, book.publishedYear?.toString()),
                        ).filterNot { it.third.isNullOrBlank() }
                        if (available.isNotEmpty()) Text(stringResource(R.string.sharing_fields), style = MaterialTheme.typography.titleSmall)
                        available.forEach { (name, label, value) ->
                            val checked = name in fields
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("book-share-$name")
                                    .toggleable(checked, !action.busy, Role.Checkbox) { fields = if (it) fields + name else fields - name },
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Checkbox(checked, null, enabled = !action.busy)
                                Column {
                                    Text(stringResource(label))
                                    Text(value.orEmpty(), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
                ActionStatus(action)
            }
        },
        confirmButton = {
            TextButton({
                if (book == null) {
                    close()
                    onPick(target)
                } else if (target != null) scope.launch {
                    action.run {
                        val result = vm.repository.api().shareBook(book.id, ShareBook(target.id, fields), owner)
                        vm.notify(AppLanguage.string(if (result.text("status") == "pending") R.string.sharing_submitted else R.string.sharing_published))
                        close()
                    }
                }
            }, Modifier.testTag("book-target-confirm"), enabled = !action.busy && (privateUpload || target != null)) {
                Text(stringResource(when {
                    book == null -> R.string.books_pick_shared_ebook
                    review -> R.string.sharing_submit
                    else -> R.string.sharing_book
                }))
            }
        },
        dismissButton = { TextButton(close, enabled = !action.busy) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun BookTrashDialog(repository: Repository, library: BookLibrary, restored: () -> Unit, close: () -> Unit) {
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
