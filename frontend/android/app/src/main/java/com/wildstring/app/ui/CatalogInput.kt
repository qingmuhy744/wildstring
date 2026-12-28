package com.wildstring.app.ui

import android.view.KeyEvent
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.core.view.ViewCompat

/** Keep results and scroll position while the IME is still revising a word. */
@Composable
internal fun TextFieldState.committedQuery(): String {
    var committed by remember(this) { mutableStateOf("") }
    if (composition != null) return committed
    val query = text.toString()
    SideEffect { committed = query }
    return query
}

/** Key handlers precede the focus target. Mouse presses reach the innermost link first. */
internal fun Modifier.catalogInput(menu: () -> Unit, primary: Modifier, enabled: Boolean = true): Modifier {
    if (!enabled) return then(primary)
    return onKeyEvent { event ->
        val key = event.nativeKeyEvent
        val shortcut = when (key.keyCode) {
            KeyEvent.KEYCODE_MENU -> key.hasNoModifiers()
            KeyEvent.KEYCODE_F10 -> key.hasModifiers(KeyEvent.META_SHIFT_ON)
            else -> false
        }
        if (shortcut && key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) menu()
        shortcut
    }.then(primary).pointerHoverIcon(PointerIcon.Hand).pointerInput(menu) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type != PointerEventType.Press || !event.buttons.isSecondaryPressed) continue
                val change = event.changes.firstOrNull() ?: continue
                if (!change.isConsumed && change.type == PointerType.Mouse) {
                    change.consume()
                    menu()
                }
            }
        }
    }
}

// ModalBottomSheet is a separate window, so MainActivity cannot handle its Escape key.
@Composable
internal fun CatalogSheetEscape(close: () -> Unit) {
    val view = LocalView.current
    val dismiss by rememberUpdatedState(close)
    DisposableEffect(view) {
        val listener = ViewCompat.OnUnhandledKeyEventListenerCompat { _, key ->
            val escape = key.keyCode == KeyEvent.KEYCODE_ESCAPE && key.hasNoModifiers()
            if (escape && key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) dismiss()
            escape
        }
        ViewCompat.addOnUnhandledKeyEventListener(view, listener)
        onDispose { ViewCompat.removeOnUnhandledKeyEventListener(view, listener) }
    }
}
