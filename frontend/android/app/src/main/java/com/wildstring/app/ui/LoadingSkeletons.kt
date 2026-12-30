package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.designsystem.SkeletonBlock
import com.wildstring.app.ui.designsystem.SkeletonLine
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing

@Composable
internal fun delayed(active: Boolean, delayMs: Long): Boolean {
    if (!active) return false
    var visible by remember(delayMs) { mutableStateOf(false) }
    LaunchedEffect(delayMs) {
        delay(delayMs)
        visible = true
    }
    return visible
}

/** Skip placeholders when the initial request finishes within the first few frames. */
@Composable
internal fun delayedSkeleton(active: Boolean): Boolean = delayed(active, 150)

@Composable
internal fun CatalogSkeleton(kind: String, modifier: Modifier = Modifier, tab: String = "", musicRoot: Boolean = false) {
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val rowSize = LocalSongListSize.current
    Surface(modifier.fillMaxSize().testTag("catalog-skeleton"), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val trackColumns = pad && maxWidth >= 760.dp && tab.isNotBlank()
            val cardGrid = pad && kind in listOf("artists", "playlists") && tab.isNotBlank()
            when {
                kind == "albums" -> {
                    val albumColumns = if (pad) ((minOf(maxWidth, 1180.dp) - 16.dp) / 156.dp).toInt().coerceAtLeast(3) else 2
                    LazyVerticalGrid(
                        columns = if (pad) GridCells.Adaptive(140.dp) else GridCells.Fixed(2),
                        modifier = Modifier.widthIn(max = 1180.dp).fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        userScrollEnabled = false,
                    ) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(Modifier.fillMaxWidth().height(CATALOG_TOOLBAR_HEIGHT), contentAlignment = Alignment.CenterStart) {
                                SkeletonLine(Modifier.width(100.dp))
                            }
                        }
                        items(albumColumns * 3) { index ->
                            Column(Modifier.testTag("album-skeleton-$index"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SkeletonBlock(Modifier.fillMaxWidth().aspectRatio(1f))
                                SkeletonLine(widthFraction = .72f)
                                SkeletonLine(widthFraction = .45f)
                            }
                        }
                    }
                }
                cardGrid -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(260.dp),
                    modifier = Modifier.widthIn(max = 1180.dp).fillMaxSize(),
                    contentPadding = if (tab == "mine") PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp) else PaddingValues(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    userScrollEnabled = false,
                ) {
                    if (kind != "artists") item(span = { GridItemSpan(maxLineSpan) }) {
                        if (tab == "mine") PadPersonalSkeletonHeader()
                        else Row(Modifier.fillMaxWidth().height(CATALOG_TOOLBAR_HEIGHT).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            repeat(5) {
                                SkeletonBlock(Modifier.width(72.dp).height(WildStringSizes.compactChip), WildStringShapes.row)
                            }
                        }
                    }
                    items(12) { index ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 16.dp, vertical = 12.dp).testTag("catalog-skeleton-card-$index"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            SkeletonBlock(Modifier.size(44.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SkeletonLine(widthFraction = .68f)
                                SkeletonLine(widthFraction = .42f)
                            }
                        }
                    }
                }
                trackColumns -> LazyColumn(
                    Modifier.widthIn(max = 1180.dp).fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    userScrollEnabled = false,
                ) {
                    item {
                        if (musicRoot && kind == "tracks") MusicToolbarSkeleton(Modifier.padding(horizontal = 16.dp))
                        else Row(Modifier.fillMaxWidth().height(CATALOG_TOOLBAR_HEIGHT).padding(start = 16.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            SkeletonBlock(Modifier.size(96.dp, WildStringSizes.filterChip), WildStringShapes.pill)
                            Spacer(Modifier.width(10.dp))
                            SkeletonLine(Modifier.width(68.dp))
                            Spacer(Modifier.weight(1f))
                            SkeletonBlock(Modifier.width(88.dp).height(WildStringSizes.compactChip), WildStringShapes.row)
                        }
                    }
                    item {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(rowSize.coverDp.dp))
                            Box(Modifier.weight(2.4f).padding(start = 14.dp)) { SkeletonLine(Modifier.width(44.dp)) }
                            Box(Modifier.weight(1.4f).padding(start = 24.dp)) { SkeletonLine(Modifier.width(44.dp)) }
                            Box(Modifier.weight(1.7f).padding(start = 24.dp)) { SkeletonLine(Modifier.width(44.dp)) }
                            Box(Modifier.width(52.dp), contentAlignment = Alignment.CenterEnd) { SkeletonLine(Modifier.width(34.dp)) }
                            Spacer(Modifier.width(48.dp))
                        }
                    }
                    items(10) { index ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = rowSize.rowDp.dp).padding(horizontal = 16.dp, vertical = 4.dp).testTag("catalog-skeleton-row-$index"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SkeletonBlock(Modifier.size(rowSize.coverDp.dp))
                            Box(Modifier.weight(2.4f).padding(start = 14.dp, end = 8.dp)) {
                                SkeletonLine(widthFraction = .62f)
                            }
                            Box(Modifier.weight(1.4f).padding(end = 12.dp)) {
                                SkeletonLine(widthFraction = .55f)
                            }
                            Box(Modifier.weight(1.7f).padding(end = 12.dp)) {
                                SkeletonLine(widthFraction = .65f)
                            }
                            Box(Modifier.width(52.dp), contentAlignment = Alignment.CenterEnd) {
                                SkeletonLine(Modifier.width(38.dp))
                            }
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                SkeletonBlock(Modifier.size(20.dp), CircleShape)
                            }
                        }
                    }
                }
                else -> LazyColumn(
                    Modifier.widthIn(max = 1180.dp).fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = if (musicRoot) 0.dp else 12.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    userScrollEnabled = false,
                ) {
                    if (tab == "mine") item {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SkeletonBlock(Modifier.fillMaxWidth().height(WildStringSizes.formControl), WildStringShapes.control)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                repeat(3) {
                                    SkeletonBlock(Modifier.weight(1f).height(WildStringSizes.shortcut), WildStringShapes.control)
                                }
                            }
                            SkeletonLine(Modifier.width(110.dp), 1f)
                        }
                    } else if (musicRoot && kind == "tracks") item {
                        MusicToolbarSkeleton()
                    } else if (tab.isNotBlank() && kind != "artists") item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SkeletonLine(Modifier.width(150.dp), .55f)
                            SkeletonLine(Modifier.width(230.dp), .78f)
                        }
                    }
                    items(8) { index ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = rowSize.rowDp.dp).testTag("catalog-skeleton-row-$index"),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SkeletonBlock(Modifier.size(rowSize.coverDp.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SkeletonLine(widthFraction = .72f)
                                SkeletonLine(widthFraction = .45f)
                            }
                            SkeletonBlock(Modifier.size(24.dp), CircleShape)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MusicToolbarSkeleton(modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().height(CATALOG_TOOLBAR_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
        if (LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone) {
            SkeletonBlock(Modifier.size(36.dp), CircleShape)
            Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SkeletonLine(Modifier.width(68.dp))
                SkeletonLine(Modifier.width(43.dp))
            }
            Spacer(Modifier.weight(1f))
            SkeletonLine(Modifier.width(88.dp))
        } else {
            SkeletonLine(Modifier.width(100.dp))
            Spacer(Modifier.weight(1f))
            SkeletonBlock(Modifier.width(96.dp).height(ButtonDefaults.MinHeight), WildStringShapes.control)
        }
    }
}

