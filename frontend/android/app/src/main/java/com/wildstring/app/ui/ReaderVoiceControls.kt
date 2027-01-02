@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wildstring.app.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.*
import kotlin.math.roundToInt
import kotlinx.coroutines.*

@Composable
internal fun ReaderEnginePicker(mode: ReaderEngine, onChange: (ReaderEngine) -> Unit, fillWidth: Boolean = false) {
    val supported by produceState<Boolean?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { readerNativeSupported() }
    }
    SegmentedControl(
        listOf(
            ReaderEngine.Auto to stringResource(R.string.narration_auto),
            ReaderEngine.Local to stringResource(R.string.narration_local),
            ReaderEngine.Worker to stringResource(R.string.narration_worker),
        ),
        mode, { "reader-engine-${it.id}" }, onChange, fillWidth = fillWidth,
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

internal fun firstVoiceLanguage(language: String?, blocks: List<BookBlock>?): String {
    return when (language?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')) {
        "en", "eng", "english", "英文", "英语" -> "en"
        "zh", "zho", "chi", "chinese", "中文", "汉语" -> "zh"
        else -> {
            // TXT and some EPUBs have no language tag. Examine only the beginning of the loaded chapter.
            val sample = blocks.orEmpty().asSequence().flatMap { it.text.asSequence() }.filter { it.isLetter() }.take(256).toList()
            if (sample.count { it.lowercaseChar() in 'a'..'z' } > sample.size / 2) "en" else "zh"
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderVoiceOptions(
    settings: BookVoiceSettings,
    narration: ReaderNarration,
    models: ReaderModelManager,
    language: String,
    compare: Boolean,
    onCompare: () -> Unit,
    animate: Boolean,
    openModels: () -> Unit,
    close: () -> Unit,
) {
    var voices by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(if (voices) R.string.narration_choose_voice else R.string.narration_settings)
    val colors = MaterialTheme.colorScheme
    val optionsScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val sheet = rememberBottomSheetState(
        initialValue = if (animate) SheetValue.Hidden else SheetValue.Expanded,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    fun dismiss() {
        if (animate) scope.launch { sheet.hide(); close() } else close()
    }
    ModalBottomSheet(
        onDismissRequest = close,
        modifier = Modifier.testTag("reader-voice-sheet").semantics { paneTitle = title },
        sheetState = sheet,
        shape = WildStringShapes.bottomSheet,
        containerColor = colors.background,
        scrimColor = colors.scrim.copy(alpha = if (LocalDarkAppearance.current) 0.58f else 0.36f),
        contentWindowInsets = { WindowInsets(0) },
        properties = systemBarSheetProperties(shouldDismissOnBackPress = !voices),
    ) {
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        DialogSystemBars()
        CatalogSheetEscape { if (voices) voices = false else dismiss() }
        BackHandler(voices) { voices = false }
        Column(Modifier.fillMaxWidth().fillMaxHeight(.86f).padding(horizontal = WildStringSpacing.section)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (voices) IconButton(tactile { voices = false }, Modifier.testTag("reader-voice-back")) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.back))
                }
                Text(title, Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                FilledIconButton(
                    onClick = tactile(::dismiss),
                    modifier = Modifier.testTag("reader-voice-close"),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = colors.surfaceContainerHigh, contentColor = colors.onSurfaceVariant,
                    ),
                ) { Icon(Icons.Default.Close, stringResource(R.string.books_close)) }
            }
            Spacer(Modifier.height(WildStringSpacing.related))
            if (!settings.loaded) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { WildSpinner(SpinnerSize.Lg28) }
            } else if (voices) {
                VoicePicker(language, settings.value.voice, bottomPadding = WildStringSpacing.section + navBottom) {
                    narration.update(settings.value.copy(voice = it))
                }
            } else {
                Column(
                    Modifier.verticalScroll(optionsScroll).padding(bottom = WildStringSpacing.section + navBottom),
                    verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group),
                ) {
                    val prefs = settings.value
                    if (settings.syncFailed) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.narration_unsynced), Modifier.weight(1f), color = colors.error)
                            TextButton(onClick = { settings.save(prefs) }) { Text(stringResource(R.string.books_retry)) }
                        }
                    }
                    ReaderSettingsCard(R.string.narration_reading) {
                        VoiceLink(
                            stringResource(R.string.narration_voice), stringResource(prefs.voice.label),
                            "reader-voice-picker", { voices = true },
                        )
                        HorizontalDivider()
                        VoiceSpeed(prefs.speed) { narration.update(prefs.copy(speed = it)) }
                    }
                    ReaderSettingsCard(R.string.narration_sleep) {
                        FlowRow(
                            Modifier.fillMaxWidth().selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                        ) {
                            for (minutes in listOf(null, 0, 15, 30, 60)) {
                                val label = when (minutes) {
                                    null -> stringResource(R.string.narration_off)
                                    0 -> stringResource(R.string.narration_end)
                                    else -> stringResource(R.string.narration_minutes, minutes)
                                }
                                FilterPill(
                                    label, narration.sleep?.minutes == minutes,
                                    tactile(TactileKind.Select) {
                                        narration.sleep = minutes?.let { ParagraphSleep(it, SystemClock.elapsedRealtime()) }
                                    },
                                    Modifier.testTag("reader-sleep-$minutes"),
                                    role = Role.RadioButton, emphasized = true,
                                )
                            }
                        }
                    }
                    ReaderSettingsCard(R.string.narration_target) {
                        SegmentedControl(
                            listOf("zh-CN" to stringResource(R.string.narration_zh), "en" to stringResource(R.string.narration_en)),
                            prefs.target ?: "zh-CN", { "reader-target-$it" },
                            { narration.update(prefs.copy(target = it)) }, fillWidth = true,
                        )
                        Row(
                            Modifier.fillMaxWidth().testTag("narration-compare")
                                .toggleable(compare, role = Role.Switch) { onCompare() }.heightIn(min = WildStringSizes.touchTarget),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(R.string.narration_compare), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Switch(checked = compare, onCheckedChange = null)
                        }
                    }
                    ReaderSettingsCard(R.string.narration_engine) {
                        ReaderEnginePicker(prefs.mode, { narration.update(prefs.copy(mode = it)) }, fillWidth = true)
                        val speech = models.installs.getValue(ReaderModelPack.Speech).observeModelState()
                        val status = if (speech.status == ReaderModelStatus.Ready) stringResource(R.string.narration_ready)
                            else speech.statusLabel()
                        VoiceLink(
                            stringResource(R.string.narration_speech_status, status), stringResource(R.string.narration_models),
                            "reader-manage-models", openModels, secondary = true,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceLink(label: String, action: String, tag: String, click: () -> Unit, secondary: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().testTag(tag).clickable(role = Role.Button, onClick = tactile(click))
            .heightIn(min = WildStringSizes.touchTarget),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f).padding(end = WildStringSpacing.related),
            color = if (secondary) colors.onSurfaceVariant else colors.onSurface,
            style = if (secondary) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium)
        Text(action, color = colors.primary, style = MaterialTheme.typography.labelLarge)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = colors.primary)
    }
}

