package com.wildstring.app.ui

import android.graphics.BitmapShader
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.wildstring.app.data.ArtworkPixels
import com.wildstring.app.data.Track
import kotlinx.coroutines.*

internal data class Atmosphere(val image: ImageBitmap, val tint: Color)

@Composable internal fun artworkAtmosphere(vm: MusicViewModel, track: Track): Atmosphere? {
    val context = LocalContext.current
    val profile by vm.repository.session.profiles.collectAsStateWithLifecycle()
    val coverRevisions by vm.repository.cache.coverRevisions.collectAsStateWithLifecycle()
    val url = if (profile != null && track.mayHaveCover) vm.repository.cover(track.id) else null
    val revision = coverRevisions[url] ?: 0L
    val atmosphere by produceState<Atmosphere?>(null, url, track.podcast?.coverUrl, profile, revision) {
        // Keep the previous atmosphere until the next one is ready; resetting here fades the whole backdrop out and back on every track change.
        if (url == null) { value = null; return@produceState }
        try {
            val result = vm.imageLoader.execute(ImageRequest.Builder(context).data(url)
                .memoryCacheKey("$profile:atmosphere:$url:$revision").size(96).allowHardware(false).build())
            if (result is SuccessResult) value = withContext(Dispatchers.Default) {
                val original = (result.drawable as? BitmapDrawable)?.bitmap ?: result.drawable.toBitmap(96, 96)
                val small = Bitmap.createScaledBitmap(original, 64, 64, true)
                val pixels = IntArray(64 * 64)
                small.getPixels(pixels, 0, 64, 0, 0, 64, 64)
                val tint = Color(ArtworkPixels.tint(pixels))
                val blurred = Bitmap.createBitmap(ArtworkPixels.blur(pixels, 64, 64), 64, 64, Bitmap.Config.ARGB_8888)
                Atmosphere(blurred.asImageBitmap(), tint)
            } else if (revision > 0) value = null
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { /* A missing cover never blocks playback or lyrics. */ }
    }
    return atmosphere
}

@Composable internal fun ArtworkBackdrop(vm: MusicViewModel, track: Track, includeTestTag: Boolean = true, fluidCover: Boolean = false, playing: Boolean = false) {
    val dark = LocalDarkAppearance.current
    val surface = MaterialTheme.colorScheme.background
    val atmosphere = artworkAtmosphere(vm, track)
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(if (dark) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLow, surface))))
        Crossfade(atmosphere, animationSpec = tween(420), label = "cover-atmosphere") { art ->
            if (art != null) Box(Modifier.fillMaxSize().then(if (includeTestTag) Modifier.testTag("artwork-atmosphere") else Modifier)) {
                val alpha = if (dark) .40f else .30f
                if (fluidCover && Build.VERSION.SDK_INT >= 33) {
                    FluidCover(art.image, alpha, playing && playbackMotionAllowed())
                } else {
                    Image(art.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                        alpha = alpha, filterQuality = FilterQuality.Medium)
                }
                Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(art.tint.copy(alpha = .18f), Color.Transparent))))
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(surface.copy(alpha = .16f), surface.copy(alpha = if (dark) .84f else .90f)))))
            }
        }
    }
}

internal val CoverPhase = SemanticsPropertyKey<State<Float>>("CoverPhase")

@RequiresApi(33)
@Composable
private fun FluidCover(image: ImageBitmap, opacity: Float, animate: Boolean) {
    val shader = remember(image) {
        RuntimeShader("""
            uniform shader cover;
            uniform float2 resolution;
            uniform float seconds;
            half4 main(float2 point) {
                float2 uv = (point - resolution * 0.5) / max(resolution.x, resolution.y);
                float t = seconds * 0.18;
                uv += 0.085 * sin(uv.yx * 5.0 + float2(t, -t * 0.8));
                uv += 0.045 * cos(uv.yx * 7.0 + float2(-t * 0.7, t));
                half3 rgb = cover.eval((0.5 + uv * 0.78) * 64.0).rgb;
                half luma = dot(rgb, half3(0.2126, 0.7152, 0.0722));
                return half4(mix(half3(luma), rgb, 0.58) * half3(1.0, 0.96, 0.90), 1.0);
            }
        """).apply {
            setInputShader("cover", BitmapShader(image.asAndroidBitmap(), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
        }
    }
    val brush = remember(shader) { ShaderBrush(shader) }
    // Keep phase across pauses. Only the draw pass observes time.
    val phase = remember { mutableFloatStateOf(0f) }
    var seconds by phase
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        var previous = withInfiniteAnimationFrameNanos { it }
        while (isActive) withInfiniteAnimationFrameNanos { now ->
            seconds += (now - previous) / 1_000_000_000f
            previous = now
        }
    }
    Canvas(Modifier.fillMaxSize().testTag("cover-fluid").semantics { this[CoverPhase] = phase }) {
        shader.setFloatUniform("resolution", size.width, size.height)
        shader.setFloatUniform("seconds", seconds)
        drawRect(brush, alpha = opacity)
    }
}
