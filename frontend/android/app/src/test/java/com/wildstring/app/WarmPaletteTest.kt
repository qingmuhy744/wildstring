package com.wildstring.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.wildstring.app.ui.designsystem.ArtworkKind
import com.wildstring.app.ui.designsystem.WildStringColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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
                for (alpha in listOf(0f, WildStringColors.browseGlow, WildStringColors.detailGlow)) {
                    val surface = colors.primary.copy(alpha = alpha).compositeOver(base)
                    checkContrast(colors.onSurface, surface)
                    checkContrast(colors.onSurfaceVariant, surface)
                    // The hero and page glows sit behind the canvas. Elevated cards are opaque.
                    if (alpha == 0f || base == colors.surface || base == colors.background) {
                        checkContrast(colors.primary, surface)
                    }
                }
            }
            // Dynamic hero light is painted only on the page or detail card, never on raised controls.
            val tints = listOf(0, 0xffffff, 0xff0000, 0x00ff00, 0x0000ff).map { WildStringColors.artworkTint(it) } +
                "ABCDEF".map { WildStringColors.artwork(it.toString(), dark).light }
            for (base in listOf(colors.background, colors.surface)) {
                for (tint in tints) {
                    val surface = tint.copy(alpha = WildStringColors.detailGlow).compositeOver(base)
                    checkContrast(colors.onSurface, surface)
                    checkContrast(colors.onSurfaceVariant, surface)
                    checkContrast(colors.primary, surface)
                }
            }
            checkContrast(colors.onPrimaryContainer, colors.primaryContainer)
            checkContrast(colors.onPrimary, colors.primary)
        }
    }

    @Test fun artworkRemainsStableAcrossMediaAndUsesTheSameUnsignedHashAsWeb() {
        val clay = WildStringColors.artwork("B", dark = true)
        for (dark in listOf(false, true)) {
            val palettes = "BCDEFA".map { WildStringColors.artwork(it.toString(), dark) }
            assertEquals(6, palettes.map { it.light }.distinct().size)
            assertSame(clay, WildStringColors.artwork("album-0", dark, ArtworkKind.Favorites))
            assertSame(palettes[2], WildStringColors.artwork("album-0", dark))
            assertSame(palettes[3], WildStringColors.artwork("track-1", dark, ArtworkKind.Playlist))
            assertSame(palettes[0], WildStringColors.artwork("山海𠀀", dark, ArtworkKind.Audiobook))
            for (palette in palettes) {
                val diff = palette.ink.luminance() - palette.shade.luminance()
                assertTrue(if (dark) diff > 0 else diff < 0)
            }
        }
        assertEquals(Color(0xFFE88A67), clay.light)
        assertEquals(Color(0xFF7C3022), clay.shade)
    }
}
