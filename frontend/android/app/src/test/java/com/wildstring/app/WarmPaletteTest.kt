package com.wildstring.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.wildstring.app.ui.designsystem.WildStringColors
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmPaletteTest {
    @Test fun textRemainsLegibleAtTheBrightestPointOfTheGlow() {
        fun checkContrast(text: Color, surface: Color) {
            val a = text.luminance()
            val b = surface.luminance()
            val ratio = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
            assertTrue("$text on $surface has contrast $ratio", ratio >= 4.5f)
        }
        for (dark in listOf(false, true)) {
            val colors = WildStringColors.materialScheme(dark)
            for (base in listOf(colors.background, colors.surfaceContainerLow, colors.surface, colors.surfaceContainerHigh)) {
                for (alpha in listOf(0f, .06f, .08f)) {
                    val surface = colors.primary.copy(alpha = alpha).compositeOver(base)
                    checkContrast(colors.onSurface, surface)
                    checkContrast(colors.onSurfaceVariant, surface)
                    // The hero and page glows sit behind the canvas. Elevated cards are opaque.
                    if (alpha == 0f || base == colors.surface || base == colors.background) {
                        checkContrast(colors.primary, surface)
                    }
                }
            }
            checkContrast(colors.onPrimaryContainer, colors.primaryContainer)
            checkContrast(colors.onPrimary, colors.primary)
        }
        for (title in listOf("A", "B", "C", "D")) {
            val (paper, ink) = WildStringColors.paper(title)
            checkContrast(ink, paper)
        }
    }
}
