package com.wildstring.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton as MaterialTextButton
import androidx.compose.material3.Shapes
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.designsystem.WildStringColors
import com.wildstring.app.ui.designsystem.WildStringShapes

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
        shape = WildStringShapes.control,
        colors = colors,
        contentPadding = contentPadding,
        content = content,
    )
}

internal val appShapes = Shapes(
    extraSmall = WildStringShapes.cover,
    small = WildStringShapes.compact,
    medium = WildStringShapes.control,
    large = WildStringShapes.panel,
    extraLarge = WildStringShapes.floatingPanel,
)

@Composable
internal fun tonalActionColors() = ButtonDefaults.filledTonalButtonColors(
    containerColor = MaterialTheme.colorScheme.primaryContainer,
    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
)

@Composable
internal fun destructiveOutlinedColors() = ButtonDefaults.outlinedButtonColors(
    contentColor = MaterialTheme.colorScheme.error,
)

@Composable
internal fun destructiveOutlinedBorder() = BorderStroke(
    1.dp,
    MaterialTheme.colorScheme.error.copy(alpha = 0.5f),
)

internal val lightColors = WildStringColors.materialScheme(dark = false)
internal val darkColors = WildStringColors.materialScheme(dark = true)

internal val SuccessColor: Color @Composable get() = WildStringColors.success(LocalDarkAppearance.current)
internal val WarnColor: Color @Composable get() = WildStringColors.warning(LocalDarkAppearance.current)
