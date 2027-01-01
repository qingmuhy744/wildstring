package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.EbookMention
import com.wildstring.app.data.EbookRecall
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing

internal fun BookSelection.recallQuery(): String? =
    text.trim().takeIf { it.codePointCount(0, it.length) in 1..120 }

@Composable
internal fun BookRecallContent(
    repository: Repository,
    bookId: String,
    query: String,
    before: ArchiveAnchor,
    onJump: (EbookMention) -> Unit,
) {
    val owner = repository.session.cacheScope()
    var retry by remember { mutableIntStateOf(0) }
    var result by remember(owner, bookId, query, before, retry) { mutableStateOf<EbookRecall?>(null) }
    var failure by remember(owner, bookId, query, before, retry) { mutableStateOf<Int?>(null) }
    LaunchedEffect(owner, bookId, query, before, retry) {
        try {
            result = repository.api().recallBookEbook(
                bookId, query, before.spine, before.block, before.offset, RequestOwner(owner),
            )
        } catch (cause: Exception) {
            failure = cause.readerMessage(R.string.books_search_failed)
        }
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = WildStringSpacing.group)
            .testTag("book-recall-content"),
        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
    ) {
        Text(query, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
        val data = result
        val error = failure
        when {
            error != null -> {
                Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                if (error != R.string.books_read_denied) {
                    OutlinedButton(onClick = { retry++ }) { Text(stringResource(R.string.books_retry)) }
                }
            }
            data == null -> WildProgressBar()
            data.totalBefore == 0 -> Text(
                stringResource(R.string.book_recall_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> {
                Text(
                    stringResource(R.string.book_recall_count, data.totalBefore),
                    style = WildStringType.numeric(MaterialTheme.typography.bodyMedium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                data.firstMention?.let { first ->
                    RecallHeading(R.string.book_recall_first)
                    RecallMention(first, "book-recall-first", onJump)
                }
                if (data.recentMentions.isNotEmpty()) {
                    RecallHeading(R.string.book_recall_recent)
                    data.recentMentions.forEachIndexed { index, mention ->
                        RecallMention(mention, "book-recall-recent-$index", onJump)
                    }
                }
            }
        }
    }
}

@Composable
private fun RecallHeading(label: Int) {
    Text(
        stringResource(label),
        Modifier.padding(top = WildStringSpacing.related).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
    )
}

@Composable
private fun RecallMention(mention: EbookMention, tag: String, onJump: (EbookMention) -> Unit) {
    Surface(
        onClick = { onJump(mention) },
        modifier = Modifier.fillMaxWidth().heightIn(min = WildStringSizes.touchTarget).testTag(tag),
        shape = WildStringShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(
            Modifier.padding(WildStringSpacing.group),
            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.inline)) {
                Text(
                    mention.chapterTitle, style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(mention.excerpt, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp))
        }
    }
}
