package com.wildstring.app.ui

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import coil.memory.MemoryCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.wildstring.app.data.ArtworkPixels
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.Track
import com.wildstring.app.ui.designsystem.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class CoverState(val profile: State<String?>, val revisions: State<Map<String, Long>>)
internal val LocalCovers = staticCompositionLocalOf<CoverState?> { null }

@Composable
internal fun rememberCoverState(vm: MusicViewModel): CoverState {
    val profile = vm.repository.session.profiles.collectAsStateWithLifecycle()
    val revisions = vm.repository.cache.coverRevisions.collectAsStateWithLifecycle()
    return remember(profile, revisions) { CoverState(profile, revisions) }
}

internal val Track.artworkId get() = podcast?.podcastId ?: podcastEpisodeId ?: bookClip?.bookId ?: id
internal val Track.artworkKind get() = when {
    isPodcast -> ArtworkKind.Podcast
    bookClip != null -> ArtworkKind.Audiobook
    else -> ArtworkKind.Album
}

@Composable
internal fun Cover(
    vm: MusicViewModel, track: Track?, title: String, modifier: Modifier,
    contentScale: ContentScale = ContentScale.Crop, keepPrevious: Boolean = false,
    shape: Shape = WildStringShapes.cover,
) {
    Cover(vm, track?.coverId, title, modifier, track?.artworkId.orEmpty(),
        track?.artworkKind ?: ArtworkKind.Album, shape, contentScale, keepPrevious)
}

internal data class BookCoverLayout(val isSquare: Boolean, val aura: Bitmap?)

internal object BookCoverAuraCache {
    private val entries = object : LruCache<String, BookCoverLayout>(64) {}
    fun get(key: String): BookCoverLayout? = entries.get(key)
    fun put(key: String, layout: BookCoverLayout) { entries.put(key, layout) }
    fun clear() { entries.evictAll() }
}

@Composable
internal fun Cover(
    vm: MusicViewModel, coverId: String?, title: String, modifier: Modifier,
    artworkId: String, kind: ArtworkKind = ArtworkKind.Album, shape: Shape = WildStringShapes.cover,
    contentScale: ContentScale = ContentScale.Crop, keepPrevious: Boolean = false,
    onArtwork: ((Bitmap?) -> Unit)? = null,
) {
    val covers = LocalCovers.current ?: rememberCoverState(vm)
    val profile = covers.profile.value
    val context = LocalContext.current
    val request = coverId?.let {
        val url = vm.repository.cover(it)
        val revision by remember(covers, url) { computedStateOf { covers.revisions.value[url] ?: 0L } }
        val hardware = onArtwork == null
        val baseKey = "$profile:$url:$revision"
        val cacheKey = if (hardware) baseKey else "$baseKey:sw"
        val hasCached = remember(vm.imageLoader, baseKey, cacheKey) {
            val cache = vm.imageLoader.memoryCache
            cache?.get(MemoryCache.Key(cacheKey)) != null || (!hardware && cache?.get(MemoryCache.Key(baseKey)) != null)
        }
        val fadeMillis = if (keepPrevious || hasCached) 0 else WildStringMotion.artworkFadeMillis
        remember(context, profile, url, revision, fadeMillis, hardware, baseKey, cacheKey) {
            ImageRequest.Builder(context).data(url).memoryCacheKey(cacheKey)
                .apply { if (!hardware) placeholderMemoryCacheKey(baseKey) }
                .allowHardware(hardware).crossfade(fadeMillis).build()
        }
    }
    ArtworkImage(vm, request, artworkId, kind, title, modifier, shape, contentScale, keepPrevious, onArtwork)
}

@Composable
internal fun ArtworkImage(
    vm: MusicViewModel, request: ImageRequest?, artworkId: String, kind: ArtworkKind, title: String?, modifier: Modifier,
    shape: Shape = WildStringShapes.cover, contentScale: ContentScale = ContentScale.Crop,
    keepPrevious: Boolean = false, onArtwork: ((Bitmap?) -> Unit)? = null,
) {
    val fallback = ArtworkPlaceholder(artworkId, kind)
    // Keep the last image only while the next one is loading and only within the same account.
    val previous = if (keepPrevious) remember(vm.repository.session.cacheScope()) { mutableStateOf<Painter?>(null) } else null
    AsyncImage(
        model = request, imageLoader = vm.imageLoader, contentDescription = title,
        placeholder = previous?.value ?: fallback, error = fallback, fallback = fallback,
        onSuccess = {
            previous?.value = it.painter
            onArtwork?.invoke((it.result.drawable as? BitmapDrawable)?.bitmap)
        },
        onError = { previous?.value = null; onArtwork?.invoke(null) },
        contentScale = contentScale, modifier = modifier.artworkFrame(shape),
    )
}

