package com.wildstring.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.BookChapter
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PdfContentsSheet(
    repository: Repository, bookId: String, edition: String?, page: Int?,
    close: () -> Unit, select: (Int) -> Unit,
) {
    var entries by remember { mutableStateOf<List<BookChapter>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(bookId, edition, retry) {
        failed = false
        try {
            val owner = RequestOwner(repository.session.cacheScope())
            val api = repository.api()
            val sha = edition ?: api.bookManifest(bookId).sha256
            entries = api.pdfOutline(bookId, sha, owner)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val sheet = rememberBottomSheetState(
        initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(onDismissRequest = close, sheetState = sheet) {
        val maxHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() * .78f }
        Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).padding(horizontal = 16.dp).padding(bottom = 16.dp)
            .testTag("pdf-contents"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.books_contents), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(close, Modifier.testTag("pdf-contents-close")) {
                    Icon(Icons.Default.Close, stringResource(R.string.close))
                }
            }
            val all = entries
            when {
                failed -> TextButton({ retry++ }) {
                    Text(stringResource(R.string.books_contents_failed) + " · " + stringResource(R.string.books_retry))
                }
                all == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                all.isEmpty() -> Text(stringResource(R.string.pdf_no_outline))
                else -> {
                    val current = remember(all, page) {
                        page?.let { target -> all.filter { it.index <= target }.maxOfOrNull { it.index } }
                    }
                    // Progress is page-based. Two bookmarks on the same page cannot be distinguished.
                    val shared = remember(all, current) { all.count { it.index == current } > 1 }
                    val filtered = remember(all, query) { all.filter { it.title.contains(query.trim(), ignoreCase = true) } }
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().testTag("pdf-contents-search"),
                        placeholder = { Text(stringResource(R.string.books_search_chapters)) },
                        leadingIcon = { Icon(Icons.Default.Search, null) },
                        trailingIcon = if (query.isEmpty()) null else {
                            { IconButton({ query = "" }) { Icon(Icons.Default.Close, stringResource(R.string.clear_search)) } }
                        }, singleLine = true)
                    val scroll = rememberLazyListState()
                    LaunchedEffect(query) {
                        scroll.scrollToItem(if (query.isBlank()) all.indexOfFirst { it.index == current }.coerceAtLeast(0) else 0)
                    }
                    LazyColumn(Modifier.weight(1f, fill = all.size > 6), state = scroll) {
                        if (filtered.isEmpty()) item { Text(stringResource(R.string.books_no_matching_chapters)) }
                        items(filtered) { chapter ->
                            val active = chapter.index == current && !shared
                            Surface(shape = MaterialTheme.shapes.small,
                                color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow) {
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .semantics { selected = active }
                                    .clickable { close(); select(chapter.index) }
                                    .padding(start = (12 + (chapter.level ?: 0).coerceAtMost(4) * 12).dp,
                                        end = 12.dp, top = 8.dp, bottom = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(chapter.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(stringResource(R.string.pdf_page_number_label, chapter.index + 1),
                                        color = if (chapter.index == current) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = if (chapter.index == current) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
