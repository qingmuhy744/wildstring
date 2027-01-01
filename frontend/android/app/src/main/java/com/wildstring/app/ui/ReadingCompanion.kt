package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.FilterPill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val citation = Regex("""\[(\d+)\]""")

internal class ReadingQuestion(
    val book: String, val edition: BookManifest, val spine: Int,
    private val anchor: Int, private val offset: Int, val range: BookSelection?,
    val pdf: PdfExcerpt? = null,
) {
    val endBlock: Int get() = range?.endBlock ?: anchor
    val endOffset: Int get() = range?.end ?: offset
    val name = range?.text?.trim()?.takeIf {
        it.codePointCount(0, it.length) in 1..24 && it.any(Char::isLetter) &&
            it.all { c -> c.isLetterOrDigit() || c in " ·-’'" }
    }.orEmpty()

    fun allows(current: Int, block: Int, char: Int) =
        current > spine || (current == spine && (block > anchor || block == anchor && char >= offset))

    fun payload(full: Boolean, card: Boolean): JsonObject {
        fun point(block: Int, char: Int) =
            jsonBody("spine_index" to spine, "block_index" to block, "char_offset" to char)
        return jsonBody(
            "book_id" to book, "sha256" to edition.sha256, "revision" to edition.contentRevision.orEmpty(),
            "mode" to if (full) "full" else "safe", "subject" to (if (card) name else ""), "card" to card,
            "start" to range?.let { point(it.block, it.start) },
            "end" to point(range?.endBlock ?: anchor, range?.end ?: offset),
        ).apply { if (pdf != null) add("pdf", pdf.selection) }
    }
}

private fun scopeAfter(a: JsonObject, spine: Int, anchor: Int, offset: Int): Boolean {
    val end = a.objectOrNull("end") ?: return false
    val s = end.number("spine_index").toInt()
    val b = end.number("block_index").toInt()
    val c = end.number("char_offset").toInt()
    return s > spine || (s == spine && (b > anchor || (b == anchor && c > offset)))
}

@Composable
internal fun companionLocale() = if (LocalConfiguration.current.locales[0].language == "zh") "zh" else "en"

internal val LocalAiAccess = compositionLocalOf<AiAccess?> { null }
internal val LocalRefreshAiAccess = compositionLocalOf<() -> Unit> { {} }
internal val LocalAssistantModels = compositionLocalOf<List<JsonObject>> { emptyList() }

@Composable
internal fun ProvideAssistantModels(vm: MusicViewModel, content: @Composable () -> Unit) {
    val profile by vm.repository.session.profiles.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var models by remember(profile) { mutableStateOf<List<JsonObject>>(emptyList()) }
    var access by remember(profile) { mutableStateOf<AiAccess?>(null) }
    var revision by remember(profile) { mutableIntStateOf(0) }
    LaunchedEffect(profile, lifecycle, revision) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                val current = AiAccess(vm.agent.request("access"))
                access = current
                models = if (current.enabled) vm.agent.all("connections").filter { it.flag("enabled") } else emptyList()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { access = null; models = emptyList() }
        }
    }
    CompositionLocalProvider(
        LocalAssistantModels provides models,
        LocalAiAccess provides access,
        LocalRefreshAiAccess provides { revision++ },
        content = content,
    )
}

