package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.FilterPill
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val anonymousSpeaker = Regex("""(?i)\[?(?:(?:s|spk|speaker|说话人)[ _-]*)?\d+]?|[A-Z]|说书人|讲述人|旁白|演播者""")

private fun indexedTranscriptLines(
    raw: List<ServerTranscriptSegment>,
    speakerLabel: (String) -> String,
): List<Pair<Int, TranscriptSegment>> =
    raw.mapIndexedNotNull { idx, row ->
        val trimmed = row.text.trim()
        if (row.start.isFinite() && row.end.isFinite() && row.start >= 0.0 && row.end > row.start && trimmed.isNotEmpty()) {
            idx to TranscriptSegment(
                startMs = (row.start * 1000.0).roundToLong(),
                endMs = (row.end * 1000.0).roundToLong(),
                speaker = speakerLabel(row.speaker.trim()),
                text = trimmed,
            )
        } else {
            null
        }
    }.sortedBy { it.second.startMs }

@Composable
internal fun ChapterTranscript(vm: MusicViewModel, id: String, state: BookPlaybackState, onSearch: () -> Unit) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    var data by remember { mutableStateOf<BookTranscript?>(null) }
    var indexedLines by remember { mutableStateOf<List<Pair<Int, TranscriptSegment>>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var submitting by remember { mutableStateOf(false) }
    var pendingDraftCount by remember(id) { mutableIntStateOf(0) }
    var reviewNotice by remember(id, state.index) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(owner, id, state.index, reload) {
        val api = vm.repository.api()
        error = null
        try {
            while (true) {
                val response = api.audioTranscript(id, state.index, owner)
                data = response
                indexedLines = response.segments?.let { raw ->
                    indexedTranscriptLines(raw) { name ->
                        name.takeUnless(anonymousSpeaker::matches).orEmpty()
                    }.takeIf { it.isNotEmpty() }
                }
                if (response.job?.status !in listOf("running", "queued")) break
                delay(5000)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = friendlyError(e); indexedLines = null }
    }
    LaunchedEffect(owner, id, reload) {
        pendingDraftCount = runCatching {
            vm.agent.all("drafts").count { draft ->
                draft.text("kind") == "book_transcript_review" &&
                    draft.text("status") in listOf("pending", "approved") &&
                    draft.objectOrNull("payload")?.text("book_id") == id
            }
        }.getOrDefault(0)
    }
    val current = data
    if (error != null) {
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
        TextButton({ reload++ }) { Text(stringResource(R.string.books_retry)) }
        BookTranscriptSearchButton(onSearch)
        return
    }
    if (current == null || submitting) {
        WildProgressBar()
        return
    }
    val status = current.job?.status
    val lines = indexedLines?.map { it.second }
    if (lines == null) BookTranscriptSearchButton(onSearch)
    if (status == "queued" || status == "running") {
        Text(stringResource(if (status == "queued") R.string.pod_transcript_queued else R.string.book_transcribing))
    } else if (lines == null || indexedLines == null) {
        Text(stringResource(when {
            !current.canTranscribe -> R.string.book_read_only
            !current.configured -> R.string.book_no_worker
            status == "failed" -> R.string.book_generate_failed
            else -> R.string.book_empty
        }))
        if (current.canTranscribe && current.configured) {
            TextButton({
                submitting = true
                scope.launch {
                    try {
                        val chapters = JsonArray().apply { add(state.index) }
                        vm.repository.api().transcribeChapter(id, jsonBody("chapters" to chapters), owner)
                        data = null
                        reload++
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = friendlyError(e) }
                    finally { submitting = false }
                }
            }) { Text(stringResource(R.string.pod_transcript_generate)) }
        }
    }
    val activeIndexed = indexedLines
    if (lines != null && activeIndexed != null) {
        val position = vm.bookPlayback.positionMs.collectAsStateWithLifecycle()
        var showOriginal by remember(id, state.index) { mutableStateOf(false) }
        var refBookId by remember(id) { mutableStateOf<String?>(null) }
        var pickedSpine by remember(id, state.index, refBookId) { mutableStateOf<Int?>(null) }
        var refMatch by remember(id, state.index, refBookId, pickedSpine) { mutableStateOf<TranscriptReferenceMatch?>(null) }
        var refBooks by remember { mutableStateOf<List<BookSummary>>(emptyList()) }
        var pickRefBook by remember { mutableStateOf(false) }
        var refText by remember(refMatch, pickedSpine) { mutableStateOf<List<BookBlock>?>(null) }
        var correcting by remember(id, state.index) { mutableStateOf(false) }
        var editingPair by remember { mutableStateOf<Pair<Int, TranscriptSegment>?>(null) }
        var draftError by remember { mutableStateOf<String?>(null) }
        var draftBusy by remember { mutableStateOf(false) }
        val jobMeta = current.job
        val canReview = current.canTranscribe && jobMeta != null && jobMeta.status == "completed" && jobMeta.id.isNotBlank()

        LaunchedEffect(owner, id, state.index, refBookId, pickedSpine) {
            refMatch = runCatching {
                vm.repository.api().audioTranscriptReference(id, state.index, refBookId, pickedSpine, owner)
            }.getOrNull()
        }
        LaunchedEffect(refMatch, pickedSpine, showOriginal) {
            if (!showOriginal) return@LaunchedEffect
            val match = refMatch ?: return@LaunchedEffect
            val targetBook = match.referenceBookId ?: return@LaunchedEffect
            val spine = pickedSpine ?: match.alignedSpine ?: match.range?.firstOrNull() ?: return@LaunchedEffect
            refText = runCatching { vm.repository.api().bookChapter(targetBook, spine).blocks }.getOrNull()
        }

        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterPill(stringResource(R.string.book_ref_transcript), !showOriginal, { showOriginal = false })
                FilterPill(stringResource(R.string.book_ref_original), showOriginal, {
                    showOriginal = true
                    correcting = false
                })
                Spacer(Modifier.weight(1f))
                TextButton({
                    pickRefBook = true
                    scope.launch {
                        refBooks = runCatching { vm.repository.api().books().items.filter { it.hasEbook && it.ebookSummary?.format != "pdf" } }
                            .getOrDefault(emptyList())
                    }
                }) { Text(stringResource(R.string.book_ref_pick)) }
            }
            if (pendingDraftCount > 0 && !showOriginal) {
                Text(
                    stringResource(R.string.book_review_pending_count, pendingDraftCount),
                    style = WildStringType.numeric(MaterialTheme.typography.labelMedium),
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            reviewNotice?.let { note ->
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            if (!showOriginal) {
                if (correcting) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            state.activeChapter?.title.orEmpty(),
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton({ correcting = false }, Modifier.testTag("book-review-toggle")) {
                            Text(stringResource(R.string.book_review_exit))
                        }
                    }
                    val timeStyle = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")
                    val timeWidth = with(LocalDensity.current) { (if (lines.last().endMs >= 3_600_000L) 64.sp else 44.sp).toDp() }
                    LazyColumn(
                        Modifier.fillMaxSize().testTag("book-review-lines"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        items(activeIndexed, key = { it.first }) { pair ->
                            val (segIdx, seg) = pair
                            Row(
                                Modifier.fillMaxWidth()
                                    .testTag("book-review-line-$segIdx")
                                    .clickable(role = Role.Button) {
                                        draftError = null
                                        editingPair = pair
                                    }
                                    .heightIn(min = 48.dp)
                                    .padding(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(formatTime(seg.startMs), Modifier.width(timeWidth), style = timeStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(seg.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                Icon(Icons.Default.Edit, stringResource(R.string.book_review_mode), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.tertiary)
                            }
                        }
                    }
                } else {
                    TranscriptReader(lines, false, { position.value }, vm.bookPlayback::seekTo, state.activeChapter?.title.orEmpty()) {
                        BookTranscriptSearchButton(onSearch)
                        if (canReview) {
                            TextButton({ correcting = true; reviewNotice = null }, Modifier.testTag("book-review-toggle")) {
                                Text(stringResource(R.string.book_review_mode))
                            }
                        }
                    }
                }
            } else {
                val match = refMatch
                if (match == null) {
                    WildProgressBar()
                } else {
                    when (match.status) {
                        "no_reference" -> Text(
                            stringResource(R.string.book_ref_no_reference),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        "unsupported" -> Text(
                            stringResource(R.string.book_ref_unsupported),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        "insufficient" -> Text(
                            stringResource(R.string.book_ref_insufficient),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                    val currentSpine = pickedSpine ?: match.alignedSpine ?: match.range?.firstOrNull()
                    if (match.chapters.isNotEmpty()) {
                        var chapterMenu by remember { mutableStateOf(false) }
                        Box(Modifier.padding(horizontal = 8.dp)) {
                            TextButton({ chapterMenu = true }, Modifier.testTag("book-ref-chapter-picker")) {
                                Text(
                                    match.chapters.firstOrNull { it.index == currentSpine }?.title
                                        ?: stringResource(R.string.book_ref_pick_chapter),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            DropdownMenu(chapterMenu, { chapterMenu = false }) {
                                match.chapters.forEach { ch ->
                                    DropdownMenuItem(text = { Text(ch.title) }, onClick = { chapterMenu = false; pickedSpine = ch.index })
                                }
                            }
                        }
                    }
                    val blocks = refText
                    if (blocks != null) {
                        OriginalTextFollowView(
                            blocks = blocks,
                            anchors = match.paragraphAnchors,
                            positionMs = { position.value },
                            onSeek = vm.bookPlayback::seekTo,
                            spanRange = match.range,
                            currentSpine = currentSpine,
                            onNextSpine = { next -> pickedSpine = next },
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                    } else if (match.status !in listOf("unsupported", "no_reference")) {
                        TranscriptReader(lines, false, { position.value }, vm.bookPlayback::seekTo, state.activeChapter?.title.orEmpty()) {}
                    }
                }
            }
        }
        editingPair?.let { (segIdx, seg) ->
            var revised by remember(segIdx, seg.text) { mutableStateOf(seg.text) }
            val refAnchor = refMatch?.paragraphAnchors?.firstOrNull { it.segmentIndex == segIdx }
            val refExcerpt = refAnchor?.let { a -> refText?.firstOrNull { it.index == a.blockIndex }?.text }
            val appliedMsg = stringResource(R.string.book_review_applied)
            val pendingMsg = stringResource(R.string.book_review_pending)
            val evidenceLabel = stringResource(R.string.book_review_evidence_manual)
            val draftTitle = stringResource(R.string.book_review_draft_title, state.book?.title.orEmpty(), state.index + 1)
            val canSubmit = !draftBusy && revised.isNotBlank() && revised != seg.text && revised.length <= 2000
            AlertDialog(
                onDismissRequest = { if (!draftBusy) editingPair = null },
                title = { Text(stringResource(R.string.book_review_dialog_title, state.index + 1)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "${formatTime(seg.startMs)} – ${formatTime(seg.endMs)}",
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(stringResource(R.string.book_review_original_asr), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(seg.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!refExcerpt.isNullOrBlank()) {
                            Text(stringResource(R.string.book_review_ref_excerpt), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                            Text(refExcerpt, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                        }
                        OutlinedTextField(
                            value = revised,
                            onValueChange = { if (it.length <= 2000) revised = it },
                            label = { Text(stringResource(R.string.book_review_suggested)) },
                            supportingText = { Text(stringResource(R.string.book_review_patch_hint)) },
                            minLines = 2,
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth().testTag("book-review-input"),
                        )
                        draftError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = canSubmit,
                        modifier = Modifier.testTag("book-review-submit"),
                        onClick = {
                            val job = jobMeta ?: return@TextButton
                            draftBusy = true
                            draftError = null
                            scope.launch {
                                try {
                                    val payload = jsonBody(
                                        "book_id" to id,
                                        "chapter_index" to state.index,
                                        "job_id" to job.id,
                                        "transcript_version" to job.version,
                                    ).apply {
                                        val refBook = refMatch?.referenceBookId
                                        val refRev = refMatch?.referenceRevision
                                        if (!refBook.isNullOrBlank() && !refRev.isNullOrBlank() && refMatch?.status == "matched") {
                                            addProperty("reference_book_id", refBook)
                                            addProperty("reference_revision", refRev)
                                        }
                                        add("patches", JsonArray().apply {
                                            add(jsonBody("index" to segIdx, "text" to revised))
                                        })
                                    }
                                    val body = jsonBody(
                                        "kind" to "book_transcript_review",
                                        "title" to draftTitle,
                                    ).apply {
                                        add("payload", payload)
                                        add("evidence", JsonArray().apply {
                                            add(jsonBody("source" to evidenceLabel, "summary" to seg.text.take(80)))
                                        })
                                    }
                                    val created = vm.agent.request("drafts", "POST", body)
                                    editingPair = null
                                    if (created.text("status") == "applied") {
                                        reviewNotice = appliedMsg
                                        reload++
                                    } else {
                                        reviewNotice = pendingMsg
                                        pendingDraftCount++
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    draftError = friendlyError(e)
                                } finally {
                                    draftBusy = false
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.book_review_submit)) }
                },
                dismissButton = {
                    TextButton({ editingPair = null }, enabled = !draftBusy) { Text(stringResource(R.string.cancel)) }
                },
            )
        }
        if (pickRefBook) {
            AlertDialog(
                onDismissRequest = { pickRefBook = false },
                title = { Text(stringResource(R.string.book_ref_pick)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        refBooks.forEach { item ->
                            TextButton({ refBookId = item.id; pickRefBook = false; showOriginal = true }, Modifier.fillMaxWidth()) {
                                Text(item.title)
                            }
                        }
                    }
                },
                confirmButton = { TextButton({ pickRefBook = false }) { Text(stringResource(R.string.close)) } },
            )
        }
    }
}

@Composable
internal fun OriginalTextFollowView(
    blocks: List<BookBlock>,
    anchors: List<TranscriptParagraphAnchor>,
    positionMs: () -> Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    spanRange: List<Int>? = null,
    currentSpine: Int? = null,
    onNextSpine: ((Int) -> Unit)? = null,
) {
    val visibleBlocks = remember(blocks) { blocks.filter { it.text.isNotBlank() } }
    val anchorByBlock = remember(anchors) { anchors.associateBy { it.blockIndex } }
    val sortedAnchors = remember(anchors) { anchors.sortedBy { it.startMs } }
    val position by rememberUpdatedState(positionMs)
    val list = rememberLazyListState()
    var following by remember { mutableStateOf(true) }
    val activeAnchor by remember(sortedAnchors) {
        derivedStateOf {
            if (sortedAnchors.isEmpty()) null
            else {
                val now = position()
                val idx = sortedAnchors.binarySearchBy(now) { it.startMs }
                val candidate = if (idx >= 0) sortedAnchors[idx] else sortedAnchors.getOrNull((-idx - 2).coerceAtLeast(0))
                candidate?.takeIf { now in it.startMs until maxOf(it.endMs, it.startMs + 1L) }
            }
        }
    }
    val activeListIndex = remember(visibleBlocks, activeAnchor) {
        val targetBlock = activeAnchor?.blockIndex ?: return@remember -1
        visibleBlocks.indexOfFirst { it.index == targetBlock }
    }
    val browse = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) following = false
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(following, activeListIndex) {
        if (!following || activeListIndex < 0) return@LaunchedEffect
        val layout = list.layoutInfo
        val row = layout.visibleItemsInfo.firstOrNull { it.index == activeListIndex }
        if (row == null || row.offset < layout.viewportStartOffset || row.offset + row.size > layout.viewportEndOffset) {
            list.scrollToItem(activeListIndex)
        }
    }
    val matchedCount = visibleBlocks.count { it.index in anchorByBlock }
    val timeStyle = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")
    val maxEnd = sortedAnchors.maxOfOrNull { it.endMs } ?: 0L
    val timeWidth = with(LocalDensity.current) { (if (maxEnd >= 3_600_000L) 64.sp else 44.sp).toDp() }
    val accent = MaterialTheme.colorScheme.primary
    val spanStart = spanRange?.getOrNull(0)
    val spanEnd = spanRange?.getOrNull(1)
    val multiSpan = if (spanStart != null && spanEnd != null && spanEnd > spanStart) spanStart to spanEnd else null

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.book_ref_coverage, matchedCount, visibleBlocks.size),
                style = WildStringType.numeric(MaterialTheme.typography.labelMedium),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            multiSpan?.let { (start, end) ->
                Text(
                    stringResource(R.string.book_ref_span, start + 1, end + 1),
                    style = WildStringType.numeric(MaterialTheme.typography.labelMedium),
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.testTag("book-original-span"),
                )
            }
            Spacer(Modifier.weight(1f))
            if (sortedAnchors.isNotEmpty()) {
                TextButton(
                    onClick = { following = !following },
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = if (following) accent.copy(alpha = 0.12f) else Color.Transparent,
                    ),
                    modifier = Modifier.testTag("book-original-follow").semantics { selected = following },
                ) {
                    Text(stringResource(if (following) R.string.pod_transcript_following else R.string.pod_transcript_follow))
                }
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().nestedScroll(browse).testTag("book-original-blocks"),
            state = list,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        ) {
            itemsIndexed(visibleBlocks, key = { _, b -> b.index }) { _, block ->
                val anchor = anchorByBlock[block.index]
                val active = anchor != null && activeAnchor?.blockIndex == block.index
                if (anchor != null) {
                    Row(
                        Modifier.fillMaxWidth()
                            .testTag("book-original-block-${block.index}")
                            .semantics { selected = active }
                            .background(if (active) accent.copy(alpha = .12f) else Color.Transparent)
                            .drawBehind {
                                if (active) {
                                    val x = 1.5.dp.toPx()
                                    drawLine(accent, Offset(x, 0f), Offset(x, size.height), 3.dp.toPx())
                                }
                            }
                            .clickable(role = Role.Button, onClick = tactile { onSeek(anchor.startMs); following = true })
                            .heightIn(min = 48.dp)
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            formatTime(anchor.startMs),
                            Modifier.width(timeWidth).alignByBaseline(),
                            style = timeStyle,
                            color = if (active) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(block.text, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.bodyLarge)
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth()
                            .testTag("book-original-block-${block.index}")
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Spacer(Modifier.width(timeWidth))
                        Text(
                            block.text,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        if (multiSpan != null && currentSpine != null && currentSpine < multiSpan.second && onNextSpine != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = { onNextSpine(currentSpine + 1) },
                    modifier = Modifier.testTag("book-original-next-chapter"),
                ) { Text(stringResource(R.string.book_ref_next_chapter)) }
            }
        }
    }
}

private const val QUESTION_LIMIT = 500

@Composable
internal fun ListeningRecap(vm: MusicViewModel, id: String, state: BookPlaybackState, transcript: () -> Unit) {
    val locale = companionLocale()
    val models = LocalAssistantModels.current
    val exhausted = LocalAiAccess.current?.remaining == 0L
    val refreshAccess = LocalRefreshAiAccess.current
    if (models.isEmpty()) return
    var model by remember(models.map { it.text("id") }) { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    var question by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    val text = question.text.trim()
    val tooLong = text.codePointCount(0, text.length) > QUESTION_LIMIT
    var expanded by remember { mutableStateOf(false) }
    var cutoff by remember(model) { mutableStateOf<Long?>(null) }
    var result by remember(model) { mutableStateOf<JsonObject?>(null) }
    var failure by remember(model) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val busy = cutoff != null && result == null && failure == null
    fun clear() {
        expanded = false
        cutoff = null
        result = null
        failure = null
    }
    LaunchedEffect(cutoff) {
        val ms = cutoff ?: return@LaunchedEffect
        vm.bookPlayback.positionMs.first { it < ms }
        clear()
    }
    LaunchedEffect(cutoff, attempt) {
        val ms = cutoff ?: return@LaunchedEffect
        try {
            val owner = RequestOwner(vm.repository.session.cacheScope())
            result = vm.repository.agentApi().audioRecap(id, jsonBody(
                "question" to text, "chapter_index" to state.index, "position_ms" to ms, "locale" to locale,
            ).withAssistantModel(model, "chat"), owner)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure = friendlyError(e) }
        finally { refreshAccess() }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CompanionModel(model, !busy, R.string.book_listen_notice) {
            model = it
            clear()
        }
        OutlinedTextField(
            value = question,
            onValueChange = {
                if (it.text != question.text) clear()
                question = it
            },
            label = { Text(stringResource(R.string.book_listen_question)) },
            isError = tooLong,
            supportingText = if (tooLong) { { DraftLengthError(QUESTION_LIMIT) } } else null,
            enabled = !busy, maxLines = 3,
            modifier = Modifier.fillMaxWidth().testTag("book-recap-question"),
        )
        Button({
            focus.clearFocus()
            clear()
            cutoff = vm.bookPlayback.positionMs.value
            attempt++
        }, enabled = !state.loading && !busy && !tooLong && !exhausted,
            modifier = Modifier.testTag("book-recap-load")) {
            Text(stringResource(when {
                failure != null -> R.string.books_retry
                text.isNotEmpty() -> R.string.book_ask_ai
                else -> R.string.book_listen_recent
            }))
        }
        if (busy) WildProgressBar()
        failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        result?.let { answer ->
            val lines = answer.objects("passages")
            if (lines.isEmpty()) {
                Text(stringResource(R.string.book_recap_empty))
                TextButton(transcript) { Text(stringResource(R.string.pod_player_tab_transcript)) }
            } else {
                Text(stringResource(R.string.book_until, state.index + 1, formatTime(cutoff ?: 0)),
                    style = WildStringType.numeric(MaterialTheme.typography.titleSmall))
                val summary = answer.text("summary")
                if (summary.isNotBlank()) {
                    Text(summary, style = MaterialTheme.typography.bodyLarge)
                    TextButton({ expanded = !expanded }, Modifier.testTag("book-recap-sources")) {
                        Text(stringResource(if (expanded) R.string.book_listen_hide else R.string.book_listen_sources, lines.size))
                    }
                } else Text(stringResource(R.string.book_listen_unverified))
                if (summary.isBlank() || expanded) lines.forEachIndexed { i, line ->
                    val chapter = line.number("chapter_index").toInt()
                    val start = line.number("start_ms")
                    HorizontalDivider()
                    TextButton(tactile(if (chapter == state.index) TactileKind.Tap else TactileKind.Select) {
                        val back = state.beforeAlignment ?: BookAudioPosition(state.index, vm.bookPlayback.positionMs.value)
                        vm.bookPlayback.selectChapter(chapter, state.playing, start, back)
                        transcript()
                    }, Modifier.fillMaxWidth().testTag("recap-line-$i"), enabled = state.canSeek) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                            Text(stringResource(R.string.book_source_at, chapter + 1, formatTime(start)),
                                style = WildStringType.numeric(MaterialTheme.typography.labelMedium))
                            Text(line.text("text"), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
    }
}
