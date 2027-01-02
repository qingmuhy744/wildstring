package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.ui.designsystem.WildProgressBar
import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.StickyNote2
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.wildstring.app.R
import com.wildstring.app.data.*
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.ReaderColors
import com.wildstring.app.ui.designsystem.WildSlider
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.PdfColors.penColors

private const val STICKY_TEXT_LIMIT = 8_000

private data class StickyDraft(
    @SerializedName("pin") val pin: PdfPin,
    @SerializedName("note") val note: PdfSticky,
    @SerializedName("keywords") val keywords: String,
)

internal class PdfStickies(val root: String, val api: Api, val owner: RequestOwner, val local: SharedPreferences) {
    val gson = Gson()
    var docked by mutableStateOf(false)
    var startWithInk = false
        private set
    var pins by mutableStateOf(emptyList<PdfPin>())
    var placing by mutableStateOf(false)
    private var editing by mutableStateOf<PdfPin?>(null)
    var editor: PdfPin?
        get() = editing
        set(value) {
            editing = value
            startWithInk = false
            docked = false
        }
    var refresh by mutableIntStateOf(0)
    var failure by mutableStateOf<String?>(null)

    fun place(page: Int, x: Float, y: Float, stylus: Boolean) {
        placing = false
        editor = PdfPin(UUID.randomUUID().toString(), page, x, y)
        startWithInk = stylus
    }
}

