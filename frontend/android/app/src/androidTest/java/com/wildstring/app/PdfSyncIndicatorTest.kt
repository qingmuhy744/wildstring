package com.wildstring.app

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.*
import java.io.File
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PdfSyncIndicatorTest {
    @get:Rule val compose = createComposeRule()

    private fun advanceFrames(totalMs: Long, stepMs: Long = 16L, onFrame: () -> Unit = {}) {
        var elapsed = 0L
        while (elapsed < totalMs) {
            compose.mainClock.advanceTimeBy(stepMs)
            elapsed += stepMs
            onFrame()
        }
    }

    private fun iconPixelDiffCount(a: Bitmap, b: Bitmap): Int {
        require(a.width == b.width && a.height == b.height)
        var diff = 0
        for (y in 0 until a.height) {
            for (x in 0 until a.width) {
                val pa = a.getPixel(x, y)
                val pb = b.getPixel(x, y)
                if (abs(AndroidColor.red(pa) - AndroidColor.red(pb)) +
                    abs(AndroidColor.green(pa) - AndroidColor.green(pb)) +
                    abs(AndroidColor.blue(pa) - AndroidColor.blue(pb)) > 18
                ) {
                    diff++
                }
            }
        }
        return diff
    }

    private fun meanForegroundRgb(bitmap: Bitmap, bg: Int): Triple<Float, Float, Float> {
        val br = AndroidColor.red(bg)
        val bgc = AndroidColor.green(bg)
        val bb = AndroidColor.blue(bg)
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f
        var count = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                val p = bitmap.getPixel(x, y)
                val r = AndroidColor.red(p)
                val g = AndroidColor.green(p)
                val b = AndroidColor.blue(p)
                val dist = abs(r - br) + abs(g - bgc) + abs(b - bb)
                if (dist > 65) {
                    sumR += r
                    sumG += g
                    sumB += b
                    count++
                }
            }
        }
        assertTrue("Expected visible foreground icon pixels (count=$count)", count > 20)
        return Triple(sumR / count, sumG / count, sumB / count)
    }

    @Test fun syncIndicatorTransitionsRotateStayPutAndInterruptCleanly() {
        var pending by mutableStateOf(false)
        var problem by mutableStateOf<Int?>(null)
        var visual by mutableStateOf(PdfSyncVisual.Idle)
        var clicks = 0
        val darkBg = AndroidColor.rgb(0x21, 0x1E, 0x1B)

        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalDarkAppearance provides true) {
                    MaterialTheme(colorScheme = classicDarkColors) {
                        Surface(color = Color(0xFF211E1B)) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(8.dp)) {
                                Text("5 / 1201", Modifier.testTag("pdf-sync-sibling"))
                                PdfSyncIndicator(
                                    hasPending = pending,
                                    problemLabel = problem,
                                    motionAllowed = true,
                                    onProblemClick = { clicks++ },
                                    syncedHoldMs = 400L,
                                    onVisualChange = { visual = it },
                                )
                            }
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(PdfSyncVisual.Idle, visual)
            compose.onNodeWithTag("pdf-sync").assertIsNotEnabled()
            val idleRgb = meanForegroundRgb(compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap(), darkBg)
            assertTrue("Idle icon must stay neutral, got $idleRgb", idleRgb.second - idleRgb.first < 8f)

            val iconEdges = mutableListOf<Float>()
            val siblingEdges = mutableListOf<Float>()
            fun sampleBounds() {
                iconEdges.add(compose.onNodeWithTag("pdf-sync").fetchSemanticsNode().boundsInRoot.left)
                siblingEdges.add(compose.onNodeWithTag("pdf-sync-sibling").fetchSemanticsNode().boundsInRoot.right)
            }

            // Idle -> Syncing (spins and stays put)
            pending = true
            advanceFrames(320L, onFrame = ::sampleBounds)
            assertEquals(PdfSyncVisual.Syncing, visual)
            val spinA = compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap()
            val spinRgb = meanForegroundRgb(spinA, darkBg)
            assertTrue("Syncing icon should be warm amber (#E5BD7C), got $spinRgb", spinRgb.first > spinRgb.second && spinRgb.second > spinRgb.third)
            advanceFrames(300L, onFrame = ::sampleBounds)
            val spinB = compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap()
            assertTrue("Syncing icon must visibly rotate across frames", iconPixelDiffCount(spinA, spinB) > 25)

            // Syncing -> JustSynced (sage green hold)
            pending = false
            advanceFrames(300L, onFrame = ::sampleBounds)
            assertEquals(PdfSyncVisual.JustSynced, visual)
            val greenRgb = meanForegroundRgb(compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap(), darkBg)
            assertTrue("JustSynced icon should be sage green (#B2C69A), got $greenRgb", greenRgb.second > greenRgb.first + 8f && greenRgb.second > greenRgb.third + 15f)

            // Interrupt JustSynced before hold expires -> returns to Syncing and cancels timer
            pending = true
            advanceFrames(600L, onFrame = ::sampleBounds)
            assertEquals(PdfSyncVisual.Syncing, visual)

            // Syncing -> JustSynced -> Idle after hold expires
            pending = false
            advanceFrames(300L, onFrame = ::sampleBounds)
            assertEquals(PdfSyncVisual.JustSynced, visual)
            advanceFrames(700L, onFrame = ::sampleBounds)
            assertEquals(PdfSyncVisual.Idle, visual)
            val settledRgb = meanForegroundRgb(compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap(), darkBg)
            assertTrue("Settled Idle icon must fade back to neutral grey, got $settledRgb", settledRgb.second - settledRgb.first < 10f)

            // Failed state is coral-red and clickable
            problem = R.string.pdf_pending
            advanceFrames(300L, onFrame = ::sampleBounds)
            assertEquals(PdfSyncVisual.Failed, visual)
            val errRgb = meanForegroundRgb(compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap(), darkBg)
            assertTrue("Failed icon should be coral-red (#F2A392), got $errRgb", errRgb.first > errRgb.second + 25f && errRgb.first > errRgb.third + 25f)
            compose.onNodeWithTag("pdf-sync").assertIsEnabled().performClick()
            assertEquals(1, clicks)

            val drift = MotionAssertions.staysPut("pdf-sync left", iconEdges) +
                MotionAssertions.staysPut("pdf-sync-sibling right", siblingEdges)
            assertTrue("Sync slot must never shift adjacent layout: $drift", drift.isEmpty())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun reducedMotionSnapsInOneFrameAndDoesNotSpin() {
        var pending by mutableStateOf(false)
        var visual by mutableStateOf(PdfSyncVisual.Idle)
        val darkBg = AndroidColor.rgb(0x21, 0x1E, 0x1B)

        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalDarkAppearance provides true) {
                    MaterialTheme(colorScheme = classicDarkColors) {
                        Surface(color = Color(0xFF211E1B)) {
                            PdfSyncIndicator(
                                hasPending = pending,
                                problemLabel = null,
                                motionAllowed = false,
                                onProblemClick = {},
                                syncedHoldMs = 400L,
                                onVisualChange = { visual = it },
                            )
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(PdfSyncVisual.Idle, visual)

            // Syncing snaps immediately and stays strictly still
            pending = true
            compose.mainClock.advanceTimeByFrame()
            assertEquals(PdfSyncVisual.Syncing, visual)
            val a = compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap()
            val amberRgb = meanForegroundRgb(a, darkBg)
            assertTrue("Reduced motion should snap to amber immediately, got $amberRgb", amberRgb.first - amberRgb.third > 40f && amberRgb.first > amberRgb.second)
            advanceFrames(300L)
            val b = compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap()
            assertEquals("Reduced motion must not rotate Sync icon", 0, iconPixelDiffCount(a, b))

            // JustSynced snaps to sage green immediately, then back to Idle after hold
            pending = false
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            assertEquals(PdfSyncVisual.JustSynced, visual)
            val greenRgb = meanForegroundRgb(compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap(), darkBg)
            assertTrue("Reduced motion should snap to sage green immediately, got $greenRgb", greenRgb.second > greenRgb.first + 8f)
            advanceFrames(500L)
            assertEquals(PdfSyncVisual.Idle, visual)
            val idleRgb = meanForegroundRgb(compose.onNodeWithTag("pdf-sync").captureToImage().asAndroidBitmap(), darkBg)
            assertTrue("Reduced motion should snap back to neutral grey, got $idleRgb", idleRgb.second - idleRgb.first < 8f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun capturesLightAndDarkFourStateStrip() {
        var triggerDone by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                Column(Modifier.testTag("pdf-sync-preview").background(Color(0xFF181614))) {
                    listOf(true, false).forEach { dark ->
                        val scheme = if (dark) classicDarkColors else classicLightColors
                        val barColor = scheme.surface
                        CompositionLocalProvider(LocalDarkAppearance provides dark) {
                            MaterialTheme(colorScheme = scheme) {
                                Surface(color = barColor, modifier = Modifier.width(360.dp)) {
                                    Column {
                                        Row(
                                            Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                if (dark) "Dark" else "Light",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = scheme.onSurfaceVariant,
                                                modifier = Modifier.width(44.dp),
                                            )
                                            PdfSyncIndicator(true, null, true, {}, Modifier, 60_000L)
                                            PdfSyncIndicator(triggerDone, null, true, {}, Modifier, 60_000L)
                                            PdfSyncIndicator(false, null, true, {}, Modifier, 60_000L)
                                            PdfSyncIndicator(false, R.string.pdf_pending, true, {}, Modifier, 60_000L)
                                        }
                                        HorizontalDivider(color = scheme.outlineVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            triggerDone = false
            advanceFrames(420L)
            val image = compose.onNodeWithTag("pdf-sync-preview").captureToImage().asAndroidBitmap()
            val run = InstrumentationRegistry.getInstrumentation()
            val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
                ?: run.targetContext.getExternalFilesDir(null)!!
            output.mkdirs()
            File(output, "pdf-sync-states.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
