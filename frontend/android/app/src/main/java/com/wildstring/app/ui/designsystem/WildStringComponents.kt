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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun searchFieldColors(
    container: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    focusedContainer: Color = container,
    border: Color = Color.Transparent,
) = OutlinedTextFieldDefaults.colors(
    unfocusedContainerColor = container,
    focusedContainerColor = focusedContainer,
    unfocusedBorderColor = border,
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
internal fun CatalogChip(
    label: String,
    active: Boolean,
    click: () -> Unit,
    modifier: Modifier,
    mode: Boolean = false,
    trailing: ImageVector? = null,
    trailingDescription: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = click,
        modifier = modifier.widthIn(min = WildStringSizes.touchTarget, max = 200.dp).semantics {
            if (mode) role = Role.Tab
            selected = active
        },
        shape = WildStringShapes.pill,
        color = if (!active) colors.surfaceContainerLow else if (mode) colors.onSurface else colors.primaryContainer,
        contentColor = if (!active) colors.onSurface else if (mode) colors.surface else colors.onPrimaryContainer,
        border = if (active) null else BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(
            Modifier.heightIn(min = WildStringSizes.filterChip).padding(horizontal = WildStringSpacing.group, vertical = WildStringSpacing.inline),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.inline, Alignment.CenterHorizontally),
        ) {
            Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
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
