package com.wildstring.app.ui.designsystem

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun searchFieldColors(
    container: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    focusedContainer: Color = container,
    border: Color = MaterialTheme.colorScheme.outlineVariant,
) = OutlinedTextFieldDefaults.colors(
    unfocusedContainerColor = container,
    focusedContainerColor = focusedContainer,
    unfocusedBorderColor = border,
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
internal fun FilterPill(
    label: String,
    active: Boolean,
    click: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    trailing: ImageVector? = null,
    trailingDescription: String? = null,
    fontFamily: FontFamily? = null,
    role: Role = Role.Checkbox,
    emphasized: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        selected = active,
        onClick = click,
        enabled = enabled,
        modifier = modifier.widthIn(min = WildStringSizes.touchTarget, max = 200.dp)
            .semantics { this.role = role }
            .alpha(if (enabled) 1f else 0.38f),
        shape = WildStringShapes.pill,
        color = when {
            !active -> colors.surfaceContainerLow
            emphasized -> colors.primary
            else -> colors.primaryContainer
        },
        contentColor = when {
            !active -> colors.onSurface
            emphasized -> colors.onPrimary
            else -> colors.onPrimaryContainer
        },
        border = if (active || emphasized) null else BorderStroke(WildStringSizes.hairline, colors.outlineVariant),
    ) {
        Row(
            Modifier.heightIn(min = WildStringSizes.filterChip).padding(horizontal = WildStringSpacing.group, vertical = WildStringSpacing.inline),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.inline, Alignment.CenterHorizontally),
        ) {
            if (leadingIcon != null) Icon(leadingIcon, null, Modifier.size(16.dp))
            Text(
                label, Modifier.weight(1f, fill = false),
                style = WildStringType.numeric(MaterialTheme.typography.labelLarge),
                fontFamily = fontFamily, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (trailing != null) Icon(trailing, trailingDescription, Modifier.size(16.dp))
        }
    }
}

/** Static placeholders reserve the space of the eventual content without a shimmer. */
@Composable
internal fun SkeletonBlock(modifier: Modifier, shape: Shape = WildStringShapes.cover) {
    Box(modifier.background(MaterialTheme.colorScheme.outlineVariant, shape))
}

private val SkeletonTextHeight = 14.dp

@Composable
internal fun SkeletonLine(modifier: Modifier = Modifier, widthFraction: Float = 1f) {
    SkeletonBlock(modifier.fillMaxWidth(widthFraction).height(SkeletonTextHeight), WildStringShapes.pill)
}
