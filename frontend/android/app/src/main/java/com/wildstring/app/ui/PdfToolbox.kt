package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import kotlin.math.roundToInt

private val penColors = listOf(0x292824, 0x2455AB, 0x19734A, 0xBE372B, 0x834B9F,
    0xFFB400, 0xF47421, 0x33C697, 0x4BBDF4, 0xFD70A6)

@Composable
internal fun PdfToolbox(pens: PdfPens, ink: PdfInkState) {
    BackHandler(pens.settings) { pens.settings = false }
    BoxWithConstraints(Modifier.fillMaxSize().padding(12.dp)) {
        val density = LocalDensity.current
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val rail = 56.dp
        val side = with(density) { rail.roundToPx() }
        val freeX = (width - side).coerceAtLeast(1)
        val freeY = (height - side).coerceAtLeast(1)
        val x = (pens.x * freeX).roundToInt()
        val y = (pens.y * freeY).roundToInt()
        val expanded = !pens.collapsed
        val drag = Modifier.pointerInput(freeX, freeY) {
            detectDragGestures { change, delta ->
                change.consume()
                pens.x = (pens.x + delta.x / freeX).coerceIn(0f, 1f)
                pens.y = (pens.y + delta.y / freeY).coerceIn(0f, 1f)
            }
        }
        val scheme = MaterialTheme.colorScheme
        val pinned = pens.pinned.let { if (pens.selected in it) it else it.take(4) + pens.selected }
        val desired = with(density) { (48.dp * (pinned.size + 4) + 2.dp).roundToPx() }
        val above = y > freeY / 2 && desired > freeY - y
        val room = if (above) y else freeY - y
        val target = if (expanded) 1f else 0f
        val progress = if (LocalWaveformMotion.current && playbackMotionAllowed()) {
            animateFloatAsState(target, spring(dampingRatio = 1f, stiffness = 560f, visibilityThreshold = .001f),
                label = "pdf-tools").value
        } else target
        val extra = (room.coerceAtMost(desired) * progress).roundToInt()
        val barHeight = with(density) { (side + extra).toDp() }
        Surface(
            modifier = Modifier.offset { IntOffset(x, if (above) y - extra else y) }
                .width(rail).height(barHeight).testTag("pdf-tools"),
            shape = RoundedCornerShape(24.dp), color = scheme.surfaceContainerHigh,
            shadowElevation = 3.dp,
        ) {
            Box(Modifier.padding(4.dp)) {
                val label = if (expanded) R.string.pdf_collapse else R.string.pdf_expand
                IconButton({
                    pens.collapsed = expanded
                    pens.settings = false
                }, drag.align(if (above) Alignment.BottomCenter else Alignment.TopCenter).testTag("pdf-handle")) {
                    if (expanded) Icon(Icons.Default.DragHandle, stringResource(label))
                    else if (pens.erasing) EraserIcon(stringResource(label))
                    else PenIcon(pens.current, stringResource(label))
                }
                if (extra > 0) Column(
                    Modifier.padding(top = if (above) 0.dp else 48.dp, bottom = if (above) 48.dp else 0.dp)
                        .verticalScroll(rememberScrollState(), reverseScrolling = above),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    pinned.forEach { index ->
                        val brush = pens.brushes[index]
                        val chosen = !pens.erasing && pens.selected == index
                        val tag = when {
                            index == 0 && brush.nib == Nib.Ballpoint -> "pdf-pen"
                            brush.nib == Nib.Marker && index == pinned.first { pens.brushes[it].nib == Nib.Marker } -> "pdf-marker"
                            else -> "pdf-brush-$index"
                        }
                        Box(Modifier.size(48.dp).clip(CircleShape).testTag(tag)
                            .background(if (chosen) scheme.primaryContainer else Color.Transparent)
                            .semantics { selected = chosen }
                            .combinedClickable(role = Role.Button,
                                onLongClick = { pens.choose(index); pens.library = true; pens.settings = true },
                                onClick = {
                                    pens.settings = chosen && !pens.settings
                                    pens.library = false
                                    pens.choose(index)
                                }), contentAlignment = Alignment.Center) {
                            PenIcon(brush, stringResource(brush.nib.label))
                        }
                    }
                    IconButton({
                        pens.settings = pens.erasing && !pens.settings
                        pens.erasing = true
                        pens.library = false
                    }, Modifier.testTag("pdf-eraser").semantics { selected = pens.erasing }
                        .background(if (pens.erasing) scheme.primaryContainer else Color.Transparent, CircleShape)) {
                        EraserIcon(stringResource(R.string.pdf_eraser))
                    }
                    HorizontalDivider(Modifier.width(28.dp))
                    IconButton(ink::undo, enabled = ink.canUndo) {
                        Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.pdf_undo))
                    }
                    IconButton(ink::redo, enabled = ink.canRedo) {
                        Icon(Icons.AutoMirrored.Filled.Redo, stringResource(R.string.pdf_redo))
                    }
                    HorizontalDivider(Modifier.width(28.dp))
                    IconButton({
                        pens.library = false
                        pens.settings = !pens.settings
                    }, Modifier.testTag("pdf-settings")) {
                        Icon(Icons.Default.Tune, stringResource(R.string.pdf_settings))
                    }
                }
            }
        }
        if (pens.settings && expanded) {
            val panel = 272.dp
            val panelX = with(density) { if (pens.x < .5f) x + 64.dp.roundToPx() else x - panel.roundToPx() - 8.dp.roundToPx() }
            Surface(Modifier.offset { IntOffset(panelX.coerceIn(0, (width - panel.roundToPx()).coerceAtLeast(0)), 0) }
                .align(Alignment.CenterStart).width(panel).testTag("pdf-options"),
                shape = RoundedCornerShape(20.dp), color = scheme.surfaceContainerHigh, shadowElevation = 4.dp) {
                PdfOptions(pens)
            }
        }
    }
}

