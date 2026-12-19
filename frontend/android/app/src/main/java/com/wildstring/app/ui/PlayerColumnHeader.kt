package com.wildstring.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal val PlayerColumnMaxWidth = 360.dp

@Composable
internal fun PlayerColumnHeader(
    modifier: Modifier = Modifier,
    navigation: @Composable () -> Unit,
    center: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) { navigation() }
        center?.invoke()
        Row(verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}
