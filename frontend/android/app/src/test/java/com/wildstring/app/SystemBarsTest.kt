package com.wildstring.app

import android.app.Activity
import android.app.Application
import com.wildstring.app.ui.applySystemBarAppearance
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class SystemBarsTest {
    @Test fun themeChangesClearNavigationBarScrim() {
        Robolectric.buildActivity(Activity::class.java).setup().use { activity ->
            val window = activity.get().window
            for (dark in listOf(false, true, false)) {
                window.isNavigationBarContrastEnforced = true
                window.applySystemBarAppearance(dark)
                assertFalse(window.isNavigationBarContrastEnforced)
            }
        }
    }
}