@Composable
private fun VoiceSpeed(speed: Float, change: (Float) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val buttons = IconButtonDefaults.filledIconButtonColors(containerColor = colors.surface, contentColor = colors.onSurface)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.narration_speed), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.background(colors.surfaceContainerLow, WildStringShapes.pill), verticalAlignment = Alignment.CenterVertically) {
            FilledIconButton(
                onClick = tactile { change(((speed * 100).roundToInt() - 5).coerceAtLeast(50) / 100f) },
                enabled = speed > .5f, colors = buttons,
            ) { Icon(Icons.Default.Remove, stringResource(R.string.narration_slower)) }
            Box(Modifier.widthIn(min = WildStringSizes.formControl), contentAlignment = Alignment.Center) {
                Text("${speed}×", style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
            }
            FilledIconButton(
                onClick = tactile { change(((speed * 100).roundToInt() + 5).coerceAtMost(200) / 100f) },
                enabled = speed < 2f, colors = buttons,
            ) { Icon(Icons.Default.Add, stringResource(R.string.narration_faster)) }
        }
    }
}

@Composable
private fun VoicePicker(
    language: String,
    selected: ReaderVoice,
    bottomPadding: Dp = WildStringSpacing.section,
    choose: (ReaderVoice) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val groups = remember(language) { ReaderVoice.entries.groupBy { it.language }.entries.sortedBy { it.key != language } }
    Column(
        Modifier.fillMaxWidth().selectableGroup().verticalScroll(rememberScrollState()).padding(bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group),
    ) {
        for ((key, voices) in groups) {
            val groupLabel = if (key == "zh") R.string.narration_voices_zh else R.string.narration_voices_en
            Text(stringResource(groupLabel, voices.size), Modifier.testTag("reader-voices-$key").semantics { heading() },
                style = WildStringType.numeric(MaterialTheme.typography.titleSmall), color = colors.onSurfaceVariant)
            Column(Modifier.fillMaxWidth().clip(WildStringShapes.card).background(colors.surfaceContainer)) {
                for (voice in voices) {
                    val active = selected == voice
                    Row(
                        Modifier.fillMaxWidth().testTag("reader-voice-${voice.id}")
                            .background(if (active) colors.primaryContainer else Color.Transparent)
                            .selectable(active, role = Role.RadioButton, onClick = tactile(TactileKind.Select) { choose(voice) })
                            .heightIn(min = WildStringSizes.touchTarget)
                            .padding(horizontal = WildStringSpacing.group, vertical = WildStringSpacing.related),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(voice.label), style = MaterialTheme.typography.titleMedium,
                                color = if (active) colors.onPrimaryContainer else colors.onSurface)
                            Text(stringResource(voice.style), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        if (active) Icon(Icons.Default.Check, null, tint = colors.primary)
                    }
                }
            }
        }
    }
}

