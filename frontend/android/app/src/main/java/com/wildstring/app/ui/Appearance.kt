package com.wildstring.app.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton as MaterialTextButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

internal val LocalDarkAppearance = staticCompositionLocalOf { true }

@Composable
internal fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    colors: ButtonColors = ButtonDefaults.textButtonColors(
        contentColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
    ),
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    MaterialTextButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors = colors,
        contentPadding = contentPadding,
        content = content,
    )
}

internal val appShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

internal val lightColors = lightColorScheme(
    primary = Color(0xFFAF4525), onPrimary = Color(0xFFFFF9F5),
    primaryContainer = Color(0xFFFBE8DE), onPrimaryContainer = Color(0xFF8D351A),
    secondary = Color(0xFF656565), onSecondary = Color.White,
    secondaryContainer = Color(0xFFF2F2F1), onSecondaryContainer = Color(0xFF202020),
    tertiary = Color(0xFFAF4525), onTertiary = Color(0xFFFFF9F5),
    tertiaryContainer = Color(0xFFFBE8DE), onTertiaryContainer = Color(0xFF8D351A),
    background = Color(0xFFFAFAFA), onBackground = Color(0xFF202020),
    surface = Color.White, onSurface = Color(0xFF202020), surfaceTint = Color.Transparent,
    surfaceVariant = Color(0xFFF2F2F1), onSurfaceVariant = Color(0xFF656565),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFAFAFA),
    surfaceContainer = Color.White, surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFF2F2F1),
    outline = Color(0xFF858585), outlineVariant = Color(0xFFE5E5E4),
    inverseSurface = Color(0xFF292929), inverseOnSurface = Color(0xFFF3F3F3),
    inversePrimary = Color(0xFFF39270),
)

internal val darkColors = darkColorScheme(
    primary = Color(0xFFF39270), onPrimary = Color(0xFF271A14),
    primaryContainer = Color(0xFF442D24), onPrimaryContainer = Color(0xFFFFC8AE),
    secondary = Color(0xFFB6B6B6), onSecondary = Color(0xFF202020),
    secondaryContainer = Color(0xFF292929), onSecondaryContainer = Color(0xFFF3F3F3),
    tertiary = Color(0xFFF39270), onTertiary = Color(0xFF271A14),
    tertiaryContainer = Color(0xFF442D24), onTertiaryContainer = Color(0xFFFFC8AE),
    background = Color(0xFF121212), onBackground = Color(0xFFF3F3F3),
    surface = Color(0xFF1D1D1D), onSurface = Color(0xFFF3F3F3), surfaceTint = Color.Transparent,
    surfaceVariant = Color(0xFF292929), onSurfaceVariant = Color(0xFFB6B6B6),
    surfaceContainerLowest = Color(0xFF121212), surfaceContainerLow = Color(0xFF171717),
    surfaceContainer = Color(0xFF1D1D1D), surfaceContainerHigh = Color(0xFF222222),
    surfaceContainerHighest = Color(0xFF292929),
    outline = Color(0xFF888888), outlineVariant = Color(0xFF373737),
    inverseSurface = Color(0xFFF2F2F1), inverseOnSurface = Color(0xFF202020),
    inversePrimary = Color(0xFFAF4525),
)

// DESIGN.md §3.1/§3.2 status colours (no Compose roles).
internal val SuccessColor: Color @Composable get() = if (LocalDarkAppearance.current) Color(0xFFB2C69A) else Color(0xFF496332)
internal val WarnColor: Color @Composable get() = if (LocalDarkAppearance.current) Color(0xFFE5BD7C) else Color(0xFF80591E)
