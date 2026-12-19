package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wildstring.app.R

@Composable
internal fun ReaderJumpNotice(
    message: String,
    action: String,
    previousTitle: String? = null,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.testTag("book-reader-jump-notice"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = onAction,
                contentPadding = PaddingValues(horizontal = 4.dp),
                modifier = Modifier.semantics { if (previousTitle != null) stateDescription = previousTitle }
                    .testTag("book-reader-jump-action"),
            ) {
                Text(action, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
            }
        }
        IconButton(onClick = onDismiss, modifier = Modifier.testTag("book-reader-jump-close")) {
            Icon(Icons.Default.Close, stringResource(R.string.books_close))
        }
    }
}

internal val pinnedPanelWidth = 320.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BoxScope.BookReaderPanel(
    visible: Boolean,
    wide: Boolean,
    animate: Boolean,
    title: String,
    close: () -> Unit,
    pinned: Boolean = false,
    bottomSheet: Boolean = false,
    onPin: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val closeButton: @Composable () -> Unit = {
        if (onPin != null) {
            IconToggleButton(checked = pinned, onCheckedChange = { onPin() }, modifier = Modifier.testTag("book-reader-pin")) {
                Icon(Icons.Default.PushPin, stringResource(if (pinned) R.string.books_unpin_panel else R.string.books_pin_panel))
            }
        }
        TextButton(onClick = close) { Text(stringResource(R.string.books_close)) }
    }
    if (!wide) {
        if (!visible) return
        if (bottomSheet) {
            ModalBottomSheet(
                onDismissRequest = close,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                Column(Modifier.fillMaxWidth().heightIn(max = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * .78f).padding(horizontal = 16.dp)
                    .semantics { paneTitle = title }.testTag("book-reader-panel")) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        closeButton()
                    }
                    HorizontalDivider()
                    Box(Modifier.weight(1f, fill = false)) { content() }
                }
            }
        } else BookReaderDialog(title, close, testTag = "book-reader-panel", content = content)
        return
    }
    val progress = readerRevealProgress(visible, animate, "book-reader-panel")
    if (!visible && (pinned || !progress.isRevealed())) return

    BackHandler(visible && !pinned, close)
    val travel = with(LocalDensity.current) { 20.dp.toPx() }
    Box(Modifier.matchParentSize()) {
        if (!pinned) Box(Modifier.matchParentSize().drawBehind { drawRect(Color.Black, alpha = 0.2f * progress.value) }
            .then(if (visible) Modifier.pointerInput(close) { detectTapGestures { close() } } else Modifier))
        Surface(
            Modifier.align(Alignment.TopEnd)
                .then(if (pinned) Modifier.width(pinnedPanelWidth).fillMaxHeight()
                    else Modifier.padding(top = 24.dp, end = 24.dp).width(360.dp).heightIn(max = 520.dp))
                .graphicsLayer { alpha = progress.value; translationX = (1f - alpha) * travel }
                .testTag("book-reader-panel"),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            val access = if (visible) Modifier.semantics { paneTitle = title } else Modifier.clearAndSetSemantics {}
            Column(access.then(if (visible) Modifier.pointerInput(Unit) { detectTapGestures {} } else Modifier)
                .fillMaxWidth().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    closeButton()
                }
                Box(Modifier.weight(1f, fill = false)) { content() }
            }
        }
    }
}

@Composable
internal fun BoxScope.BookReaderDialog(
    title: String,
    close: () -> Unit,
    testTag: String? = null,
    content: @Composable () -> Unit,
) {
    BackHandler(true, close)
    Box(Modifier.matchParentSize()) {
        Box(
            Modifier.matchParentSize()
                .background(Color.Black.copy(alpha = 0.32f))
                .pointerInput(close) { detectTapGestures { close() } },
        )
        Surface(
            Modifier.align(Alignment.Center)
                .padding(16.dp)
                .widthIn(max = 360.dp)
                .heightIn(max = 480.dp)
                .let { if (testTag != null) it.testTag(testTag) else it },
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                Modifier.semantics { paneTitle = title }
                    .pointerInput(Unit) { detectTapGestures {} }
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = close) { Text(stringResource(R.string.books_close)) }
                }
                Box(Modifier.weight(1f, fill = false)) { content() }
            }
        }
    }
}

