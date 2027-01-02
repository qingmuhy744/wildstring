package com.wildstring.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.activity.compose.LocalActivity
import androidx.core.view.WindowCompat
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.*
import org.junit.Rule
import org.junit.Test

class ReaderModelSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun modesAndIndependentInstalls() {
        val dark = InstrumentationRegistry.getArguments().getString("auditTheme") == "dark"
        compose.setContent {
            val window = checkNotNull(LocalActivity.current).window
            val view = LocalView.current
            DisposableEffect(window) {
                val bars = WindowCompat.getInsetsController(window, view)
                val original = bars.isAppearanceLightStatusBars
                val navigation = bars.isAppearanceLightNavigationBars
                bars.isAppearanceLightStatusBars = !dark
                bars.isAppearanceLightNavigationBars = !dark
                onDispose {
                    bars.isAppearanceLightStatusBars = original
                    bars.isAppearanceLightNavigationBars = navigation
                }
            }
            CompositionLocalProvider(LocalDarkAppearance provides dark,
                LocalAndroidLayoutMode provides currentAndroidLayoutMode()) {
                MaterialTheme(colorScheme = if (dark) darkColors else lightColors, shapes = appShapes) {
                    // SettingsPage already reserves the navigation bar.
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow).statusBarsPadding()) {
                        WaveModelFixture()
                    }
                }
            }
        }
        fun tag(name: String) = compose.onNodeWithTag(name)
        val speech = "reader-model-speech"
        val translation = "reader-model-translation"
        compose.waitUntil(10_000) {
            tag("$speech-progress").isDisplayed() &&
                tag("$speech-progress").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current == 0.4f
        }
        for (mode in listOf("local", "worker", "auto")) {
            tag("reader-engine-$mode").performScrollTo().performClick().assertIsSelected()
        }
        for (source in listOf("modelscope", "huggingface", "server", "auto")) {
            tag("reader-source-$source").performScrollTo().performClick().assertIsSelected()
        }
        compose.onNodeWithText("kyoro1123/baybook", substring = true).assertDoesNotExist()
        auditShot("models", settle = true)
        tag("$speech-pause").performScrollTo().performClick()
        compose.waitUntil(5_000) { tag("$speech-paused").isDisplayed() }
        auditShot("models-paused", settle = true)
        tag("$speech-resume").performClick()
        compose.waitUntil(5_000) { tag("$speech-ready").isDisplayed() }
        tag("$translation-download").performScrollTo().performClick()
        compose.waitUntil(5_000) { tag("$translation-ready").isDisplayed() }
        tag("$speech-remove").performScrollTo().performClick()
        compose.waitUntil(5_000) { tag("$speech-download").isDisplayed() }
        tag("$translation-ready").assertExists()
    }
}