@Composable
internal fun CompanionModel(selected: String?, enabled: Boolean, notice: Int?, change: (String?) -> Unit) {
    AgentConnectionChoice(LocalAssistantModels.current, selected, enabled, compact = true) {
        if (it != selected) change(it)
    }
    if (LocalAiAccess.current?.remaining == 0L) Text(stringResource(R.string.ai_limit_reached), style = MaterialTheme.typography.bodySmall)
    else if (notice != null) Text(stringResource(notice), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private data class CompanionTurn(
    val prompt: String,
    val message: JsonObject,
    val scope: JsonObject? = null,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
// Keep requests, input and both kinds of conversation in the reader composition.
// Only the returned controls move between a side panel and a separate sheet window.
internal fun rememberReadingCompanion(
    vm: MusicViewModel,
    question: ReadingQuestion,
    available: Boolean,
    restart: () -> Unit,
    jump: (Int, Int, Int) -> Unit,
): @Composable () -> Unit {
    val scope = rememberCoroutineScope()
    val locale = companionLocale()
    val models = LocalAssistantModels.current
    val exhausted = LocalAiAccess.current?.remaining == 0L
    val refreshAccess = LocalRefreshAiAccess.current
    if (models.isEmpty()) return {}
    var model by remember(models.map { it.text("id") }) { mutableStateOf<String?>(null) }
    var full by remember(question.book) { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var session by remember(question.book) { mutableStateOf<String?>(null) }
    var history by remember(question.book) { mutableStateOf<List<JsonObject>>(emptyList()) }
    var historyLoading by remember(question.book) { mutableStateOf(false) }
    var historyError by remember(question.book) { mutableStateOf<String?>(null) }
    var historyOpen by remember(question.book) { mutableStateOf(false) }
    var ephemeral by remember(question.book) { mutableStateOf(false) }
    var initializedBook by remember(question.book) { mutableStateOf(false) }
    val replies = remember(question.book) { mutableStateListOf<CompanionTurn>() }
    val ephemeralReplies = remember(question.book) { mutableStateListOf<CompanionTurn>() }
    var error by remember(question.book) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val recap = stringResource(R.string.book_recall_here)
    val pdf = question.pdf
    val failed = stringResource(when {
        pdf == null -> R.string.book_recall_error
        pdf.bitmap != null -> R.string.pdf_image_failed
        else -> R.string.pdf_ask_failed
    })
    val tooLong = stringResource(R.string.book_recall_long)

    DisposableEffect(Unit) {
        onDispose { ephemeralReplies.clear() }
    }

    fun reset() {
        session = null
        replies.clear()
        error = null
    }

    suspend fun refreshHistory(): List<JsonObject> {
        return try {
            val loaded = vm.agent.request(
                "conversations",
                query = mapOf("scope" to "book", "book_id" to question.book, "limit" to "50"),
            ).objects()
            history = loaded
            historyError = null
            loaded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            historyError = friendlyError(e)
            history
        }
    }

    suspend fun loadBookConversation(id: String) {
        try {
            val detail = vm.agent.request("conversations/$id")
            val messages = detail.objects("messages")
            val pairs = mutableListOf<CompanionTurn>()
            var lastMode: String? = null
            var pendingUser: Pair<String, JsonObject?>? = null
            for (item in messages) {
                if (item.text("role") == "user") {
                    val userScope = item.objectOrNull("reader")
                    if (userScope != null) lastMode = userScope.text("mode").ifBlank { null }
                    pendingUser = item.text("content") to userScope
                } else if (item.text("role") == "assistant" && pendingUser != null) {
                    pairs += CompanionTurn(pendingUser.first, item, pendingUser.second)
                    pendingUser = null
                }
            }
            model = detail.manualModel()
            full = lastMode == "full"
            session = id
            replies.clear()
            replies.addAll(pairs)
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = friendlyError(e)
        }
    }

    LaunchedEffect(question.book) {
        historyLoading = true
        val loaded = refreshHistory()
        historyLoading = false
        if (!initializedBook) {
            initializedBook = true
            val latestId = loaded.firstOrNull()?.text("id").orEmpty()
            if (latestId.isNotBlank() && session == null && !ephemeral) {
                loadBookConversation(latestId)
            }
        }
    }

    fun deleteHistory(id: String) {
        if (busy) return
        scope.launch {
            try {
                vm.agent.request("conversations/$id", "DELETE")
                history = history.filterNot { it.text("id") == id }
                if (session == id) reset()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = friendlyError(e)
            }
        }
    }

    fun ask(text: String, card: Boolean = false) {
        if (busy || exhausted) return
        val quote = pdf?.text ?: question.range?.text.orEmpty()
        if (quote.codePointCount(0, quote.length) + text.codePointCount(0, text.length) > 8000) {
            error = tooLong
            return
        }
        val role = if (pdf?.bitmap != null) "vision" else "chat"
        val reader = question.payload(full, card)
        if (!ephemeral && session != null) reader.remove("start")
        busy = true
        error = null
        scope.launch {
            try {
                if (ephemeral) {
                    val turnsArray = JsonArray().apply {
                        ephemeralReplies.takeLast(3).forEach { turn ->
                            add(jsonBody("role" to "user", "content" to turn.prompt.take(1200), "end" to turn.scope?.objectOrNull("end"),
                                "pdf" to turn.scope?.objectOrNull("pdf")))
                            add(jsonBody("role" to "assistant", "content" to turn.message.text("content").take(1200), "end" to turn.scope?.objectOrNull("end"),
                                "pdf" to turn.scope?.objectOrNull("pdf")))
                        }
                    }
                    val result = vm.agent.request(
                        "reader/ask",
                        "POST",
                        jsonBody(
                            "content" to text,
                            "reader" to reader,
                            "locale" to locale,
                            "history" to turnsArray,
                        ).withAssistantModel(model, role),
                    )
                    ephemeralReplies.add(CompanionTurn(text, result, reader))
                    if (input.trim() == text) input = ""
                } else {
                    val id = session ?: vm.agent.request(
                        "conversations",
                        "POST",
                        jsonBody(
                            "title" to text.take(80),
                            "scope" to "book",
                            "book_id" to question.book,
                        ).withAssistantModel(model, role),
                    ).text("id")
                    val result = vm.agent.request(
                        "conversations/$id/messages",
                        "POST",
                        jsonBody("content" to text, "reader" to reader, "locale" to locale).withAssistantModel(model, role),
                    )
                    val message = result.objects("messages").lastOrNull()
                    if (message?.text("role") == "assistant" && result.objects("runs").firstOrNull()?.text("status") == "succeeded") {
                        replies.add(CompanionTurn(text, message, reader))
                        session = id
                        if (input.trim() == text) input = ""
                        refreshHistory()
                    } else error = failed
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                busy = false
                refreshAccess()
            }
        }
    }

    if (!available) {
        return { TextButton(restart) { Text(stringResource(R.string.book_new_position)) } }
    }
    val scroll = rememberScrollState()
    val chapter = if (pdf != null) stringResource(R.string.pdf_page_number_label, question.spine + 1)
        else question.edition.chapters.getOrNull(question.spine)?.title.orEmpty()
    val currentEnd = question.endBlock
    val currentOffset = question.endOffset
    val activeTurns = (if (ephemeral) ephemeralReplies else replies).filter { turn ->
        if (full || turn.scope == null) true
        else !scopeAfter(turn.scope, question.spine, currentEnd, currentOffset)
    }
    return {
        Column(Modifier.fillMaxSize().imePadding().testTag("reading-companion"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(
                    onClick = {
                        val opening = !historyOpen
                        historyOpen = opening
                        if (opening && !historyLoading) {
                            scope.launch {
                                historyLoading = true
                                refreshHistory()
                                historyLoading = false
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.testTag("reading-history-toggle"),
                ) {
                    Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (history.isNotEmpty()) "${stringResource(R.string.book_chat_history)} (${history.size})"
                        else stringResource(R.string.book_chat_history),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                IconButton(
                    onClick = {
                        ephemeral = false
                        ephemeralReplies.clear()
                        historyOpen = false
                        reset()
                    },
                    enabled = !busy,
                    modifier = Modifier.testTag("reading-new-chat"),
                ) {
                    Icon(Icons.Default.AddComment, stringResource(R.string.book_chat_new))
                }
                Spacer(Modifier.weight(1f))
                FilterPill(
                    label = stringResource(R.string.book_ephemeral_mode),
                    active = ephemeral,
                    click = {
                        val next = !ephemeral
                        ephemeral = next
                        ephemeralReplies.clear()
                        if (next) historyOpen = false
                        error = null
                    },
                    enabled = !busy,
                    modifier = Modifier.testTag("reading-ephemeral-toggle"),
                )
            }
            if (historyOpen) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp).testTag("reading-history-list"),
                ) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
                        if (historyLoading && history.isEmpty()) {
                            WildProgressBar()
                        } else if (history.isEmpty() && historyError != null) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    historyError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            historyLoading = true
                                            refreshHistory()
                                            historyLoading = false
                                        }
                                    },
                                    enabled = !busy,
                                ) { Text(stringResource(R.string.books_retry)) }
                            }
                        } else if (history.isEmpty()) {
                            Text(
                                stringResource(R.string.book_chat_history_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(12.dp),
                            )
                        } else {
                            history.forEach { item ->
                                val itemId = item.text("id")
                                val title = item.text("title").ifBlank { stringResource(R.string.book_chat_new) }
                                val selectedItem = !ephemeral && session == itemId
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !busy) {
                                            ephemeral = false
                                            ephemeralReplies.clear()
                                            historyOpen = false
                                            scope.launch { loadBookConversation(itemId) }
                                        }
                                        .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        title,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (selectedItem) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    IconButton(
                                        onClick = { deleteHistory(itemId) },
                                        enabled = !busy,
                                    ) {
                                        Icon(Icons.Default.Delete, stringResource(R.string.book_chat_delete), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CompanionModel(model, !busy, R.string.book_model_notice.takeIf { pdf == null }) {
                    model = it
                    if (ephemeral) ephemeralReplies.clear()
                    else {
                        full = false
                        reset()
                    }
                }
                TextButton({ if (full) { full = false; if (ephemeral) ephemeralReplies.clear() else reset() } else confirm = true }, enabled = !busy) {
                    Text(if (full) stringResource(R.string.book_full) else stringResource(R.string.book_scope, chapter))
                    Icon(Icons.Default.ArrowDropDown, null)
                }
                if (pdf != null) PdfExcerptPreview(pdf, !busy, restart)
                question.range?.let {
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Text(it.text, Modifier.padding(10.dp), maxLines = 3, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (ephemeral && activeTurns.isEmpty()) {
                    Text(
                        stringResource(R.string.book_ephemeral_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                if (pdf != null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (label in listOfNotNull(R.string.pdf_appreciate, R.string.pdf_plain_language,
                            R.string.pdf_describe.takeIf { pdf.bitmap != null })) {
                            val title = stringResource(label)
                            SuggestionChip({ ask(title) }, { Text(title) }, enabled = !busy && !exhausted)
                        }
                    }
                } else if (activeTurns.isEmpty()) {
                    FlowRow {
                        TextButton({ ask(recap) }, enabled = !busy && !exhausted, modifier = Modifier.testTag("reading-recap")) {
                            Text(recap)
                        }
                        if (question.name.isNotEmpty()) {
                            for (label in listOf(R.string.book_who, R.string.book_relations, R.string.book_events)) {
                                val title = stringResource(label)
                                TextButton({ ask(title, true) }, enabled = !busy && !exhausted) { Text(title) }
                            }
                        }
                    }
                }
                activeTurns.forEach { turn ->
                    val sourcePage = turn.scope?.objectOrNull("end")?.number("spine_index")?.toInt()
                    val prompt = if (pdf != null && sourcePage != null) {
                        stringResource(R.string.pdf_page_number_label, sourcePage + 1) + " · " + turn.prompt
                    } else turn.prompt
                    val message = turn.message
                    val anchor = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                    Surface(Modifier.align(Alignment.End).bringIntoViewRequester(anchor),
                        color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                        Text(prompt, Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                    }
                    val sameSelection = sourcePage == question.spine && turn.scope.objectOrNull("pdf") == pdf?.selection
                    if (pdf == null || sameSelection) LaunchedEffect(Unit) {
                        withFrameNanos { }
                        scroll.scrollTo(scroll.maxValue)
                        anchor.bringIntoView()
                    }
                    val passages = message.objects("passages")
                    val card = message.objectOrNull("card")
                    fun go(p: JsonObject) = jump(p.number("spine_index").toInt(), p.number("block_index").toInt(), p.number("char_offset").toInt())
                    @Composable fun location(point: JsonObject): String {
                        val title = question.edition.chapters.getOrNull(point.number("spine_index").toInt())?.title.orEmpty()
                        return stringResource(R.string.book_location, title, point.number("block_index").toInt() + 1)
                    }
                    if (card != null) {
                        for ((key, label) in listOf("identity" to R.string.book_identity, "relationships" to R.string.book_relations, "events" to R.string.book_events)) {
                            val facts = card.objects(key)
                            if (facts.isNotEmpty()) Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
                            for (fact in facts) {
                                val point = passages[fact.number("source").toInt() - 1]
                                Text(fact.text("text"))
                                TextButton({ go(point) }) { Text(location(point)) }
                            }
                        }
                    } else {
                        val body = message.text("content")
                        val clean = if (passages.isEmpty()) body else citation.replace(body) {
                            if (it.groupValues[1].toIntOrNull() in 1..passages.size) "" else it.value
                        }.trim()
                        Text(clean, Modifier.testTag("reading-answer"))
                        if (passages.isNotEmpty()) {
                            var expanded by remember { mutableStateOf(false) }
                            TextButton({ expanded = !expanded }, Modifier.testTag("reading-sources")) {
                                Text(stringResource(if (expanded) R.string.book_hide_sources else R.string.book_show_sources))
                            }
                            if (expanded) passages.forEach { point ->
                                TextButton({ go(point) }) { Text(location(point)) }
                            }
                        }
                    }
                }
            }
            if (busy) WildProgressBar()
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth().testTag("reading-input"), maxLines = 3,
                placeholder = { Text(stringResource(R.string.book_question_hint)) }, enabled = !busy,
                trailingIcon = {
                    IconButton({ ask(input.trim()) }, enabled = !busy && !exhausted && input.isNotBlank(), modifier = Modifier.testTag("reading-send")) {
                        Icon(Icons.AutoMirrored.Filled.Send, stringResource(R.string.agent_ws_chat_send))
                    }
                })
        }
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false }, title = { Text(stringResource(R.string.book_full)) },
            text = { Text(stringResource(R.string.book_spoiler_warning)) },
            confirmButton = {
                TextButton({
                    confirm = false
                    full = true
                    if (ephemeral) ephemeralReplies.clear() else reset()
                }) { Text(stringResource(R.string.book_full)) }
            },
            dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
