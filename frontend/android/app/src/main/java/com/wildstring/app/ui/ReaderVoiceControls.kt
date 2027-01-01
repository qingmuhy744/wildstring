@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.wildstring.app.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.*
import kotlin.math.roundToInt
import kotlinx.coroutines.*

private val ReaderVoice.label: Int
    get() = when (this) {
        ReaderVoice.Warm -> R.string.narration_warm
        ReaderVoice.Calm -> R.string.narration_calm
        ReaderVoice.Deep -> R.string.narration_deep
        ReaderVoice.Bright -> R.string.narration_bright
        ReaderVoice.Gentle -> R.string.narration_gentle
        ReaderVoice.Lively -> R.string.narration_lively
        ReaderVoice.Clear -> R.string.narration_clear
        ReaderVoice.Soft -> R.string.narration_soft
    }

@Composable
internal fun ReaderEnginePicker(mode: ReaderEngine, onChange: (ReaderEngine) -> Unit) {
    val supported by produceState<Boolean?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { readerNativeSupported() }
    }
    SegmentedControl(
        listOf(
            ReaderEngine.Auto to stringResource(R.string.narration_auto),
            ReaderEngine.Local to stringResource(R.string.narration_local),
            ReaderEngine.Worker to stringResource(R.string.narration_worker),
        ),
        mode, { "reader-engine-${it.id}" }, onChange,
    )
    if (mode == ReaderEngine.Auto) {
        Text(stringResource(R.string.narration_auto_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (supported == false && mode != ReaderEngine.Worker) {
        Text(stringResource(R.string.narration_abi), style = MaterialTheme.typography.bodySmall,
            color = if (mode == ReaderEngine.Local) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ReaderVoiceOptions(
    settings: BookVoiceSettings,
    narration: ReaderNarration,
    openModels: () -> Unit,
) {
    if (!settings.loaded) {
        Box(Modifier.fillMaxWidth().padding(vertical = WildStringSpacing.section), contentAlignment = Alignment.Center) {
            WildSpinner(SpinnerSize.Lg28)
        }
        return
    }
    val prefs = settings.value
    var voices by remember { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        if (settings.syncFailed) {
            Text(stringResource(R.string.narration_unsynced), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { settings.save(prefs) }) { Text(stringResource(R.string.books_retry)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.reader_models_book_engine), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            SettingsButton(openModels, Modifier.testTag("reader-manage-models")) {
                Text(stringResource(R.string.narration_models))
            }
        }
        ReaderEnginePicker(prefs.mode) { narration.update(prefs.copy(mode = it)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.narration_voice), Modifier.weight(1f))
            Box {
                TextButton(onClick = { voices = true }) {
                    Text(stringResource(prefs.voice.label))
                    Icon(Icons.Default.ArrowDropDown, null)
                }
                DropdownMenu(voices, { voices = false }) {
                    ReaderVoice.entries.forEach { voice ->
                        WildMenuItem(
                            label = stringResource(voice.label),
                            selected = voice == prefs.voice,
                            onClick = {
                                voices = false
                                narration.update(prefs.copy(voice = voice))
                            },
                        )
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.narration_speed), Modifier.weight(1f))
            IconButton(
                onClick = { narration.update(prefs.copy(speed = ((prefs.speed * 100).roundToInt() - 5).coerceAtLeast(50) / 100f)) },
                enabled = prefs.speed > 0.5f,
            ) { Icon(Icons.Default.Remove, stringResource(R.string.narration_slower)) }
            Text("${prefs.speed}×", style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
            IconButton(
                onClick = { narration.update(prefs.copy(speed = ((prefs.speed * 100).roundToInt() + 5).coerceAtMost(200) / 100f)) },
                enabled = prefs.speed < 2f,
            ) { Icon(Icons.Default.Add, stringResource(R.string.narration_faster)) }
        }
        Text(stringResource(R.string.narration_target), style = MaterialTheme.typography.titleSmall)
        SegmentedControl(
            listOf("zh-CN" to stringResource(R.string.narration_zh), "en" to stringResource(R.string.narration_en)),
            prefs.target ?: "zh-CN",
            { "reader-target-$it" },
            { narration.update(prefs.copy(target = it)) },
        )
        Text(stringResource(R.string.narration_sleep), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            for (minutes in listOf(null, 0, 15, 30, 60)) {
                val label = when (minutes) {
                    null -> stringResource(R.string.narration_off)
                    0 -> stringResource(R.string.narration_end)
                    else -> stringResource(R.string.narration_minutes, minutes)
                }
                BookChoicePill(
                    label,
                    narration.sleep?.minutes == minutes,
                    { narration.sleep = minutes?.let { ParagraphSleep(it, SystemClock.elapsedRealtime()) } },
                    Modifier.testTag("reader-sleep-$minutes"),
                )
            }
        }
    }
}

@Composable
internal fun NaturalVoiceBar(
    narration: ReaderNarration,
    prefs: ReadingPreferences,
    compare: Boolean,
    palette: Color,
    ink: Color,
    onCompare: () -> Unit,
    toggle: () -> Unit,
    options: () -> Unit,
    openModels: () -> Unit,
    audiobook: (() -> Unit)?,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = narration.playing || narration.loading
    val colors = MaterialTheme.colorScheme
    val mutedInk = ink.copy(alpha = 0.72f)
    Column(
        modifier.widthIn(max = 620.dp).fillMaxWidth().background(palette)
            .testTag("reader-narration").padding(horizontal = WildStringSpacing.related),
    ) {
        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.35f))
        narration.error?.let { ParagraphProblem(it, options, openModels) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!narration.following) IconButton(onClick = { narration.following = true }) {
                Icon(Icons.Default.MyLocation, stringResource(R.string.narration_follow), tint = ink)
            }
            TextButton(
                onClick = options,
                modifier = Modifier.weight(1f).testTag("narration-options"),
                colors = ButtonDefaults.textButtonColors(contentColor = ink),
                contentPadding = PaddingValues(vertical = WildStringSpacing.related),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.narration_title), color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val timer = narration.sleep?.minutes
                    val status = when {
                        narration.loading -> stringResource(R.string.preparing)
                        timer == 0 -> stringResource(R.string.narration_end)
                        timer != null -> stringResource(R.string.narration_minutes, timer)
                        else -> stringResource(prefs.voice.label) + " · ${prefs.speed}×"
                    }
                    Text(
                        status,
                        style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                        color = mutedInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(Icons.Default.Tune, stringResource(R.string.narration_settings), tint = mutedInk)
            }
            IconButton(onClick = onCompare, modifier = Modifier.testTag("narration-compare").semantics { selected = compare }) {
                Icon(
                    Icons.Default.Translate,
                    stringResource(R.string.narration_compare),
                    tint = if (compare) colors.primary else ink,
                )
            }
            FilledIconButton(onClick = toggle, modifier = Modifier.testTag("narration-play")) {
                Icon(
                    if (active) Icons.Default.Pause else Icons.Default.PlayArrow,
                    stringResource(if (active) R.string.pause else R.string.play),
                )
            }
            if (audiobook != null) IconButton(onClick = audiobook) {
                Icon(Icons.Default.Headphones, stringResource(R.string.narration_human), tint = ink)
            }
            IconButton(onClick = close) {
                Icon(Icons.Default.Close, stringResource(R.string.books_close), tint = mutedInk)
            }
        }
    }
}

@Composable
private fun ParagraphProblem(message: Int, options: () -> Unit, openModels: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(message),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        if (message == R.string.narration_no_model) {
            SettingsButton(openModels) { Text(stringResource(R.string.narration_models)) }
        } else {
            IconButton(onClick = options) { Icon(Icons.Default.Tune, stringResource(R.string.narration_settings)) }
        }
    }
}

internal class ChapterTranslations(
    private val compute: ReaderCompute,
    private val spine: Int,
    private val settings: BookVoiceSettings,
    private val scope: CoroutineScope,
) {
    class Entry {
        var result by mutableStateOf<String?>(null)
        var failure by mutableStateOf<Int?>(null)
        var job: Job? = null
    }

    val expanded = mutableStateMapOf<Int, Entry>()
    fun toggle(block: BookBlock) {
        expanded.remove(block.index)?.let {
            it.job?.cancel()
            return
        }
        val entry = Entry()
        expanded[block.index] = entry
        entry.job = scope.launch {
            try {
                entry.result = compute.translation(spine, block, settings.value)
            } catch (e: Exception) {
                entry.failure = e.paragraphError()
            }
        }
    }

    fun clear() {
        expanded.values.forEach { it.job?.cancel() }
        expanded.clear()
    }
}

@Composable
internal fun InlineTranslation(
    block: BookBlock,
    translations: ChapterTranslations,
    options: () -> Unit,
    openModels: () -> Unit,
) {
    DisableSelection {
        val entry = translations.expanded[block.index]
        Column {
            TextButton(onClick = { translations.toggle(block) }, modifier = Modifier.testTag("translate-${block.index}")) {
                Icon(if (entry == null) Icons.Default.Translate else Icons.Default.KeyboardArrowUp, null)
                Spacer(Modifier.width(WildStringSpacing.related))
                Text(stringResource(if (entry == null) R.string.narration_translate else R.string.narration_collapse))
            }
            if (entry != null) Surface(
                Modifier.fillMaxWidth(),
                shape = WildStringShapes.row,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Box(Modifier.padding(WildStringSpacing.group)) {
                    val failure = entry.failure
                    if (failure != null) ParagraphProblem(failure, options, openModels)
                    else Text(
                        entry.result ?: stringResource(R.string.preparing),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.testTag("translation-${block.index}"),
                    )
                }
            }
        }
    }
}