@Composable
private fun EraserIcon(name: String) {
    val tint = LocalContentColor.current
    Canvas(Modifier.size(24.dp).semantics { contentDescription = name }) {
        val a = Offset(size.width * .3f, size.height * .7f)
        val b = Offset(size.width * .8f, size.height * .2f)
        drawLine(tint, a, b, 10.dp.toPx())
        drawLine(tint.copy(alpha = .5f), a + (a - b) * .18f, a, 10.dp.toPx())
        drawLine(tint, Offset(4.dp.toPx(), 21.dp.toPx()), Offset(21.dp.toPx(), 21.dp.toPx()), 2.dp.toPx())
    }
}

@Composable
private fun PenIcon(brush: PdfBrush, name: String) {
    val icon = when (brush.nib) {
        Nib.Ballpoint -> Icons.Default.Edit
        Nib.Fountain -> Icons.Default.Draw
        Nib.Fineliner -> Icons.Default.EditNote
        Nib.Marker -> Icons.Default.BorderColor
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Icon(icon, name, Modifier.size(21.dp))
        Box(Modifier.size(20.dp, 4.dp).background(Color(0xff000000.toInt() or brush.color), CircleShape)
            .border(.5.dp, MaterialTheme.colorScheme.outline, CircleShape))
    }
}

@Composable
private fun PenCase(pens: PdfPens) {
    var adding by remember { mutableStateOf(false) }
    Box {
        TextButton({ adding = true }, Modifier.testTag("pdf-add-pen")) {
            Icon(Icons.Default.Add, null)
            Text(stringResource(R.string.pdf_add_pen))
        }
        DropdownMenu(adding, { adding = false }) {
            Nib.entries.forEach { nib ->
                DropdownMenuItem(text = { Text(stringResource(nib.label)) }, onClick = {
                    adding = false
                    pens.add(PdfBrush.create(nib))
                    pens.library = false
                })
            }
        }
    }
    val colors = stringArrayResource(R.array.pdf_colors)
    pens.brushes.forEachIndexed { index, brush ->
        val chosen = !pens.erasing && pens.selected == index
        var open by remember(index) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .background(if (chosen) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable { pens.choose(index); pens.library = false }
            .padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            PenIcon(brush, stringResource(brush.nib.label))
            Column(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text(stringResource(brush.nib.label), style = MaterialTheme.typography.bodyMedium)
                Text("${colors[penColors.indexOf(brush.color).coerceAtLeast(0)]} · ${brush.width}",
                    style = MaterialTheme.typography.bodySmall)
            }
            val pin = if (brush.pinned) R.string.pdf_unpin else R.string.pdf_pin
            IconButton({
                pens.brushes[index] = brush.copy(pinned = !brush.pinned)
                pens.saveBox()
            }, enabled = brush.pinned || pens.pinned.size < 5) {
                Icon(Icons.Default.PushPin, stringResource(pin), tint = if (brush.pinned)
                    MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
            }
            Box {
                IconButton({ open = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.pdf_settings)) }
                DropdownMenu(open, { open = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.pdf_duplicate)) },
                        onClick = { open = false; pens.add(brush) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pdf_up)) }, enabled = index > 0,
                        onClick = { open = false; pens.moveUp(index) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, enabled = pens.brushes.size > 1,
                        onClick = { open = false; pens.remove(index) })
                }
            }
        }
    }
}

