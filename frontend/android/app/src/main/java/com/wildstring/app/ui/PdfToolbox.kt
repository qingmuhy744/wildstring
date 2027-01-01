package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import com.wildstring.app.ui.designsystem.WildStringMotion
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import kotlin.math.roundToInt
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.ReaderColors
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.PdfColors.penColors

@Composable
internal fun PdfToolbox(
    pens: PdfPens,
    ink: PdfInkState,
    aspect: Float = 1f,
    topInset: Dp = 0.dp,
    onConvert: (List<com.wildstring.app.data.PdfStroke>) -> Unit = {},
) {
    LaunchedEffect(pens.selecting) {
        if (!pens.selecting) ink.selection = null
    }
    BackHandler(ink.selection != null) { ink.selection = null }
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
            detectDragGestures(onDragEnd = pens::savePosition) { change, delta ->
                change.consume()
                pens.x = (pens.x + delta.x / freeX).coerceIn(0f, 1f)
                pens.y = (pens.y + delta.y / freeY).coerceIn(0f, 1f)
            }
        }
        val scheme = MaterialTheme.colorScheme
        val pinned = pens.pinned
        val toolCount = pinned.size + listOf(pens.showEraser, pens.showSelection).count { it }
        val desired = with(density) { (48.dp * (toolCount + 3) + 2.dp).roundToPx() }
        val above = y > freeY / 2 && desired > freeY - y
        val room = if (above) y else freeY - y
        val target = if (expanded) 1f else 0f
        val progress = if (LocalWaveformMotion.current && playbackMotionAllowed()) {
            animateFloatAsState(target, WildStringMotion.foldingRail,
                label = "pdf-tools").value
        } else target
        val extra = (room.coerceAtMost(desired) * progress).roundToInt()
        val barHeight = with(density) { (side + extra).toDp() }
        Surface(
            modifier = Modifier.offset { IntOffset(x, if (above) y - extra else y) }
                .width(rail).height(barHeight).testTag("pdf-tools"),
            shape = WildStringShapes.pill, color = scheme.surface,
            border = BorderStroke(WildStringSizes.hairline, scheme.outlineVariant),
        ) {
            Box(Modifier.padding(4.dp)) {
                val label = if (expanded) R.string.pdf_collapse else R.string.pdf_expand
                IconButton({
                    pens.collapsed = expanded
                    pens.savePosition()
                    pens.settings = false
                }, drag.align(if (above) Alignment.BottomCenter else Alignment.TopCenter).testTag("pdf-handle")) {
                    if (expanded) Icon(Icons.Default.DragHandle, stringResource(label))
                    else if (pens.selecting) Icon(Icons.Default.SelectAll, stringResource(label))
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
                        val chosen = !pens.selecting && !pens.erasing && pens.selected == index
                        val tag = when {
                            index == 0 && brush.nib == Nib.Ballpoint -> "pdf-pen"
                            brush.nib == Nib.Marker && index == pinned.first { pens.brushes[it].nib == Nib.Marker } -> "pdf-marker"
                            else -> "pdf-brush-$index"
                        }
                        Box(Modifier.size(48.dp).clip(CircleShape).testTag(tag)
                            .background(if (chosen) scheme.primaryContainer else Color.Transparent)
                            .semantics { selected = chosen }
                            .combinedClickable(role = Role.Button,
                                onLongClick = { pens.choose(index); pens.library = false; pens.settings = true },
                                onClick = {
                                    pens.settings = chosen && (pens.library || !pens.settings)
                                    pens.library = false
                                    pens.choose(index)
                                }), contentAlignment = Alignment.Center) {
                            PenIcon(brush, brush.name ?: stringResource(brush.nib.label))
                        }
                    }
                    if (pens.showEraser) IconButton({
                        pens.settings = pens.erasing && (pens.library || !pens.settings)
                        pens.selecting = false
                        pens.erasing = true
                        pens.library = false
                    }, Modifier.testTag("pdf-eraser").semantics { selected = pens.erasing }
                        .background(if (pens.erasing) scheme.primaryContainer else Color.Transparent, CircleShape)) {
                        EraserIcon(stringResource(R.string.pdf_eraser))
                    }
                    if (pens.showSelection) IconButton({
                        pens.settings = !pens.selecting || pens.library || !pens.settings
                        pens.library = false
                        pens.selecting = true
                        pens.erasing = false
                    }, Modifier.testTag("pdf-select").semantics { selected = pens.selecting }
                        .background(if (pens.selecting) scheme.primaryContainer else Color.Transparent, CircleShape)) {
                        Icon(if (pens.lasso) Icons.Default.Gesture else Icons.Default.SelectAll, stringResource(R.string.pdf_selection))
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
                        pens.settings = !pens.library || !pens.settings
                        pens.library = true
                    }, Modifier.testTag("pdf-case")) {
                        Icon(Icons.Default.Inventory2, stringResource(R.string.pdf_manage))
                    }
                }
            }
        }
        val group = ink.selection
        if (group != null && pens.selecting && !pens.settings) {
            val picked = remember(group, ink.strokes) { ink.strokes.filterIndexed { index, _ -> index in group.indices } }
            Surface(Modifier.align(Alignment.TopCenter).padding(top = topInset).testTag("pdf-selection-actions"),
                shape = MaterialTheme.shapes.extraLarge, color = scheme.surfaceContainerHigh, shadowElevation = 3.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({
                        val b = group.bounds
                        ink.shift(Offset(if (b.right > .96f) -.04f else .04f, if (b.bottom > .96f) -.04f else .04f), aspect, duplicate = true)
                    }, Modifier.testTag("pdf-copy")) { Icon(Icons.Default.ContentCopy, stringResource(R.string.pdf_copy)) }
                    IconButton({ onConvert(picked) }, Modifier.testTag("pdf-to-text"), enabled = picked.any { it.tool == "pen" }) {
                        Icon(Icons.Default.TextFields, stringResource(R.string.ink_convert))
                    }
                    InkDragHandle(picked, aspect, stringResource(R.string.ink_drag), stringResource(R.string.ink_drag_failed))
                    IconButton({ ink.edit(ink.strokes.filterIndexed { i, _ -> i !in group.indices }) }, Modifier.testTag("pdf-delete")) {
                        Icon(Icons.Default.DeleteOutline, stringResource(R.string.delete), tint = scheme.error)
                    }
                    IconButton({ ink.selection = null }) { Icon(Icons.Default.Close, stringResource(R.string.pdf_clear)) }
                }
            }
        }
        if (pens.settings && expanded) {
            val panel = if (pens.library) 320.dp else 272.dp
            val panelX = with(density) { if (pens.x < .5f) x + 64.dp.roundToPx() else x - panel.roundToPx() - 8.dp.roundToPx() }
            Surface(Modifier.offset { IntOffset(panelX.coerceIn(0, (width - panel.roundToPx()).coerceAtLeast(0)), 0) }
                .align(Alignment.CenterStart).padding(top = topInset).width(panel).testTag("pdf-options"),
                shape = WildStringShapes.panel, color = scheme.surfaceContainerHigh, shadowElevation = 4.dp) {
                key(pens.library, pens.selected, pens.tool) { PdfOptions(pens) }
            }
        }
    }
}