@Composable
internal fun BoxScope.BookReaderToolbar(
    visible: Boolean,
    animate: Boolean,
    close: () -> Unit = {},
    contentMaxWidth: Dp = Dp.Unspecified,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable () -> Unit,
) {
    val progress = readerRevealProgress(visible, animate, "book-reader-tools")
    if (!visible && !progress.isRevealed()) return

    val travel = with(LocalDensity.current) { 20.dp.toPx() }
    val access = if (visible) Modifier else Modifier.clearAndSetSemantics {}
    Box(Modifier.matchParentSize()) {
        if (visible) {
            Box(
                Modifier
                    .matchParentSize()
                    .testTag("book-reader-tools-backdrop")
                    .pointerInput(close) { detectTapGestures { close() } },
            )
        }
        Box(
            Modifier
                .let { if (contentMaxWidth != Dp.Unspecified) it.widthIn(max = contentMaxWidth) else it }
                .fillMaxHeight()
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(contentPadding),
        ) {
            Surface(
                Modifier.align(Alignment.TopEnd)
                    .graphicsLayer { alpha = progress.value; translationY = (alpha - 1f) * travel }
                    .testTag("book-reader-tools"),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Box(access.then(if (visible) Modifier.pointerInput(Unit) { detectTapGestures {} } else Modifier)) {
                    content()
                }
            }
        }
    }
}

@Composable
internal fun BoxScope.BookReaderChrome(
    visible: Boolean,
    animate: Boolean,
    topBar: @Composable () -> Unit,
    bottomBar: (@Composable () -> Unit)? = null,
    showBottomBar: Boolean = bottomBar != null,
    onTopBarTap: (() -> Unit)? = null,
) {
    val topProgress = readerRevealProgress(visible, animate, "book-reader-chrome")
    val bottomProgress = readerRevealProgress(visible && showBottomBar && bottomBar != null, animate, "book-reader-bottom")
    val travel = with(LocalDensity.current) { 20.dp.toPx() }
    if (visible || topProgress.isRevealed()) {
        val access = if (visible) Modifier else Modifier.clearAndSetSemantics {}
        val pointer = if (visible) Modifier.pointerInput(onTopBarTap) { detectTapGestures { onTopBarTap?.invoke() } } else Modifier
        Box(
            Modifier.align(Alignment.TopCenter)
                .fillMaxWidth()
                .graphicsLayer { alpha = topProgress.value; translationY = (alpha - 1f) * travel }
                .testTag("book-reader-top-bar"),
        ) {
            Box(access.then(pointer)) { topBar() }
        }
    }
    if (bottomBar != null && ((visible && showBottomBar) || bottomProgress.isRevealed())) {
        val bottomVisible = visible && showBottomBar
        val access = if (bottomVisible) Modifier else Modifier.clearAndSetSemantics {}
        val pointer = if (bottomVisible) Modifier.pointerInput(Unit) { detectTapGestures {} } else Modifier
        Box(
            Modifier.align(Alignment.BottomCenter)
                .fillMaxWidth()
                .graphicsLayer { alpha = bottomProgress.value; translationY = (1f - alpha) * travel }
                .testTag("book-reader-bottom-bar"),
        ) {
            Box(access.then(pointer)) { bottomBar() }
        }
    }
}

@Composable
private fun State<Float>.isRevealed(): Boolean = remember(this) { computedStateOf { value > 0.001f } }.value

@Composable
private fun readerRevealProgress(visible: Boolean, animate: Boolean, label: String): State<Float> {
    val target = if (visible) 1f else 0f
    return if (animate) animateFloatAsState(target, tween(240, easing = FastOutSlowInEasing), label = label)
    else rememberUpdatedState(target)
}

@Composable
internal fun AnnotationColors(chosen: String?, onChoose: (String) -> Unit) {
    Row(Modifier.testTag("book-annotation-colors"), horizontalArrangement = Arrangement.Center) {
        for ((key, label) in readerAnnotationColors) {
            val description = stringResource(label)
            Box(
                Modifier
                    .size(48.dp)
                    .selectable(selected = chosen == key, role = if (chosen == null) Role.Button else Role.RadioButton) { onChoose(key) }
                    .semantics { contentDescription = description },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(24.dp)
                        .background(annotationHighlightColorOrNull(key) ?: Color.Transparent, CircleShape)
                        .border(
                            if (chosen == key) 2.dp else 1.dp,
                            if (chosen == key) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                            CircleShape,
                        ),
                )
            }
        }
    }
}

private val readerAnnotationColors = listOf(
    "amber" to R.string.books_amber, "terracotta" to R.string.books_terracotta,
    "sage" to R.string.books_sage, "stone" to R.string.books_stone,
)
