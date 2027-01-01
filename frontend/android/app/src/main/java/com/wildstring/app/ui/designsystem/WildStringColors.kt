package com.wildstring.app.ui.designsystem

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

/** Material surfaces and their inverse roles share the same two palettes. */
internal object WildStringColors {
    private val dayText = Color(0xFF22201D)
    private val nightText = Color(0xFFF4F1EC)
    private val daySubtle = Color(0xFFEBE6DE)
    private val nightSubtle = Color(0xFF272420)
    private val dayAccent = Color(0xFFAF4525)
    private val nightAccent = Color(0xFFF39270)
    private val nightBackground = Color(0xFF141311)

    class ArtworkPalette(val light: Color, val shade: Color, val ink: Color)

    // Web and Android share the order, UTF-16 hash and unsigned remainder.
    private val nightArt = listOf(
        ArtworkPalette(Color(0xFFE88A67), Color(0xFF7C3022), Color(0xFFFFF4EC)),
        ArtworkPalette(Color(0xFFE4A178), Color(0xFF4D2A2D), Color(0xFFFFF2E8)),
        ArtworkPalette(Color(0xFF77907A), Color(0xFF2D3930), Color(0xFFEBF2EC)),
        ArtworkPalette(Color(0xFF6D8F8B), Color(0xFF233033), Color(0xFFEAF4F2)),
        ArtworkPalette(Color(0xFF9F8A6E), Color(0xFF352E27), Color(0xFFF5EEE4)),
        ArtworkPalette(Color(0xFFC97B5D), Color(0xFF3A231E), Color(0xFFFCEFE6)),
    )
    private val dayArt = listOf(
        ArtworkPalette(Color(0xFFF7DFD2), Color(0xFFE5BDAB), Color(0xFF843D25)),
        ArtworkPalette(Color(0xFFF4DBD3), Color(0xFFDFBFB6), Color(0xFF76433E)),
        ArtworkPalette(Color(0xFFDFEAE0), Color(0xFFC2D4C4), Color(0xFF35523B)),
        ArtworkPalette(Color(0xFFDCEAE9), Color(0xFFBBD2D0), Color(0xFF2E504F)),
        ArtworkPalette(Color(0xFFF0E6D8), Color(0xFFD8CAB6), Color(0xFF5D4A35)),
        ArtworkPalette(Color(0xFFF6E2D6), Color(0xFFE1C1AD), Color(0xFF76432D)),
    )

    fun artwork(id: String, dark: Boolean, kind: ArtworkKind = ArtworkKind.Album): ArtworkPalette {
        if (kind == ArtworkKind.Favorites) return nightArt.first()
        val palettes = if (dark) nightArt else dayArt
        return palettes[(id.hashCode().toUInt() % palettes.size.toUInt()).toInt()]
    }

    const val browseGlow = .04f
    const val detailGlow = .08f

    fun artworkTint(rgb: Int): Color {
        val color = Color(rgb)
        val gray = (.30f * color.red + .59f * color.green + .11f * color.blue).coerceIn(.3f, .7f)
        return Color(color.red * .55f + gray * .45f, color.green * .55f + gray * .45f, color.blue * .55f + gray * .45f)
    }

    fun artworkEdge(dark: Boolean) = if (dark) Color(0xFFFFF8F0).copy(alpha = .10f) else dayText.copy(alpha = .09f)
    fun playerGlass(dark: Boolean) = if (dark) nightSubtle.copy(alpha = .95f) else Color(0xFFFFFCF7).copy(alpha = .95f)
    fun playerRim(dark: Boolean) = if (dark) nightText.copy(alpha = .24f) else dayText.copy(alpha = .12f)

    val audioBadge = nightBackground.copy(alpha = .68f)

    fun success(dark: Boolean) = if (dark) Color(0xFFB2C69A) else Color(0xFF496332)
    fun warning(dark: Boolean) = if (dark) Color(0xFFE5BD7C) else Color(0xFF80591E)