@Composable
internal fun PdfStickies.SyncAndEdit(canSplit: Boolean, pens: PdfPens, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(this, refresh) {
        val job = scope.launch {
            failure = null
            try {
                val saved = api.pdfPins("$root/stickies", owner)
                pins = withContext(Dispatchers.IO) {
                    val drafts = local.all.filterKeys { it.startsWith("draft:") }.values.map {
                        gson.fromJson(it as String, StickyDraft::class.java)
                    }.associateBy { it.pin.id }
                    val synced = saved.map { p ->
                        val draft = drafts[p.id]?.takeIf { it.note.version == p.version }
                        val label = draft?.let { it.note.text.ifEmpty { it.keywords } }
                            ?: p.text.ifEmpty { local.getString("index:${p.id}:${p.version}", null).orEmpty() }
                        p.copy(text = label)
                    }
                    synced + drafts.values.filter { it.pin.version == 0 && saved.none { p -> p.id == it.pin.id } }
                        .map { it.pin.copy(text = it.note.text.ifEmpty { it.keywords }) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                pins = emptyList()
                failure = friendlyError(e)
            }
        }
        onPauseOrDispose { job.cancel() }
    }
    editor?.let { pin ->
        key(pin.id) { StickyEditor(pin, canSplit, pens, modifier) }
    }
}

@Composable
internal fun StickyMarker(pin: PdfPin, paper: () -> Rect, open: () -> Unit) {
    IconButton(open, Modifier.offset {
        val frame = paper()
        val radius = 24.dp.roundToPx()
        IntOffset((frame.left + frame.width * pin.x).roundToInt() - radius,
            (frame.top + frame.height * pin.y).roundToInt() - radius)
    }.size(48.dp).testTag("pdf-sticky-marker")) {
        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primary) {
            Icon(Icons.AutoMirrored.Filled.StickyNote2, pin.text.ifEmpty { stringResource(R.string.pdf_sticky_handwritten) },
                Modifier.padding(3.dp).size(18.dp))
        }
    }
}

@Composable
private fun PdfStickies.StickyEditor(pin: PdfPin, canSplit: Boolean, pens: PdfPens, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val path = "$root/${pin.page}/stickies/${pin.id}"
    var original by remember { mutableStateOf<PdfSticky?>(null) }
    var input by remember { mutableStateOf(TextFieldValue()) }
    var strokes by remember { mutableStateOf(emptyList<PdfStroke>()) }
    var handwriting by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    val draftKey = "draft:${pin.id}"
    val undo = remember { mutableStateListOf<List<PdfStroke>>() }
    val redo = remember { mutableStateListOf<List<PdfStroke>>() }
    val viewport = remember { StickyViewport() }
    var expanded by remember { mutableStateOf(false) }
    var pen by remember { mutableStateOf(pens.current) }
    var eraser by remember { mutableStateOf(false) }
    var recognizing by remember { mutableStateOf(false) }
    var transcript by remember { mutableStateOf("") }
    val split = docked && canSplit
    val fullScreen = expanded || (docked && !canSplit)
    val conflict = stringResource(R.string.pdf_sticky_conflict)
    val full = stringResource(R.string.pdf_sticky_full)
    LaunchedEffect(retry) {
        error = null
        try {
            val value = if (pin.version == 0) PdfSticky(pin.x, pin.y, "", emptyList(), 0)
                else api.pdfSticky(path, owner)
            val restored = withContext(Dispatchers.IO) {
                local.getString(draftKey, null)?.let { gson.fromJson(it, StickyDraft::class.java) }
                    ?.takeIf { it.note.version == value.version }
            }
            original = value
            val text = restored?.note?.text ?: value.text
            input = TextFieldValue(text, TextRange(text.length))
            strokes = restored?.note?.strokes ?: value.strokes
            handwriting = startWithInk || strokes.isNotEmpty() || value.strokes.isNotEmpty()
            transcript = restored?.keywords ?: local.getString("index:${pin.id}:${value.version}", null).orEmpty()
            if (handwriting) {
                undo.addAll(strokes.indices.map { strokes.subList(0, it) })
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = friendlyError(e) }
    }
    val initial = original
    val text = input.text
    val content = text.trim()
    val tooLong = content.codePointCount(0, content.length) > STICKY_TEXT_LIMIT
    val dirty = initial != null && (initial.text != text || initial.strokes != strokes)
    val hasContent = content.isNotEmpty() || strokes.isNotEmpty()
    // IMEs can leave the last visible word under autocorrection until focus moves.
    val canSave = dirty && !saving && hasContent && !tooLong
    suspend fun checkpoint(value: PdfSticky) {
        val draft = StickyDraft(pin, value, transcript)
        val encoded = withContext(Dispatchers.Default) { gson.toJson(draft) }
        local.edit { putString(draftKey, encoded) }
    }
    LaunchedEffect(initial, text, strokes, transcript) {
        if (initial == null) return@LaunchedEffect
        if (dirty) {
            delay(350)
            checkpoint(initial.copy(text = text, strokes = strokes))
        } else local.edit { remove(draftKey) }
    }
    fun replace(next: List<PdfStroke>) {
        strokes = next
        transcript = if (next == initial?.strokes) local.getString("index:${pin.id}:${initial.version}", null).orEmpty() else ""
        error = null
    }
    fun shift(from: MutableList<List<PdfStroke>>, to: MutableList<List<PdfStroke>>) {
        if (saving || from.isEmpty()) return
        to.add(strokes)
        replace(from.removeAt(from.lastIndex))
    }
    fun close() {
        if (saving) return
        if (dirty) discard = true else editor = null
    }
    fun back() {
        if (fullScreen) {
            expanded = false
            if (!canSplit) docked = false
        } else close()
    }
    fun commit(delete: Boolean) {
        if (initial == null || saving) return
        saving = true
        error = null
        scope.launch {
            try {
                local.edit {
                    remove(draftKey)
                    remove("index:${pin.id}:${initial.version}")
                    if (delete) api.deletePdfSticky(path, initial.version, owner)
                    else {
                        val result = api.savePdfSticky(path, initial.copy(text = content, strokes = strokes), owner)
                        if (transcript.isNotBlank()) putString("index:${pin.id}:${result.get("version").asInt}", transcript)
                    }
                }
                refresh++
                editor = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = if (e is HttpException && e.code() == 409) conflict else friendlyError(e)
                refresh++
            } finally { saving = false }
        }
    }

    val edit: @Composable () -> Unit = {
        val view = LocalView.current
        val action by rememberUpdatedState<(KeyEvent) -> Boolean> { key ->
            val pressed = key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0
            when {
                key.keyCode == KeyEvent.KEYCODE_ESCAPE && key.hasNoModifiers() -> if (pressed && input.composition == null) back()
                key.isCtrlPressed && key.keyCode == KeyEvent.KEYCODE_S -> if (pressed && canSave) commit(false)
                handwriting && key.isCtrlPressed && key.keyCode == KeyEvent.KEYCODE_Z -> if (pressed) {
                    if (key.isShiftPressed) shift(redo, undo) else shift(undo, redo)
                }
                else -> return@rememberUpdatedState false
            }
            true
        }
        DisposableEffect(view) {
            val listener = ViewCompat.OnUnhandledKeyEventListenerCompat { _, k -> action(k) }
            ViewCompat.addOnUnhandledKeyEventListener(view, listener)
            onDispose { ViewCompat.removeOnUnhandledKeyEventListener(view, listener) }
        }
        val small = !fullScreen && !split
        val tools: @Composable () -> Unit = {
            StickyTools(pen, eraser, pens, !saving, { pen = it; eraser = false }, { eraser = !eraser },
                undo.isNotEmpty(), redo.isNotEmpty(), { shift(undo, redo) }, { shift(redo, undo) },
                viewport, strokes.isNotEmpty(), transcript.isNotBlank(), { recognizing = true })
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = if (small) 12.dp else 8.dp, vertical = 8.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val inline = handwriting && maxWidth >= 760.dp
                val showPage = maxWidth >= 420.dp
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(::close, enabled = !saving, modifier = Modifier.testTag("sticky-close")) {
                            Icon(Icons.Default.Close, stringResource(R.string.close))
                        }
                        Box(Modifier.weight(1f)) {
                            if (small && initial != null && pin.version == 0 && strokes.isEmpty() && text.isEmpty()) {
                                StickyMode(handwriting, enabled = !saving) { handwriting = it }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text(stringResource(R.string.pdf_sticky), style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (showPage) {
                                        Text(stringResource(R.string.pdf_page_number_label, pin.page + 1),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
                                    }
                                }
                            }
                        }
                        if (inline) {
                            tools()
                            Spacer(Modifier.weight(1f))
                        }
                        if (handwriting) {
                            if (canSplit) IconToggleButton(split && !fullScreen, {
                                docked = !split || fullScreen
                                expanded = false
                            }, Modifier.testTag("sticky-split")) {
                                Icon(Icons.Default.VerticalSplit, stringResource(if (split && !fullScreen) R.string.sticky_window else R.string.sticky_split))
                            }
                            IconButton({ if (fullScreen) back() else expanded = true }, Modifier.testTag("sticky-fullscreen")) {
                                Icon(if (fullScreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                                    stringResource(if (fullScreen) R.string.pdf_exit_fullscreen else R.string.sticky_expand))
                            }
                        }
                        if (pin.version > 0) Box {
                            var menu by remember { mutableStateOf(false) }
                            IconButton({ menu = true }, Modifier.testTag("sticky-more"), enabled = !saving) {
                                Icon(Icons.Default.MoreVert, stringResource(R.string.more_options))
                            }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) },
                                    leadingIcon = { Icon(Icons.Default.DeleteOutline, null) },
                                    onClick = { menu = false; confirmDelete = true })
                            }
                        }
                        Button({ commit(false) }, enabled = canSave, shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 16.dp), modifier = Modifier.testTag("sticky-save")) {
                            if (saving) WildSpinner(SpinnerSize.Md20)
                            else Text(stringResource(R.string.save), maxLines = 1)
                        }
                    }
                    if (handwriting && !inline) {
                        // A separate row keeps pen controls within reach on narrow screens.
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { tools() }
                    }
                }
            }
            Spacer(Modifier.height(WildStringSpacing.related))
            if (initial == null) {
                if (error == null) WildProgressBar()
                else TextButton({ retry++ }) { Text(stringResource(R.string.books_retry)) }
            } else {
                if (handwriting) {
                    val edgeColor = MaterialTheme.colorScheme.outlineVariant.toArgb()
                    AndroidView(
                        factory = { context -> StickyInkView(context, viewport) { next ->
                            if (next.size > 512 || next.sumOf { InkCodec.pointCount(it) } > 64000) {
                                error = full
                                false
                            } else {
                                if (undo.size >= 512) undo.removeAt(0)
                                undo.add(strokes)
                                redo.clear()
                                replace(next)
                                true
                            }
                        } },
                        modifier = Modifier.weight(1f, fill = !small).fillMaxWidth()
                            .then(if (small) Modifier.aspectRatio(2f) else Modifier)
                            .clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHighest)
                            .testTag("sticky-pad"),
                        update = { it.show(strokes, pen, eraser, edgeColor); it.isEnabled = !saving },
                    )
                } else {
                    TextField(input, { input = it },
                        Modifier.fillMaxWidth().weight(1f, false).testTag("sticky-text"),
                        minLines = 4, maxLines = 7, enabled = !saving, shape = MaterialTheme.shapes.small,
                        isError = tooLong,
                        supportingText = if (tooLong) { { DraftLengthError(STICKY_TEXT_LIMIT) } } else null,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            unfocusedIndicatorColor = Color.Transparent,
                        ),
                        placeholder = { Text(stringResource(R.string.pdf_sticky_hint)) })
                }
            }
            error?.let { Text(it, Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error) }
            if (small) Spacer(Modifier.height(WildStringSpacing.inline))
        }
    }
    if (split && !fullScreen) {
        BackHandler { close() }
        VerticalDivider()
        Surface(modifier.testTag("sticky-pane"), content = edit)
    } else {
        Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            DialogSystemBars(edgeToEdge = true)
            // Keep the same Ink view attached while the dialog changes size.
            val window = if (fullScreen) Modifier.fillMaxSize().testTag("sticky-expanded")
                else Modifier.safeDrawingPadding().imePadding().padding(12.dp)
                    .widthIn(max = if (handwriting) 680.dp else 520.dp).fillMaxWidth().testTag("sticky-window")
            Surface(window, shape = if (fullScreen) RectangleShape else MaterialTheme.shapes.extraLarge) {
                Box(if (fullScreen) Modifier.safeDrawingPadding() else Modifier) { edit() }
            }
        }
    }
    if (recognizing) StickyRecognition(strokes, transcript, { recognizing = false }) { result ->
        transcript = result
        if (!dirty) {
            local.edit { putString("index:${pin.id}:${initial?.version}", result) }
            refresh++
        }
    }
    if (confirmDelete || discard) {
        val cancel = { confirmDelete = false; discard = false }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(if (discard) R.string.books_discard_edits else R.string.pdf_sticky_delete)) },
            dismissButton = {
                TextButton(cancel) { Text(stringResource(R.string.cancel)) }
                if (discard && hasContent && initial != null) TextButton({
                    scope.launch {
                        saving = true
                        checkpoint(initial.copy(text = text, strokes = strokes))
                        refresh++
                        editor = null
                    }
                }) { Text(stringResource(R.string.sticky_keep)) }
            },
            confirmButton = {
                TextButton({
                    if (discard) {
                        local.edit { remove(draftKey) }
                        refresh++
                        editor = null
                    } else { confirmDelete = false; commit(true) }
                }) { Text(stringResource(if (discard) R.string.books_discard else R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}

@Composable
private fun StickyMode(handwriting: Boolean, enabled: Boolean, choose: (Boolean) -> Unit) {
    Row(Modifier.selectableGroup().horizontalScroll(rememberScrollState())) {
        for (ink in listOf(false, true)) {
            val selected = ink == handwriting
            val colors = MaterialTheme.colorScheme
            Box(Modifier.heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
                .selectable(selected, enabled, Role.Tab) { choose(ink) }
                .testTag(if (ink) "sticky-ink" else "sticky-type"), contentAlignment = Alignment.Center) {
                Text(stringResource(if (ink) R.string.pdf_sticky_ink else R.string.pdf_sticky_text),
                    Modifier.background(if (selected) colors.primaryContainer else Color.Transparent, MaterialTheme.shapes.small)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}

@Composable
private fun StickyTools(
    pen: PdfBrush, erasing: Boolean, pens: PdfPens, enabled: Boolean,
    choose: (PdfBrush) -> Unit, erase: () -> Unit, canUndo: Boolean, canRedo: Boolean,
    undo: () -> Unit, redo: () -> Unit, viewport: StickyViewport, hasInk: Boolean, indexed: Boolean, recognize: () -> Unit,
) {
    var options by remember { mutableStateOf(false) }
    val toggleColors = IconButtonDefaults.filledTonalIconToggleButtonColors(
        containerColor = Color.Transparent,
        checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
        checkedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    )
    Row(Modifier.horizontalScroll(rememberScrollState()).testTag("sticky-tools"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Box {
            IconToggleButton(!erasing, { if (erasing) choose(pen) else options = true },
                Modifier.testTag("sticky-pen"), enabled = enabled,
                colors = toggleColors) {
                PenIcon(pen, stringResource(R.string.pdf_settings))
            }
            DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                Row(Modifier.padding(horizontal = 8.dp)) {
                    pens.brushes.filter { it.pinned }.take(5).forEach { brush ->
                        IconButton({ choose(brush) }) { PenIcon(brush, brush.name ?: stringResource(brush.nib.label)) }
                    }
                }
                Row(Modifier.padding(horizontal = 8.dp)) {
                    val labels = stringArrayResource(R.array.pdf_colors)
                    penColors.take(5).forEachIndexed { i, color ->
                        val label = labels[i]
                        Box(Modifier.size(48.dp).clip(CircleShape)
                            .selectable(pen.color == color, role = Role.RadioButton) { choose(pen.copy(color = color)) }
                            .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                            Box(Modifier.size(28.dp).background(ReaderColors.opaqueRgb(color), CircleShape))
                            if (pen.color == color) Icon(Icons.Default.Check, null, Modifier.size(18.dp), tint = Color.White)
                        }
                    }
                }
                Text(stringResource(R.string.pdf_ink_width), Modifier.padding(start = 16.dp, top = 4.dp),
                    style = MaterialTheme.typography.labelLarge)
                WildSlider(pen.width, { choose(pen.copy(width = it)) }, Modifier.width(256.dp).padding(horizontal = 16.dp),
                    valueRange = .5f..if (pen.nib == Nib.Marker) 40f else 10f)
            }
        }
        IconToggleButton(erasing, { erase() }, Modifier.testTag("sticky-eraser"), enabled = enabled,
            colors = toggleColors) {
            EraserIcon(stringResource(R.string.pdf_eraser))
        }
        VerticalDivider(Modifier.height(WildStringSizes.toolDivider).padding(horizontal = WildStringSpacing.inline))
        IconButton(undo, Modifier.testTag("sticky-undo"), enabled = enabled && canUndo) {
            Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.pdf_undo))
        }
        IconButton(redo, Modifier.testTag("sticky-redo"), enabled = enabled && canRedo) {
            Icon(Icons.AutoMirrored.Filled.Redo, stringResource(R.string.pdf_redo))
        }
        IconButton(recognize, Modifier.testTag("sticky-recognize"), enabled = enabled && hasInk) {
            Icon(if (indexed) Icons.Default.TextSnippet else Icons.Default.TextFields,
                stringResource(if (indexed) R.string.sticky_index else R.string.ink_recognize))
        }
        TextButton({ if (viewport.zoom == 1f) viewport.zoom = 2f else viewport.reset() },
            Modifier.testTag("sticky-fit"), contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text("${(viewport.zoom * 100).roundToInt()}%", style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
        }
    }
}

@Composable
private fun StickyRecognition(strokes: List<PdfStroke>, existing: String, close: () -> Unit, apply: (String) -> Unit) {
    var language by remember { mutableStateOf("zh-Hans") }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf(existing) }
    var error by remember { mutableStateOf<String?>(null) }
    val missing = stringResource(R.string.sticky_model)
    val empty = stringResource(R.string.ink_no_text)
    val failed = stringResource(R.string.ink_recognition_error)
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        error = null
        try {
            result = InkRecognition(language).use { it.recognize(strokes, .5f).first }
            if (result.isBlank()) error = empty
        } catch (e: CancellationException) { throw e }
        catch (_: InkRecognition.ModelUnavailable) { error = missing }
        catch (_: Exception) { error = failed }
        finally { running = false }
    }
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.sticky_index)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((code, label) in listOf("zh-Hans" to R.string.ink_language_cn, "en-US" to R.string.ink_language_en)) {
                        FilterPill(stringResource(label), language == code, {
                            language = code
                            error = null
                        }, enabled = !running)
                    }
                }
                if (running) WildProgressBar()
                else {
                    OutlinedTextField(result, { result = it }, minLines = 2, maxLines = 5,
                        label = { Text(stringResource(R.string.sticky_keywords)) })
                    TextButton({ running = true }) { Text(stringResource(R.string.ink_recognize)) }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton({ apply(result.trim()); close() }, enabled = !running && result.isNotBlank()) {
                Text(stringResource(R.string.save))
            }
        })
}
