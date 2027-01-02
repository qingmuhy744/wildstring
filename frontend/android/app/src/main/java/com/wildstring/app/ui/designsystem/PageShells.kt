package com.wildstring.app.ui.designsystem

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.VerticalDivider
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wildstring.app.data.ArtworkPixels
import com.wildstring.app.ui.LocalDarkAppearance
import com.wildstring.app.ui.artworkSample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Draw over the page's opaque canvas, never blend with a previous navigation entry. */
@Composable
private fun Modifier.warmLight(accent: Color? = null): Modifier {
    val detail = accent != null
    val warm = accent ?: MaterialTheme.colorScheme.primary
    return drawWithCache {
        val radius = if (detail) maxOf(size.height, size.width * .88f)
            else minOf(size.height, size.width, 580.dp.toPx())
        val strength = if (detail) WildStringColors.detailGlow else WildStringColors.browseGlow
        val glow = Brush.radialGradient(
            colors = listOf(warm.copy(alpha = strength), warm.copy(alpha = 0f)),
            center = Offset(size.width * if (detail) .24f else .19f, 0f),
            radius = radius.coerceAtLeast(1f),
        )
        onDrawBehind { drawRect(glow) }
    }
}

@Composable
internal fun SearchButton(title: String, modifier: Modifier, onClick: () -> Unit) {
    OutlinedIconButton(onClick, modifier, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Icon(Icons.Default.Search, title)
    }
}

@Composable
internal fun PageHeader(
    title: String,
    modifier: Modifier = Modifier,
    search: @Composable RowScope.() -> Unit = {},
    action: @Composable () -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = WildStringSizes.phoneToolbar),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
    ) {
        Text(title, Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        search()
        action()
    }
}

@Composable
internal fun SectionHeader(
    title: String,
    count: Int?,
    modifier: Modifier = Modifier,
    action: @Composable () -> Unit = {},
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        Text(title, Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (count != null) Text(count.toString(), style = WildStringType.numeric(MaterialTheme.typography.labelLarge),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        action()
    }
}

@Composable
internal fun <T> SegmentedControl(
    options: List<Pair<T, String>>,
    selected: T,
    tag: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val track = if (fillWidth) Modifier.fillMaxWidth().height(IntrinsicSize.Min)
        else Modifier.horizontalScroll(rememberScrollState())
    Row(
        modifier.selectableGroup().clip(WildStringShapes.compact)
            .background(colors.surfaceContainerLow)
            .border(WildStringSizes.hairline, colors.outlineVariant, WildStringShapes.compact)
            .padding(horizontal = WildStringShapes.segmentInset)
            .then(track),
    ) {
        options.forEach { (key, text) ->
            val active = key == selected
            val segment = if (fillWidth) Modifier.weight(1f).fillMaxHeight() else Modifier
            Box(
                segment.testTag(tag(key)).selectable(active, role = Role.Tab) { onSelect(key) }
                    .heightIn(min = WildStringSizes.touchTarget)
                    .padding(vertical = 4.dp)
                    .background(when {
                        !active -> Color.Transparent
                        fillWidth -> colors.primary
                        LocalDarkAppearance.current -> colors.onSurface.copy(alpha = .14f)
                        else -> colors.surface
                    }, WildStringShapes.segment)
                    .sizeIn(minWidth = WildStringSizes.touchTarget, minHeight = 40.dp)
                    .padding(horizontal = if (fillWidth) WildStringSpacing.inline else WildStringSpacing.group),
                contentAlignment = Alignment.Center,
            ) {
                Text(text, style = MaterialTheme.typography.labelLarge,
                    color = when {
                        !active -> colors.onSurfaceVariant
                        fillWidth -> colors.onPrimary
                        else -> colors.onSurface
                    },
                    textAlign = if (fillWidth) TextAlign.Center else TextAlign.Unspecified,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    maxLines = if (fillWidth) Int.MAX_VALUE else 1)
            }
        }
    }
}

@Composable
internal fun ControlStrip(
    modifier: Modifier = Modifier,
    mode: @Composable () -> Unit,
    filters: @Composable RowScope.() -> Unit = {},
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
        mode()
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related, Alignment.End),
            verticalAlignment = Alignment.CenterVertically, content = filters)
    }
}

@Composable
internal fun BrowseShell(
    header: @Composable () -> Unit,
    controls: @Composable () -> Unit = {},
    showGlow: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxSize().then(if (showGlow) Modifier.warmLight() else Modifier)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
    ) {
        header()
        controls()
        content()
    }
}

@Composable
internal fun TwoPaneSplitShell(
    sidebarWidth: Dp?,
    modifier: Modifier = Modifier,
    sidebar: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(modifier) {
        if (sidebarWidth != null) {
            Box(Modifier.width(sidebarWidth).fillMaxHeight().background(colors.surfaceContainerLow)) { sidebar() }
            VerticalDivider(thickness = WildStringSizes.hairline, color = colors.outlineVariant)
        }
        Box(Modifier.weight(1f).fillMaxHeight().background(colors.background)) { content() }
    }
}

@Composable
internal fun DetailHeroShell(
    modifier: Modifier = Modifier,
    artworkId: String,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.((Bitmap?) -> Unit) -> Unit,
) {
    var source by remember(artworkId) { mutableStateOf<Bitmap?>(null) }
    val fallback = WildStringColors.artwork(artworkId, LocalDarkAppearance.current).light
    val tint = source?.let { image ->
        key(image) {
            produceState<Color?>(null) {
                value = withContext(Dispatchers.Default) {
                    val sample = image.artworkSample().filter { it ushr 24 >= 128 }
                    ArtworkPixels.dominant(sample)?.let(WildStringColors::artworkTint)
                }
            }.value
        }
    }
    Column(Modifier.fillMaxWidth().warmLight(tint ?: fallback).then(modifier), verticalArrangement = verticalArrangement) {
        content { source = it }
    }
}

@Composable
internal fun ProfileFootprintCard(
    name: String,
    avatar: @Composable () -> Unit,
    shortcuts: @Composable () -> Unit,
) {
    Surface(shape = WildStringShapes.panel, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(WildStringSpacing.section),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.section)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
                avatar()
                Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            shortcuts()
        }
    }
}