    fun materialScheme(dark: Boolean): ColorScheme {
        val base = if (dark) darkColorScheme() else lightColorScheme()
        val background = if (dark) nightBackground else Color(0xFFF8F6F2)
        val surface = if (dark) Color(0xFF1E1C19) else Color.White
        val subtle = if (dark) nightSubtle else daySubtle
        val text = if (dark) nightText else dayText
        val muted = if (dark) Color(0xFFB0A99F) else Color(0xFF655F57)
        val border = if (dark) Color(0xFF2B2824) else Color(0xFFE4DFD7)
        val accent = if (dark) nightAccent else dayAccent
        val onAccent = if (dark) Color(0xFF271A14) else Color(0xFFFFF9F5)
        val accentContainer = if (dark) Color(0xFF442D24) else Color(0xFFFBE8DE)
        val onAccentContainer = if (dark) Color(0xFFFFC8AE) else Color(0xFF8D351A)
        val danger = if (dark) Color(0xFFF2A392) else Color(0xFFA64027)
        return base.copy(
            primary = accent, onPrimary = onAccent,
            primaryContainer = accentContainer, onPrimaryContainer = onAccentContainer,
            secondary = muted, onSecondary = if (dark) dayText else surface,
            secondaryContainer = subtle, onSecondaryContainer = text,
            tertiary = accent, onTertiary = onAccent,
            tertiaryContainer = accentContainer, onTertiaryContainer = onAccentContainer,
            background = background, onBackground = text,
            surface = surface, onSurface = text, surfaceTint = Color.Transparent,
            surfaceVariant = subtle, onSurfaceVariant = muted,
            surfaceContainerLowest = if (dark) background else surface,
            surfaceContainerLow = if (dark) Color(0xFF191714) else Color(0xFFF1EEE8),
            surfaceContainer = surface,
            surfaceContainerHigh = subtle,
            surfaceContainerHighest = subtle,
            surfaceBright = if (dark) subtle else surface,
            surfaceDim = if (dark) background else subtle,
            outline = if (dark) Color(0xFF575048) else Color(0xFFC9C1B7),
            outlineVariant = border,
            inverseSurface = if (dark) daySubtle else nightSubtle,
            inverseOnSurface = if (dark) dayText else nightText,
            inversePrimary = if (dark) dayAccent else nightAccent,
            scrim = if (dark) Color.Black else nightBackground,
            error = danger, onError = onAccent,
            errorContainer = danger.copy(alpha = .12f).compositeOver(surface), onErrorContainer = danger,
        )
    }
}

/** Paper and annotation colours belong to the document, independent of the app theme. */
internal object ReaderColors {
    val night = Color(0xFF222424)
    val warm = Color(0xFFF5ECD9)
    val sage = Color(0xFFE2EBE6)
    val customPaperDefault = Color(0xFFEDE4D9)

    class Annotation(val highlight: Color, val accent: Color)

    val stone = Annotation(Color(0xFFD4C8BB), Color(0xFF8A7F72))
    val annotations = mapOf(
        "amber" to Annotation(Color(0xFFECCB84), Color(0xFFC58A1C)),
        "terracotta" to Annotation(Color(0xFFE1AD99), Color(0xFFBC5438)),
        "sage" to Annotation(Color(0xFFC1C8AA), Color(0xFF6C8052)),
        "stone" to stone,
    )

    fun opaqueRgb(rgb: Int) = Color(0xFF000000.toInt() or rgb)
}

/** Ink is persisted as RGB. Android Paint overlays use ARGB on the original PDF paper. */
internal object PdfColors {
    const val blackInk = 0x292824
    const val blueInk = 0x2455AB
    const val greenInk = 0x19734A
    const val redInk = 0xBE372B
    const val highlighter = 0xFFB400

    // Keep this order in sync with the localized pdf_colors array.
    val penColors = listOf(
        blackInk, blueInk, greenInk, redInk, 0x834B9F,
        highlighter, 0xF47421, 0x33C697, 0x4BBDF4, 0xFD70A6,
    )

    val notePaper = 0xFFFAF9F6.toInt()
    val lensFill = 0x17BC5438
    val lensStroke = 0x8CBC5438.toInt()
    val searchFill = 0x38BC5438
    val searchStroke = 0x99BC5438.toInt()
    val selectionBorder = 0xB3626457.toInt()
    val eraser = 0xFF665F59.toInt()
}
