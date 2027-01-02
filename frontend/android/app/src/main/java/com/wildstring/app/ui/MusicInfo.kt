package com.wildstring.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSpacing

@Composable
internal fun copyMusicText(text: String, @StringRes label: Int): () -> Unit {
    val context = LocalContext.current
    val name = stringResource(label)
    return {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(name, text))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun CopyMusicButton(text: String, @StringRes label: Int) {
    IconButton(onClick = tactile(copyMusicText(text, label)), modifier = Modifier.size(48.dp)) {
        Icon(Icons.Outlined.ContentCopy, stringResource(label), Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MusicInfoSheet(
    @StringRes label: Int,
    tag: String,
    close: () -> Unit,
    back: (() -> Unit)? = null,
    fromPlayer: Boolean = false,
    headerAction: (@Composable () -> Unit)? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val title = stringResource(label)
    val sheet = Modifier.testTag("$tag-sheet").semantics { paneTitle = title }
    val dark = LocalDarkAppearance.current
    val scroll = rememberScrollState()
    val sidePanel = fromPlayer && LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad &&
        with(LocalDensity.current) {
            val insets = WindowInsets.safeDrawing
            val window = LocalWindowInfo.current.containerSize
            window.width - insets.getLeft(this, androidx.compose.ui.unit.LayoutDirection.Ltr) -
                insets.getRight(this, androidx.compose.ui.unit.LayoutDirection.Ltr) >= 840.dp.roundToPx() &&
                window.height - insets.getTop(this) - insets.getBottom(this) >= 480.dp.roundToPx()
        }
    val body: @Composable ColumnScope.() -> Unit = {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (back != null) IconButton(tactile(back)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
            }
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold)
            headerAction?.invoke()
            IconButton(tactile(close)) { Icon(Icons.Default.Close, stringResource(R.string.close)) }
        }
        // Short windows need the full height for scrolling, including the actions.
        val pin = footer != null && with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() >= 480.dp }
        Column(Modifier.fillMaxWidth().weight(1f, fill = sidePanel).testTag("$tag-scroll")
            .verticalScroll(scroll).padding(horizontal = 16.dp)) {
            content()
            if (!pin) footer?.invoke(this)
        }
        if (pin) Column(Modifier.padding(horizontal = 16.dp), content = footer)
        Spacer(Modifier.height(WildStringSpacing.section))
    }
    if (sidePanel) {
        Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            DialogSystemBars(edgeToEdge = true)
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect { window?.setDimAmount(if (dark) 0.30f else 0.18f) }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
                Spacer(Modifier.matchParentSize().pointerInput(close) { detectTapGestures { close() } })
                Surface(
                    modifier = Modifier.safeDrawingPadding().padding(end = 24.dp, top = 16.dp, bottom = 16.dp)
                        .width(400.dp).fillMaxHeight().then(sheet),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = WildStringShapes.floatingPanel,
                ) { Column(content = body) }
            }
        }
        return
    }
    ModalBottomSheet(
        onDismissRequest = back ?: close,
        modifier = sheet,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        sheetGesturesEnabled = false,
        dragHandle = null,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        properties = systemBarSheetProperties(),
    ) {
        DialogSystemBars()
        body()
    }
}
