package com.wildstring.app.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.LocalDarkAppearance

/** Single-stroke artwork in a 24-unit viewport. */
internal enum class ArtworkKind(data: String) {
    Album("M3 12a9 9 0 1 1 18 0a9 9 0 1 1-18 0ZM9.4 12a2.6 2.6 0 1 1 5.2 0a2.6 2.6 0 1 1-5.2 0Z"),
    Playlist("M4 7h16M4 12h11M4 17h7"),
    Favorites("M19 14c1.5-1.5 3-3.2 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.8 0-3 .5-4.5 2-1.5-1.5-2.7-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4 3 5.5l7 7Z"),
    Podcast("M10 11a2 2 0 1 1 4 0a2 2 0 1 1-4 0ZM7.5 16a7 7 0 0 1 0-10M16.5 6a7 7 0 0 1 0 10M12 13v7"),
    Book("M4 5a2 2 0 0 1 2-2h6v18H6a2 2 0 0 1-2-2ZM20 5a2 2 0 0 0-2-2h-6v18h6a2 2 0 0 0 2-2Z"),
    Audiobook("M4 14v-2a8 8 0 0 1 16 0v2M3 15a2 2 0 0 1 4 0v3a2 2 0 0 1-4 0ZM17 15a2 2 0 0 1 4 0v3a2 2 0 0 1-4 0Z");

    val path by lazy { PathParser().parsePathString(data).toPath() }
}

private val iconStroke = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round)

@Composable
internal fun Modifier.artworkFrame(shape: Shape = WildStringShapes.cover) =
    border(WildStringSizes.hairline, WildStringColors.artworkEdge(LocalDarkAppearance.current), shape).clip(shape)

private class ArtworkField(val palette: WildStringColors.ArtworkPalette) {
    val base = Brush.radialGradient(listOf(palette.light, palette.shade), Offset(.30f, .25f), .86f)
    val reflection = Brush.radialGradient(
        listOf(palette.light.copy(alpha = .17f), palette.light.copy(alpha = 0f)), Offset(.88f, .83f), .56f,
    )
}

private fun DrawScope.glyph(kind: ArtworkKind, color: Color, center: Offset, side: Float) {
    withTransform({
        translate(center.x - side / 2f, center.y - side / 2f)
        scale(side / 24f, side / 24f, Offset.Zero)
    }) {
        drawPath(kind.path, color, style = iconStroke)
    }
}

internal fun Modifier.audioBadge() = drawWithCache {
    val radius = minOf(size.width * .12f, 15.dp.toPx())
    val center = Offset(size.width - radius * 1.5f, size.height - radius * 1.65f)
    onDrawWithContent {
        drawContent()
        drawCircle(WildStringColors.audioBadge, radius, center)
        glyph(ArtworkKind.Audiobook, Color.White, center, radius * 1.25f)
    }
}

/** Coil may keep its error painter across theme changes, so read the current brushes when drawing. */
@Composable
internal fun artworkPlaceholder(id: String, kind: ArtworkKind): Painter {
    val palette = WildStringColors.artwork(id, LocalDarkAppearance.current, kind)
    val field by rememberUpdatedState(remember(palette) { ArtworkField(palette) })
    return remember(kind) {
        object : Painter() {
            override val intrinsicSize = Size.Unspecified

            override fun DrawScope.onDraw() {
                scale(size.width, size.height, pivot = Offset.Zero) {
                    drawRect(field.base, size = Size(1f, 1f))
                    drawRect(field.reflection, size = Size(1f, 1f))
                }
                val side = size.minDimension * if (size.minDimension <= 64.dp.toPx()) .45f else .34f
                glyph(kind, field.palette.ink, center, side)
            }
        }
    }
}

@Composable
internal fun MediaCard(
    title: String,
    byline: String,
    modifier: Modifier = Modifier,
    artwork: @Composable () -> Unit,
) {
    Column(modifier) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) { artwork() }
        Text(title, Modifier.padding(top = WildStringSpacing.related),
            style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(byline, color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun BookCoverCard(
    progress: Float?,
    modifier: Modifier = Modifier,
    badges: @Composable RowScope.() -> Unit = {},
    artwork: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.aspectRatio(2f / 3f).artworkFrame()) {
        artwork()
        Row(Modifier.align(Alignment.TopEnd), content = badges)
        if (progress != null) Box(
            Modifier.fillMaxWidth().height(WildStringSizes.bookProgress).align(Alignment.BottomStart)
                .background(Color.Black.copy(alpha = .28f)).progressSemantics(progress),
        ) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(colors.primary))
        }
    }
}
