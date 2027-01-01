package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSpacing

internal class BookTranscriptSearch(val owner: RequestOwner, val bookId: String, initialQuery: String? = null) {
    var query by mutableStateOf(initialQuery)
        private set
    var result by mutableStateOf<BookSearchResult<BookTranscriptHit>?>(null)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var searching by mutableStateOf(false)
        private set
    val canSubmit get() = !query.isNullOrBlank() && !searching && error != R.string.books_read_denied

    fun open() = edit("")
    fun edit(value: String?) {
        query = value
        result = null
        searching = false
        if (value == null || error != R.string.books_read_denied) error = null
    }

    fun submit() {
        if (!canSubmit) return
        error = null
        result = null
        searching = true
    }

    suspend fun load(fetch: suspend (String) -> BookSearchResult<BookTranscriptHit>) {
        if (!searching) return
        try {
            result = fetch(checkNotNull(query).trim())
        } catch (cause: Exception) {
            error = cause.readerMessage(R.string.books_search_failed)
        }
        searching = false
    }
}

@Composable
internal fun rememberBookTranscriptSearch(vm: MusicViewModel, bookId: String): BookTranscriptSearch {
    val profile by vm.repository.session.profiles.collectAsStateWithLifecycle()
    val owner = RequestOwner(profile)
    val search = key(owner, bookId) {
        rememberSaveable(saver = Saver(
            save = { it: BookTranscriptSearch -> it.query },
            restore = { BookTranscriptSearch(owner, bookId, it) },
        )) { BookTranscriptSearch(owner, bookId) }
    }
    LaunchedEffect(search, search.query, search.searching) {
        search.load { term -> vm.repository.api().searchBookTranscripts(bookId, term, owner) }
    }
    return search
}

@Composable
internal fun BookTranscriptSearchButton(onClick: () -> Unit) {
    IconButton(tactile(onClick), Modifier.testTag("book-transcript-search")) {
        Icon(Icons.Default.Search, stringResource(R.string.book_search_transcripts))
    }
}

@Composable
internal fun BookTranscriptSearchPane(
    vm: MusicViewModel, playback: BookPlaybackState, search: BookTranscriptSearch, modifier: Modifier,
) {
    val feedback = LocalTactileFeedback.current
    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { requester.requestFocus() }
    fun submit() {
        focus.clearFocus()
        search.submit()
    }
    Column(modifier.padding(top = WildStringSpacing.related), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                search.query.orEmpty(), search::edit,
                Modifier.weight(1f).focusRequester(requester).testTag("book-transcript-search-input"),
                label = { Text(stringResource(R.string.book_search_transcripts)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                shape = WildStringShapes.control,
                trailingIcon = {
                    IconButton(onClick = ::submit, enabled = search.canSubmit,
                        modifier = Modifier.testTag("book-transcript-search-submit")) {
                        Icon(Icons.Default.Search, stringResource(R.string.books_search))
                    }
                },
            )
            IconButton(onClick = { search.edit(null) }) {
                Icon(Icons.Default.Close, stringResource(R.string.close))
            }
        }
        if (search.searching) WildProgressBar()
        search.error?.let {
            Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
        }
        val result = search.result ?: return@Column
        BookSearchStatus(result.semanticAvailable)
        if (result.items.isEmpty()) Text(stringResource(R.string.books_search_no_matches))
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(result.items) { index, hit ->
                TextButton(
                    onClick = {
                        if (vm.bookPlayback.seekToTranscript(search.owner, search.bookId, hit)) {
                            feedback(if (hit.chapter != playback.index) TactileKind.Select else TactileKind.Tap)
                            search.edit(null)
                        }
                    },
                    enabled = playback.canSeekToTranscript(search.bookId, hit),
                    modifier = Modifier.fillMaxWidth().testTag("book-transcript-hit-$index"),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.book_source_at, hit.chapter + 1, formatTime(hit.positionMs)),
                            style = WildStringType.numeric(MaterialTheme.typography.labelMedium))
                        Text(bookSearchExcerpt(hit.text, hit.matchKind), style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}
