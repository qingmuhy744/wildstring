package com.wildstring.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Article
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
import com.wildstring.app.data.BookManifest
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PdfContentsSheet(
    repository: Repository, directory: BookDirectory, page: Int?,
    close: () -> Unit, select: (Int) -> Unit,
) {
    val sheet = rememberBottomSheetState(
        initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(onDismissRequest = close, sheetState = sheet) {
        val maxHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() * .78f }
        PdfContents(repository, directory, page,
            Modifier.fillMaxWidth().heightIn(max = maxHeight).padding(horizontal = 16.dp).padding(bottom = 16.dp)
                .testTag("pdf-contents"), close, select = select)
    }
}

@Composable
internal fun PdfContents(
    repository: Repository, directory: BookDirectory, page: Int?, modifier: Modifier,
    close: (() -> Unit)? = null, previewEmpty: Boolean = false, select: (Int) -> Unit,
) {
    val bookId = directory.id
    var entries by remember(directory) { mutableStateOf(directory.outline) }
    var failed by remember(directory) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var query by remember(directory) { mutableStateOf("") }
    LaunchedEffect(directory, retry) {
        failed = false
        try {
            val api = repository.api()
            directory.load { api.bookManifest(bookId) }
            entries = directory.outline
            entries = directory.bookmarks { sha -> api.pdfOutline(bookId, sha, directory.owner) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            directory.discard()
            entries = null
            failed = true
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (close != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.books_contents), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(close, Modifier.testTag("pdf-contents-close")) {
                    Icon(Icons.Default.Close, stringResource(R.string.close))
                }
            }
        }
        val all = entries
        when {
            failed -> TextButton({ retry++ }) {
                Text(stringResource(R.string.books_contents_failed) + " · " + stringResource(R.string.books_retry))
            }
            all == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            all.isEmpty() -> {
                Text(stringResource(R.string.pdf_no_outline), style = MaterialTheme.typography.bodyMedium)
                var previews by remember { mutableStateOf(previewEmpty) }
                if (!previews) {
                    TextButton({ previews = true }, Modifier.testTag("pdf-previews")) { Text(stringResource(R.string.pdf_thumbnails)) }
                } else PagePreviews(repository, bookId, checkNotNull(directory.manifest), page) {
                    close?.invoke()
                    select(it)
                }
            }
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
                LazyColumn(
                    Modifier.weight(1f, fill = all.size > 6),
                    state = scroll,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (filtered.isEmpty()) item { Text(stringResource(R.string.books_no_matching_chapters)) }
                    itemsIndexed(filtered) { index, chapter ->
                        val active = chapter.index == current && !shared
                        val nextActive = index < filtered.lastIndex &&
                            filtered[index + 1].index == current && !shared
                        Column {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                    .semantics { selected = active }
                                    .clickable { close?.invoke(); select(chapter.index) }
                                    .padding(
                                        start = (12 + (chapter.level ?: 0).coerceAtMost(4) * 12).dp,
                                        end = 12.dp, top = 10.dp, bottom = 10.dp,
                                    ),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    chapter.title,
                                    Modifier.weight(1f),
                                    color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    stringResource(R.string.pdf_page_number_label, chapter.index + 1),
                                    color = if (chapter.index == current) MaterialTheme.colorScheme.tertiary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = if (chapter.index == current) FontWeight.SemiBold else FontWeight.Normal,
                                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                )
                            }
                            if (index < filtered.lastIndex && !active && !nextActive) {
                                HorizontalDivider(
                                    Modifier.padding(horizontal = 12.dp),
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PagePreviews(repository: Repository, id: String, manifest: BookManifest, page: Int?, select: (Int) -> Unit) {
    val context = LocalContext.current
    val owner = remember { RequestOwner(repository.session.cacheScope()) }
    val count = manifest.chapters.size
    val sha = manifest.sha256
    var number by remember { mutableStateOf("") }
    key(sha) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(number, { number = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f),
                placeholder = { Text(stringResource(R.string.pdf_page_number)) }, singleLine = true)
            TextButton({ select(number.toInt() - 1) }, enabled = (number.toIntOrNull() ?: 0) in 1..count) {
                Text(stringResource(R.string.pdf_go))
            }
        }
        LazyVerticalGrid(GridCells.Adaptive(112.dp), state = rememberLazyGridState(page ?: 0),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(count) { i ->
                val thumb by produceState<Bitmap?>(null, i) {
                    value = try {
                        withContext(Dispatchers.IO) {
                            val file = pdfFile(pdfCache(context, checkNotNull(repository.session.storageScope())), id, sha)
                            if (file.isFile) renderPdf(file, i, edge = 288)
                            else repository.api().pdfPage("api/v1/books/$id/ebook/pdf/$sha/$i/page.jpg", owner).use {
                                BitmapFactory.decodeStream(it.byteStream(), null, BitmapFactory.Options().apply { inSampleSize = 8 })
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                Column(Modifier.clickable { select(i) }.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().aspectRatio(.75f), contentAlignment = Alignment.Center) {
                        thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().testTag("pdf-thumb-$i")) }
                            ?: Icon(Icons.Default.Article, null, tint = MaterialTheme.colorScheme.outline)
                    }
                    Text(stringResource(R.string.pdf_page_number_label, i + 1), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
