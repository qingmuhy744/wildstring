package com.wildstring.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.wildstring.app.R
import com.wildstring.app.ui.designsystem.WildStringShapes

private val MusicPlayMode.icon get() = when (this) {
    MusicPlayMode.Sequential -> Icons.AutoMirrored.Filled.PlaylistPlay
    MusicPlayMode.RepeatAll -> Icons.Default.Repeat
    MusicPlayMode.RepeatOne -> Icons.Default.RepeatOne
    MusicPlayMode.Shuffle -> Icons.Default.Shuffle
}

@Composable
internal fun PlaybackModeButton(vm: MusicViewModel, state: MusicState, phone: Boolean) {
    val current = MusicPlayMode.from(state.repeatMode, state.shuffle)
    val active = current != MusicPlayMode.Sequential
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.play_mode_change)
    val tint = if (active) colors.primary else colors.onSurfaceVariant
    val cycle = tactile(vm::cycleMode)
    if (!phone) {
        IconButton(cycle, Modifier.semantics { selected = active }) {
            Icon(if (active) current.icon else Icons.Default.Repeat, label, tint = tint)
        }
        return
    }

    val feedback = LocalTactileFeedback.current
    val name = stringResource(current.label)
    val choose = stringResource(R.string.play_mode_choose)
    var preview by remember(current) { mutableStateOf<Int?>(null) }
    var choices by remember(current) { mutableStateOf(false) }
    val open = { choices = true }
    Box {
        IconButton(cycle, Modifier.catalogInput(open, Modifier).semantics {
            stateDescription = name
            onLongClick(choose) { open(); true }
        }.pointerInput(current) {
            val step = 26.dp.toPx()
            val margin = 3.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                feedback(TactileKind.DragStart)
                var index = 0
                var moved = false
                preview = 0
                try {
                    while (true) {
                        // Own the release before IconButton can interpret it as a tap.
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                            ?: break
                        if (change.isConsumed || change.id != down.id) break
                        change.consume()
                        val distance = change.position.x - down.position.x
                        val previous = index
                        while (index < MusicPlayMode.entries.lastIndex && distance >= (index + .5f) * step + margin) index++
                        while (index > 0 && distance <= (index - .5f) * step - margin) index--
                        if (index != previous) {
                            moved = true
                            preview = index
                            feedback(TactileKind.ScrollTick)
                        }
                        if (!change.pressed) {
                            if (!moved) open() else if (index != 0) vm.setPlaybackMode(current.advance(index))
                            break
                        }
                    }
                } finally {
                    preview = null
                }
            }
        }) { Icon(current.icon, label, tint = tint) }

        val index = preview
        if (index != null || choices) {
            val gap = with(LocalDensity.current) { 40.dp.roundToPx() }
            val position = remember(gap) {
                object : PopupPositionProvider {
                    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
                        IntOffset(maxOf(anchorBounds.left, (windowSize.width - popupContentSize.width) / 2),
                            anchorBounds.center.y - gap - popupContentSize.height)
                }
            }
            Popup(position, onDismissRequest = { choices = false }, properties = PopupProperties(focusable = choices)) {
                Surface(shape = WildStringShapes.modePicker, shadowElevation = 3.dp) {
                    if (index != null) ModePreview(current.advance(index), index)
                    else Row(Modifier.testTag("mode-options").selectableGroup().padding(horizontal = WildStringShapes.modeInset)) {
                        MusicPlayMode.entries.forEach { mode ->
                            val selected = mode == current
                            Box(Modifier.size(48.dp).clip(WildStringShapes.modeOption)
                                .selectable(selected, role = Role.RadioButton, onClick = {
                                    choices = false
                                    if (!selected) {
                                        feedback(TactileKind.Select)
                                        vm.setPlaybackMode(mode)
                                    }
                                }).padding(WildStringShapes.modeInset)
                                .then(if (selected) Modifier.background(colors.primaryContainer, WildStringShapes.modeOption) else Modifier),
                                contentAlignment = Alignment.Center) {
                                Icon(mode.icon, stringResource(mode.label), tint = if (selected) colors.primary else colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModePreview(mode: MusicPlayMode, index: Int) {
    val accent = MaterialTheme.colorScheme.primary
    Column(Modifier.testTag("mode-preview").widthIn(min = 116.dp).heightIn(min = 48.dp)
        .padding(horizontal = 12.dp, vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(mode.icon, null, Modifier.size(20.dp), tint = accent)
            Text(stringResource(mode.label), color = accent, style = MaterialTheme.typography.labelLarge)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(MusicPlayMode.entries.size) {
                Box(Modifier.size(9.dp, 3.dp).background(if (index == it) accent else MaterialTheme.colorScheme.outlineVariant, WildStringShapes.pill))
            }
        }
    }
}
