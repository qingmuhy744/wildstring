package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.filled.ArrowDropDown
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
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val citation = Regex("""\[(\d+)\]""")

internal class ReadingQuestion(
    val book: String, val edition: BookManifest, val spine: Int,
    private val anchor: Int, private val offset: Int, val range: BookSelection?,
) {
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
        )
    }
}

@Composable
internal fun companionLocale() = if (LocalConfiguration.current.locales[0].language == "zh") "zh" else "en"

internal val LocalAssistantModels = compositionLocalOf<List<JsonObject>> { emptyList() }

@Composable
internal fun ProvideAssistantModels(vm: MusicViewModel, content: @Composable () -> Unit) {
    val profile by vm.repository.session.profiles.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var models by remember(profile) { mutableStateOf<List<JsonObject>>(emptyList()) }
    LaunchedEffect(profile, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            models = try {
                vm.agent.all("connections").filter { it.flag("enabled") }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyList() }
        }
    }
    CompositionLocalProvider(LocalAssistantModels provides models, content = content)
}

@Composable
internal fun CompanionModel(selected: String, enabled: Boolean, notice: Int, change: (String) -> Unit) {
    AgentConnectionChoice(LocalAssistantModels.current, selected, enabled, compact = true) {
        if (it != null && it != selected) change(it)
    }
    Text(stringResource(notice), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadingCompanion(vm: MusicViewModel, question: ReadingQuestion, available: Boolean, restart: () -> Unit, jump: (Int, Int, Int) -> Unit) {
    val scope = rememberCoroutineScope()
    val locale = companionLocale()
    val models = LocalAssistantModels.current
    if (models.isEmpty()) return
    var model by remember(models.map { it.text("id") }) { mutableStateOf(models.first().text("id")) }
    var full by remember(model) { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var session by remember(model) { mutableStateOf<String?>(null) }
    val replies = remember(model) { mutableStateListOf<Pair<String, JsonObject>>() }
    var error by remember(model) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val recap = stringResource(R.string.book_recall_here)
    val failed = stringResource(R.string.book_recall_error)
    val tooLong = stringResource(R.string.book_recall_long)
    fun reset() {
        session = null
        replies.clear()
        error = null
    }
    fun ask(text: String, card: Boolean = false) {
        if (busy) return
        val quote = question.range?.text.orEmpty()
        if (quote.codePointCount(0, quote.length) + text.codePointCount(0, text.length) > 8000) {
            error = tooLong
            return
        }
        val reader = question.payload(full, card)
        if (session != null) reader.remove("start")
        busy = true
        error = null
        scope.launch {
            try {
                val id = session ?: vm.agent.request("conversations", "POST",
                    jsonBody("title" to text.take(80), "connection_id" to model)).text("id")
                val result = vm.agent.request("conversations/$id/messages", "POST",
                    jsonBody("content" to text, "reader" to reader, "locale" to locale, "connection_id" to model))
                val message = result.objects("messages").lastOrNull()
                if (message?.text("role") == "assistant" && result.objects("runs").firstOrNull()?.text("status") == "succeeded") {
                    replies.add(text to message)
                    session = id
                    if (input.trim() == text) input = ""
                } else error = failed
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = friendlyError(e) }
            finally { busy = false }
        }
    }
    if (!available) {
        TextButton(restart) { Text(stringResource(R.string.book_new_position)) }
        return
    }
    val scroll = rememberScrollState()
    val chapter = question.edition.chapters.getOrNull(question.spine)?.title.orEmpty()
    Column(Modifier.fillMaxSize().imePadding().testTag("reading-companion"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CompanionModel(model, !busy, R.string.book_model_notice) { model = it; full = false; reset() }
            TextButton({ if (full) { full = false; reset() } else confirm = true }, enabled = !busy) {
                Text(if (full) stringResource(R.string.book_full) else stringResource(R.string.book_scope, chapter))
                Icon(Icons.Default.ArrowDropDown, null)
            }
            question.range?.let {
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(it.text, Modifier.padding(10.dp), maxLines = 3, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (replies.isEmpty()) {
                FlowRow {
                    TextButton({ ask(recap) }, enabled = !busy, modifier = Modifier.testTag("reading-recap")) {
                        Text(recap)
                    }
                    if (question.name.isNotEmpty()) {
                        for (label in listOf(R.string.book_who, R.string.book_relations, R.string.book_events)) {
                            val title = stringResource(label)
                            TextButton({ ask(title, true) }, enabled = !busy) { Text(title) }
                        }
                    }
                }
            }
            replies.forEach { (prompt, message) ->
                val anchor = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                Surface(Modifier.align(Alignment.End).bringIntoViewRequester(anchor),
                    color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                    Text(prompt, Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                }
                LaunchedEffect(Unit) {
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
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth().testTag("reading-input"), maxLines = 3,
            placeholder = { Text(stringResource(R.string.book_question_hint)) }, enabled = !busy,
            trailingIcon = {
                IconButton({ ask(input.trim()) }, enabled = !busy && input.isNotBlank(), modifier = Modifier.testTag("reading-send")) {
                    Icon(Icons.AutoMirrored.Filled.Send, stringResource(R.string.agent_ws_chat_send))
                }
            })
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, title = { Text(stringResource(R.string.book_full)) },
        text = { Text(stringResource(R.string.book_spoiler_warning)) },
        confirmButton = { TextButton({ confirm = false; full = true; reset() }) { Text(stringResource(R.string.book_full)) } },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
