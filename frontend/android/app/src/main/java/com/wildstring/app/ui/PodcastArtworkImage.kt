package com.wildstring.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.wildstring.app.data.PodcastSummary
import com.wildstring.app.ui.designsystem.WildStringMotion
import com.wildstring.app.ui.designsystem.ArtworkPlaceholder
import com.wildstring.app.ui.designsystem.ArtworkKind

@Composable
internal fun PodcastArtworkImage(vm: MusicViewModel, podcast: PodcastSummary, modifier: Modifier) {
    val artwork = vm.repository.podcastArtwork(podcast.id)
    val profile = vm.repository.session.cacheScope()
    val fallback = ArtworkPlaceholder(ArtworkKind.Podcast)
    AsyncImage(
        model = ImageRequest.Builder(LocalContext.current)
            .data(artwork)
            .memoryCacheKey("$profile:podcast:${podcast.id}:${podcast.coverUrl}")
            .crossfade(WildStringMotion.artworkFadeMillis).build(),
        imageLoader = vm.imageLoader,
        contentDescription = podcast.title,
        contentScale = ContentScale.Crop,
        placeholder = fallback, error = fallback,
        modifier = modifier,
    )
}
