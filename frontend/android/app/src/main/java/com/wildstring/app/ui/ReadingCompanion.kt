package com.wildstring.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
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
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class ReadingQuestion(
    val book: String, val edition: BookManifest, val spine: Int,
    private val anchor: Int, private val offset: Int, val range: BookSelection?,
) {
    val name = range?.text?.trim()?.takeIf {
        it.codePointCount(0, it.length) in 1..24 && '\n' !in it && it.any(Char::isLetter)
    }.orEmpty()

    fun allows(current: Int, block: Int, char: Int) =
        current > spine || (current == spine && (block > anchor || block == anchor && char >= offset))

    fun payload(full: Boolean, subject: String, card: Boolean): JsonObject {
        fun point(block: Int, char: Int) =
            jsonBody("spine_index" to spine, "block_index" to block, "char_offset" to char)
        return jsonBody(
            "book_id" to book, "sha256" to edition.sha256, "revision" to edition.contentRevision.orEmpty(),
            "mode" to if (full) "full" else "safe", "subject" to subject, "card" to card,
            "start" to range?.let { point(it.block, it.start) },
            "end" to point(range?.endBlock ?: anchor, range?.end ?: offset),
        )
    }
}

@Composable
internal fun companionLocale() = if (LocalConfiguration.current.locales[0].language == "zh") "zh" else "en"

@Composable
internal fun CompanionModel(vm: MusicViewModel, selected: String, enabled: Boolean, change: (String) -> Unit) {
    var models by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var retry by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(vm.agent, retry) {
        failed = false
        try {
            models = vm.agent.all("connections").filter { it.flag("enabled") }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val local = stringResource(R.string.book_recall_local)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (models.isEmpty()) {
            Text(local, style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else Box(Modifier.weight(1f, fill = false)) {
            TextButton({ expanded = true }, enabled = enabled) {
                val current = models.firstOrNull { it.text("id") == selected }
                Text(current?.text("name") ?: local, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                Icon(Icons.Default.ArrowDropDown, null)
            }
            DropdownMenu(expanded, { expanded = false }) {
                DropdownMenuItem({ Text(local) }, { expanded = false; change("local") })
                models.forEach { model ->
                    DropdownMenuItem({ Text(model.text("name") + " · " + model.text("model")) },
                        { expanded = false; change(model.text("id")) })
                }
            }
        }
        if (failed) TextButton({ retry++ }) { Text(stringResource(R.string.book_models_retry)) }
    }
    if (selected != "local") Text(stringResource(R.string.book_model_notice),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ReadingCompanion(vm: MusicViewModel, question: ReadingQuestion, jump: (Int, Int, Int) -> Unit) {
    val scope = rememberCoroutineScope()
    val locale = companionLocale()
    var model by remember { mutableStateOf("local") }
    var full by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var session by remember { mutableStateOf<String?>(null) }
    var reply by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val local = model == "local"
    val recap = stringResource(R.string.book_recall_here)
    val failed = stringResource(R.string.book_recall_error)
    val tooLong = stringResource(R.string.book_recall_long)
    fun reset() {
        session = null
        reply = null
        error = null
    }
    fun ask(text: String, card: Boolean = false) {
        if (busy) return
        val quote = question.range?.text.orEmpty()
        if (quote.codePointCount(0, quote.length) + text.codePointCount(0, text.length) > 8000) {
            error = tooLong
            return
        }
        val subject = if (local && question.range == null && text != recap) text.take(64) else question.name
        val reader = question.payload(full, subject, card)
        if (session != null && !local) reader.remove("start")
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
                    reply = message
                    session = id
                    input = ""
                } else error = failed
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = friendlyError(e) }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).testTag("reading-companion"),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        CompanionModel(vm, model, !busy) { model = it; full = false; reset() }
        val chapter = question.edition.chapters.getOrNull(question.spine)?.title.orEmpty()
        if (local) Text(stringResource(R.string.book_scope, chapter), style = MaterialTheme.typography.labelMedium)
        else TextButton({ if (full) { full = false; reset() } else confirm = true }, enabled = !busy) {
            Text(if (full) stringResource(R.string.book_full) else stringResource(R.string.book_scope, chapter))
            Icon(Icons.Default.ArrowDropDown, null)
        }
        question.range?.let {
            Text(it.text, maxLines = 3, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!local && question.name.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                for (label in listOf(R.string.book_who, R.string.book_relations, R.string.book_events)) {
                    val title = stringResource(label)
                    TextButton({ ask(title, true) }, enabled = !busy) { Text(title) }
                }
            }
        }
        if (!local || question.range == null) OutlinedTextField(
            input, { input = it }, Modifier.fillMaxWidth(), maxLines = 3,
            label = { Text(stringResource(if (local) R.string.book_lookup else R.string.ask_assistant)) },
            enabled = !busy,
        )
        Button({ ask(input.trim().ifEmpty { recap }) }, enabled = !busy, modifier = Modifier.testTag("reading-send")) {
            Text(if (input.isNotBlank()) stringResource(if (local) R.string.books_search else R.string.agent_ws_chat_send)
                else if (question.range != null && local) stringResource(R.string.book_sources) else recap)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        reply?.let { message ->
            val passages = message.objects("passages")
            val card = message.objectOrNull("card")
            fun go(p: JsonObject) = jump(p.number("spine_index").toInt(), p.number("block_index").toInt(), p.number("char_offset").toInt())
            if (card != null) {
                for ((key, label) in listOf("identity" to R.string.book_identity, "relationships" to R.string.book_relations, "events" to R.string.book_events)) {
                    val facts = card.objects(key)
                    if (facts.isNotEmpty()) Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
                    for (fact in facts) {
                        val index = fact.number("source").toInt()
                        TextButton({ go(passages[index - 1]) }) { Text(fact.text("text") + " [$index]") }
                    }
                }
            } else {
                Text(message.text("content"), Modifier.testTag("reading-answer"))
                passages.forEachIndexed { i, point ->
                    val title = question.edition.chapters.getOrNull(point.number("spine_index").toInt())?.title.orEmpty()
                    TextButton({ go(point) }) { Text("[${i + 1}] " + title) }
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, title = { Text(stringResource(R.string.book_full)) },
        text = { Text(stringResource(R.string.book_spoiler_warning)) },
        confirmButton = { TextButton({ confirm = false; full = true; reset() }) { Text(stringResource(R.string.book_full)) } },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
