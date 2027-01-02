package com.wildstring.app

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.data.*
import com.wildstring.app.ui.*
import com.wildstring.app.ui.designsystem.ReaderColors
import com.wildstring.app.ui.designsystem.WildStringColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class NaturalVoiceBarTest {
    @get:Rule val compose = createComposeRule()

    // x86 devices reject local speech before the model check. Supply that failure at the inference boundary.
    @Test fun missingModelAndRecovery() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dark = InstrumentationRegistry.getArguments().getString("auditTheme") == "dark"
        val paper = if (dark) ReaderColors.night else ReaderColors.warm
        val blocks = listOf(
            "渡口的灯刚熄，第一班船沿着旧桥缓缓驶来。",
            "我把这句话写在明信片的背面。雨点打湿了纸角，墨水在最后一个字上晕开。",
            "河面吹来的风掀开了信纸，又轻轻把它放下。等我再抬起头，船已经到了对岸。",
        ).mapIndexed { index, text -> BookBlock(index, "p", text, imageKey = null) }
        val compute = ReaderCompute(
            { error("Device only") }, "river", RequestOwner(null),
            speech = { _, _ -> throw OnDeviceUnavailable(OnDeviceUnavailable.Reason.MissingModel) },
            translate = { _, _ -> error("No translation") },
        )
        var ready by mutableStateOf(false)
        var managed = false
        var played = false
        var width by mutableStateOf(Dp.Unspecified)
        compose.setContent {
            val window = checkNotNull(LocalActivity.current).window
            LaunchedEffect(window, dark) {
                WindowCompat.enableEdgeToEdge(window)
                window.applySystemBarAppearance(dark)
            }
            val scope = rememberCoroutineScope()
            val settings = remember {
                BookVoiceSettings(compute, context.getSharedPreferences("voice-bar-test", Context.MODE_PRIVATE),
                    "river", ReaderEngine.Local, scope)
            }
            val narration = remember { ReaderNarration(context, scope, compute, settings, listOf(0)) { blocks } }
            LaunchedEffect(Unit) { narration.start(0, 1) }
            MaterialTheme(colorScheme = WildStringColors.materialScheme(dark), shapes = appShapes) {
                Box(Modifier.fillMaxSize().background(paper).systemBarsPadding(), contentAlignment = Alignment.BottomCenter) {
                    NaturalVoiceBar(
                        narration, settings.value, paper, speechModelReady = ready,
                        toggle = { played = true }, options = {}, openModels = { managed = true }, close = {},
                        modifier = Modifier.widthIn(max = width).testTag("voice-bar-area"),
                    )
                }
            }
        }
        val card = compose.onNodeWithTag("reader-narration")
        val manage = compose.onNodeWithTag("narration-manage-models")
        val play = compose.onNodeWithTag("narration-play")
        val follow = compose.onNodeWithTag("narration-follow")
        compose.waitUntil(5_000) { manage.isDisplayed() }
        compose.waitForKeyWindow(manage)
        compose.onAllNodesWithTag("reader-narration").assertCountEquals(1)
        val inside = hasAnyAncestor(hasTestTag("reader-narration"))
        compose.onNodeWithText(uiString(R.string.narration_no_model)).assert(inside)
        manage.assert(inside).assertIsEnabled()
        play.assertDoesNotExist()
        follow.assertDoesNotExist()
        val bounds = card.getBoundsInRoot()
        assertEquals(24f, (bounds.top - compose.onNodeWithTag("voice-bar-area").getBoundsInRoot().top).value, .5f)
        manage.performClick()
        assertTrue(managed)
        compose.runOnIdle { ready = true }
        manage.assertDoesNotExist()
        compose.onNodeWithTag("narration-error").assertDoesNotExist()
        for (size in listOf(390, 360, 320)) {
            compose.runOnIdle { width = size.dp }
            val controls = listOf("previous", "play", "next", "settings", "close").map {
                compose.onNodeWithTag("narration-$it").assertIsDisplayed().assertIsEnabled()
                    .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).getBoundsInRoot()
            }
            assertTrue(controls.zipWithNext().all { (a, b) -> a.right <= b.left && a.top == b.top })
            val options = compose.onNodeWithTag("narration-options").getBoundsInRoot()
            if (card.getBoundsInRoot().let { it.right - it.left } >= 343.dp) assertTrue(options.right <= controls.first().left)
        }
        play.performClick()
        assertTrue(played)
    }
}
