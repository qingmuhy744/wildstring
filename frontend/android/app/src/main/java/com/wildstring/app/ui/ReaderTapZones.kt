package com.wildstring.app.ui

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.wildstring.app.R
import com.wildstring.app.ui.designsystem.*
import kotlin.math.roundToInt

/** Edge widths, measured in whole percentages of the reading viewport. */
internal data class ReaderTapZones(val left: Int = 28, val right: Int = 28) {
    val center get() = 100 - left - right

    fun turn(fraction: Float) = when {
        fraction < left / 100f -> -1
        fraction > (100 - right) / 100f -> 1
        else -> 0
    }

    fun limit(start: Boolean, linked: Boolean) =
        if (linked) 40 else minOf(45, 80 - (if (start) right else left))

    fun resize(start: Boolean, percent: Int, linked: Boolean): ReaderTapZones {
        val edge = percent.coerceIn(5, limit(start, linked))
        return when {
            linked -> ReaderTapZones(edge, edge)
            start -> copy(left = edge)
            else -> copy(right = edge)
        }
    }

    fun swapped() = ReaderTapZones(right, left)
}

internal class ReaderTapSettings(private val prefs: SharedPreferences, mode: AndroidLayoutMode) {
    private val key = if (mode == AndroidLayoutMode.Pad) "pad" else "phone"
    var zones by mutableStateOf(load())
        private set

    private fun load(): ReaderTapZones {
        // Old PDF settings wrote the default 22 even when editing unrelated pen options.
        val legacy = prefs.getInt("edge", 22).takeIf { it != 22 } ?: 28
        val left = prefs.getInt("$key.left", legacy).coerceIn(5, 45)
        val right = prefs.getInt("$key.right", legacy).coerceIn(5, minOf(45, 80 - left))
        return ReaderTapZones(left, right)
    }

    fun save(next: ReaderTapZones) {
        zones = next
        prefs.edit {
            putInt("$key.left", next.left)
            putInt("$key.right", next.right)
        }
    }
}

@Composable
internal fun rememberReaderTapSettings(): ReaderTapSettings {
    val mode = LocalAndroidLayoutMode.current
    val context = LocalContext.current
    return remember(mode) { ReaderTapSettings(context.getSharedPreferences("pdf-tools", 0), mode) }
}

@Composable
internal fun EditTapZonesItem(onClick: () -> Unit) {
    WildMenuItem(stringResource(R.string.tap_zones_edit), Modifier.testTag("edit-tap-zones"),
        icon = Icons.Default.ViewColumn, onClick = onClick)
}

private val presets = listOf(
    R.string.tap_balanced to ReaderTapZones(),
    R.string.tap_one_hand to ReaderTapZones(18, 36),
    R.string.tap_narrow to ReaderTapZones(14, 14),
    R.string.tap_large to ReaderTapZones(34, 34),
)

