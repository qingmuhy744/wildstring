package com.wildstring.app.ui

import androidx.compose.foundation.background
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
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
        Text(display, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
    }
    Slider(value.toFloat(), { change(it.roundToInt()) },
        modifier = Modifier.semantics { contentDescription = label },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = (range.last - range.first) / step - 1)
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun PdfGestureSettings(pens: PdfPens, clear: suspend () -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var cleared by remember { mutableStateOf(false) }
    val prefs = pens.gestures
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.pdf_gestures)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((mode, title) in listOf(PageTurn.Tap to R.string.pdf_tap,
                        PageTurn.Swipe to R.string.pdf_swipe, PageTurn.Both to R.string.pdf_both)) {
                        FilterChip(prefs.turn == mode, { pens.update(prefs.copy(turn = mode)) },
                            { Text(stringResource(title)) }, Modifier.testTag("pdf-turn-$mode"))
                    }
                }
                val edge = prefs.edgePercent / 100f
                val tap = prefs.turn != PageTurn.Swipe
                val scheme = MaterialTheme.colorScheme
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp)
                    .background(scheme.surfaceVariant, MaterialTheme.shapes.medium),
                    verticalAlignment = Alignment.CenterVertically) {
                    @Composable
                    fun RowScope.zone(weight: Float, label: String, tinted: Boolean) {
                        Box(Modifier.weight(weight).heightIn(min = 48.dp)
                            .background(if (tinted) scheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                                MaterialTheme.shapes.medium), contentAlignment = Alignment.Center) {
                            Text(label, style = MaterialTheme.typography.labelMedium,
                                color = if (tinted) scheme.onPrimaryContainer else scheme.onSurfaceVariant)
                        }
                    }
                    zone(edge, if (tap) "←" else "", tap)
                    zone(1f - 2 * edge, stringResource(R.string.pdf_center), false)
                    zone(edge, if (tap) "→" else "", tap)
                }
                OptionSwitch(R.string.pdf_double_tap, prefs.doubleTap) { pens.update(prefs.copy(doubleTap = it)) }
                if (tap) OptionSwitch(R.string.pdf_screens, prefs.screens) { pens.update(prefs.copy(screens = it)) }
                PdfRange(R.string.pdf_edge, prefs.edgePercent, 10..36, 2, "${prefs.edgePercent}%") {
                    pens.update(prefs.copy(edgePercent = it))
                }
                if (prefs.turn != PageTurn.Tap) {
                    PdfRange(R.string.pdf_swipe_distance, prefs.swipeDp, 24..120, 8, "${prefs.swipeDp} dp") {
                        pens.update(prefs.copy(swipeDp = it))
                    }
                }
                val zoom = if (prefs.zoomPercent == 0) stringResource(R.string.pdf_off) else "±${prefs.zoomPercent}%"
                PdfRange(R.string.pdf_snap_zoom, prefs.zoomPercent, 0..12, 1, zoom) {
                    pens.update(prefs.copy(zoomPercent = it))
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                if (LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad) {
                    OptionSwitch(R.string.pen_hover, prefs.hover) { pens.update(prefs.copy(hover = it)) }
                    OptionSwitch(R.string.pen_side, prefs.sideErase) { pens.update(prefs.copy(sideErase = it)) }
                    if (android.os.Build.VERSION.SDK_INT >= 34) {
                        OptionSwitch(R.string.pen_predict, prefs.prediction) { pens.update(prefs.copy(prediction = it)) }
                    }
                    val observed = pens.observed.map { stringResource(it) }
                    Text(if (observed.isEmpty()) stringResource(R.string.pen_unseen)
                        else stringResource(R.string.pen_seen, observed.joinToString(" · ")),
                        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    HorizontalDivider(Modifier.padding(vertical = 10.dp))
                }
                Text(stringResource(R.string.pdf_cache), style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((key, label) in listOf("auto" to R.string.pdf_auto, "wifi" to R.string.pdf_wifi, "off" to R.string.pdf_no_cache)) {
                        FilterChip(pens.cacheMode == key, { pens.cache(mode = key); cleared = false },
                            { Text(stringResource(label)) })
                    }
                }
                if (pens.cacheMode != "off") PdfRange(R.string.pdf_limit, pens.cacheMb, 64..1024, 64, "${pens.cacheMb} MiB") {
                    pens.cache(mb = it)
                }
                TextButton({ scope.launch { clear(); cleared = true } }) {
                    Text(stringResource(if (cleared) R.string.pdf_cleaned else R.string.pdf_clean))
                }
            }
        },
        dismissButton = {
            TextButton({ pens.resetReader(); close() }, Modifier.testTag("pdf-reset-reader")) {
                Text(stringResource(R.string.pdf_read_reset))
            }
        },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } },
    )
}
