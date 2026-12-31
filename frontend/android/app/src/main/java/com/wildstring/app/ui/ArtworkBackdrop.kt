package com.wildstring.app.ui

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.scale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.wildstring.app.data.ArtworkPixels
import com.wildstring.app.data.Track
import kotlinx.coroutines.*

private data class Atmosphere(val image: ImageBitmap, val tint: Color)

@Composable
internal fun ArtworkBackdrop(vm: MusicViewModel, track: Track, lyrics: Boolean = false) {
    ArtworkBackdrop(vm, if (track.mayHaveCover) vm.repository.cover(track.id) else null)
    if (lyrics) {
        val base = MaterialTheme.colorScheme.background
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
            base.copy(alpha = .12f), base.copy(alpha = .42f), base.copy(alpha = .16f),
        ))))
    }
}

/** Draw a single blurred thumbnail under a neutral scrim. The foreground cover stays sharp. */
@Composable
internal fun ArtworkBackdrop(vm: MusicViewModel, url: String?) {
    val surface = MaterialTheme.colorScheme.background
    Box(Modifier.fillMaxSize().background(surface)) {
        if (url == null) return@Box
        val context = LocalContext.current
        val profile by vm.repository.session.profiles.collectAsStateWithLifecycle()
        if (profile == null) return@Box
        val revisions by vm.repository.cache.coverRevisions.collectAsStateWithLifecycle()
        val revision = revisions[url] ?: 0L
        val atmosphere by produceState<Atmosphere?>(null, url, profile, revision) {
            val request = ImageRequest.Builder(context).data(url).size(96).allowHardware(false)
                .memoryCacheKey("$profile:atmosphere:$url:$revision").build()
            val result = vm.imageLoader.execute(request)
            value = if (result is SuccessResult) withContext(Dispatchers.Default) {
                val source = (result.drawable as? BitmapDrawable)?.bitmap ?: result.drawable.toBitmap(96, 96)
                val small = source.scale(64, 64)
                val pixels = IntArray(64 * 64)
                small.getPixels(pixels, 0, 64, 0, 0, 64, 64)
                val blurred = Bitmap.createBitmap(ArtworkPixels.blur(pixels, 64, 64), 64, 64, Bitmap.Config.ARGB_8888)
                Atmosphere(blurred.asImageBitmap(), Color(ArtworkPixels.tint(pixels)))
            } else null
        }
        val art = atmosphere ?: return@Box
        Image(
            art.image, null, Modifier.fillMaxSize().testTag("artwork-atmosphere"),
            contentScale = ContentScale.Crop, alpha = if (LocalDarkAppearance.current) .32f else .22f,
            filterQuality = FilterQuality.Medium,
        )
        val scrim = Brush.verticalGradient(
            0f to surface.copy(alpha = .60f),
            .34f to art.tint.copy(alpha = .05f),
            .72f to surface.copy(alpha = .86f),
            1f to surface,
        )
        Box(Modifier.fillMaxSize().background(scrim))
    }
}

/** Reuse the decoded cover for the detail glow and square audiobook backing. */
internal fun Bitmap.artworkSample(): IntArray {
    val small = scale(32, 32)
    return IntArray(32 * 32).also { small.getPixels(it, 0, 32, 0, 0, 32, 32) }
}