@Composable
private fun PadPersonalSkeletonHeader() {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.width(336.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                SkeletonBlock(Modifier.size(56.dp), CircleShape)
                SkeletonLine(Modifier.width(120.dp), 1f)
            }
            SkeletonBlock(Modifier.fillMaxWidth().height(WildStringSizes.formControl), WildStringShapes.control)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(3) {
                    SkeletonBlock(Modifier.weight(1f).height(WildStringSizes.shortcut), WildStringShapes.control)
                }
            }
            SkeletonLine(Modifier.width(110.dp), 1f)
        }
    }
}

@Composable
internal fun DiscoverySkeleton(cardWidth: Dp, coverWidth: Dp, columns: Boolean) {
    val headingHeight = WildStringSizes.touchTarget + WildStringSpacing.related
    val cardHeight = WildStringSizes.discoveryArt + WildStringSpacing.related * 2
    Surface(Modifier.widthIn(max = 1040.dp).fillMaxSize().testTag("discovery-skeleton"), color = MaterialTheme.colorScheme.background) {
        LazyColumn(userScrollEnabled = false) {
            item {
                Box(Modifier.padding(horizontal = 20.dp).height(headingHeight), contentAlignment = Alignment.CenterStart) {
                    SkeletonLine(Modifier.width(96.dp))
                }
                LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    userScrollEnabled = false) {
                    items(3) { SkeletonBlock(Modifier.size(cardWidth, cardHeight), WildStringShapes.panel) }
                }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(headingHeight),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    SkeletonLine(Modifier.width(96.dp))
                    SkeletonLine(Modifier.width(120.dp))
                }
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 20.dp), maxItemsInEachRow = if (columns) 3 else 1,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    repeat(3) { index ->
                        Row(Modifier.weight(1f)
                            .height(WildStringSizes.trackRow).testTag("discovery-skeleton-track-$index"),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            SkeletonBlock(Modifier.size(48.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SkeletonLine(widthFraction = .66f)
                                SkeletonLine(widthFraction = .42f)
                            }
                            SkeletonLine(Modifier.width(32.dp))
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(3) { index ->
                        SkeletonBlock(Modifier.weight(1f).height(WildStringSizes.shortcut).testTag("discovery-skeleton-shortcut-$index"), WildStringShapes.control)
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(headingHeight),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    SkeletonLine(Modifier.width(140.dp))
                    SkeletonLine(Modifier.width(56.dp))
                }
                LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    userScrollEnabled = false) {
                    items(6) { index ->
                        Column(Modifier.width(coverWidth).testTag("discovery-skeleton-album-$index"),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SkeletonBlock(Modifier.size(coverWidth))
                            SkeletonLine(widthFraction = .78f)
                            SkeletonLine(widthFraction = .52f)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LyricsSkeleton(modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().testTag("lyrics-skeleton"), verticalArrangement = Arrangement.spacedBy(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f))
        repeat(5) { index ->
            SkeletonLine(Modifier.width(if (index == 2) 210.dp else 150.dp), 1f)
            SkeletonLine(Modifier.width(if (index == 2) 120.dp else 90.dp), 1f)
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
internal fun AgentSkeleton(cardCount: Int = 4) {
    Box(Modifier.fillMaxWidth().testTag("agent-skeleton"), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SkeletonLine(Modifier.width(160.dp), .55f)
            repeat(cardCount) {
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        SkeletonLine(widthFraction = .32f); SkeletonLine(widthFraction = .88f); SkeletonLine(widthFraction = .64f)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PodcastExploreResultsSkeleton(modifier: Modifier = Modifier, count: Int = 8) {
    Column(modifier.fillMaxWidth().testTag("podcast-explore-results-skeleton"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        repeat(count) {
            Row(Modifier.fillMaxWidth().heightIn(min = 68.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SkeletonBlock(Modifier.size(56.dp))
                Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    SkeletonLine(widthFraction = .72f)
                    SkeletonLine(widthFraction = .45f)
                }
            }
        }
    }
}

@Composable
internal fun PodcastExplorePreviewSkeleton(modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().testTag("podcast-explore-preview-skeleton"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            SkeletonBlock(Modifier.size(92.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SkeletonLine(widthFraction = .7f)
                SkeletonLine(widthFraction = .42f)
            }
        }
        SkeletonLine(widthFraction = .55f)
        SkeletonLine(widthFraction = 1f)
        SkeletonLine(widthFraction = .86f)
        SkeletonLine(widthFraction = .64f)
    }
}
