package com.wildstring.app

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry

/** Opt-in evidence from synthetic test fixtures, collected via adb run-as. */
internal fun auditShot(name: String, settle: Boolean = false) {
    val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: return
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.waitForIdleSync()
    if (settle) instrumentation.uiAutomation.waitForIdle(650, 5_000)
    val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    instrumentation.targetContext.openFileOutput("$theme-$name.png", 0).use {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
    }
    bitmap.recycle()
}
