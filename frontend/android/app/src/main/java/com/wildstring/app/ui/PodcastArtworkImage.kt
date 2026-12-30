package com.wildstring.app.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import coil.request.ImageRequest
import com.wildstring.app.data.PodcastSummary
import com.wildstring.app.ui.designsystem.ArtworkKind
import com.wildstring.app.ui.designsystem.WildStringMotion

@Composable
internal fun PodcastArtworkImage(
    vm: MusicViewModel, podcast: PodcastSummary, modifier: Modifier,
    onArtwork: ((Bitmap?) -> Unit)? = null,
) {
    val profile = vm.repository.session.cacheScope()
    val request = ImageRequest.Builder(LocalContext.current)
        .data(vm.repository.podcastArtwork(podcast.id))
        .memoryCacheKey("$profile:podcast:${podcast.id}:${podcast.coverUrl}")
        .allowHardware(onArtwork == null)
        .crossfade(WildStringMotion.artworkFadeMillis).build()
    ArtworkImage(vm, request, podcast.id, ArtworkKind.Podcast, podcast.title, modifier, onArtwork = onArtwork)
}
