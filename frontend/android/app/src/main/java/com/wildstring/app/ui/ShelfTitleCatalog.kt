package com.wildstring.app.ui

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TITLE_PAGE_SIZE = 100

internal class ShelfTitleCatalog(
    private val api: Api,
    private val owner: RequestOwner,
    private val filters: ShelfFilters,
    search: String,
) {
    private val query = filters.titleQuery(search)
    private val slots = mutableStateMapOf<Int, BookTitleEntry>()
    private var index by mutableStateOf<BrowseIndex?>(null)
    var error by mutableStateOf<Int?>(null)
        private set

    fun order(visible: List<BookSummary>) = index?.titleOrder(slots, visible)

    suspend fun load(offset: Int) {
        try {
            val scope = index ?: api.booksIndex(query, owner)
            // Only the local tag filter needs the whole position map before the first frame.
            val end = if (index == null && filters.tag != null) scope.total else offset + 1
            for (start in offset until end step TITLE_PAGE_SIZE) {
                val page = api.booksByTitle(query, start, owner, TITLE_PAGE_SIZE)
                check(page.total == scope.total) { "Shelf changed during title lookup" }
                page.items.forEachIndexed { i, entry -> slots[start + i] = entry }
            }
            index = scope
            error = null
        } catch (cause: Exception) {
            error = cause.readerMessage(R.string.books_error)
        }
    }
}

@Composable
internal fun BoxScope.ShelfTitleRail(
    catalog: ShelfTitleCatalog,
    order: BookTitleOrder,
    list: LazyListState,
    columns: Int,
    showRail: Boolean,
    bottomPadding: Dp = LocalCatalogBottomPadding.current + 12.dp,
) {
    // Fill gaps in either direction. An alphabet jump may begin in the middle of a page or row.
    LaunchedEffect(catalog, order, columns) {
        val missing = snapshotFlow {
            list.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { row ->
                val start = row.index * columns
                (start until minOf(start + columns, order.entries.size)).firstOrNull { order.entries[it] == null }
            }
        }.filterNotNull().first()
        val offset = order.offsets[missing]
        catalog.load(offset / TITLE_PAGE_SIZE * TITLE_PAGE_SIZE)
    }
    if (!showRail) return
    val scope = rememberCoroutineScope()
    var jump by remember { mutableStateOf<Job?>(null) }
    var picked by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(list.isScrollInProgress) { if (list.isScrollInProgress) picked = null }
    val activeKey by remember(order, list, columns) {
        derivedStateOf {
            val offset = picked ?: order.offsets.getOrNull(list.firstVisibleItemIndex * columns) ?: 0
            order.groups.lastOrNull { it.count > 0 && it.offset != null && it.offset <= offset }?.key
        }
    }
    AlphabetRail(
        order.groups,
        activeKey,
        Modifier.align(Alignment.CenterEnd)
            .padding(bottom = bottomPadding)
            .fillMaxHeight()
            .width(ALPHABET_RAIL_TOUCH_WIDTH)
            .testTag("books-title-rail"),
        scrolling = list.isScrollInProgress,
        jump = { offset ->
            jump?.cancel()
            jump = scope.launch {
                catalog.load(offset)
                if (catalog.error == null) {
                    list.requestScrollToItem(order.positionAt(offset) / columns)
                    picked = offset
                }
            }
        },
    )
}
