package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.graphics.vector.ImageVector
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

private val colors = listOf(0x292824, 0x2455AB, 0x19734A, 0xBE372B, 0x834B9F,
    0xFFB400, 0xF47421, 0x33C697, 0x4BBDF4, 0xFD70A6)

@Composable
internal fun PdfToolbox(pens: PdfPens, ink: PdfInkState) {
    BackHandler(pens.settings) { pens.settings = false }
    BoxWithConstraints(Modifier.fillMaxSize().padding(12.dp)) {
        val density = LocalDensity.current
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val rail = 56.dp
        val freeX = (width - with(density) { rail.roundToPx() }).coerceAtLeast(1)
        val expanded = !pens.collapsed
        val barHeight = with(density) { (if (expanded) 346.dp else rail).roundToPx() }
        val freeY = (height - barHeight).coerceAtLeast(1)
        val x = (pens.x * freeX).roundToInt()
        val y = (pens.y * freeY).roundToInt()
        val drag = Modifier.pointerInput(freeX, freeY) {
            detectDragGestures { change, delta ->
                change.consume()
                pens.x = (pens.x + delta.x / freeX).coerceIn(0f, 1f)
                pens.y = (pens.y + delta.y / freeY).coerceIn(0f, 1f)
            }
        }
        val scheme = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.offset { IntOffset(x, y) }.width(rail).testTag("pdf-tools"),
            shape = RoundedCornerShape(24.dp), color = scheme.surfaceContainerHigh,
            shadowElevation = 3.dp,
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                val label = if (expanded) R.string.pdf_collapse else R.string.pdf_expand
                IconButton({
                    // Keep the handle under the same finger when folding the rail.
                    val targetHeight = with(density) { (if (expanded) rail else 346.dp).roundToPx() }
                    pens.y = (y.toFloat() / (height - targetHeight).coerceAtLeast(1)).coerceIn(0f, 1f)
                    pens.collapsed = expanded
                    pens.settings = false
                }, drag.testTag("pdf-handle")) {
                    if (expanded) Icon(Icons.Default.DragHandle, stringResource(label))
                    else Icon(Icons.Default.Edit, stringResource(label))
                }
                if (expanded) {
                    @Composable
                    fun tool(id: String, name: Int, icon: ImageVector?) {
                        val selected = pens.tool == id
                        val modifier = Modifier.size(48.dp).testTag("pdf-$id").clip(CircleShape)
                            .background(if (selected) scheme.primaryContainer else Color.Transparent)
                            .selectable(selected, role = Role.Button) {
                                if (id == "eraser") pens.settings = false
                                else if (selected) pens.settings = !pens.settings
                                pens.tool = id
                            }
                        val description = stringResource(name)
                        val tint = if (selected) scheme.onPrimaryContainer else scheme.onSurface
                        Box(modifier, contentAlignment = Alignment.Center) {
                            if (icon != null) Icon(icon, description, tint = tint)
                            else Canvas(Modifier.size(24.dp).semantics { contentDescription = description }) {
                                val w = 2.dp.toPx()
                                val a = Offset(size.width * .3f, size.height * .72f)
                                val b = Offset(size.width * .78f, size.height * .24f)
                                drawLine(tint, a, b, 11.dp.toPx())
                                drawLine(if (selected) scheme.primaryContainer else scheme.surfaceContainerHigh,
                                    a, a + (b - a) * .38f, 7.dp.toPx())
                                drawLine(tint, Offset(4.dp.toPx(), 21.dp.toPx()), Offset(21.dp.toPx(), 21.dp.toPx()), w)
                            }
                        }
                    }
                    tool("pen", R.string.pdf_pen, Icons.Default.Edit)
                    tool("marker", R.string.pdf_marker, Icons.Default.BorderColor)
                    tool("eraser", R.string.pdf_eraser, null)
                    HorizontalDivider(Modifier.width(28.dp))
                    IconButton(ink::undo, enabled = ink.canUndo) {
                        Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.pdf_undo))
                    }
                    IconButton(ink::redo, enabled = ink.canRedo) {
                        Icon(Icons.AutoMirrored.Filled.Redo, stringResource(R.string.pdf_redo))
                    }
                    HorizontalDivider(Modifier.width(28.dp))
                    IconButton({
                        if (pens.tool == "eraser") pens.tool = "pen"
                        pens.settings = !pens.settings
                    }, Modifier.testTag("pdf-settings")) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.Tune, stringResource(R.string.pdf_settings))
                            Box(Modifier.size(22.dp, 4.dp).background(Color(0xff000000.toInt() or pens.current.color), CircleShape))
                        }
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
private fun PdfOptions(pens: PdfPens) {
    val marker = pens.tool == "marker"
    val brush = pens.current
    val ink = MaterialTheme.colorScheme.onSurface
    val names = stringArrayResource(R.array.pdf_colors)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(if (marker) R.string.pdf_marker else R.string.pdf_pen),
                Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            IconButton({ pens.settings = false }, Modifier.testTag("pdf-close-options")) {
                Icon(Icons.Default.Close, stringResource(R.string.close))
            }
        }
        for (row in 0..1) Row {
            for (i in row * 5 until row * 5 + 5) {
                val selected = brush.color == colors[i]
                val name = names[i]
                Canvas(Modifier.size(48.dp).clip(CircleShape).testTag("pdf-color-$i")
                    .selectable(selected, role = Role.RadioButton) { pens.configure(brush.copy(color = colors[i])) }
                    .semantics { contentDescription = name }) {
                    drawCircle(Color(0xff000000.toInt() or colors[i]), 12.dp.toPx())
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
