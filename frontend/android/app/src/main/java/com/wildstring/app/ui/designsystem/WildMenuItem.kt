package com.wildstring.app.ui.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun WildMenuItem(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    selected: Boolean? = null,
    enabled: Boolean = true,
    detail: String? = null,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(label, style = WildStringType.numeric(LocalTextStyle.current)) },
        leadingIcon = icon?.let { { Icon(it, null, Modifier.size(20.dp)) } },
        trailingIcon = if (selected != null || detail != null) {
            {
                Row(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related), verticalAlignment = Alignment.CenterVertically) {
                    if (detail != null) Text(detail, style = WildStringType.numeric(MaterialTheme.typography.labelMedium))
                    if (selected == true) Icon(Icons.Default.Check, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        } else null,
        modifier = if (selected == null) modifier else modifier.semantics { this.selected = selected },
        enabled = enabled,
        onClick = onClick,
    )
}
