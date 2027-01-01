package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.BookNoteSettings
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.WildSlider
import com.wildstring.app.ui.designsystem.WildStringSizes
import kotlin.math.roundToInt

@Composable
internal fun PdfRange(
    name: Int, value: Int, range: IntRange, step: Int, display: String, default: Int? = null, change: (Int) -> Unit,
) {
    val label = stringResource(name)
    Row(Modifier.heightIn(min = if (default == null) 0.dp else 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        if (default != null && value != default) IconButton({ change(default) }) {
            Icon(Icons.Default.Restore, stringResource(R.string.pdf_restore) + " · " + label, Modifier.size(18.dp))
        }
        Text(display, style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
    }
    WildSlider(value.toFloat(), { change(it.roundToInt()) },
        modifier = Modifier.semantics { contentDescription = label },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = (range.last - range.first) / step - 1)
}

private enum class ReaderTab(val label: Int) {
    Turn(R.string.pdf_turn_page), Zoom(R.string.pdf_zoom), Pen(R.string.pdf_pen_tab), Cache(R.string.pdf_cache_tab)
}

@Composable
private fun PreferenceSwitch(name: Int, value: Boolean, hint: Int? = null, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value, enabled = enabled, role = Role.Switch, onValueChange = change)
        .heightIn(min = WildStringSizes.formControl).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(name), style = MaterialTheme.typography.bodyLarge)
            if (hint != null) Text(stringResource(hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(value, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun BookNotePreferences(
    repository: Repository,
    owner: RequestOwner,
    showSync: Boolean,
    onSaved: () -> Unit = {},
): Unit = key(owner) {
    var settings by remember { mutableStateOf<BookNoteSettings?>(null) }
    var failure by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    val feedback = LocalTactileFeedback.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(attempt) {
        failure = null
        try {
            settings = repository.api().bookNoteSettings(owner)
        } catch (cause: Exception) {
            failure = cause.readerMessage(R.string.book_search_settings_load_failed)
        }
    }
    val current = settings
    if (current != null) {
        fun save(next: BookNoteSettings, enabled: Boolean) {
            if (saving) return
            saving = true
            failure = null
            scope.launch {
                try {
                    settings = repository.api().updateBookNoteSettings(next, owner)
                    feedback(if (enabled) TactileKind.ToggleOn else TactileKind.ToggleOff)
                    onSaved()
                } catch (cause: Exception) {
                    failure = cause.readerMessage(R.string.book_search_settings_save_failed)
                    if (failure == R.string.books_read_denied) settings = null
                } finally {
                    saving = false
                }
            }
        }
        if (showSync) {
            PreferenceSwitch(R.string.ink_sync_notes, current.syncRecognizedNotes, R.string.ink_sync_notes_detail, !saving) {
                save(current.copy(syncRecognizedNotes = it), it)
            }
        }
        PreferenceSwitch(
            if (showSync) R.string.ink_worker_notes else R.string.book_search_worker_consent,
            current.allowWorkerNoteProcessing,
            if (showSync) R.string.ink_worker_notes_detail else null,
            enabled = !saving,
        ) { save(current.copy(allowWorkerNoteProcessing = it), it) }
    } else if (failure == null) {
        Box(Modifier.fillMaxWidth().heightIn(min = WildStringSizes.formControl), contentAlignment = Alignment.Center) {
            WildProgressBar()
        }
    }
    failure?.let { message ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(message), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (message == R.string.book_search_settings_load_failed) {
                TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.books_retry)) }
            }
        }
    }
}

