package com.wildstring.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.BookLibrary
import com.wildstring.app.data.BookSeriesGroup
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.extractSeriesOptions

internal data class ShelfFilters(
    val library: String? = null,
    val format: String = "all",
    val status: String = "all",
    val tag: String? = null,
    val series: String? = null,
    val grouped: Boolean = true,
) : java.io.Serializable {
    fun withLibrary(library: String?): ShelfFilters =
        if (library == this.library) this else copy(library = library, tag = null, series = null)
}

internal fun extractTagOptions(books: List<BookSummary>, libraryFilter: String?): List<String> =
    books.asSequence()
        .filter { libraryFilter == null || it.libraryId == libraryFilter }
        .flatMap { it.tags.orEmpty() }
        .map(String::trim)
        .filter(String::isNotEmpty)
        .toSortedSet(String.CASE_INSENSITIVE_ORDER)
        .toList()

@Composable
internal fun ShelfFilterBar(
    notes: Boolean,
    onMode: (Boolean) -> Unit,
    books: List<BookSummary>,
    libraries: List<BookLibrary>,
    tags: List<String>,
    series: List<BookSeriesGroup>,
    filters: ShelfFilters,
    onChange: (ShelfFilters) -> Unit,
    onSearch: () -> Unit,
    more: @Composable () -> Unit,
) {
    val compact = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    var draft by rememberSaveable(libraries) { mutableStateOf<ShelfFilters?>(null) }
    val formats = listOf(
        "all" to stringResource(R.string.books_all_formats),
        "ebook" to stringResource(R.string.books_ebook),
        "audiobook" to stringResource(R.string.books_audiobook),
    )
    val statuses = listOf(
        "all" to stringResource(R.string.books_all_statuses),
        "in_progress" to stringResource(R.string.books_status_in_progress),
        "unread" to stringResource(R.string.books_status_unread),
        "finished" to stringResource(R.string.books_status_finished),
    )

    @Composable
    fun options(value: ShelfFilters, groups: List<BookSeriesGroup>, panel: Boolean, update: (ShelfFilters) -> Unit) {
        if (libraries.size > 1) {
            ShelfMenu(
                R.string.books_filter_library, "books-library-filter", panel, value.library,
                listOf(null to stringResource(R.string.books_all_libraries)) + libraries.map { it.id to it.name },
            ) { update(value.withLibrary(it)) }
        }
        if (notes) return
        ShelfMenu(R.string.books_filter_format, "books-format-filter", panel, value.format, formats) {
            update(value.copy(format = it))
        }
        ShelfMenu(R.string.books_filter_status, "books-status-filter", panel, value.status, statuses) {
            update(value.copy(status = it))
        }
        val availableTags = if (value.library == filters.library) tags else {
            remember(books, value.library) { extractTagOptions(books, value.library) }
        }
        if (availableTags.isNotEmpty()) {
            ShelfMenu(
                R.string.books_field_tags, "books-tag-filter", panel, value.tag,
                listOf(null to stringResource(R.string.books_all_tags)) + availableTags.map { it to it },
            ) { update(value.copy(tag = it)) }
        }
        if (groups.isNotEmpty()) {
            ShelfMenu(
                R.string.books_field_series_name, "books-series-filter", panel, value.series,
                listOf(null to stringResource(R.string.books_all_series)) +
                    groups.map { it.key to "${it.seriesName} (${it.books.size})" },
            ) { update(value.copy(series = it)) }
        }
        if (value.series == null && groups.any { it.books.size >= 2 }) {
            val label = stringResource(R.string.books_group_series_toggle)
            val toggle = { update(value.copy(grouped = !value.grouped)) }
            val modifier = Modifier.testTag("books-group-series-toggle")
            if (panel) {
                Surface(checked = value.grouped, onCheckedChange = { toggle() }, modifier = modifier, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(value.grouped, onCheckedChange = null)
                    }
                }
            } else {
                CatalogChip(label, value.grouped, toggle, modifier, trailing = Icons.Default.Check.takeIf { value.grouped })
            }
        }
    }

    if (!compact) {
        Row(
            Modifier.fillMaxWidth().testTag("books-filters").horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CatalogChip(
                stringResource(R.string.search_mode_books), !notes, { onMode(false) },
                Modifier.testTag("books-search-mode-books"), mode = true,
            )
            CatalogChip(
                stringResource(R.string.search_mode_notes), notes, { onMode(true) },
                Modifier.testTag("books-search-mode-notes"), mode = true,
            )
            options(filters, series, panel = false, onChange)
        }
    } else {
        val active = buildList {
            libraries.find { it.id == filters.library }?.let { add(it.name) }
            if (!notes) {
                formats.find { it.first != "all" && it.first == filters.format }?.let { add(it.second) }
                statuses.find { it.first != "all" && it.first == filters.status }?.let { add(it.second) }
                filters.tag?.let { add(it) }
                // The series and its back action already occupy the row below.
            }
        }
        PhoneShelfBar(
            notes, onMode, onSearch, showFilters = !notes || libraries.size > 1 || active.isNotEmpty(),
            active = active, onFilters = { draft = filters },
            clear = { onChange(if (notes) filters.withLibrary(null) else ShelfFilters(grouped = filters.grouped)) },
            more = more,
        )
    }

    draft?.let { pending ->
        val groups = remember(books, pending.library) { extractSeriesOptions(books, pending.library) }
        AlertDialog(
            onDismissRequest = { draft = null },
            title = { Text(stringResource(R.string.books_filters)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    options(pending, groups, panel = true) { draft = it }
                }
            },
            confirmButton = {
                TextButton(onClick = { onChange(pending); draft = null }, modifier = Modifier.testTag("books-apply-filters")) {
                    Text(stringResource(R.string.books_apply_filters))
                }
            },
            dismissButton = { TextButton(onClick = { draft = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun PhoneShelfBar(
    notes: Boolean,
    onMode: (Boolean) -> Unit,
    onSearch: () -> Unit,
    showFilters: Boolean,
    active: List<String>,
    onFilters: () -> Unit,
    clear: () -> Unit,
    more: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val filtered = active.isNotEmpty()
    BoxWithConstraints(Modifier.fillMaxWidth().height(64.dp).testTag("books-filters").padding(start = 10.dp, end = 6.dp)) {
        // Reserve both tabs and all icon targets before allowing a long library or series name to grow.
        val showClear = filtered && maxWidth >= 300.dp
        val filterRoom = (maxWidth - 112.dp - if (showClear) 144.dp else 96.dp).coerceIn(48.dp, 108.dp)
        val iconOnly = filterRoom < 72.dp * LocalDensity.current.fontScale
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (isNotes in listOf(false, true)) {
                    val selected = notes == isNotes
                    Box(
                        Modifier.weight(1f, fill = false).widthIn(min = 48.dp).height(48.dp)
                            .testTag(if (isNotes) "books-search-mode-notes" else "books-search-mode-books")
                            .selectable(selected, role = Role.Tab) { onMode(isNotes) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(if (isNotes) R.string.search_mode_notes else R.string.search_mode_books),
                            color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.titleMedium,
                            fontSize = 18.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        if (selected) Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp).background(colors.primary, CircleShape))
                    }
                }
            }
            IconButton(onSearch, Modifier.testTag("books-open-search")) {
                Icon(Icons.Default.Search, stringResource(R.string.books_search))
            }
            if (showFilters) {
                val title = stringResource(R.string.books_filters)
                val summary = active.joinToString(" · ")
                Box(
                    Modifier.widthIn(min = 48.dp, max = filterRoom).height(48.dp).testTag("books-open-filters")
                        .clip(CircleShape).clickable(role = Role.Button, onClick = onFilters)
                        .semantics { contentDescription = if (filtered) "$title · $summary" else title },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier.heightIn(min = 36.dp)
                            .then(if (filtered) Modifier.background(colors.primaryContainer, CircleShape) else Modifier)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val tint = if (filtered) colors.onPrimaryContainer else colors.onSurfaceVariant
                        BadgedBox(badge = { if (iconOnly && filtered) Badge { Text(active.size.toString()) } }) {
                            Icon(Icons.Default.FilterList, null, Modifier.size(20.dp), tint = tint)
                        }
                        if (!iconOnly) Text(
                            summary.ifEmpty { title }, color = tint, style = MaterialTheme.typography.labelLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (showClear) IconButton(clear, Modifier.testTag("books-clear-active-filters")) {
                    Icon(Icons.Default.Close, stringResource(R.string.books_clear_filters), Modifier.size(18.dp))
                }
            }
            more()
        }
    }
}

@Composable
private fun <T> ShelfMenu(
    title: Int,
    tag: String,
    panel: Boolean,
    value: T,
    choices: List<Pair<T, String>>,
    select: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = choices.firstOrNull { it.first == value } ?: choices.first()
    val modifier = Modifier.testTag(tag)
    Box {
        if (panel) {
            Surface(onClick = { expanded = true }, modifier = modifier, shape = MaterialTheme.shapes.medium) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(title), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                        Text(selected.second, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                    }
                    Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp))
                }
            }
        } else {
            CatalogChip(selected.second, selected != choices.first(), { expanded = true }, modifier, trailing = Icons.Default.ArrowDropDown)
        }
        // On a phone the whole row is tappable. Anchor the popup to its
        // trailing edge, not the label at the start of the row.
        val anchor = if (panel) Modifier.matchParentSize().wrapContentWidth(Alignment.End) else Modifier.matchParentSize()
        Box(anchor) {
            DropdownMenu(expanded, { expanded = false }) {
                choices.forEach { item ->
                    DropdownMenuItem(
                        text = { Text(item.second) },
                        trailingIcon = if (item == selected) {
                            { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) }
                        } else null,
                        onClick = { expanded = false; select(item.first) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun CatalogChip(
    label: String,
    active: Boolean,
    click: () -> Unit,
    modifier: Modifier,
    mode: Boolean = false,
    trailing: ImageVector? = null,
    trailingDescription: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = click,
        modifier = modifier.widthIn(min = 48.dp, max = 200.dp).semantics {
            if (mode) role = Role.Tab
            selected = active
        },
        shape = CircleShape,
        color = if (!active) colors.surfaceContainerLow else if (mode) colors.onSurface else colors.primaryContainer,
        contentColor = if (!active) colors.onSurface else if (mode) colors.surface else colors.onPrimaryContainer,
        border = if (active) null else BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(
            Modifier.heightIn(min = 36.dp).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        ) {
            Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (trailing != null) Icon(trailing, trailingDescription, Modifier.size(16.dp))
        }
    }
}
