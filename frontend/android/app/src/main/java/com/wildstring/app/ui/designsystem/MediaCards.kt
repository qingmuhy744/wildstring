package com.wildstring.app.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class ArtworkKind { Album, Playlist, Favorites, Podcast }

/** Coil uses the same painter for empty, loading and failed artwork. */
@Composable
internal fun ArtworkPlaceholder(kind: ArtworkKind): Painter {
    val heart = rememberVectorPainter(Icons.Default.FavoriteBorder)
    return remember(kind, heart) {
        val palette = WildStringColors.artwork(kind)
        val gradient = Brush.linearGradient(palette)
        object : Painter() {
            override val intrinsicSize = Size.Unspecified

            override fun DrawScope.onDraw() {
                drawRect(gradient)
                val side = size.minDimension
                val ivory = WildStringColors.ivory
                when (kind) {
                    ArtworkKind.Favorites -> inset(side * .27f) {
                        with(heart) { draw(size, colorFilter = ColorFilter.tint(ivory)) }
                    }
                    ArtworkKind.Album -> {
                        drawCircle(Color.Black.copy(alpha = .58f), side * .36f)
                        repeat(4) { ring ->
                            drawCircle(ivory.copy(alpha = .21f), side * (.2f + .04f * ring), style = Stroke(side * .008f))
                        }
                        drawCircle(palette.first(), side * .13f)
                        drawCircle(ivory, side * .035f)
                    }
                    ArtworkKind.Playlist, ArtworkKind.Podcast -> {
                        val heights = if (kind == ArtworkKind.Playlist) playlistWave else podcastWave
                        heights.forEachIndexed { i, height ->
                            val x = center.x + (i - heights.lastIndex / 2f) * side * .08f
                            drawLine(ivory, Offset(x, center.y - height * side), Offset(x, center.y + height * side),
                                strokeWidth = side * .043f, cap = StrokeCap.Round)
                        }
                    }
                }
            }
        }
    }
}

private val playlistWave = listOf(.08f, .18f, .11f, .25f, .16f, .08f, .2f, .13f, .06f)
private val podcastWave = listOf(.06f, .11f, .21f, .12f, .25f, .12f, .21f, .11f, .06f)

@Composable
internal fun MediaCard(
    title: String,
    byline: String,
    modifier: Modifier = Modifier,
    artwork: @Composable () -> Unit,
) {
    Column(modifier) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(WildStringShapes.card)) { artwork() }
        Text(title, Modifier.padding(top = WildStringSpacing.related),
            style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(byline, color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ArtworkPlaceholder(title: String, author: String) {
    val paper = WildStringColors.paper(title)
    BoxWithConstraints(
        Modifier.fillMaxSize().background(paper.first).clearAndSetSemantics {},
    ) {
        val compact = maxWidth < 90.dp
        Column(
            Modifier.fillMaxSize().padding(start = maxWidth * .14f, end = maxWidth * .08f,
                top = maxHeight * .13f, bottom = maxHeight * .12f),
        ) {
            Box(Modifier.fillMaxWidth(.38f).height(WildStringSizes.hairline).background(paper.second.copy(alpha = .6f)))
            Spacer(Modifier.height(this@BoxWithConstraints.maxHeight * .06f))
            Text(title, fontFamily = FontFamily.Serif, color = paper.second, fontWeight = FontWeight.SemiBold,
                style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleLarge,
                maxLines = if (compact) 2 else 4, overflow = TextOverflow.Ellipsis)
            if (!compact && author.isNotBlank()) {
                Spacer(Modifier.weight(1f))
                Text(author, fontFamily = FontFamily.Serif, color = paper.second,
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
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
    Box(modifier.aspectRatio(2f / 3f).clip(WildStringShapes.cover)) {
        Box(Modifier.fillMaxSize().drawWithCache {
            val spine = Brush.horizontalGradient(
                0f to Color.Black.copy(alpha = .27f), .04f to Color.White.copy(alpha = .16f),
                .065f to Color.Black.copy(alpha = .19f), .1f to Color.Transparent,
            )
            onDrawWithContent { drawContent(); drawRect(spine) }
        }) { artwork() }
        Row(Modifier.align(Alignment.TopEnd), content = badges)
        if (progress != null) Box(
            Modifier.fillMaxWidth().height(WildStringSizes.taskProgress).align(Alignment.BottomStart)
                .background(colors.surfaceContainerHigh).progressSemantics(progress),
        ) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(colors.primary))
        }
    }
}