@Composable
private fun PageTurns(pens: PdfPens) {
    val tapZonePreviewHeight = 60.dp
    val prefs = pens.gestures
    val colors = MaterialTheme.colorScheme
    val modes = listOf(PageTurn.Tap to R.string.pdf_tap, PageTurn.Swipe to R.string.pdf_swipe,
        PageTurn.Both to R.string.pdf_both)
    Text(stringResource(R.string.pdf_turn_method), style = MaterialTheme.typography.titleSmall)
    Row(Modifier.padding(top = 8.dp).fillMaxWidth().selectableGroup()
        .background(colors.surfaceContainerHighest, MaterialTheme.shapes.medium).padding(4.dp)) {
        for ((mode, label) in modes) {
            val active = prefs.turn == mode
            Box(Modifier.weight(if (mode == PageTurn.Both) 1.3f else 1f).clip(MaterialTheme.shapes.small)
                .then(if (active) Modifier.background(colors.inverseSurface) else Modifier)
                .testTag("pdf-turn-$mode")
                .selectable(active, role = Role.RadioButton) { pens.update(prefs.copy(turn = mode)) }
                .heightIn(min = 48.dp).padding(4.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(label), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge,
                    color = if (active) colors.inverseOnSurface else colors.onSurfaceVariant)
            }
        }
    }
    if (prefs.turn != PageTurn.Swipe) {
        val edge = prefs.edgePercent / 100f
        Row(Modifier.padding(top = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.pdf_centre_tap), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.pdf_edge) + " " + prefs.edgePercent + "%",
                style = WildStringType.numeric(MaterialTheme.typography.bodyMedium), color = colors.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).height(tapZonePreviewHeight)) {
            for (side in -1..1) {
                val label = stringResource(when (side) {
                    -1 -> R.string.pdf_tap_previous
                    1 -> R.string.pdf_tap_next
                    else -> R.string.pdf_center
                })
                BoxWithConstraints(Modifier.weight(if (side == 0) 1f - 2f * edge else edge)
                    .background(if (side == 0) colors.surfaceContainerHighest else colors.primaryContainer)
                    .fillMaxHeight().padding(horizontal = 2.dp),
                    contentAlignment = Alignment.Center) {
                    if (side != 0 && maxWidth < 56.dp) {
                        Icon(if (side < 0) Icons.AutoMirrored.Filled.ArrowBack else Icons.AutoMirrored.Filled.ArrowForward,
                            label, Modifier.size(18.dp), tint = colors.onPrimaryContainer)
                    } else Text(label, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium,
                        color = if (side == 0) colors.onSurfaceVariant else colors.onPrimaryContainer)
                }
            }
        }
        val area = stringResource(R.string.pdf_edge)
        WildSlider(prefs.edgePercent.toFloat(), { pens.update(prefs.copy(edgePercent = it.roundToInt())) },
            modifier = Modifier.testTag("pdf-tap-range").semantics { contentDescription = area },
            valueRange = 10f..36f, steps = 12)
        PreferenceSwitch(R.string.pdf_screens, prefs.screens,
            if (prefs.screens) R.string.pdf_screens_hint else R.string.pdf_screens_off) {
            pens.update(prefs.copy(screens = it))
        }
    }
    if (prefs.turn != PageTurn.Tap) {
        HorizontalDivider(Modifier.padding(vertical = 14.dp))
        Text(stringResource(R.string.pdf_swipe_distance), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(if (prefs.turn == PageTurn.Swipe) R.string.pdf_tap_hint else R.string.pdf_swipe_hint),
            Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        val distance = stringResource(R.string.pdf_swipe_distance)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.pdf_short_swipe), style = MaterialTheme.typography.labelMedium)
            WildSlider(prefs.swipeDp.toFloat(), { pens.update(prefs.copy(swipeDp = it.roundToInt())) },
                Modifier.weight(1f).testTag("pdf-swipe-range").semantics { contentDescription = distance },
                valueRange = 24f..120f, steps = 11)
            Text(stringResource(R.string.pdf_long_swipe), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
internal fun PdfGestureSettings(
    vm: MusicViewModel? = null,
    pens: PdfPens,
    openModels: ((String) -> Unit)? = null,
    clear: suspend () -> Unit,
    close: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var cleared by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val prefs = pens.gestures
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val tabs = ReaderTab.entries.filter { pad || it != ReaderTab.Pen }
    var tab by remember(pad) { mutableStateOf(ReaderTab.Turn) }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 600.dp).fillMaxHeight().wrapContentHeight(Alignment.Top),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.pdf_gestures), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(close) { Text(stringResource(R.string.close)) }
                }
                PrimaryTabRow(tabs.indexOf(tab), containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    tabs.forEach { item ->
                        Tab(tab == item, { tab = item }, modifier = Modifier.testTag("pdf-settings-$item"),
                            selectedContentColor = MaterialTheme.colorScheme.primary,
                            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            text = { Text(stringResource(item.label)) })
                    }
                }
                key(tab) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp)) {
                        when (tab) {
                            ReaderTab.Turn -> PageTurns(pens)
                            ReaderTab.Zoom -> {
                                PreferenceSwitch(R.string.pdf_double_tap, prefs.doubleTap, R.string.pdf_zoom_hint) {
                                    pens.update(prefs.copy(doubleTap = it))
                                }
                                HorizontalDivider(Modifier.padding(vertical = 16.dp))
                                val zoom = if (prefs.zoomPercent == 0) stringResource(R.string.pdf_off) else "±${prefs.zoomPercent}%"
                                PdfRange(R.string.pdf_snap_zoom, prefs.zoomPercent, 0..12, 1, zoom) {
                                    pens.update(prefs.copy(zoomPercent = it))
                                }
                                Text(stringResource(R.string.pdf_snap_hint), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            ReaderTab.Pen -> {
                                PreferenceSwitch(R.string.ink_scratch, prefs.scratch, R.string.ink_scratch_detail) {
                                    pens.update(prefs.copy(scratch = it))
                                }
                                PreferenceSwitch(R.string.ink_auto_recognize, prefs.autoRecognize, R.string.ink_auto_recognize_detail) {
                                    pens.update(prefs.copy(autoRecognize = it))
                                }
                                if (vm != null) {
                                    BookNotePreferences(vm.repository, RequestOwner(vm.repository.session.cacheScope()), showSync = true)
                                }
                                if (openModels != null) {
                                    TextButton({ close(); openModels("zh-Hans") }) {
                                        Text(stringResource(R.string.ink_model_group))
                                    }
                                }
                                PreferenceSwitch(R.string.pen_hover, prefs.hover) { pens.update(prefs.copy(hover = it)) }
                                PreferenceSwitch(R.string.pen_side, prefs.sideErase) { pens.update(prefs.copy(sideErase = it)) }
                                if (android.os.Build.VERSION.SDK_INT >= 34) {
                                    PreferenceSwitch(R.string.pen_predict, prefs.prediction, R.string.pdf_predict_hint) {
                                        pens.update(prefs.copy(prediction = it))
                                    }
                                }
                                HorizontalDivider(Modifier.padding(vertical = 16.dp))
                                Text(stringResource(R.string.pdf_hand_signals), style = MaterialTheme.typography.titleSmall)
                                val observed = pens.observed.map { stringResource(it) }
                                Text(if (observed.isEmpty()) stringResource(R.string.pen_unseen)
                                    else stringResource(R.string.pen_seen, observed.joinToString(" · ")),
                                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            ReaderTab.Cache -> {
                                Text(stringResource(R.string.pdf_cache), style = MaterialTheme.typography.titleSmall)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for ((key, label) in listOf("auto" to R.string.pdf_auto, "wifi" to R.string.pdf_wifi,
                                        "off" to R.string.pdf_no_cache)) {
                                        FilterPill(stringResource(label), pens.cacheMode == key, {
                                            pens.cache(mode = key)
                                            cleared = false
                                        })
                                    }
                                }
                                if (pens.cacheMode != "off") PdfRange(R.string.pdf_limit, pens.cacheMb, 64..1024, 64, "${pens.cacheMb} MiB") {
                                    pens.cache(mb = it)
                                }
                                TextButton({ scope.launch { clear(); cleared = true } }) {
                                    Text(stringResource(if (cleared) R.string.pdf_cleaned else R.string.pdf_clean))
                                }
                            }
                        }
                    }
                }
                if (tab != ReaderTab.Cache) {
                    HorizontalDivider()
                    TextButton({ confirm = true }, Modifier.padding(horizontal = 10.dp, vertical = 4.dp).testTag("pdf-reset-reader")) {
                        Text(stringResource(R.string.pdf_read_reset))
                    }
                }
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.pdf_reset_question)) },
        text = { Text(stringResource(R.string.pdf_reset_scope)) },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { TextButton({ pens.resetReader(); close() }) { Text(stringResource(R.string.pdf_read_reset)) } })
}
