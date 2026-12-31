package com.wildstring.app.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import coil.memory.MemoryCache
import coil.request.ImageRequest
import com.wildstring.app.data.PodcastSummary
import com.wildstring.app.ui.designsystem.ArtworkKind
import com.wildstring.app.ui.designsystem.WildStringMotion

@Composable
internal fun PodcastArtworkImage(
    vm: MusicViewModel, podcast: PodcastSummary, modifier: Modifier,
    onArtwork: ((Bitmap?) -> Unit)? = null,
) {
    val context = LocalContext.current
    val profile = vm.repository.session.cacheScope()
    val url = vm.repository.podcastArtwork(podcast.id)
    val hardware = onArtwork == null
    val baseKey = "$profile:podcast:${podcast.id}:${podcast.coverUrl}"
    val cacheKey = if (hardware) baseKey else "$baseKey:sw"
    val hasCached = remember(vm.imageLoader, baseKey, cacheKey) {
        val cache = vm.imageLoader.memoryCache
        cache?.get(MemoryCache.Key(cacheKey)) != null || (!hardware && cache?.get(MemoryCache.Key(baseKey)) != null)
    }
    val fadeMillis = if (hasCached) 0 else WildStringMotion.artworkFadeMillis
    val request = remember(context, url, baseKey, cacheKey, hardware, fadeMillis) {
        ImageRequest.Builder(context)
            .data(url)
            .memoryCacheKey(cacheKey)
            .apply { if (!hardware) placeholderMemoryCacheKey(baseKey) }
            .allowHardware(hardware)
            .crossfade(fadeMillis).build()
    }
    ArtworkImage(vm, request, podcast.id, ArtworkKind.Podcast, podcast.title, modifier, onArtwork = onArtwork)
}