@Composable
internal fun ReaderTapEditor(settings: ReaderTapSettings, close: () -> Unit) {
    BackHandler(onBack = close)
    var draft by rememberSaveable(settings, stateSaver = Saver<ReaderTapZones, IntArray>(
        save = { intArrayOf(it.left, it.right) },
        restore = { ReaderTapZones(it[0], it[1]) },
    )) { mutableStateOf(settings.zones) }
    var linked by rememberSaveable(settings) { mutableStateOf(false) }
    val left = draft.left
    val right = draft.right
    fun update(value: ReaderTapZones) {
        draft = value
        if (value.left != value.right) linked = false
    }

    val colors = MaterialTheme.colorScheme
    val accent = colors.primary
    val title = stringResource(R.string.tap_zones_edit)
    Column(Modifier.fillMaxSize().testTag("tap-zone-editor").semantics { paneTitle = title }
        .pointerInput(Unit) { detectTapGestures {} }
        .drawBehind {
            val tint = accent.copy(alpha = .18f)
            val x1 = size.width * left / 100f
            val x2 = size.width * (100 - right) / 100f
            drawRect(tint, size = Size(x1, size.height))
            drawRect(tint, Offset(x2, 0f), Size(size.width - x2, size.height))
            for (x in listOf(x1, x2)) drawLine(accent, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
        }, horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val width = constraints.maxWidth
            val labels = listOf(R.string.pdf_previous, R.string.tap_menu_select, R.string.pdf_next)
            Row(Modifier.fillMaxWidth().padding(top = WildStringSpacing.group)) {
                for ((index, percent) in listOf(left, draft.center, right).withIndex()) {
                    Box(Modifier.weight(percent.coerceAtLeast(22).toFloat()), contentAlignment = Alignment.Center) {
                        Surface(shape = WildStringShapes.control, shadowElevation = 2.dp) {
                            Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(labels[index]), style = MaterialTheme.typography.labelMedium)
                                Text("$percent%", Modifier.testTag("tap-percent-$index"),
                                    style = WildStringType.numeric(MaterialTheme.typography.titleMedium), color = accent)
                            }
                        }
                    }
                }
            }
            for (start in listOf(true, false)) key(start) {
                val percent = if (start) left else right
                val max = draft.limit(start, linked)
                val label = stringResource(if (start) R.string.pdf_previous else R.string.pdf_next)
                val edge = if (start) "left" else "right"
                fun resize(value: Int) = update(draft.resize(start, value, linked))
                var position by remember { mutableFloatStateOf(0f) }
                val drag = rememberDraggableState { delta ->
                    position = (position + (if (start) delta else -delta) * 100f / width).coerceIn(5f, max.toFloat())
                    resize(position.roundToInt())
                }
                Box(Modifier.offset {
                    val target = WildStringSizes.touchTarget.roundToPx()
                    val center = (width * (if (start) left else 100 - right) / 100f).roundToInt()
                    IntOffset((center - target / 2).coerceIn(0, (width - target).coerceAtLeast(0)), 0)
                }.fillMaxHeight().width(WildStringSizes.touchTarget)
                    .testTag("tap-handle-$edge").semantics {
                        contentDescription = label
                        stateDescription = "$percent%"
                        progressBarRangeInfo = ProgressBarRangeInfo(percent.toFloat(), 5f..max.toFloat(), max - 6)
                        setProgress { resize(it.roundToInt()); true }
                    }.draggable(drag, Orientation.Horizontal, onDragStarted = { position = percent.toFloat() }),
                    contentAlignment = Alignment.Center) {
                    Surface(shape = WildStringShapes.pill, color = accent, shadowElevation = 3.dp) {
                        Icon(Icons.Default.DragIndicator, null, Modifier.padding(horizontal = 5.dp, vertical = 14.dp))
                    }
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
            val columns = if (maxWidth >= 700.dp) 4 else 2
            Surface(Modifier.padding(WildStringSpacing.group).widthIn(max = 700.dp).fillMaxWidth()
                .heightIn(max = maxHeight * .62f), shape = WildStringShapes.floatingPanel,
                color = colors.surface, shadowElevation = 6.dp,
                border = BorderStroke(WildStringSizes.hairline, colors.outlineVariant)) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(WildStringSpacing.group),
                    verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        FilterPill(stringResource(R.string.tap_linked), linked, {
                            linked = !linked
                            if (linked) update(draft.resize(true, (left + right + 1) / 2, true))
                        }, Modifier.testTag("tap-linked"), leadingIcon = if (linked) Icons.Default.Link else Icons.Default.LinkOff)
                        TextButton({ update(draft.swapped()) }, Modifier.testTag("tap-swap")) {
                            Icon(Icons.Default.SwapHoriz, null)
                            Spacer(Modifier.width(WildStringSpacing.inline))
                            Text(stringResource(R.string.tap_swap))
                        }
                    }
                    for (row in presets.chunked(columns)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                            for ((name, value) in row) {
                                FilterPill(stringResource(name) + " ${value.left}/${value.center}/${value.right}",
                                    draft == value, { update(value) }, Modifier.weight(1f).heightIn(min = WildStringSizes.touchTarget)
                                        .testTag("tap-preset-${value.left}"), role = Role.RadioButton)
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton({ linked = false; update(ReaderTapZones()) }) { Text(stringResource(R.string.tap_reset)) }
                        Button({ settings.save(draft); close() }, Modifier.testTag("tap-done").widthIn(min = 112.dp)) {
                            Text(stringResource(R.string.done))
                        }
                    }
                }
            }
        }
    }
}
