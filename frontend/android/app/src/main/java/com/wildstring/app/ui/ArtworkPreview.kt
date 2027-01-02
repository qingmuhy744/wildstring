package com.wildstring.app.ui

import androidx.compose.ui.res.stringResource
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.wildstring.app.data.Track
import com.wildstring.app.data.friendlyError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Separate window: dismissing artwork never changes the player or lyric viewport. */
@Composable internal fun ArtworkPreview(vm: MusicViewModel, track: Track, onClose: () -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Pair<String, ByteArray>?>(null) }
    var busy by remember { mutableStateOf(false) }; var message by remember { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        val captured = pending; pending = null
        if (uri != null && captured != null) scope.launch {
            busy = true
            try {
                withContext(Dispatchers.IO) {
                    check(vm.repository.session.cacheScope() == captured.first) { AppLanguage.string(R.string.art_prev_session_changed) }
                    checkNotNull(context.contentResolver.openOutputStream(uri, "w")).use { it.write(captured.second) }
                }
                message = AppLanguage.string(R.string.art_prev_saved)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { message = friendlyError(error) }
            finally { busy = false }
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        DialogSystemBars(edgeToEdge = true, dark = true)
        BoxWithConstraints(Modifier.fillMaxSize().background(darkColors.background).safeDrawingPadding()
            .testTag("artwork-preview").pointerInput(onClose) { detectTapGestures(onTap = { onClose() }) }, contentAlignment = Alignment.Center) {
            val density = androidx.compose.ui.platform.LocalDensity.current
            val imageSize = minOf(maxWidth, maxHeight, 900.dp)
            val imageSizePx = with(density) { imageSize.toPx() }
            var scale by remember { mutableFloatStateOf(1f) }
            var offset by remember { mutableStateOf(Offset.Zero) }
            val transformState = rememberTransformableState { _, zoomChange, panChange, _ ->
                val nextScale = (scale * zoomChange).coerceIn(1f, 4f)
                val maxPan = imageSizePx * (nextScale - 1f) / 2f
                scale = nextScale
                offset = Offset(
                    (offset.x + panChange.x).coerceIn(-maxPan, maxPan),
                    (offset.y + panChange.y).coerceIn(-maxPan, maxPan),
                )
            }
            // Keep gesture coordinates in screen space even when the cover is scaled.
            Box(Modifier.fillMaxSize().transformable(transformState), contentAlignment = Alignment.Center) {
                Cover(vm, track, track.title,
                    Modifier.padding(20.dp).size(imageSize)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        }
                        .pointerInput(Unit) { detectTapGestures(onTap = {}) }, ContentScale.Fit)
            }
            Row(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                if (track.mayHaveCover && !track.isPodcast) IconButton({ scope.launch {
                    busy = true; message = AppLanguage.string(R.string.art_prev_preparing)
                    try {
                        val owner = checkNotNull(vm.repository.session.cacheScope())
                        val bytes = vm.repository.coverImage(track.id)
                        pending = owner to bytes; message = null
                        save.launch(track.title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(100).ifBlank { "WildString" } + AppLanguage.string(R.string.art_prev_filename_suffix))
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) { pending = null; message = friendlyError(error) }
                    finally { busy = false }
                } }, enabled = !busy && pending == null) {
                    Icon(Icons.Default.Download, stringResource(R.string.art_prev_download), tint = darkColors.onBackground)
                }
                IconButton(onClose) { Icon(Icons.Default.Close, stringResource(R.string.art_prev_close), tint = darkColors.onBackground) }
            }
            message?.let { Text(it, Modifier.align(Alignment.BottomCenter).padding(20.dp), color = darkColors.onBackground, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