@Composable
internal fun Modifier.narrationParagraph(active: Boolean, start: () -> Unit): Modifier {
    val label = stringResource(R.string.narration_tap)
    val paragraph = semantics {
        if (active) selected = true
        customActions = listOf(CustomAccessibilityAction(label) { start(); true })
    }
    if (!active) return paragraph
    val accent = MaterialTheme.colorScheme.primary
    return paragraph.drawBehind {
        val bleed = 10.dp.toPx()
        val stripe = WildStringSizes.narrationStripe.toPx()
        drawRect(accent.copy(alpha = .11f), topLeft = Offset(-bleed, 0f), size = Size(size.width + bleed * 2f, size.height))
        // Keep the stripe in the margin with breathing room before wrapped text lines.
        drawRect(accent, topLeft = Offset(-bleed, 0f), size = Size(stripe, size.height))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NaturalVoiceBar(
    narration: ReaderNarration,
    prefs: ReadingPreferences,
    palette: Color,
    speechModelReady: Boolean,
    toggle: () -> Unit,
    options: () -> Unit,
    openModels: () -> Unit,
    close: () -> Unit,
    modifier: Modifier = Modifier,
    bottomInset: Dp = 0.dp,
) {
    val colors = MaterialTheme.colorScheme
    val active = narration.active
    val settings = stringResource(R.string.narration_settings)
    val error = narration.error?.takeUnless { it == R.string.narration_no_model && speechModelReady }
    val missing = error == R.string.narration_no_model
    val frame = Modifier.widthIn(max = 620.dp).fillMaxWidth().padding(horizontal = WildStringSpacing.related)
    val fade = remember(palette) { Brush.verticalGradient(listOf(palette.copy(alpha = 0f), palette)) }
    fun skip(previous: Boolean) {
        narration.following = true
        narration.skip(previous)
    }
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!narration.following) {
            Box(frame.padding(bottom = WildStringSpacing.related), contentAlignment = Alignment.BottomEnd) {
                Surface(
                    onClick = tactile { narration.following = true },
                    modifier = Modifier.testTag("narration-follow").heightIn(min = WildStringSizes.touchTarget),
                    shape = WildStringShapes.pill, color = colors.surface, contentColor = colors.primary,
                    border = BorderStroke(WildStringSizes.hairline, colors.primary.copy(alpha = .32f)),
                    shadowElevation = WildStringSpacing.optical,
                ) {
                    Box(Modifier.padding(horizontal = WildStringSpacing.section), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.narration_follow), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        Spacer(Modifier.fillMaxWidth().height(WildStringSpacing.page).background(fade))
        Column(
            Modifier.fillMaxWidth().background(palette).padding(bottom = bottomInset),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                modifier = frame.padding(bottom = WildStringSpacing.group).testTag("reader-narration"),
                color = colors.surface, shape = WildStringShapes.floatingPanel, shadowElevation = WildStringSpacing.inline,
                border = BorderStroke(WildStringSizes.hairline, colors.outlineVariant),
            ) {
                Column(Modifier.padding(start = WildStringSpacing.group, end = WildStringSpacing.inline)) {
                    if (error != null) {
                        FlowRow(
                            Modifier.fillMaxWidth().padding(top = WildStringSpacing.related, end = WildStringSpacing.related),
                            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(error),
                                Modifier.weight(1f).widthIn(min = 128.dp).testTag("narration-error"),
                                style = MaterialTheme.typography.bodyMedium, color = colors.error,
                            )
                            if (missing) Button(
                                onClick = tactile(openModels),
                                modifier = Modifier.testTag("narration-manage-models"),
                            ) { Text(stringResource(R.string.narration_models)) }
                        }
                    }
                    FlowRow(
                        Modifier.fillMaxWidth().padding(vertical = WildStringSpacing.inline),
                        horizontalArrangement = Arrangement.End,
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            Modifier.weight(1f).widthIn(min = 84.dp * LocalDensity.current.fontScale)
                                .testTag("narration-options")
                                .clickable(role = Role.Button, onClickLabel = settings, onClick = tactile(options))
                                .heightIn(min = WildStringSizes.touchTarget),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val titleStyle = WildStringType.numeric(MaterialTheme.typography.labelMedium)
                                Text(stringResource(prefs.voice.label), Modifier.weight(1f, fill = false),
                                    style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(" · ${prefs.speed.toString().removeSuffix(".0")}×", style = titleStyle)
                                Icon(Icons.Default.ArrowDropDown, null, Modifier.size(WildStringSpacing.section),
                                    tint = colors.onSurfaceVariant)
                            }
                            val timer = narration.sleep?.minutes
                            val state = stringResource(when {
                                narration.loading -> R.string.preparing
                                narration.playing -> R.string.narration_playing
                                else -> R.string.playback_paused
                            })
                            val paragraph = narration.current?.block?.index
                            val status = when {
                                timer == 0 -> "$state · " + stringResource(R.string.narration_end)
                                timer != null -> "$state · " + stringResource(R.string.narration_minutes, timer)
                                paragraph != null -> stringResource(R.string.narration_paragraph, state, paragraph + 1)
                                else -> state
                            }
                            Text(status, style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val target = Modifier.size(WildStringSizes.touchTarget)
                            if (!missing) {
                                val canSkip = narration.current != null
                                IconButton(
                                    onClick = tactile { skip(previous = true) }, enabled = canSkip,
                                    modifier = target.testTag("narration-previous"),
                                ) { Icon(Icons.Default.SkipPrevious, stringResource(R.string.narration_previous)) }
                                IconButton(
                                    onClick = tactile(toggle),
                                    modifier = target.testTag("narration-play").semantics { selected = active },
                                ) {
                                    Box(
                                        Modifier.fillMaxSize().padding(WildStringSpacing.inline)
                                            .background(colors.primary, WildStringShapes.pill),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            if (active) Icons.Default.Pause else Icons.Default.PlayArrow,
                                            stringResource(if (active) R.string.pause else R.string.play),
                                            if (active) Modifier else Modifier.offset(x = WildStringSizes.hairline),
                                            tint = colors.onPrimary,
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = tactile { skip(previous = false) }, enabled = canSkip,
                                    modifier = target.testTag("narration-next"),
                                ) { Icon(Icons.Default.SkipNext, stringResource(R.string.narration_next)) }
                            }
                            IconButton(onClick = tactile(options), modifier = target.testTag("narration-settings")) {
                                Icon(Icons.Default.Settings, settings, tint = colors.onSurfaceVariant)
                            }
                            IconButton(onClick = tactile(close), modifier = target.testTag("narration-close")) {
                                Icon(Icons.Default.Close, stringResource(R.string.narration_stop), tint = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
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