@Composable
internal fun EraserIcon(name: String) {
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
internal fun PenIcon(brush: PdfBrush, name: String) {
    val ink = LocalContentColor.current
    val color = ReaderColors.opaqueRgb(brush.color)
    val outline = MaterialTheme.colorScheme.outline
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Canvas(Modifier.size(28.dp).semantics { contentDescription = name }) {
            scale(size.width / 28f, pivot = Offset.Zero) {
                rotate(38f, Offset(14f, 14f)) {
                    val nib = brush.nib
                    val broad = nib == Nib.Marker || nib == Nib.Paint
                    val width = if (broad) 11f else if (nib == Nib.Fineliner) 5f else 7f
                    val end = if (nib == Nib.Fountain || nib == Nib.Brush) 14f else 18f
                    drawLine(ink, Offset(14f, 2f), Offset(14f, end), width)
                    drawLine(color, Offset(14f, 4f), Offset(14f, end - 2f), width - 2.5f)
                    val tip = Path()
                    when (nib) {
                        Nib.Fountain -> {
                            tip.moveTo(11f, 15f); tip.lineTo(9f, 20f); tip.lineTo(14f, 27f)
                            tip.lineTo(19f, 20f); tip.lineTo(17f, 15f); tip.close()
                            drawPath(tip, ink, style = Stroke(1.6f))
                            drawLine(ink, Offset(14f, 20f), Offset(14f, 26f), 1.3f)
                            drawCircle(ink, 1.5f, Offset(14f, 20f))
                        }
                        Nib.Marker, Nib.Paint -> {
                            tip.moveTo(10f, 19f); tip.lineTo(10f, 26f)
                            tip.lineTo(18f, if (nib == Nib.Marker) 23f else 26f)
                            tip.lineTo(18f, 19f); tip.close()
                            drawPath(tip, color); drawPath(tip, ink, style = Stroke(1.4f))
                        }
                        Nib.Brush -> {
                            tip.moveTo(11f, 15f); tip.cubicTo(6f, 21f, 14f, 22f, 12f, 27f)
                            tip.cubicTo(19f, 24f, 20f, 19f, 17f, 15f); tip.close()
                            drawPath(tip, ink)
                        }
                        Nib.Fineliner -> {
                            drawLine(ink, Offset(14f, 19f), Offset(14f, 23f), 4f)
                            drawLine(ink, Offset(14f, 23f), Offset(14f, 27f), 1.5f)
                        }
                        else -> {
                            tip.moveTo(10.5f, 19f); tip.lineTo(17.5f, 19f); tip.lineTo(14f, 26f); tip.close()
                            drawPath(tip, ink, style = Stroke(1.4f))
                            if (nib == Nib.Ballpoint) {
                                drawCircle(ink, 1.6f, Offset(14f, 26f))
                                drawLine(ink, Offset(19.5f, 3f), Offset(19.5f, 11f), 1.6f)
                            }
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            val segments = if (brush.nib == Nib.Dashed) 3 else 1
            repeat(segments) {
                Box(Modifier.size(if (segments == 1) 24.dp else 6.dp, 4.dp).background(color, CircleShape)
                    .border(.5.dp, outline, CircleShape))
            }
        }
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
    var rename by remember { mutableStateOf<Int?>(null) }
    val scheme = MaterialTheme.colorScheme
    pens.brushes.forEachIndexed { index, brush ->
        val chosen = !pens.selecting && !pens.erasing && pens.selected == index
        var open by remember { mutableStateOf(false) }
        var drag by remember { mutableFloatStateOf(0f) }
        val name = brush.name ?: stringResource(brush.nib.label)
        Row(Modifier.fillMaxWidth().offset { IntOffset(0, drag.roundToInt()) }.clip(MaterialTheme.shapes.medium)
            .background(if (chosen || drag != 0f) scheme.secondaryContainer else Color.Transparent)
            .clickable {
                if (!brush.pinned) {
                    pens.brushes[index] = brush.copy(pinned = true)
                    pens.saveBox()
                }
                pens.choose(index)
                pens.library = false
            }, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).pointerInput(index, brush) {
                detectDragGestures(onDragCancel = { drag = 0f }, onDragEnd = {
                    val dest = (index + (drag / size.height).roundToInt()).coerceIn(0, pens.brushes.lastIndex)
                    drag = 0f
                    if (dest != index) pens.move(index, dest)
                }) { change, delta -> change.consume(); drag += delta.y }
            }, contentAlignment = Alignment.Center) {
                Icon(Icons.Default.DragIndicator, stringResource(R.string.pdf_sort), tint = scheme.outline)
            }
            PenIcon(brush, name)
            Column(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text("${colors[penColors.indexOf(brush.color).coerceAtLeast(0)]} · ${brush.width}", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            IconButton({
                pens.brushes[index] = brush.copy(pinned = !brush.pinned)
                if (!pens.current.pinned) pens.choose(pens.pinned.first())
                pens.saveBox()
            }, enabled = !brush.pinned || pens.pinned.size > 1, modifier = Modifier.testTag("pdf-pin-$index")) {
                Icon(if (brush.pinned) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                    stringResource(if (brush.pinned) R.string.pdf_unpin else R.string.pdf_pin),
                    tint = if (brush.pinned) scheme.primary else scheme.outline)
            }
            Box {
                IconButton({ open = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.pdf_settings)) }
                DropdownMenu(open, { open = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.pdf_rename)) }, onClick = { open = false; rename = index })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pdf_duplicate)) },
                        onClick = { open = false; pens.add(brush); pens.library = false })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pdf_up)) }, enabled = index > 0,
                        onClick = { open = false; pens.move(index, index - 1) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pdf_down)) }, enabled = index < pens.brushes.lastIndex,
                        onClick = { open = false; pens.move(index, index + 1) })
                    if (brush.custom) DropdownMenuItem(text = { Text(stringResource(R.string.delete)) },
                        onClick = { open = false; pens.remove(index) })
                }
            }
        }
    }
    rename?.let { index ->
        val brush = pens.brushes[index]
        var text by remember { mutableStateOf(brush.name.orEmpty()) }
        AlertDialog(onDismissRequest = { rename = null }, text = {
            OutlinedTextField(text, { text = it.take(32) }, singleLine = true,
                label = { Text(stringResource(R.string.pdf_rename)) }, placeholder = { Text(stringResource(brush.nib.label)) })
        }, confirmButton = { TextButton({
            pens.brushes[index] = brush.copy(name = text.trim().ifEmpty { null })
            pens.saveBox()
            rename = null
        }) { Text(stringResource(R.string.save)) } }, dismissButton = {
            TextButton({ rename = null }) { Text(stringResource(R.string.cancel)) }
        })
    }
    HorizontalDivider()
    OptionSwitch(R.string.pdf_eraser, pens.showEraser) {
        pens.showEraser = it
        if (!it && pens.erasing) pens.choose(pens.selected)
        pens.saveBox()
    }
    OptionSwitch(R.string.pdf_selection, pens.showSelection) {
        pens.showSelection = it
        if (!it && pens.selecting) pens.choose(pens.selected)
        pens.saveBox()
    }
    TextButton(pens::resetBox, Modifier.testTag("pdf-reset-box")) { Text(stringResource(R.string.pdf_reset_case)) }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun PdfOptions(pens: PdfPens) {
    val marker = pens.tool == "marker"
    val brush = pens.current
    val ink = MaterialTheme.colorScheme.onSurface
    val names = stringArrayResource(R.array.pdf_colors)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                pens.library -> stringResource(R.string.pdf_case)
                pens.selecting -> stringResource(R.string.pdf_selection)
                pens.erasing -> stringResource(R.string.pdf_eraser)
                else -> brush.name ?: stringResource(brush.nib.label)
            },
                Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            IconButton({ pens.settings = false }, Modifier.testTag("pdf-close-options")) {
                Icon(Icons.Default.Close, stringResource(R.string.close))
            }
        }
        if (pens.library) {
            PenCase(pens)
            return@Column
        }
        if (pens.selecting) {
            for (lasso in listOf(false, true)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag(if (lasso) "pdf-lasso" else "pdf-rectangle")
                    .selectable(pens.lasso == lasso, role = Role.RadioButton) {
                        pens.lasso = lasso
                        pens.saveBox()
                        pens.settings = false
                    }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(pens.lasso == lasso, null, Modifier.padding(end = 12.dp))
                    Text(stringResource(if (lasso) R.string.pdf_lasso else R.string.pdf_rectangle))
                }
            }
            Text(stringResource(R.string.pdf_move), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        if (pens.erasing) {
            for (partial in listOf(false, true)) {
                FilterPill(
                    stringResource(if (partial) R.string.pdf_partial else R.string.pdf_whole),
                    pens.partial == partial, { pens.eraseParts(partial) },
                )
            }
            return@Column
        }
        PenSample(brush)
        for (row in 0..1) Row {
            for (i in row * 5 until row * 5 + 5) {
                val selected = brush.color == penColors[i]
                val name = names[i]
                Canvas(Modifier.size(48.dp).clip(CircleShape).testTag("pdf-color-$i")
                    .selectable(selected, role = Role.RadioButton) { pens.configure(brush.copy(color = penColors[i])) }
                    .semantics { contentDescription = name }) {
                    drawCircle(ReaderColors.opaqueRgb(penColors[i]), 12.dp.toPx())
                    drawCircle(ink.copy(alpha = .42f), 12.dp.toPx(), style = Stroke(1.dp.toPx()))
                    if (selected) drawCircle(ink, 16.dp.toPx(), style = Stroke(2.dp.toPx()))
                }
            }
        }
        val widths = if (marker || brush.nib == Nib.Paint) listOf(6f, 10f, 16f, 22f, 30f) else listOf(1f, 1.5f, 2.5f, 4f, 6f)
        Row {
            widths.forEachIndexed { i, size ->
                val selected = size == brush.width
                val label = stringResource(R.string.pdf_ink_width)
                Canvas(Modifier.size(48.dp).testTag("pdf-width-$i").clip(CircleShape)
                    .selectable(selected, role = Role.RadioButton) { pens.configure(brush.copy(width = size)) }
                    .semantics { contentDescription = "$label $size" }) {
                    val thickness = if (marker || brush.nib == Nib.Paint) size * .55f else size
                    drawLine(ink, center - Offset(9.dp.toPx(), 0f), center + Offset(9.dp.toPx(), 0f),
                        thickness.dp.toPx(), StrokeCap.Round)
                    if (selected) drawCircle(ink, 21.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                }
            }
        }
        HorizontalDivider()
        val defaults = PdfBrush.create(brush.nib)
        PdfRange(R.string.pdf_opacity, brush.opacity, 10..100, 5,
            stringResource(R.string.pdf_percent, brush.opacity), defaults.opacity) {
            pens.configure(pens.current.copy(opacity = it))
        }
        if (!marker) {
            FlowRow(maxItemsInEachRow = 2, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((key, label) in listOf("raw" to R.string.pen_raw, "natural" to R.string.pen_natural,
                    "steady" to R.string.pen_steady, "ink" to R.string.pen_ink)) {
                    FilterPill(stringResource(label), brush.feel == key, {
                        val preset = when (key) {
                            "raw" -> brush.copy(smoothing = 0, pressure = false)
                            "steady" -> brush.copy(smoothing = 65, pressure = false)
                            "ink" -> brush.copy(smoothing = 35, pressure = true, response = 90)
                            else -> brush.copy(smoothing = 25, pressure = defaults.pressure, response = 60)
                        }
                        pens.configure(preset.copy(feel = key))
                    }, Modifier.weight(1f))
                }
            }
            OptionSwitch(R.string.pen_shape, brush.shapes) { pens.configure(brush.copy(shapes = it)) }
            OptionSwitch(R.string.pdf_pressure, brush.pressure) { pens.configure(brush.copy(pressure = it, feel = null)) }
            if (brush.pressure) PdfRange(R.string.pdf_response, brush.response, 10..100, 5,
                stringResource(when { brush.response < 40 -> R.string.pdf_light; brush.response < 75 -> R.string.pdf_medium; else -> R.string.pdf_strong }),
                defaults.response) { pens.configure(pens.current.copy(response = it, feel = null)) }
            PdfRange(R.string.pdf_smoothing, brush.smoothing, 0..80, 5, stringResource(when { brush.smoothing < 20 -> R.string.pdf_direct; brush.smoothing < 50 -> R.string.pdf_medium; else -> R.string.pdf_smooth }), defaults.smoothing) {
                pens.configure(pens.current.copy(smoothing = it, feel = null))
            }
        }
        if (marker) {
            Text(stringResource(R.string.pdf_line_mode), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((mode, label) in listOf(MarkerMode.Hold to R.string.pdf_hold, MarkerMode.Auto to R.string.pdf_auto,
                    MarkerMode.Free to R.string.pdf_free)) {
                    FilterPill(
                        stringResource(label), pens.mode == mode,
                        { pens.configure(trigger = mode) }, Modifier.testTag("pdf-mode-$mode"),
                    )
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
        TextButton(pens::resetBrush, Modifier.testTag("pdf-reset-brush")) { Text(stringResource(R.string.pdf_reset_brush)) }
    }
}

@Composable
internal fun OptionSwitch(label: Int, value: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(value, change)
    }
}
