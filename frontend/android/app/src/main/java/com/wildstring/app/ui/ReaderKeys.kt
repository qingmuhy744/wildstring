package com.wildstring.app.ui

import android.view.KeyEvent
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import com.wildstring.app.MainActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import com.wildstring.app.diagnostics.DiagnosticLog

/** Only the foreground shelf or reader overrides the music shortcut. */
@Composable
internal fun rememberBookFind(enabled: Boolean, open: () -> Unit): MutableState<Boolean> {
    val activity = LocalActivity.current as? MainActivity
    val pending = remember { mutableStateOf(false) }
    val show by rememberUpdatedState(open)
    if (enabled && activity != null) DisposableEffect(activity) {
        activity.onBookFind = { pending.value = true; show() }
        onDispose { activity.onBookFind = null }
    }
    return pending
}

// A bottom sheet can attach later than the shortcut that opened it.
@Composable
internal fun Modifier.focusOnFind(request: MutableState<Boolean>): Modifier {
    val focus = remember { FocusRequester() }
    if (request.value) LaunchedEffect(Unit) {
        focus.requestFocus()
        request.value = false
    }
    return focusRequester(focus)
}

internal fun KeyEvent.readerPageStep(): Int? {
    if (action != KeyEvent.ACTION_DOWN || !hasNoModifiers()) return null
    return when (keyCode) {
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> -1
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> 1
        else -> null
    }
}

@Composable
internal fun Modifier.readerPageKeys(enabled: Boolean, turn: (Int) -> Unit): Modifier {
    val requester = remember { FocusRequester() }
    LaunchedEffect(enabled) { if (enabled) requester.requestFocus() }
    return focusRequester(requester).onFocusChanged {
        if (DiagnosticLog.detailUntil.value != 0L) {
            DiagnosticLog.record("navigation", if (it.isFocused) "text_focused" else "text_unfocused")
        }
    }.onKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (DiagnosticLog.detailUntil.value != 0L && key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
            when (key.keyCode) {
                KeyEvent.KEYCODE_BACK -> DiagnosticLog.record("navigation", "text_back_down")
                KeyEvent.KEYCODE_ESCAPE -> DiagnosticLog.record("navigation", "text_escape_down")
            }
        }
        if (!enabled) return@onKeyEvent false
        val step = key.readerPageStep() ?: return@onKeyEvent false
        turn(step)
        true
    }
}
