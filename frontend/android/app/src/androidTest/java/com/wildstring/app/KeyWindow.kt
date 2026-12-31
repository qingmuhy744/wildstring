package com.wildstring.app

import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.ComposeTestRule

// Semantics may be ready while a closing dialog still owns hardware input.
// Use the target's own Android window, including panes and nested dialogs.
internal fun ComposeTestRule.waitForKeyWindow(target: SemanticsNodeInteraction) {
    val view = (target.fetchSemanticsNode().root as ViewRootForTest).view
    waitUntil(5_000) {
        runOnUiThread { view.isAttachedToWindow && view.isShown && view.hasWindowFocus() }
    }
}