@Composable
private fun PdfOptions(pens: PdfPens) {
    val marker = pens.tool == "marker"
    val brush = pens.current
    val ink = MaterialTheme.colorScheme.onSurface
    val names = stringArrayResource(R.array.pdf_colors)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(when {
                pens.library -> R.string.pdf_case
                pens.erasing -> R.string.pdf_eraser
                else -> brush.nib.label
            }),
                Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            IconButton({ pens.settings = false }, Modifier.testTag("pdf-close-options")) {
                Icon(Icons.Default.Close, stringResource(R.string.close))
            }
        }
        if (pens.library) {
            PenCase(pens)
            return@Column
        }
        TextButton({ pens.library = true }, Modifier.testTag("pdf-case")) {
            Icon(Icons.Default.Inventory2, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.pdf_case))
        }
        if (pens.erasing) {
            for (partial in listOf(false, true)) {
                FilterChip(pens.partial == partial, { pens.eraseParts(partial) },
                    { Text(stringResource(if (partial) R.string.pdf_partial else R.string.pdf_whole)) })
            }
            return@Column
        }
        for (row in 0..1) Row {
            for (i in row * 5 until row * 5 + 5) {
                val selected = brush.color == penColors[i]
                val name = names[i]
                Canvas(Modifier.size(48.dp).clip(CircleShape).testTag("pdf-color-$i")
                    .selectable(selected, role = Role.RadioButton) { pens.configure(brush.copy(color = penColors[i])) }
                    .semantics { contentDescription = name }) {
                    drawCircle(Color(0xff000000.toInt() or penColors[i]), 12.dp.toPx())
                    drawCircle(ink.copy(alpha = .42f), 12.dp.toPx(), style = Stroke(1.dp.toPx()))
                    if (selected) drawCircle(ink, 16.dp.toPx(), style = Stroke(2.dp.toPx()))
                }
            }
        }
        val widths = if (marker) listOf(6f, 10f, 16f, 22f, 30f) else listOf(1f, 1.5f, 2.5f, 4f, 6f)
        Row {
            widths.forEachIndexed { i, size ->
                val selected = size == brush.width
                val label = stringResource(R.string.pdf_ink_width)
                Canvas(Modifier.size(48.dp).testTag("pdf-width-$i").clip(CircleShape)
                    .selectable(selected, role = Role.RadioButton) { pens.configure(brush.copy(width = size)) }
                    .semantics { contentDescription = "$label $size" }) {
                    val thickness = if (marker) size * .55f else size
                    drawLine(ink, center - Offset(9.dp.toPx(), 0f), center + Offset(9.dp.toPx(), 0f),
                        thickness.dp.toPx(), StrokeCap.Round)
                    if (selected) drawCircle(ink, 21.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                }
            }
        }
        HorizontalDivider()
        PdfRange(R.string.pdf_opacity, brush.opacity, 10..100, 5, stringResource(R.string.pdf_percent, brush.opacity)) {
            pens.configure(pens.current.copy(opacity = it))
        }
        if (!marker) {
            OptionSwitch(R.string.pdf_pressure, brush.pressure) { pens.configure(brush.copy(pressure = it)) }
            if (brush.pressure) PdfRange(R.string.pdf_response, brush.response, 10..100, 5,
                stringResource(R.string.pdf_percent, brush.response)) { pens.configure(pens.current.copy(response = it)) }
            PdfRange(R.string.pdf_smoothing, brush.smoothing, 0..80, 5, stringResource(R.string.pdf_percent, brush.smoothing)) {
                pens.configure(pens.current.copy(smoothing = it))
            }
        }
        if (marker) {
            Text(stringResource(R.string.pdf_line_mode), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((mode, label) in listOf(MarkerMode.Hold to R.string.pdf_hold, MarkerMode.Auto to R.string.pdf_auto,
                    MarkerMode.Free to R.string.pdf_free)) {
                    FilterChip(pens.mode == mode, { pens.configure(trigger = mode) },
                        { Text(stringResource(label)) }, Modifier.testTag("pdf-mode-$mode"))
                }
            }
            if (pens.mode == MarkerMode.Hold) {
                PdfRange(R.string.pdf_hold_time, pens.delayMs, 200..700, 50, stringResource(R.string.pdf_wait, pens.delayMs)) {
                    pens.configure(delay = it)
                }
            }
            if (pens.mode != MarkerMode.Free) {
                OptionSwitch(R.string.pdf_snap, pens.snapText) { pens.configure(text = it) }
                if (pens.snapText) {
                    val gestures = pens.gestures
                    PdfRange(R.string.pdf_snap_distance, gestures.linePercent, 20..100, 10,
                        stringResource(R.string.pdf_line_unit, gestures.linePercent)) {
                        pens.update(gestures.copy(linePercent = it))
                    }
                }
            }
            TextButton({
                pens.configure(trigger = MarkerMode.Hold, text = true, delay = 350)
                pens.update(pens.gestures.copy(linePercent = PdfGestures().linePercent))
            }) { Text(stringResource(R.string.pdf_restore_marker)) }
        }

    }
}

@Composable
private fun OptionSwitch(label: Int, value: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(value, change)
    }
}
