package com.wildstring.app.ui

import android.view.KeyEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.formatTime
import com.wildstring.app.ui.designsystem.WildStringSizes

/**
 * See docs/design/player.md for seek preview, cancellation and accessibility requirements.
 * Values and range are in milliseconds. A null preview cancels the drag without seeking.
 */
@Composable internal fun PlaybackSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    bufferedValue: Float = valueRange.start,
    segmentAt: ((Long) -> Int)? = null,
    onValueChange: (Float?) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    val feedback = LocalTactileFeedback.current
    val accent = MaterialTheme.colorScheme.primary
    val played = MaterialTheme.colorScheme.tertiary
    val track = MaterialTheme.colorScheme.outlineVariant
    val buffer = accent.copy(alpha = 0.28f)
    val thumbFill = MaterialTheme.colorScheme.onPrimary.copy(alpha = if (enabled) 1f else 0.6f)
    val thumbStroke = if (enabled) accent else MaterialTheme.colorScheme.onSurfaceVariant
    val currentValue = value.coerceIn(valueRange)
    val latestValue by rememberUpdatedState(currentValue)
    val preview by rememberUpdatedState(onValueChange)
    val finish by rememberUpdatedState(onValueChangeFinished)
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-6f)
    val fraction = (currentValue - valueRange.start) / span
    val bufferedFraction = ((bufferedValue - valueRange.start) / span).coerceIn(0f, 1f)
    val label = stringResource(R.string.playback_progress_label)
    val time = stringResource(R.string.playback_progress_time, formatTime(currentValue.toLong()), formatTime(valueRange.endInclusive.toLong()))
    fun valueAt(x: Float, width: Float): Float =
        valueRange.start + (x / width).coerceIn(0f, 1f) * span
    fun previewValue(from: Float, target: Float) {
        if (segmentAt != null && segmentAt(from.toLong()) != segmentAt(target.toLong())) feedback(TactileKind.Select)
        preview(target)
    }
    fun commitValue(target: Float) {
        previewValue(latestValue, target)
        finish()
    }
    var focused by remember { mutableStateOf(false) }
    val gestureModifier = if (!enabled) Modifier
    else Modifier
        .onKeyEvent { key ->
            val event = key.nativeKeyEvent
            if (!event.hasNoModifiers()) return@onKeyEvent false
            val step = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -5_000f
                KeyEvent.KEYCODE_DPAD_RIGHT -> 5_000f
                else -> return@onKeyEvent false
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                val target = (currentValue + step).coerceIn(valueRange)
                if (target != currentValue) commitValue(target)
                else if (event.repeatCount == 0) feedback(TactileKind.Reject)
            }
            true
        }
        .onFocusChanged { focused = it.isFocused }
        .focusable()
        .pointerInput(valueRange, segmentAt, feedback) {
            detectTapGestures { offset -> commitValue(valueAt(offset.x, size.width.toFloat())) }
        }
        .pointerInput(valueRange, segmentAt, feedback) {
            // Whole books use real chapter boundaries in place of the evenly spaced detents.
            fun detent(x: Float) = ((x / size.width).coerceIn(0f, 1f) * 20).toInt()
            var previous = 0f
            detectHorizontalDragGestures(
                onDragStart = { offset ->
                    previous = valueAt(offset.x, size.width.toFloat())
                    previewValue(latestValue, previous)
                },
                onDragCancel = { preview(null) },
                onDragEnd = { finish() },
            ) { change, _ ->
                change.consume()
                if (segmentAt == null && detent(change.previousPosition.x) != detent(change.position.x)) feedback(TactileKind.ScrollTick)
                val target = valueAt(change.position.x, size.width.toFloat())
                previewValue(previous, target)
                previous = target
            }
        }
    Box(modifier.height(WildStringSizes.touchTarget).fillMaxWidth().semantics {
        contentDescription = label
        stateDescription = time
        progressBarRangeInfo = ProgressBarRangeInfo(currentValue, valueRange)
        if (enabled) {
            setProgress { requested ->
                val target = requested.coerceIn(valueRange)
                if (target == currentValue) false
                else {
                    commitValue(target)
                    true
                }
            }
        } else {
            disabled()
        }
    }.then(gestureModifier)) {
        Canvas(Modifier.matchParentSize()) {
            val trackHeight = 5.dp.toPx()
            val thumbRadius = 7.dp.toPx()
            val midY = size.height / 2f
            val left = thumbRadius
            val right = size.width - thumbRadius
            val pin = left + (right - left) * fraction
            val bufferPin = left + (right - left) * bufferedFraction
            drawRoundRect(track, Offset(left, midY - trackHeight / 2f), androidx.compose.ui.geometry.Size(right - left, trackHeight), CornerRadius(trackHeight / 2f, trackHeight / 2f))
            if (bufferPin > left) {
                drawRoundRect(buffer, Offset(left, midY - trackHeight / 2f), androidx.compose.ui.geometry.Size(bufferPin - left, trackHeight), CornerRadius(trackHeight / 2f, trackHeight / 2f))
            }
            if (pin > left) {
                drawRoundRect(played, Offset(left, midY - trackHeight / 2f), androidx.compose.ui.geometry.Size(pin - left, trackHeight), CornerRadius(trackHeight / 2f, trackHeight / 2f))
            }
            if (enabled && focused) {
                drawCircle(accent.copy(alpha = .22f), thumbRadius + 6.dp.toPx(), Offset(pin, midY))
            }
            drawCircle(thumbFill, thumbRadius, Offset(pin, midY))
            drawCircle(thumbStroke, thumbRadius, Offset(pin, midY), style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
        }
    }
}