@Composable
internal fun BookCoverThumb(
    vm: MusicViewModel,
    book: BookSummary,
    modifier: Modifier = Modifier,
    shape: Shape? = WildStringShapes.cover,
    cacheRevision: Int = 0,
    onArtwork: ((Bitmap?) -> Unit)? = null,
    showAudioBadge: Boolean = true,
) {
    val kind = if (book.hasAudiobook) ArtworkKind.Audiobook else ArtworkKind.Book
    val fallback = ArtworkPlaceholder(book.id, kind)
    // A grid card owns the frame around both the artwork and its progress bar.
    val frame = if (shape == null) modifier else modifier.artworkFrame(shape)
    if (!book.hasCover) {
        if (onArtwork != null) SideEffect { onArtwork(null) }
        Image(fallback, book.title, frame)
        return
    }
    val context = LocalContext.current
    val profile = (LocalCovers.current ?: rememberCoverState(vm)).profile.value
    val fade = WildStringMotion.artworkFadeMillis
    val url = vm.repository.url("api", "v1", "books", book.id, "cover") + "?rev=$cacheRevision"
    val cacheKey = "${profile.orEmpty()}:${book.id}:cover:$cacheRevision"
    val request = remember(context, url, cacheKey, fade) {
        ImageRequest.Builder(context).data(url)
            .memoryCacheKey(cacheKey)
            .allowHardware(false).crossfade(fade).build()
    }
    val cachedLayout = remember(cacheKey) { BookCoverAuraCache.get(cacheKey) }
    var isSquare by remember(cacheKey) { mutableStateOf(cachedLayout?.isSquare == true) }
    var squareSource by remember(cacheKey) { mutableStateOf<Bitmap?>(null) }
    var cachedAura by remember(cacheKey) { mutableStateOf(cachedLayout?.aura) }
    val showSquareFrame = isSquare
    Box(if (showSquareFrame && book.hasAudiobook && showAudioBadge) frame.audioBadge() else frame, contentAlignment = Alignment.Center) {
        val computedAura by produceState(cachedAura, squareSource, cacheKey) {
            if (value != null) return@produceState
            val source = squareSource ?: return@produceState
            val blurred = withContext(Dispatchers.Default) {
                val pixels = source.artworkSample()
                Bitmap.createBitmap(ArtworkPixels.blur(pixels, 32, 32, 5), 32, 32, Bitmap.Config.ARGB_8888)
            }
            BookCoverAuraCache.put(cacheKey, BookCoverLayout(true, blurred))
            cachedAura = blurred
            value = blurred
        }
        if (showSquareFrame) {
            computedAura?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
        AsyncImage(
            model = request, imageLoader = vm.imageLoader, contentDescription = book.title,
            placeholder = fallback, error = fallback,
            contentScale = if (!showSquareFrame) ContentScale.Crop else ContentScale.Fit,
            modifier = if (!showSquareFrame) Modifier.fillMaxSize()
                else Modifier.fillMaxWidth(.82f).aspectRatio(1f).artworkFrame(WildStringShapes.cover),
            onSuccess = {
                val bitmap = (it.result.drawable as? BitmapDrawable)?.bitmap
                val square = bitmap != null && bitmap.width.toFloat() / bitmap.height in .9f..1.1f
                isSquare = square
                if (square) {
                    if (cachedAura == null) squareSource = bitmap
                } else {
                    squareSource = null
                    cachedAura = null
                    BookCoverAuraCache.put(cacheKey, BookCoverLayout(false, null))
                }
                onArtwork?.invoke(bitmap)
            },
            onError = { isSquare = false; squareSource = null; cachedAura = null; onArtwork?.invoke(null) },
        )
    }
}
