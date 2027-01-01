package com.wildstring.app.ui

import com.wildstring.app.diagnostics.DiagnosticLog

import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import android.content.ComponentName
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.ImageLoader
import coil.disk.DiskCache
import java.io.File
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import com.wildstring.app.data.*
import com.wildstring.app.playback.CastSessionBinding
import com.wildstring.app.playback.LOCAL_MUSIC_CONTROLLER
import com.wildstring.app.playback.HeartBatch
import com.wildstring.app.playback.MUSIC_QUEUE_LIMIT
import com.wildstring.app.playback.heartBatch
import com.wildstring.app.playback.PlaybackService
import com.wildstring.app.playback.PlaybackBuffering
import com.wildstring.app.playback.mediaItem
import com.wildstring.app.playback.mediaItems
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import java.io.IOException
import com.wildstring.app.playback.AudioCache
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class QueueRow(val entryId: String, val trackId: String, val title: String, val artist: String, val index: Int)
enum class SessionRestore { Idle, Checking, Unreachable }

sealed interface CollectionRequest {
    // A data object generates equals() that checkcasts and discards the value.
    // CodeQL reports that temporary as an unread local (alert 461).
    object PlayAll : CollectionRequest
    data class PlayTrack(val id: String) : CollectionRequest
    object Download : CollectionRequest
}

internal enum class MusicPlayMode(val repeatMode: Int, val label: Int) {
    Sequential(Player.REPEAT_MODE_OFF, R.string.play_mode_sequential),
    RepeatAll(Player.REPEAT_MODE_ALL, R.string.play_mode_repeat_all),
    RepeatOne(Player.REPEAT_MODE_ONE, R.string.play_mode_repeat_one),
    Shuffle(Player.REPEAT_MODE_ALL, R.string.play_mode_shuffle);

    fun advance(steps: Int) = entries[(ordinal + steps) % entries.size]

    companion object {
        fun from(repeatMode: Int, shuffle: Boolean) = when {
            shuffle -> Shuffle
            repeatMode == Player.REPEAT_MODE_ONE -> RepeatOne
            repeatMode == Player.REPEAT_MODE_ALL -> RepeatAll
            else -> Sequential
        }
    }
}

data class MusicState(
    val account: Account? = null, val playbackQuality: String = "", val connected: Boolean = false, val connecting: Boolean = false, val loading: Boolean = false,
    val restore: SessionRestore = SessionRestore.Idle,
    val qrLogin: QrLoginDisplay? = null,
    val server: String = "", val serverSelection: String = "", val localHttp: Boolean = false, val error: String? = null,
    val tab: String = "search", val kind: String = "discover", val title: String = AppLanguage.string(R.string.nav_home),
    val query: String = "", val offset: Int = 0, val total: Int = 0, val catalogAccessDenied: Boolean = false,
    val collection: String? = null, val collectionId: String? = null, val activePlaylist: Playlist? = null,
    val tracks: List<Track> = emptyList(), val albums: List<Album> = emptyList(),
    val addedTracks: List<Track> = emptyList(),
    val albumEditions: Map<String, String> = emptyMap(),
    val home: HomeRecommendations? = null, val homeError: String? = null,
    val artists: List<Artist> = emptyList(), val playlists: List<Playlist> = emptyList(),
    val current: Track? = null, val playing: Boolean = false, val buffering: Boolean = false,
    val position: Long = 0, val duration: Long = 0, val queue: List<QueueRow> = emptyList(),
    val entryId: String? = null, val heartBatch: HeartBatch? = null, val repeatMode: Int = Player.REPEAT_MODE_OFF, val shuffle: Boolean = false,
    val playbackError: String? = null, val lyrics: Lyrics = Lyrics(), val lyricsLoading: Boolean = false,
    val lyricsError: String? = null, val offline: Boolean = false, val hasContent: Boolean = false,
    val discs: List<DiscSummary> = emptyList(), val order: String = "asc", val role: String = "album_artist", val sort: String = "title", val albumFilter: String? = null, val collectionRequest: CollectionRequest? = null,
    val artistLibraryId: String? = null,
    val tagFilter: String? = null, val genreFilter: String? = null, val labelFilter: String? = null,
    val contentKey: String = "", val canGoBack: Boolean = false,
    val window: CatalogWindow = CatalogWindow(), val rangeLoading: Set<Int> = emptySet(),
    val rangeErrors: Map<Int, String> = emptyMap(), val browseIndex: BrowseIndex? = null,

    val pendingFavorites: Set<String> = emptySet(), val mutationMessage: String? = null,
    val handoff: SharedPlayback? = null, val serverVersion: String? = null, val serverBuild: ServerBuild? = null,
    val supportsRichMetadataFilters: Boolean = false,
    val readingBook: Boolean = false,
    val focusedBookId: String? = null,
    val focusedAnchor: ArchiveAnchor? = null,
    val bookBarActive: Boolean = false,
    val libraries: List<MusicLibrary> = emptyList(), val selectedLibraryId: String? = null, val librariesSupported: Boolean = false,
    val sharing: SharingState = SharingState(), val shelfRevision: Int = 0,
) {
    val collecting get() = collectionRequest != null
    val preparingTrackId get() = (collectionRequest as? CollectionRequest.PlayTrack)?.id
}

data class SharingState(val data: Sharing? = null, val error: String? = null)

internal fun MusicState.canEditMusic(libraryId: String?) = libraries.find { it.id == libraryId }?.role.mayEdit

internal fun MusicState.musicScanTarget(): LibraryScan? {
    if (!isMusicRoot || catalogAccessDenied) return null
    val library = libraries.singleOrNull {
        it.displayed && it.enabled && (selectedLibraryId == null || it.id == selectedLibraryId)
    } ?: return null
    if (library.role != LibraryRole.Manager) return null
    when (library.storageBackend) {
        "local" -> Unit
        "gdrive" -> if (account?.isOwner != true) return null
        else -> return null
    }
    return LibraryScan(ScanKind.Music, library.id, library.name)
}

internal fun DailyRecommendations.authorizedFor(state: MusicState): DailyRecommendations {
    if (!state.librariesSupported) return this
    val allowed = state.libraries.filter { it.displayed }.map { it.id }.toSet()
    return copy(items = items.filter { it.track.libraryId in allowed })
}

@HiltViewModel
class MusicViewModel @Inject constructor(
    val repository: Repository, val imageLoader: ImageLoader, val settings: AppSettings, private val castSession: CastSessionBinding,
    val sharing: PlaybackSharing, val podcastProgress: PodcastProgress, val sleep: com.wildstring.app.playback.SleepTimer, val audioCache: AudioCache, val playbackHealth: com.wildstring.app.playback.PlaybackHealth, val playbackResolver: com.wildstring.app.playback.PlaybackResolver, @ApplicationContext private val context: Context,
) : ViewModel() {
    /** Player-only landscape the user asked for; most phones keep system auto-rotate off. Reset when the player collapses. */
    val playerLandscape = MutableStateFlow(false)
    val agent = AgentPlatform(repository) { owner, draft ->
        val deleted = revertedCreatedPlaylistId(draft)
        if (deleted != null) refreshCatalogAfterPlaylistDeletion(deleted, owner)
        else {
            invalidateCatalog(owner)
            refreshRevertedTrackAssets(repository, imageLoader, owner, draft, { lyricTrack }) { refreshLyrics(discardCurrent = true) }
            load()
        }
    }
    private val handoffChanges = Channel<Unit>(Channel.CONFLATED)
    val cast = com.wildstring.app.cast.CastCoordinator(
        context = context,
        repository = repository,
        scope = viewModelScope,
        podcastProgress = podcastProgress,
        liveQueueProvider = ::currentCastQueue,
        onPlaybackChanged = { handoffChanges.trySend(Unit) },
        onShouldStopAfterTrack = { endedEntryId ->
            val timer = sleep.state.value
            val stop = timer.expired(android.os.SystemClock.elapsedRealtime()) ||
                (timer.entryId != null && timer.entryId == endedEntryId)
            if (stop) sleep.cancel()
            stop
        },
        onPauseLocalPlayback = {
            sharing.detachLocalOutput()
            pausePlayback()
        },
    ).also { castSession.coordinator.value = it }
    internal val bookPlayback: BookPlaybackController
    internal val localTranscript = MutableStateFlow<LocalTranscript?>(null)
    private var agentJob: Job? = null
    private var agentNetworkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private fun connectionState(error: String? = null) = MusicState(account = repository.session.account, server = repository.session.endpoint?.toString().orEmpty(), serverSelection = repository.session.requestState()?.selection.orEmpty(), localHttp = repository.session.localHttp, error = error)
    private fun initialConnection() = connectionState().let { state ->
        if (repository.session.cacheScope() != null) state.copy(restore = SessionRestore.Checking) else state
    }
    private val mutable = MutableStateFlow(initialConnection())
    val state = mutable.asStateFlow()
    internal data class DailyState(
        val owner: String? = null,
        val batch: DailyRecommendations? = null,
        val busy: Boolean = false,
        val error: String? = null,
        val generation: Int = 0,
    )
    private val dailyState = MutableStateFlow(DailyState())
    internal val daily = dailyState.asStateFlow()

    private var dailyJob: Job? = null
    private fun clearDaily() {
        dailyJob?.cancel()
        dailyState.value = DailyState()
    }

    internal fun playDaily(entries: List<RecommendationItem>) {
        val first = entries.firstOrNull() ?: return
        play(entries.map { it.track })
        viewModelScope.launch {
            runCatching { repository.feedback(RecommendationFeedback(trackId = first.track.id, action = "accept")).close() }
        }
    }

    internal data class AvatarState(
        val owner: String? = null,
        val revision: Long = -1L,
        val version: String? = null,
        val loaded: Boolean = false,
    )
    private val avatarState = MutableStateFlow(AvatarState())
    internal val avatar = avatarState.asStateFlow()
    private var avatarJob: Job? = null

    private fun clearAvatarState() {
        avatarJob?.cancel()
        avatarJob = null
        avatarState.value = AvatarState()
    }

    internal fun clearAvatarVersion() {
        val owner = repository.session.cacheScope()
        avatarJob?.cancel()
        avatarJob = null
        avatarState.value = if (owner == null) AvatarState() else AvatarState(owner = owner, version = null, loaded = false)
    }

    internal fun ensureAvatar(owner: String?, revision: Long) {
        if (owner == null) {
            clearAvatarState()
            return
        }
        val current = avatarState.value
        if (current.owner == owner && current.revision == revision && (current.loaded || avatarJob?.isActive == true)) return
        // Preserve the existing version hash for the same account while refreshing to avoid placeholder flash.
        val retained = current.version.takeIf { current.owner == owner }
        avatarJob?.cancel()
        avatarState.value = AvatarState(owner = owner, revision = revision, version = retained, loaded = false)
        avatarJob = viewModelScope.launch {
            try {
                val value = repository.feature("auth/avatar/info").text("version").takeIf { it.matches(Regex("[a-f0-9]{64}")) }
                if (owner == repository.session.cacheScope()) {
                    avatarState.value = AvatarState(owner = owner, revision = revision, version = value, loaded = true)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (owner == repository.session.cacheScope()) {
                    avatarState.value = AvatarState(owner = owner, revision = revision, version = retained, loaded = true)
                }
            }
        }
    }

    private val albumDetailCache = object : LinkedHashMap<String, Album>(24, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Album>?) = size > 24
    }
    private val missingTracksCache = mutableMapOf<String, Page<MissingTrack>>()
    private val podcastPublisherCache = mutableMapOf<String, PodcastPublisherDetail>()

    private fun clearTransientCaches() {
        albumDetailCache.clear()
        missingTracksCache.clear()
        podcastPublisherCache.clear()
        BookCoverAuraCache.clear()
    }

    internal fun cachedAlbumDetail(id: String): Album? = albumDetailCache[id]
    internal fun rememberAlbumDetail(album: Album) { albumDetailCache[album.id] = album }

    private fun missingKey(owner: String?, playlistId: String?) = "${owner.orEmpty()}:${playlistId.orEmpty()}"
    internal fun cachedMissingTracks(owner: String?, playlistId: String?): Page<MissingTrack>? =
        missingTracksCache[missingKey(owner, playlistId)]
    internal fun rememberMissingTracks(owner: String?, playlistId: String?, page: Page<MissingTrack>) {
        missingTracksCache[missingKey(owner, playlistId)] = page
    }
    internal fun invalidateMissingTracks(owner: String?, playlistId: String?) {
        missingTracksCache.remove(missingKey(owner, playlistId))
    }

    internal fun cachedPodcastPublisher(id: String): PodcastPublisherDetail? = podcastPublisherCache[id]
    internal fun rememberPodcastPublisher(detail: PodcastPublisherDetail) { podcastPublisherCache[detail.publisher.id] = detail }

    internal val bookImageLoader: ImageLoader by lazy {
        ImageLoader.Builder(context).okHttpClient(repository.client).networkObserverEnabled(false).diskCache {
            DiskCache.Builder().directory(File(context.filesDir, "book_cache/images"))
                .maxSizeBytes(32L * 1024 * 1024).build()
        }.build()
    }

    internal fun loadDaily(refresh: Boolean = false) {
        if (state.value.librariesSupported && state.value.libraries.none { it.displayed }) return
        val owner = repository.session.cacheScope() ?: return
        val previous = daily.value.takeIf { it.owner == owner }
        if (previous?.busy == true) return
        val loading = (previous ?: DailyState(owner)).copy(busy = true, error = null)
        dailyJob?.cancel()
        dailyState.value = loading
        dailyJob = viewModelScope.launch {
            fun publish(next: DailyState) {
                if (isActive && repository.session.cacheScope() == owner)
                    dailyState.value = next.copy(batch = next.batch?.authorizedFor(state.value))
            }
            try {
                if (!refresh && loading.batch == null && state.value.librariesSupported) publish(loading.copy(batch = repository.cachedDaily()))
                val result = repository.daily(refresh)
                publish(loading.copy(batch = result, generation = loading.generation + if (refresh) 1 else 0))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                publish(daily.value.copy(error = friendlyError(error)))
            } finally {
                publish(daily.value.copy(busy = false))
            }
        }
    }

    internal fun ensureDaily() {
        val owner = repository.session.cacheScope() ?: return
        val previous = daily.value.takeIf { it.owner == owner }
        if (previous?.batch != null && previous.error == null) return
        loadDaily(refresh = false)
    }

    val podcastBrowser = PodcastBrowser(viewModelScope, repository.session::cacheScope,
        repository::podcasts, repository::cachedPodcastDetail, repository::podcastDetail,
        repository::refreshPodcast)
    private val mutablePosition = MutableStateFlow(0L)
    val position = mutablePosition.asStateFlow()
    private val mutableBuffered = MutableStateFlow(0L)
    private val buffering = PlaybackBuffering(repository.client.readTimeoutMillis)
    val buffered = mutableBuffered.asStateFlow()
    var controller: Player? = null
        private set
    private val controllerFuture = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
        .setConnectionHints(android.os.Bundle().apply { putBoolean(LOCAL_MUSIC_CONTROLLER, true) }).buildAsync()
    private var selectionJob: Job? = null
    private var loadJob: Job? = null
    private var lyricJob: Job? = null
    private val rangeJobs = mutableMapOf<Int, Job>()
    private val windows = object : LinkedHashMap<String, CatalogWindow>(12, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CatalogWindow>?) = size > 12
    }
    private val browseIndices = mutableMapOf<String, BrowseIndex>()
    private var progressJob: Job? = null
    private var handoffJob: Job? = null
    private data class CatalogSource(val query: CatalogQuery, val generation: Long, val revision: Long, val server: ServerRequestState?, val owner: String?, val editions: Map<String, String>)
    private data class CatalogPlayback(
        val source: CatalogSource, val total: Int, val offset: Int, val tracks: List<Track>,
        val entryIds: List<String>, val local: List<Track>? = null,
    ) {
        val range get() = offset until offset + tracks.size
        fun position(entryId: String?) = entryIds.indexOf(entryId).takeIf { it >= 0 }?.plus(offset)
    }
    private var catalogPlayback: CatalogPlayback? = null
    private var modeBeforePodcast: MusicPlayMode? = null
    private var collectionPlaybackJob: Job? = null
    private val queueAdditionLock = Mutex()
    private fun catalogSource() = CatalogSource(query().copy(offset = 0), loadGeneration, repository.cache.catalogRevision,
        repository.session.requestState(), repository.session.cacheScope(), mutable.value.albumEditions)

    private var localOnlyPlaybackEpoch = 0L
    // Queue edits bump localOnlyPlaybackEpoch before any lock; exclude cast.queueEditRevision so
    // an in-flight enqueueTracks() finishing inside queueAdditionLock cannot invalidate a newer playCollection().
    private val localPlaybackEpoch: Long
        get() = localOnlyPlaybackEpoch + cast.queueRevision
    // Automatic and manual cross-device handoff must still abort if an already-started queue edit finishes in-flight.
    private val sharedHandoffEpoch: Long
        get() = localPlaybackEpoch + cast.queueEditRevision + bookPlayback.handoffEpoch
    private fun idleForHandoff() = controller?.let { !it.isPlaying && !it.playWhenReady } == true &&
        !cast.state.value.isCasting && bookPlayback.idleForHandoff && !podcastQueues.preparingPlayback &&
        podcastProgress.prompt.value == null && !mutable.value.collecting
    private fun bumpLocalPlaybackEpoch(): Long {
        localOnlyPlaybackEpoch++
        cast.queueRevision++
        return localPlaybackEpoch
    }
    private fun bumpQueueEditEpoch() {
        castSession.queueFill?.cancel()
        localOnlyPlaybackEpoch++
        cast.onQueueEdited()
    }
    private var queueReplacementGeneration = 0L
    private var pendingSeekTargetMs: Long? = null
    private var pendingSeekAtElapsedMs = 0L
    private var lastPositionEntryId: String? = null
    private var diskBufferKey: String? = null
    private var diskBufferedMs = 0L
    private var diskBufferedFull = false
    private var diskBufferJob: Job? = null
    private var offlineSyncJob: Job? = null
    private val offlineSyncLock = kotlinx.coroutines.sync.Mutex()
    private val mutableOfflineSync = MutableStateFlow("")
    val offlineSyncStatus = mutableOfflineSync.asStateFlow()
    private var albumNavigationJob: Job? = null
    private var lyricTrack: String? = null
    private var invalidationMessage: String? = null
    // Invalidation erases the saved account before the login form opens.
    private var expiredAccountId: String? = null
    private var supersededInvalidationSelection: String? = null
    @Volatile private var authGeneration = 0
    private var loadGeneration = 0L
    internal val navigation = LibraryNavigation()
    private val favoriteJobs = mutableSetOf<String>()
    private val playlistJobs = mutableSetOf<String>()
    private val optimisticFavorites = mutableMapOf<String, Boolean>()
    val pendingPodcastFavorites = MutableStateFlow<Set<String>>(emptySet())
    val podcastFavoriteOverrides = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    @Volatile private var queueSnapshot: List<QueueRow> = emptyList()
    private val pages = object : LinkedHashMap<String, CatalogPage>(24, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CatalogPage>?) = size > 24
    }
    private fun query() = navigation.page.query
    private fun MusicState.withPage(page: CatalogPage) = copy(tracks = page.tracks.map { row ->
        val track = row.activeEdition(albumEditions)
        track.copy(loved = optimisticFavorites[track.id] ?: repository.knownTracks[track.id]?.loved ?: track.loved)
    }, albums = page.albums, artists = page.artists,
        addedTracks = page.addedTracks.orEmpty(), playlists = page.playlists, total = page.total, discs = page.discs.orEmpty(), hasContent = true)
    private fun MusicState.withWindow(value: CatalogWindow): MusicState {
        val ordered = value.pages.toSortedMap().values
        return withPage(CatalogPage(tracks = ordered.flatMap { it.tracks }, albums = ordered.flatMap { it.albums },
            artists = ordered.flatMap { it.artists }, playlists = ordered.flatMap { it.playlists }, addedTracks = ordered.flatMap { it.addedTracks.orEmpty() }, total = value.total, discs = ordered.firstOrNull()?.discs)).copy(window = value)
    }
    private fun cancelRanges() {
        val active = rangeJobs.values.toList()
        rangeJobs.clear()
        active.forEach { it.cancel() }
    }
    suspend fun cacheUsage(): Triple<Long, Long, Long> = withContext(Dispatchers.IO) { val (metadata, art) = repository.cache.usage(); Triple(metadata, art + repository.bookCacheBytes(), audioCache.bytes()) }
    internal val bookDirectories = BookDirectories()
    internal var shelf by mutableStateOf(ShelfSnapshot(repository.session.cacheScope()))
        private set
    internal val runningScans = mutableStateSetOf<LibraryScan>()
    internal val pdfDrafts = PdfDrafts(viewModelScope, repository, context)
    internal val handwritingModels = HandwritingModelManager(viewModelScope)
    internal val readerModels by lazy { ReaderModelManager(viewModelScope, context, repository) }
    internal val readerFonts = ReaderFontManager(viewModelScope, context, repository)
    internal val inkRecognition = InkRecognitionCoordinator(viewModelScope, context, repository, handwritingModels, ::notify)
    private val externalEbookFlow = MutableStateFlow<ExternalEbookImport?>(null)
    internal val pendingExternalEbook: StateFlow<ExternalEbookImport?> = externalEbookFlow.asStateFlow()
    internal fun queueExternalEbookImport(item: ExternalEbookImport) { externalEbookFlow.value = item }
    internal fun clearExternalEbookImport() { externalEbookFlow.value = null }

    fun clearCache() = viewModelScope.launch {
        val owner = repository.session.cacheScope()
        val profile = repository.session.storageScope()
        withContext(Dispatchers.IO) {
            repository.cache.clear(owner)
            audioCache.clear(owner)
            if (profile != null) trimPdfCache(pdfCache(context, profile), 0)
        }
        bookDirectories.clear()
        repository.clearBookshelfStorage()
        if (owner == repository.session.cacheScope()) {
            loadGeneration++
            shelf = ShelfSnapshot(owner)
            clearDaily()
            clearAvatarState()
            clearTransientCaches()
            pages.clear(); windows.clear(); browseIndices.clear(); cancelRanges(); podcastBrowser.reset(); imageLoader.memoryCache?.clear()
        }
    }
    private fun requireOwner(owner: String?) { if (owner == null || owner != repository.session.cacheScope()) throw CancellationException(AppLanguage.string(R.string.vm_server_or_account_changed)) }
    private suspend fun invalidateCatalog(owner: String? = repository.session.cacheScope()) {
        requireOwner(owner); loadGeneration++; albumDetailCache.clear(); missingTracksCache.clear(); pages.clear(); windows.clear(); browseIndices.clear(); cancelRanges()
        withContext(Dispatchers.IO) { repository.cache.invalidateCatalog(owner) }
        requireOwner(owner)
    }

    private val podcastQueues = PodcastQueueController(
        repository, settings, context, viewModelScope, { deviceId() }, { controller },
        { preparePodcastAdvance() },
        { tracks, index, position, autoplay, items -> playPrepared(tracks, index, autoplay, position, false, items) },
        { owner -> requireOwner(owner) },
        { podcastProgress.positions.value },
        { episodeId -> podcastProgress.prepareNextAutomatically(episodeId) },
        { cast.state.value.displayedTrack(mutable.value.current)?.podcastEpisodeId },
        startPlaybackWithContext = { tracks, index, position, autoplay, items, followsQueue, onCommitted ->
            playPrepared(tracks, index, autoplay, position, false, items, podcastQueueContext = followsQueue, onCommitted = onCommitted)
        },
        onQueueMutated = {
            rebuildQueue()
            bumpQueueEditEpoch()
        },
    )
    val podcastCloud = podcastQueues.state
    internal val followsPodcastQueue get() = podcastQueues.followsQueue()

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_TIMELINE_CHANGED) || events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) || events.contains(Player.EVENT_MEDIA_METADATA_CHANGED)) {
                rebuildQueue()
                podcastQueues.refreshAutoPreview()
            }
            refreshPlayer()
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) && player.currentMediaItem != null) {
                if (mutable.value.current?.isPodcast == true) preparePodcastAdvance()
                else {
                    modeBeforePodcast?.let { mode ->
                        modeBeforePodcast = null
                        player.repeatMode = mode.repeatMode
                        player.shuffleModeEnabled = mode == MusicPlayMode.Shuffle
                    }
                    fillMusicWindow()
                }
            }
        }
    }

    data class OfflineConfirmation(
        val count: Int,
        internal val tracks: List<Track>,
        internal val owner: String,
        internal val catalogRevision: Long,
    )
    private val mutableOfflineConfirmation = MutableStateFlow<OfflineConfirmation?>(null)
    val offlineConfirmation = mutableOfflineConfirmation.asStateFlow()
    private val offlineRequestLock = kotlinx.coroutines.sync.Mutex()

    init {
        bookPlayback = BookPlaybackController(
            repository = repository,
            cast = cast,
            scope = viewModelScope,
            context = context,
            onPlayStarted = {
                castSession.handsetPlayer?.pause()
                mutable.update { it.copy(bookBarActive = true, handoff = null) }
            },
            onSessionCleared = {
                mutable.update { it.copy(bookBarActive = false) }
            },
        )
        settings.bindAccount(repository.session.activeServerId, repository.session.account?.id)
        viewModelScope.launch { state.map { it.connected to it.account?.id }.distinctUntilChanged().collect { (connected, _) -> cast.onSessionActive(connected); if (connected) refreshLibraries() } }
        viewModelScope.launch { podcastProgress.queueChanges.collect { podcastQueues.refresh() } }
        viewModelScope.launch { repository.libraryAccessChanges.collect {
            bookDirectories.clear()
            shelf = ShelfSnapshot(repository.session.cacheScope())
            refreshLibraries(recheck = true)
        } }
        viewModelScope.launch { repository.session.profiles.collect { owner ->
            castSession.queueFill?.cancel()
            catalogPlayback = null
            modeBeforePodcast = null
            bookDirectories.clear()
            shelf = ShelfSnapshot(owner)
            runningScans.clear()
            repository.selectLibrary(null)
            pdfDrafts.changeOwner()
            inkRecognition.changeOwner()
            clearDaily()
            localTranscript.value = null
            mutableOfflineConfirmation.update { it?.takeIf { request -> request.owner == owner } }
            settings.bindAccount(repository.session.activeServerId, repository.session.account?.id)
            agent.reset(); cast.reset(); podcastBrowser.reset(); podcastQueues.reset()
        } }
        viewModelScope.launch {
            cast.state.mapNotNull { st ->
                val playback = st.activeState?.takeIf { it.trackId != null }
                if (st.isCasting && st.bookTrack == null && playback != null) Triple(playback, st.activeQueue, st.lastTransitionAutomatic) else null
            }.map { (playback, queue, automatic) ->
                Triple(playback.trackId, queue?.reported(playback), automatic)
            }.distinctUntilChanged().collect { (remoteTrackId, queue, automatic) ->
                val c = controller ?: return@collect
                val live = currentCastQueue()
                val idx = if (queue != null && live != null && queue.tracks.getOrNull(queue.index)?.id == remoteTrackId) {
                    val index = queue.indexIn(live)
                    live.entryIds.getOrNull(index)?.let { id -> queueSnapshot.indexOfFirst { it.entryId == id } }?.takeIf { it >= 0 }
                } else queueSnapshot.indexOfFirst { it.trackId == remoteTrackId }.takeIf { it >= 0 }
                if (idx != null && idx != c.currentMediaItemIndex) {
                    handleCastSleepTransition(
                        sleep = sleep,
                        previousEntryId = c.currentMediaItem?.mediaId,
                        nextEntryId = c.getMediaItemAt(idx).mediaId,
                        automatic = automatic,
                        onPauseRemote = cast::pauseRemote,
                    )
                    if (c is com.wildstring.app.playback.AbsolutePlayer) c.seekProgrammatically(idx, 0L)
                    else c.seekToDefaultPosition(idx)
                    refreshPlayer()
                }
            }
        }
        viewModelScope.launch {
            combine(state, cast.state) { local, remote -> remote.remoteTrackId ?: local.current?.id }
                .distinctUntilChanged().collect(::loadPlaybackLyrics)
        }
        controllerFuture.addListener({
            // The connected controller keeps the service bound. Queue operations use
            // the handset timeline, while MediaSession can publish a remote item.
            runCatching { controllerFuture.get(); checkNotNull(castSession.handsetPlayer) }.onSuccess { c ->
                controller = c; c.addListener(playerListener); rebuildQueue(); refreshPlayer()
            }
                .onFailure { notify(AppLanguage.string(R.string.vm_player_connection_failed)) }
        }, ContextCompat.getMainExecutor(context))
        viewModelScope.launch { repository.session.invalidations.collect { selection ->
            yield()
            if (selection == supersededInvalidationSelection || selection != repository.session.requestState()?.selection.orEmpty()) return@collect
            if (DiagnosticLog.enabled.value) expiredAccountId = mutable.value.account?.id
            DiagnosticLog.record("session", "invalidated")
            cast.reset()
            authGeneration++; optimisticFavorites.clear(); pendingPodcastFavorites.value = emptySet(); podcastFavoriteOverrides.value = emptyMap()
            loadGeneration++; clearDaily(); clearAvatarState(); clearTransientCaches()
            loadJob?.cancel(); lyricJob?.cancel(); lyricTrack = null; pages.clear(); windows.clear(); browseIndices.clear(); cancelRanges(); navigation.reset(); repository.knownTracks.clear(); controller?.stop(); controller?.clearMediaItems(); bookPlayback.stopAndClose()
            val message = invalidationMessage ?: AppLanguage.string(R.string.vm_login_expired)
            invalidationMessage = null
            mutable.value = connectionState(message.takeIf { it.isNotBlank() })
            imageLoader.memoryCache?.clear()
        } }
        viewModelScope.launch { repository.connectionRoutes.changes.collect {
            imageLoader.memoryCache?.clear()
            mutable.update { it.copy(connected = true, offline = false, error = null) }
            load()
        } }
        if (mutable.value.restore == SessionRestore.Checking) resumeServer()
    }

    fun retrySession() {
        if (mutable.value.restore == SessionRestore.Unreachable) resumeServer()
    }

    fun showSignIn() {
        if (mutable.value.restore == SessionRestore.Unreachable) mutable.value = connectionState()
    }

    private fun resumeServer() {
        DiagnosticLog.record("session.restore", "checking")
        mutable.update { it.copy(restore = SessionRestore.Checking, error = null, connecting = true) }
        selectionJob = viewModelScope.launch {
            val generation = authGeneration
            val selection = repository.session.requestState()?.selection
            fun requireSelection() { if (generation != authGeneration || selection != repository.session.requestState()?.selection) throw CancellationException(AppLanguage.string(R.string.vm_server_changed)) }
            try {
                val saved = repository.cachedCatalog(CatalogQuery())
                    ?: repository.cachedCatalog(CatalogQuery(tab = "library", kind = "albums", title = AppLanguage.string(R.string.vm_title_library)))
                    ?: repository.downloads.entries.value.filter { it.state == "complete" && it.track.bookClip == null }.map { it.track }.takeIf { it.isNotEmpty() }?.let { CatalogPage(tracks = it, total = it.size) }
                val home = repository.cachedHome()
                requireSelection()
                if (saved != null && repository.session.cacheScope() != null) {
                    mutable.update { it.withWindow(CatalogWindow(mapOf(0 to saved))).copy(connected = true, restore = SessionRestore.Idle, offline = true, contentKey = query().key, home = home) }
                    pages[query().key] = saved
                }
                val status = repository.status()
                requireSelection()
                if (status.authenticated) {
                    DiagnosticLog.record("session.restore", "accepted")
                    val changed = repository.acceptAccount(status.user)
                    if (generation != authGeneration) throw CancellationException(AppLanguage.string(R.string.vm_server_changed))
                    if (changed) {
                        DiagnosticLog.enable(false)
                        loadGeneration++; clearDaily(); clearAvatarState(); clearTransientCaches()
                        pages.clear(); windows.clear(); browseIndices.clear(); cancelRanges(); navigation.reset(); controller?.stop(); controller?.clearMediaItems()
                        mutable.update { connectionState().copy(account = status.user, connected = true) }
                    }
                    mutable.update { it.copy(connected = true, restore = SessionRestore.Idle, offline = false,
                        account = status.user, serverVersion = status.version, serverBuild = status.build,
                        supportsRichMetadataFilters = status.supportsRichMetadataFilters) }
                    load()
                } else {
                    DiagnosticLog.record("session.restore", "unauthenticated")
                    repository.session.invalidate()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticLog.record("session.restore", if (e is IOException) "unreachable" else "failed")
                if (generation == authGeneration) mutable.update {
                    it.copy(error = if (it.connected && e is IOException) null else friendlyError(e),
                        restore = if (it.connected) SessionRestore.Idle else SessionRestore.Unreachable, offline = it.connected)
                }
            }
            finally { if (generation == authGeneration) mutable.update { it.copy(connecting = false) } }
        }
    }

    fun observeProgress(visible: Boolean) {
        observeAgent(visible)
        progressJob?.cancel()
        if (visible) progressJob = viewModelScope.launch { while (isActive) { refreshPlayer(); delay(500) } }
        handoffJob?.cancel()
        if (visible) handoffJob = viewModelScope.launch {
            while (isActive) {
                if (mutable.value.connected) {
                    runCatching { checkSharedPlayback() }
                    // Account events wake this same foreground check. HTTP remains the fallback.
                    withTimeoutOrNull(15_000) { handoffChanges.receive() }
                } else delay(500)
            }
        }
        offlineSyncJob?.cancel()
        if (visible) offlineSyncJob = viewModelScope.launch {
            while (isActive) {
                if (mutable.value.connected) runCatching { syncOfflinePlaylists() }
                delay(60_000)
            }
        }
    }
    private fun observeAgent(visible: Boolean) {
        agentJob?.cancel()
        val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
        agentNetworkCallback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        agentNetworkCallback = null
        if (!visible) return
        agentJob = viewModelScope.launch {
            combine(state.map { it.connected }.distinctUntilChanged(), repository.session.profiles) { connected, owner -> connected to owner }
                .distinctUntilChanged().collectLatest { (connected, owner) ->
                if (!connected || owner == null) return@collectLatest
                var first = true
                while (isActive) {
                    agent.refreshInbox(force = first); first = false; delay(300_000)
                }
            }
        }
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { viewModelScope.launch { if (mutable.value.connected) agent.refreshInbox(force = true) } }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback); agentNetworkCallback = callback }
    }
    private suspend fun stopForServerChange() {
        readerModels.cancelDownloads()
        // A pending expiry must not cancel an explicit reconnect while its first IO is suspended.
        // A later expiry rotates the selection token and remains actionable.
        supersededInvalidationSelection = repository.session.requestState()?.selection.orEmpty()
        val generation = ++authGeneration
        invalidationMessage = null
        loadGeneration++; clearDaily(); clearAvatarState(); clearTransientCaches(); optimisticFavorites.clear(); favoriteJobs.clear(); playlistJobs.clear(); pendingPodcastFavorites.value = emptySet(); podcastFavoriteOverrides.value = emptyMap()
        loadJob?.cancel(); lyricJob?.cancel(); lyricTrack = null; pages.clear(); windows.clear(); browseIndices.clear(); cancelRanges(); navigation.reset()
        repository.client.dispatcher.cancelAll(); sleep.cancel()
        controller?.stop(); controller?.clearMediaItems(); bookPlayback.stopAndClose(); repository.knownTracks.clear(); queueSnapshot = emptyList()
        withContext(Dispatchers.IO) { repository.downloads.awaitPendingPause(); repository.downloads.pauseAll(); repository.database.queue().clear() }
        if (generation != authGeneration) throw CancellationException(AppLanguage.string(R.string.vm_server_changed))
        imageLoader.memoryCache?.clear()
    }
    fun switchServer(id: String) {
        if (id == repository.session.activeServerId && mutable.value.connected) return
        selectionJob?.cancel()
        selectionJob = viewModelScope.launch {
            stopForServerChange()
            DiagnosticLog.enable(false)
            repository.session.selectServer(id)
            repository.downloads.switchScope()
            mutable.value = initialConnection()
            if (mutable.value.restore == SessionRestore.Checking) resumeServer()
        }
    }
    suspend fun saveServer(id: String?, url: String, name: String, localHttp: Boolean): ServerConfiguration {
        val old = repository.session.servers.value.firstOrNull { it.id == id }
        val canonical = ServerAddress.normalize(url, localHttp).toString()
        require(repository.session.servers.value.none { it.url == canonical && it.id != id }) { AppLanguage.string(R.string.vm_server_already_saved) }
        val changedActive = id != null && id == repository.session.activeServerId && old?.url != canonical
        if (changedActive) { selectionJob?.cancel(); stopForServerChange(); DiagnosticLog.enable(false) }
        val saved = repository.session.saveServer(id, url, name, localHttp)
        if (changedActive) { repository.downloads.switchScope(); mutable.value = connectionState() }
        return saved
    }
    fun deleteServer(id: String) {
        if (id != repository.session.activeServerId) {
            repository.session.removeServer(id)
            return
        }
        selectionJob?.cancel()
        selectionJob = viewModelScope.launch {
            stopForServerChange()
            DiagnosticLog.enable(false)
            repository.session.removeServer(id)
            bookDirectories.clear()
            repository.clearBookshelfStorage()
            repository.downloads.switchScope()
            mutable.value = connectionState()
        }
    }
    fun connect(server: String, username: String, password: String, localHttp: Boolean): Job =
        connect(server, localHttp, LoginRequest(username.trim(), password))

    fun connectQr(server: String, localHttp: Boolean) = connect(server, localHttp, null)

    fun cancelQr() {
        if (mutable.value.qrLogin == null) return
        mutable.update { it.copy(qrLogin = null) }
        selectionJob?.cancel()
    }

    private fun connect(server: String, localHttp: Boolean, credentials: LoginRequest?): Job {
        selectionJob?.cancel()
        return viewModelScope.launch {
            var generation = authGeneration
            try {
                val base = ServerAddress.normalize(server, localHttp)
                stopForServerChange()
                generation = authGeneration
                mutable.update { it.copy(connecting = true, error = null) }
                val (authenticated, cookie) = repository.authenticate(base) { api ->
                    if (credentials != null) api.login(credentials).close()
                    else {
                        awaitQrLogin(api) { display -> mutable.update { it.copy(qrLogin = display) } }
                        mutable.update { it.copy(qrLogin = null) }
                    }
                }
                if (generation != authGeneration) throw CancellationException(AppLanguage.string(R.string.vm_server_changed))
                if (DiagnosticLog.enabled.value) {
                    val previous = repository.session.account?.id ?: expiredAccountId
                    if (previous == null || previous != authenticated.user?.id || repository.session.endpoint != base) {
                        DiagnosticLog.enable(false)
                    }
                }
                expiredAccountId = null
                DiagnosticLog.record("session", if (credentials == null) "qr_login" else "signed_in")
                repository.session.configure(server, localHttp)
                repository.session.write(null)
                repository.session.write(cookie)
                authenticated.server?.let(repository.session::updateServerInfo)
                repository.downloads.switchScope()
                repository.acceptAccount(authenticated.user)
                if (generation != authGeneration) return@launch
                mutable.value = connectionState().copy(account = authenticated.user, connected = true, serverVersion = authenticated.version, serverBuild = authenticated.build, supportsRichMetadataFilters = authenticated.supportsRichMetadataFilters)
                load()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == authGeneration) mutable.update { it.copy(error = if (credentials != null && e is HttpException && e.code() == 401) AppLanguage.string(R.string.vm_invalid_credentials) else if (e is IllegalStateException) e.message else friendlyError(e)) } }
            finally { if (generation == authGeneration) mutable.update { it.copy(connecting = false, qrLogin = null) } }
        }.also { selectionJob = it }
    }
    fun logout(): Job {
        DiagnosticLog.enable(false)
        selectionJob?.cancel()
        val serverId = repository.session.activeServerId
        val accountId = repository.session.account?.id
        return viewModelScope.launch {
            clearBookVoicePrefs(context, serverId, accountId)
            stopForServerChange()
            val generation = authGeneration
            invalidationMessage = ""
            runCatching { repository.logout() }
            if (generation == authGeneration) mutable.value = connectionState()
        }.also { selectionJob = it }
    }

    suspend fun updateProfile(username: String, displayName: String, email: String) {
        val updated = repository.updateProfile(username, displayName, email)
        mutable.update { it.copy(account = updated) }
    }

    suspend fun updateLanguage(language: String) {
        val updated = repository.updateLanguage(language)
        mutable.update { it.copy(account = updated) }
    }

    suspend fun changePassword(current: String, next: String) {
        repository.changePassword(current, next)
        DiagnosticLog.record("session", "password_changed")
        invalidationMessage = AppLanguage.string(R.string.vm_password_changed_relogin)
        repository.session.invalidate()
    }
    fun refreshLyrics(discardCurrent: Boolean = false) {
        val id = lyricTrack ?: return
        lyricJob?.cancel()
        lyricJob = viewModelScope.launch {
            mutable.update { it.copy(lyrics = if (discardCurrent) Lyrics() else it.lyrics, lyricsLoading = true, lyricsError = null) }
            try { val lyrics = repository.lyrics(id); if (lyricTrack == id) mutable.update { it.copy(lyrics = lyrics) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (lyricTrack == id) mutable.update { it.copy(lyricsError = friendlyError(e)) } }
            finally { if (lyricTrack == id) mutable.update { it.copy(lyricsLoading = false) } }
        }
    }

    internal fun openPersonalPage() {
        if (query().tab == "profile") return
        navigation.openPersonalPage()
        show(query())
    }

    fun navigate(tab: String) {
        if (tab == query().tab) return
        navigation.select(tab)
        show(query())
    }

    internal fun returnToCatalogHome(): Boolean {
        cancelAlbumNavigation()
        val discover = query().tab == "search" && query().kind != "discover"
        if (!discover && navigation.depth == 0 && query().libraryId == null) return false
        navigation.toRoot()
        show(if (discover) CatalogQuery() else query().copy(libraryId = null))
        return true
    }

    fun refreshLibraries(recheck: Boolean = false) = viewModelScope.launch {
        val owner = repository.session.cacheScope()
        refreshSharing()
        var hadDaily = daily.value.owner != null
        if (recheck) {
            clearDaily()
            mutable.update { it.copy(home = null) }
        }
        try {
            if (recheck) withContext(Dispatchers.IO) { repository.cache.invalidateCatalog(owner) }
            val libraries = repository.libraries()
            requireOwner(owner)
            hadDaily = hadDaily || daily.value.owner != null
            val allowed = libraries.map { it.id }.toSet()
            val old = mutable.value
            val accessChanged = recheck || !old.librariesSupported || old.libraries != libraries
            if (accessChanged) clearDaily()
            val revoked = old.libraries.any { it.id !in allowed }
            fun permitted(track: Track?) = track?.let { it.isPodcast || (it.libraryId != null && it.libraryId in allowed) } ?: false
            val forbidden = repository.knownTracks.values.filterNot(::permitted).map { it.id }.toSet()
            controller?.let { player ->
                if (old.current != null && !permitted(old.current)) player.pause()
                for (index in player.mediaItemCount - 1 downTo 0) {
                    val extras = player.getMediaItemAt(index).mediaMetadata.extras
                    val trackId = extras?.getString("track_id")
                    val extraLibraryId = extras?.getString("library_id")
                    if (shouldRemoveQueueItemForLibraries(
                            trackId = trackId,
                            knownTrack = trackId?.let { repository.knownTracks[it] },
                            extraLibraryId = extraLibraryId,
                            allowedLibraries = allowed,
                            forbiddenTrackIds = forbidden,
                            revoked = revoked,
                        )
                    ) {
                        player.removeMediaItem(index)
                    }
                }
            }
            repository.knownTracks.keys.removeAll(forbidden)
            if (revoked || forbidden.isNotEmpty()) mutableOfflineConfirmation.value = null
            withContext(Dispatchers.IO) { repository.downloads.removeMatching(owner) { !permitted(it) } }
            requireOwner(owner)
            val visible = libraries.filter { it.displayed }
            if (visible.size < 2 || visible.none { it.id == repository.selectedLibraryId }) repository.selectLibrary(null)
            mutable.update { it.copy(libraries = libraries, librariesSupported = true, selectedLibraryId = repository.selectedLibraryId) }
            if (accessChanged) {
                loadGeneration++; loadJob?.cancel(); albumNavigationJob?.cancel()
                invalidateCatalog(owner)
                if (revoked || forbidden.isNotEmpty()) {
                    withContext(Dispatchers.IO) { repository.cache.clear(owner) }
                    requireOwner(owner)
                    imageLoader.memoryCache?.clear()
                }
                if (hadDaily && libraries.any { it.displayed }) loadDaily()
                navigation.resetCatalog(query().copy(libraryId = repository.selectedLibraryId,
                    collection = null, collectionId = null, playlist = null, albumFilter = null, artistLibraryId = null))
                mutable.update { it.copy(home = null, tracks = emptyList(), addedTracks = emptyList(), albums = emptyList(), artists = emptyList(),
                    window = CatalogWindow(), playlists = emptyList(), total = 0, hasContent = false, activePlaylist = null,
                    canGoBack = navigation.depth > 0 && !navigation.filteringLibrary, collection = null, collectionId = null,
                    albumFilter = null, artistLibraryId = null) }
                load()
            }
        } catch (e: CancellationException) { throw e }
        catch (error: Exception) {
            // A failed permission recheck must not restore old picks.
            if (recheck && hadDaily && owner == repository.session.cacheScope()) {
                dailyState.value = DailyState(owner, error = friendlyError(error))
            }
        }
    }

    fun togglePodcastFollow(podcast: PodcastSummary) = viewModelScope.launch {
        val owner = repository.session.cacheScope()
        try {
            val followed = repository.followPodcast(podcast.id, !podcast.followed)
            requireOwner(owner)
            podcastBrowser.followed(podcast.id, followed)
            repository.clearDiscoveryCache()
            notify(if (followed) AppLanguage.string(R.string.vm_followed_podcast) else AppLanguage.string(R.string.vm_unfollowed_podcast))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { notify(friendlyError(e)) }
    }

    internal fun scanLibrary(target: LibraryScan, isCurrent: () -> Boolean) = viewModelScope.launch {
        val owner = repository.session.cacheScope() ?: return@launch
        if (!runningScans.add(target)) return@launch
        val result = try {
            repository.api().scanLibrary(target, RequestOwner(owner))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            requireOwner(owner)
            if (isCurrent()) notify(friendlyError(e))
            return@launch
        } finally {
            if (owner == repository.session.cacheScope()) runningScans.remove(target)
        }
        requireOwner(owner)
        if (result == ScanResult.Denied) {
            // Remove stale management actions even if the permission refresh fails.
            if (target.kind == ScanKind.Music) {
                mutable.update { state -> state.copy(libraries = state.libraries.map {
                    if (it.id == target.id) it.copy(role = null) else it
                }) }
                refreshLibraries()
            } else {
                shelf.libraries = shelf.libraries?.map { if (it.id == target.id) it.copy(role = null) else it }
                refreshShelf()
                refreshSharing()
            }
        }
        if (!isCurrent()) return@launch
        val message = when (result) {
            is ScanResult.Books -> AppLanguage.string(R.string.library_scan_summary, target.name,
                result.added, result.updated, result.errors)
            ScanResult.Completed -> AppLanguage.string(R.string.library_scan_done, target.name)
            ScanResult.Partial -> AppLanguage.string(R.string.library_scan_partial, target.name)
            ScanResult.Failed -> AppLanguage.string(R.string.library_scan_failed, target.name)
            ScanResult.Busy -> AppLanguage.string(R.string.library_scan_busy, target.name)
            ScanResult.Denied -> AppLanguage.string(R.string.library_scan_denied, target.name)
        }
        notify(message)
        if (result is ScanResult.Books) refreshShelf()
        if (result == ScanResult.Completed || result == ScanResult.Partial) load(preserveWindow = true)
    }

    fun refreshShelf() {
        mutable.update { it.copy(shelfRevision = it.shelfRevision + 1) }
        if (state.value.kind == "discover") load()
    }

    fun refreshSharing() = viewModelScope.launch {
        val owner = repository.session.cacheScope() ?: return@launch
        val next = try {
            SharingState(data = repository.api().sharing(RequestOwner(owner)))
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            SharingState(error = friendlyError(error))
        }
        requireOwner(owner)
        val previous = state.value.sharing.data?.spaces
        val changed = previous != null && next.data != null && previous != next.data.spaces
        if (changed && previous.filter { it.kind == "book" } != next.data.spaces.filter { it.kind == "book" }) {
            shelf = ShelfSnapshot(owner)
        }
        if (changed && previous.filter { it.kind == "podcast" } != next.data.spaces.filter { it.kind == "podcast" }) {
            podcastBrowser.reset()
            repository.clearDiscoveryCache()
        }
        mutable.update { it.copy(sharing = next, home = if (changed) null else it.home) }
        if (changed && state.value.kind == "discover") load()
    }

    fun filterSongs(libraryId: String?) {
        if (libraryId == query().libraryId) return
        val target = query().copy(libraryId = libraryId)
        // Back from a temporary library previews all songs, preserving the unfiltered viewport.
        if (libraryId == null) navigation.pop()
        else if (!navigation.filteringLibrary) navigation.open(target, libraryFilter = true)
        show(target)
    }

    private fun show(target: CatalogQuery, delayMs: Long = 0) {
        val context = catalogSortContext(target.kind, target.collection, target.albumFilter)
        val preference = context?.let { settings.catalogSort(repository.session.cacheScope(), it) }
        repository.selectLibrary(target.libraryId)
        val target = target.copy(offset = 0, sort = preference?.sort ?: target.sort, order = preference?.order ?: target.order,
            artistLibraryId = target.artistLibraryId.takeIf { target.collection == "artists" })
        navigation.page.query = target
        mutable.update { catalogState(it, target, navigation.depth > 0 && !navigation.filteringLibrary) }
        load(delayMs, preserveWindow = true)
    }

    /** A predictive preview only reads the cached window. It must not select a library,
     * restart a load or change the active query before the gesture is committed. */
    internal fun catalogState(current: MusicState, target: CatalogQuery, canGoBack: Boolean): MusicState {
        val savedWindow = windows[target.key] ?: pages[target.key]?.let { CatalogWindow(mapOf(0 to it)) }
        val next = current.copy(tab = target.tab, kind = target.kind, title = target.title, query = target.query, offset = target.offset,
            collection = target.collection, collectionId = target.collectionId, activePlaylist = target.playlist, role = target.role, sort = target.sort, order = target.order, albumFilter = target.albumFilter, discs = emptyList(),
            tagFilter = target.tagFilter, genreFilter = target.genreFilter, labelFilter = target.labelFilter, artistLibraryId = target.artistLibraryId,
            albumEditions = if (target.collectionId == current.collectionId && target.albumFilter == current.albumFilter &&
                target.collection == current.collection) current.albumEditions else emptyMap(),
            contentKey = target.key, selectedLibraryId = target.libraryId, canGoBack = canGoBack, error = null, catalogAccessDenied = false,
            window = CatalogWindow(), rangeLoading = emptySet(), rangeErrors = emptyMap(), browseIndex = browseIndices[target.key],
            tracks = emptyList(), addedTracks = emptyList(), albums = emptyList(), artists = emptyList(), playlists = emptyList(), total = 0, hasContent = false, loading = true)
        return if (savedWindow == null) next else next.withWindow(savedWindow)
    }

    fun back() {
        DiagnosticLog.record("navigation.back", "app")
        val origin = navigation.page
        navigation.pop()
        if (origin != navigation.page) show(query())
    }
    fun setReadingBook(active: Boolean) {
        mutable.update { if (it.readingBook == active) it else it.copy(readingBook = active) }
    }
    fun openBookDetail(bookId: String, resumeReading: Boolean = false, anchor: ArchiveAnchor? = null) {
        if (query().tab != "books") {
            navigation.openBook()
            show(query())
        }
        mutable.update {
            it.copy(
                readingBook = resumeReading,
                focusedBookId = bookId, focusedAnchor = anchor,
            )
        }
    }
    fun consumeFocusedBook() {
        mutable.update { if (it.focusedBookId == null) it else it.copy(focusedBookId = null, focusedAnchor = null) }
    }
    fun openPodcast(id: String) {
        navigate("podcast")
        navigation.podcastPage.open(PodcastPane.Show(id))
    }
    fun openPlayingPodcast() {
        val track = cast.state.value.displayedTrack(mutable.value.current) ?: return
        track.podcast?.podcastId?.let { openPodcast(it); return }
        val episodeId = track.podcastEpisodeId ?: return
        val owner = repository.session.cacheScope()
        viewModelScope.launch {
            try {
                val episode = repository.podcastEpisode(episodeId)
                requireOwner(owner)
                openPodcast(episode.podcastId)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { notify(friendlyError(error)) }
        }
    }
    /** Contract §5: podcasts never inherit music shuffle/repeat; either would block auto-advance. */
    private fun preparePodcastAdvance() {
        val c = controller ?: return
        if (podcastAdvanceBlocked(c.repeatMode == Player.REPEAT_MODE_ONE, c.repeatMode == Player.REPEAT_MODE_ALL, c.shuffleModeEnabled)) {
            modeBeforePodcast = MusicPlayMode.from(c.repeatMode, c.shuffleModeEnabled)
            c.repeatMode = Player.REPEAT_MODE_OFF
            c.shuffleModeEnabled = false
        }
    }

    fun refreshPodcastCloud() = podcastQueues.refresh()
    fun refreshPodcastQueuePreferences() = podcastQueues.refreshPreferences()
    fun refreshPodcastAutoPreview() = podcastQueues.refreshAutoPreview()
    fun retryPodcastQueueSync() = podcastQueues.retry()
    fun resolvePodcastQueueConflict(choice: PodcastQueueConflictChoice) = podcastQueues.resolveConflict(choice)
    fun removePodcastQueueEpisode(episodeId: String) = podcastQueues.removeQueued(episodeId)
    fun restorePodcastQueueRow(row: PodcastQueueRow, index: Int) = podcastQueues.restoreQueued(row, index)
    fun reorderPodcastPending(rows: List<PodcastQueueRow>) = podcastQueues.reorderPending(rows)
    fun updatePodcastShowPreference(podcastId: String, action: String, autoLimit: Int = 3) = podcastQueues.updateShow(podcastId, action, autoLimit)
    fun updatePodcastAutoContinue(enabled: Boolean) = podcastQueues.updateAutoContinue(enabled)
    fun clearPodcastQueueNotice() = podcastQueues.clearNotice()

    fun togglePodcastEpisodeFavorite(episodeId: String, loved: Boolean) = viewModelScope.launch {
        val profile = repository.session.cacheScope()
        val key = "$profile:podcast:$episodeId"
        if (!favoriteJobs.add(key)) return@launch
        val generation = authGeneration
        val previousIds = repository.podcastFavoriteIds.value
        val previousOverride = podcastFavoriteOverrides.value
        podcastFavoriteOverrides.value = previousOverride + (episodeId to loved)
        pendingPodcastFavorites.value = pendingPodcastFavorites.value + episodeId
        if (loved) repository.podcastFavoriteIds.value = previousIds + episodeId
        else repository.podcastFavoriteIds.value = previousIds - episodeId
        rememberPodcastEpisodeFavorite(episodeId, loved)
        try {
            repository.favoritePodcastEpisode(episodeId, loved)
            if (generation != authGeneration || profile != repository.session.cacheScope()) return@launch
            rememberPodcastEpisodeFavorite(episodeId, loved)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (generation == authGeneration && profile == repository.session.cacheScope()) {
                repository.podcastFavoriteIds.value = previousIds
                podcastFavoriteOverrides.value = previousOverride + (episodeId to !loved)
                rememberPodcastEpisodeFavorite(episodeId, !loved)
                notify(AppLanguage.string(R.string.vm_favorite_not_saved, friendlyError(e)))
            }
        } finally {
            favoriteJobs.remove(key)
            if (generation == authGeneration && profile == repository.session.cacheScope()) {
                pendingPodcastFavorites.value = pendingPodcastFavorites.value - episodeId
                podcastFavoriteOverrides.value = podcastFavoriteOverrides.value - episodeId
            }
        }
    }

    private suspend fun rememberPodcastEpisodeFavorite(episodeId: String, loved: Boolean) {
        val episode = repository.cachedPodcastEpisode(episodeId)
        val podcastId = episode?.podcastId
        if (podcastId != null) {
            val detail = repository.cachedPodcastDetail(podcastId)
            if (detail != null) {
                podcastBrowser.remember(detail.copy(episodes = detail.episodes.map {
                    if (it.id == episodeId) it.copy(loved = loved, favorite = loved) else it
                }))
            }
        }
    }

    fun markPodcastEpisodeCompleted(episodeId: String, completed: Boolean, durationSeconds: Int = 0) = viewModelScope.launch {
        try {
            val progress = repository.savePodcastProgress(episodeId, completed, durationSeconds, podcastProgress.deviceId())
            podcastProgress.recordManualProgress(episodeId, progress, completed)
            val episode = repository.cachedPodcastEpisode(episodeId)
            val podcastId = episode?.podcastId
            if (podcastId != null) {
                val detail = repository.cachedPodcastDetail(podcastId)
                if (detail != null) {
                    podcastBrowser.remember(detail.copy(episodes = detail.episodes.map {
                        if (it.id == episodeId) it.copy(completed = completed, positionSeconds = progress.positionSeconds.toInt()) else it
                    }))
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { notify(friendlyError(e)) }
    }

    fun refreshPodcastFavoriteIds() = viewModelScope.launch {
        try { repository.getPodcastFavoriteIds() } catch (_: Exception) {}
    }

    internal fun playPodcastSpeech(hit: PodcastSpeech) =
        podcastQueues.playSpeech(hit) { cast.state.value.activeTarget.canSeekSpeech() }

    fun playHomeEpisode(item: HomeEpisode) = podcastQueues.playHomeEpisode(item)

    fun playPodcastPendingQueue(startEpisodeId: String? = null) = podcastQueues.playFromQueue(startEpisodeId)

    /** Show, episode, search, and favorites. Follows that show and does not rewrite the queue. */
    fun playPodcastEpisode(episode: PodcastEpisode, podcast: PodcastSummary, positionMs: Long? = null, @Suppress("UNUSED_PARAMETER") preserveQueue: Boolean = true) {
        podcastQueues.playEpisode(episode, podcast, positionMs)
    }

    /** Previous / next stay in the context where playback started. */
    fun skipPodcastEpisode(offset: Int, automatic: Boolean = false) = viewModelScope.launch {
        if (offset == 0) return@launch
        if (cast.state.value.isCasting) {
            cast.step(offset, automatic = automatic)
            return@launch
        }
        val owner = repository.session.cacheScope()
        try {
            val c = controller ?: return@launch
            val id = podcastEpisodeId(c.currentMediaItem?.mediaMetadata?.extras?.getString("track_id")) ?: return@launch
            bumpLocalPlaybackEpoch()
            if (offset > 0 && c.hasNextMediaItem()) {
                if (automatic) podcastProgress.prepareNextAutomatically(podcastEpisodeId(c.getMediaItemAt(c.nextMediaItemIndex).mediaMetadata.extras?.getString("track_id")))
                c.seekToNextMediaItem()
                if (automatic) c.play()
                return@launch
            }
            if (offset < 0 && c.hasPreviousMediaItem()) {
                c.seekToPreviousMediaItem()
                return@launch
            }
            if (podcastQueues.followsQueue()) return@launch
            val episode = repository.cachedPodcastEpisode(id) ?: repository.podcastEpisode(id)
            val detail = repository.cachedPodcastDetail(episode.podcastId) ?: repository.podcastDetail(episode.podcastId)
            requireOwner(owner)
            val target = podcastManualNeighbor(episode, detail, podcastQueues.preferenceFor(episode.podcastId), offset, podcastProgress.positions.value) ?: run { if (offset > 0 && podcastProgress.positions.value[id]?.completed == true) notify(AppLanguage.string(R.string.podcast_already_completed)); return@launch }
            if (offset > 0 && podcastProgress.positions.value[id]?.completed != true) podcastQueues.onEpisodeFinished(id, advanceLocally = false)
            if (automatic) podcastProgress.prepareNextAutomatically(target.id)
            podcastQueues.playEpisode(target, detail.podcast, null)
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { notify(friendlyError(error)) }
    }

    /** Adds to the cloud queue only. Does not follow the show. */
    fun addPodcastEpisodeToQueue(episode: PodcastEpisode, podcast: PodcastSummary, next: Boolean = false) {
        repository.rememberPlaybackTrack(episode.toTrack(podcast))
        viewModelScope.launch { runCatching { repository.rememberPodcastEpisode(episode, podcast) } }
        podcastQueues.enqueue(episode, next)
    }
    private fun open(target: CatalogQuery) {
        navigation.open(target)
        show(target)
    }
    fun kind(kind: String) {
        val current = query()
        if (kind == current.kind) return
        if (navigation.filteringLibrary) navigation.pop()
        show(current.withoutMetadataFilters().copy(kind = kind, offset = 0, sort = "title",
            libraryId = current.libraryId.takeUnless { mutable.value.isMusicRoot }))
    }
    fun role(value: String) { show(query().copy(role = value, offset = 0)) }
    fun sort(value: String) {
        val current = query()
        val context = catalogSortContext(current.kind, current.collection, current.albumFilter) ?: return
        settings.catalogSort(repository.session.cacheScope(), context, CatalogSort(value, if (value in listOf("title", "name", "track_number", "artist")) "asc" else "desc"))
        show(current)
    }
    fun toggleSortOrder() {
        val current = query()
        val context = catalogSortContext(current.kind, current.collection, current.albumFilter) ?: return
        settings.catalogSort(repository.session.cacheScope(), context, CatalogSort(current.sort, if (current.order == "asc") "desc" else "asc"))
        show(current)
    }
    fun search(query: String) {
        show(this.query().withoutMetadataFilters().copy(kind = if (query.isBlank()) "discover" else "tracks", query = query.take(256), offset = 0,
            title = AppLanguage.string(R.string.nav_home), collection = null, collectionId = null, playlist = null, albumFilter = null), 300)
    }
    fun openAlbum(album: Album) = open(if (mutable.value.collection == "artists") query().withoutMetadataFilters().copy(kind = "tracks", albumFilter = album.id, title = album.title, query = "", offset = 0, sort = "title")
        else query().withoutMetadataFilters().copy(kind = "tracks", collection = "albums", collectionId = album.id, title = album.title, query = "", offset = 0, playlist = null, albumFilter = null, sort = "title"))
    fun cancelAlbumNavigation() { albumNavigationJob?.cancel() }
    fun openTrackAlbum(track: Track) {
        albumNavigationJob?.cancel()
        albumNavigationJob = viewModelScope.launch {
            val owner = repository.session.cacheScope()
            val generation = authGeneration
            val catalogGeneration = loadGeneration
            try {
                // Older queue/cache entries have no album ID; refresh the track before navigating.
                val current = if (track.albumId.isNullOrBlank()) repository.track(track.id) else track
                requireOwner(owner)
                if (generation != authGeneration || catalogGeneration != loadGeneration) return@launch
                val id = current.albumId?.takeIf { it.isNotBlank() }
                if (id == null) {
                    notify(AppLanguage.string(R.string.vm_cannot_read_album))
                    return@launch
                }
                // Open the whole album, clearing any artist/playlist/search constraints.
                val preference = settings.catalogSort(owner, "album-tracks")
                val destination = query().withoutMetadataFilters().copy(kind = "tracks", collection = "albums", collectionId = id,
                    title = current.album ?: AppLanguage.string(R.string.vm_unknown_album), query = "", offset = 0, playlist = null,
                    albumFilter = null, sort = preference.sort, order = preference.order, artistLibraryId = null)
                // Resolve the first page before dismissing the player. A failed lookup leaves it visible.
                val first = repository.catalog(destination)
                requireOwner(owner)
                if (generation != authGeneration || catalogGeneration != loadGeneration) return@launch
                pages[destination.key] = first
                windows[destination.key] = CatalogWindow(mapOf(0 to first))
                if (navigation.layers.last() is LibraryLayer.Player || destination.key != query().key) open(destination)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == authGeneration && catalogGeneration == loadGeneration && owner == repository.session.cacheScope())
                    notify(friendlyError(e))
            }
        }
    }
    fun openArtist(artist: Artist) = open(query().withoutMetadataFilters().copy(kind = "albums", albumFilter = null, collection = "artists", collectionId = artist.id, artistLibraryId = null, title = artist.name, query = "", offset = 0, playlist = null))
    fun openArtistName(name: String, role: String = "artist", libraryId: String? = null) {
        val rich = mutable.value.supportsRichMetadataFilters
        val query = if (rich) name else name.trim()
        if (query.isBlank()) return
        viewModelScope.launch {
            try {
                val item = repository.findArtist(query, role, libraryId, rich)
                if (item == null) {
                    notify(AppLanguage.string(R.string.vm_artist_not_found, query))
                    return@launch
                }
                val kind = if (role in setOf("lyricist", "composer", "arranger", "vocalist")) "tracks" else "albums"
                open(query().withoutMetadataFilters().copy(kind = kind, role = role, albumFilter = null, collection = "artists",
                    collectionId = item.id, artistLibraryId = libraryId?.takeIf(String::isNotBlank), title = item.name, query = "", offset = 0, playlist = null, sort = "title"))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                notify(friendlyError(error))
            }
        }
    }
    fun openPlaylist(playlist: Playlist) = open(query().withoutMetadataFilters().copy(kind = "tracks", collection = "playlists", collectionId = playlist.id, playlist = playlist, title = playlist.name, query = "", offset = 0, albumFilter = null))
    fun recent() = open(query().withoutMetadataFilters().copy(kind = "recent", title = AppLanguage.string(R.string.vm_title_recent_played), collection = null, collectionId = null, offset = 0, query = "",
        sort = "last_played_at", playlist = null, albumFilter = null))

    fun recentlyAdded(kind: String) {
        settings.catalogSort(repository.session.cacheScope(), kind, CatalogSort("added_at", "desc"))
        open(query().withoutMetadataFilters().copy(kind = kind, title = if (kind == "albums") AppLanguage.string(R.string.vm_title_recent_albums) else AppLanguage.string(R.string.vm_title_recent_tracks),
            collection = null, collectionId = null, query = "", playlist = null, albumFilter = null, sort = "added_at", order = "desc"))
    }

    fun openTagFilter(tag: String) = openMetadataFilter(tag, tag = tag)
    fun openGenreFilter(genre: String) = openMetadataFilter(genre, genre = genre)
    fun openLabelFilter(label: String) = openMetadataFilter(label, label = label)

    private fun openMetadataFilter(title: String, tag: String? = null, genre: String? = null, label: String? = null) {
        open(query().copy(kind = "tracks", title = title, collection = null, collectionId = null, playlist = null,
            albumFilter = null, query = "", sort = "title", order = "asc", tagFilter = tag, genreFilter = genre, labelFilter = label))
    }

    fun clearMetadataFilter() {
        show(query().withoutMetadataFilters().copy(title = AppLanguage.string(R.string.tracks)))
    }

    fun load(delayMs: Long = 0, preserveWindow: Boolean = false) {
        cancelCollectionPlayback()
        val generation = ++loadGeneration
        loadJob?.cancel(); cancelRanges()
        val request = query().copy(offset = 0)
        val owner = repository.session.cacheScope()
        val sameRoute = mutable.value.contentKey == request.key
        val keepVisualState = preserveWindow || sameRoute
        if (!preserveWindow) {
            browseIndices.remove(request.key)
            if (!sameRoute) windows.remove(request.key)
        }
        loadJob = viewModelScope.launch {
            if (!mutable.value.connected) return@launch
            if (navigation.page !is LibraryPage.Catalog || request.kind == "profile") {
                mutable.update {
                    it.copy(
                        tab = request.tab,
                        kind = request.kind,
                        title = request.title,
                        loading = false,
                        hasContent = true,
                        error = null,
                        contentKey = request.key,
                    )
                }
                return@launch
            }
            mutable.update {
                it.copy(
                    loading = true,
                    error = null,
                    catalogAccessDenied = false,
                    rangeErrors = emptyMap(),
                    rangeLoading = emptySet(),
                    browseIndex = if (keepVisualState && request.indexed) it.browseIndex else browseIndices[request.key],
                    contentKey = request.key,
                )
            }
            // Publish the cross-media feed independently of music history and arrivals.
            val homeRequest = if (request.kind == "discover") launch {
                mutable.update { it.copy(homeError = null) }
                try {
                    val home = repository.homeRecommendations()
                    mutable.update { it.copy(home = home) }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    val cached = if (error is IOException) repository.cachedHome() else null
                    mutable.update { it.copy(home = cached, homeError = friendlyError(error)) }
                }
            } else null
            try {
                if (!mutable.value.hasContent) repository.cachedCatalog(request)?.let { cached ->
                    if (generation == loadGeneration) {
                        val window = CatalogWindow(mapOf(0 to cached)); windows[request.key] = window
                        pages[request.key] = cached; mutable.update { it.withWindow(window) }
                    }
                }
                delay(delayMs)
                val result = repository.catalog(request)
                requireOwner(owner)
                if (generation == loadGeneration) {
                    val previous = windows[request.key]
                    val window = if (previous != null && previous.total == result.total) previous.withPage(0, result) else CatalogWindow(mapOf(0 to result))
                    pages[request.key] = result; windows[request.key] = window
                    mutable.update { it.withWindow(window).copy(offline = false) }
                }
                if (request.indexed) {
                    try {
                        val index = repository.browseIndex(request)
                        if (generation == loadGeneration && owner == repository.session.cacheScope() && index?.total == mutable.value.total) {
                            browseIndices[request.key] = index; mutable.update { it.copy(browseIndex = index) }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Basic browsing remains available when the index is unavailable. */ }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == loadGeneration) mutable.update { it.copy(offline = e is IOException,
                    catalogAccessDenied = e is HttpException && e.code() == 403,
                    error = if (e is IOException && e !is javax.net.ssl.SSLException && it.hasContent) null else friendlyError(e)) }
            } finally {
                homeRequest?.join()
                if (generation == loadGeneration) mutable.update { it.copy(loading = false) }
            }
        }
    }

    /** Fetch only missing visible slices; failures require explicit retry and never spin in a loop. */
    fun ensureRange(index: Int, retry: Boolean = false) {
        val current = mutable.value
        if (current.loading || current.kind == "discover" || index !in 0 until current.total) return
        val offset = index / CATALOG_PAGE_SIZE * CATALOG_PAGE_SIZE
        if (current.window.pages.containsKey(offset) || offset in rangeJobs || (!retry && offset in current.rangeErrors)) return
        val request = query().copy(offset = offset)
        val generation = loadGeneration
        val owner = repository.session.cacheScope()
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            mutable.update { it.copy(rangeLoading = it.rangeLoading + offset, rangeErrors = it.rangeErrors - offset) }
            try {
                val cached = if (current.offline) repository.cachedCatalog(request) else null
                val page = cached ?: repository.catalog(request)
                requireOwner(owner)
                if (generation != loadGeneration) return@launch
                require(page.total == mutable.value.total) { AppLanguage.string(R.string.vm_library_changed_refresh) }
                require(page.itemCount == minOf(CATALOG_PAGE_SIZE, page.total - offset)) { AppLanguage.string(R.string.vm_list_read_incomplete) }
                val window = mutable.value.window.withPage(offset, page)
                windows[query().key] = window
                mutable.update { it.withWindow(window).copy(offline = cached != null && current.offline) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == loadGeneration && owner == repository.session.cacheScope())
                    mutable.update { it.copy(rangeErrors = it.rangeErrors + (offset to friendlyError(e))) }
            } finally {
                if (generation == loadGeneration && rangeJobs[offset] === coroutineContext[Job]) {
                    rangeJobs.remove(offset)
                }
                if (generation == loadGeneration) {
                    mutable.update { it.copy(rangeLoading = it.rangeLoading - offset) }
                }
            }
        }
        rangeJobs[offset] = job
        job.start()
    }

    fun deviceId() = sharing.deviceId
    fun syncMode(value: String) { sharing.mode(value); if (value == "off") mutable.update { it.copy(handoff = null) } }
    suspend fun checkSharedPlayback(): Unit = withContext(Dispatchers.Main.immediate) {
        if (sharing.mode.value == "off" || !idleForHandoff()) {
            mutable.update { it.copy(handoff = null) }
            return@withContext
        }
        val owner = repository.session.cacheScope(); requireOwner(owner)
        val epoch = sharedHandoffEpoch
        val saved = repository.api().sharedPlayback(RequestOwner(owner)); requireOwner(owner)
        if (epoch != sharedHandoffEpoch || sharing.mode.value == "off" || !idleForHandoff()) return@withContext
        val localDevice = when (saved.longForm?.kind) {
            "podcast" -> podcastProgress.deviceId()
            "audiobook" -> repository.bookDeviceId()
            else -> sharing.deviceId
        }
        val samePause = mutable.value.handoff?.pauseEvent() == saved.pauseEvent()
        val offered = if (samePause) null else sharing.lastOfferedPause(saved.longForm?.kind)
        if (!saved.canOfferHandoff(localDevice, sharing.lastSeen(), offered)) {
            mutable.update { it.copy(handoff = null) }; return@withContext
        }
        if (sharing.mode.value == "auto") resumeShared(saved, requirePausedHandoff = true)
        else if (sharing.mode.value == "ask") {
            if (!samePause) sharing.pauseOffered(saved)
            mutable.update { it.copy(handoff = saved) }
        }
    }
    fun dismissHandoff() {
        mutable.value.handoff?.takeIf { it.longForm == null }?.let { sharing.seen(it.version) }
        mutable.update { it.copy(handoff = null) }
    }
    suspend fun acceptHandoff(): Unit = withContext(Dispatchers.Main.immediate) {
        val offer = mutable.value.handoff ?: return@withContext
        val owner = repository.session.cacheScope(); requireOwner(owner)
        val epoch = sharedHandoffEpoch
        val saved = repository.api().sharedPlayback(RequestOwner(owner)); requireOwner(owner)
        if (!saved.isRecentPausedHandoff() || offer.pauseEvent() != saved.pauseEvent()) {
            mutable.update { it.copy(handoff = null) }; return@withContext
        }
        check(epoch == sharedHandoffEpoch && idleForHandoff() && sharing.mode.value != "off") { AppLanguage.string(R.string.vm_local_playback_changed) }
        mutable.update { it.copy(handoff = saved) }
        if (saved.longForm?.version != offer.longForm?.version) throw IOException(AppLanguage.string(R.string.vm_other_device_updated))
        resumeShared(saved, requirePausedHandoff = true, autoplay = true)
        mutable.update { it.copy(handoff = null) }
    }
    suspend fun sharePlayback(): SharedPlayback = withContext(Dispatchers.Main.immediate) {
        val c = controller ?: throw IOException(AppLanguage.string(R.string.vm_player_not_connected))
        val snapshot = SharedPlayback(trackIds = queueSnapshot.map { it.trackId }, index = c.currentMediaItemIndex.coerceAtLeast(0),
            positionMs = c.currentPosition.coerceAtLeast(0), playbackState = if (c.playbackState == Player.STATE_ENDED) "ended" else if (c.playWhenReady) "playing" else "paused", mode = if (c.shuffleModeEnabled) "shuffle" else when(c.repeatMode) {
                Player.REPEAT_MODE_ONE -> "repeat_one"; Player.REPEAT_MODE_ALL -> "repeat_all"; else -> "sequential"
            })
        sharing.publish(snapshot, claim = true) ?: throw IOException(AppLanguage.string(R.string.vm_no_syncable_playback))
    }
    private suspend fun loadLongForm(saved: SharedPlayback, offer: LongFormHandoff, autoplay: Boolean) {
        val owner = repository.session.cacheScope() ?: return
        val epoch = sharedHandoffEpoch
        suspend fun recheck() {
            requireOwner(owner)
            val latest = repository.api().sharedPlayback(RequestOwner(owner))
            requireOwner(owner)
            if (latest.pauseEvent() != saved.pauseEvent()) {
                mutable.update { it.copy(handoff = null) }
                throw IOException(AppLanguage.string(R.string.vm_other_device_resumed_or_expired))
            }
            if (latest.longForm != offer) throw IOException(AppLanguage.string(R.string.vm_other_device_updated))
            check(epoch == sharedHandoffEpoch && idleForHandoff() && sharing.mode.value != "off") {
                AppLanguage.string(R.string.vm_local_playback_changed)
            }
        }
        if (offer.kind == "audiobook") {
            bookPlayback.loadHandoff(offer, owner, ::recheck)
            mutable.update { it.copy(bookBarActive = true) }
            if (autoplay) bookPlayback.togglePlay()
        } else {
            val fromQueue = offer.source == "queue"
            val tracks = podcastQueues.handoffTracks(offer.contentId, fromQueue)
            val index = tracks.indexOfFirst { it.podcastEpisodeId == offer.contentId }
            requireOwner(owner)
            val progress = repository.api().podcastProgress(offer.contentId, RequestOwner(owner))
            if (index < 0 || progress.completed || progress.version != offer.version) {
                throw IOException(AppLanguage.string(R.string.vm_other_device_updated))
            }
            repository.api().checkStream(repository.url("api", "v1", "podcasts", "episodes", offer.contentId, "stream"), RequestOwner(owner))
            val items = withContext(Dispatchers.IO) { tracks.mediaItems(repository) }
            recheck()
            if (!playPrepared(tracks, index, autoplay, progress.positionSeconds * 1000, false, items,
                    explicitPosition = false, podcastQueueContext = fromQueue)) return
            podcastProgress.leave()
            podcastQueues.handoffLoaded(fromQueue)
            mutable.update { it.copy(bookBarActive = false) }
        }
        sharing.pauseOffered(saved)
        mutable.update { it.copy(handoff = null) }
    }
    suspend fun resumeShared(saved: SharedPlayback, requirePausedHandoff: Boolean = false, autoplay: Boolean = false): Unit = withContext(Dispatchers.Main.immediate) {
        if (requirePausedHandoff && saved.longForm != null) return@withContext loadLongForm(saved, saved.longForm, autoplay)
        require(saved.trackIds.none { podcastEpisodeId(it) != null }) { AppLanguage.string(R.string.vm_podcast_resume_hint) }
        val owner = repository.session.cacheScope()
        val epoch = sharedHandoffEpoch
        val start = if (saved.trackIds.size > MUSIC_QUEUE_LIMIT) saved.index else 0
        val ids = saved.trackIds.subList(start, minOf(start + MUSIC_QUEUE_LIMIT, saved.trackIds.size))
        val tracks = ids.chunked(8).flatMap { batch -> coroutineScope { batch.map { async { repository.track(it) } }.awaitAll() } }
        check(owner != null && owner == repository.session.cacheScope()) { AppLanguage.string(R.string.vm_session_changed) }
        requireOwner(owner)
        val latest = repository.api().sharedPlayback(RequestOwner(owner)); requireOwner(owner)
        if (requirePausedHandoff && (!latest.isRecentPausedHandoff() || latest.pauseEvent() != saved.pauseEvent())) {
            mutable.update { it.copy(handoff = null) }
            throw IOException(AppLanguage.string(R.string.vm_other_device_resumed_or_expired))
        }
        if (latest.version != saved.version) throw IOException(AppLanguage.string(R.string.vm_other_device_updated))
        check(epoch == sharedHandoffEpoch && idleForHandoff()) { AppLanguage.string(R.string.vm_local_playback_changed) }
        val items = withContext(Dispatchers.IO) { tracks.mediaItems(repository) }
        requireOwner(owner)
        check(epoch == sharedHandoffEpoch && idleForHandoff() && (!requirePausedHandoff || sharing.mode.value != "off")) { AppLanguage.string(R.string.vm_local_playback_changed) }
        if (!playPrepared(tracks, saved.index - start, autoplay, saved.positionMs, false, items)) return@withContext
        mutable.update { it.copy(bookBarActive = false, handoff = null) }
        sharing.pauseOffered(saved.copy(longForm = null))
        if (autoplay) sharing.seen(saved.version) else sharing.acceptRemote(saved.version)
        controller?.shuffleModeEnabled = saved.mode == "shuffle"
        controller?.repeatMode = when(saved.mode) { "repeat_one" -> Player.REPEAT_MODE_ONE; "repeat_all", "shuffle" -> Player.REPEAT_MODE_ALL; else -> Player.REPEAT_MODE_OFF }
    }
    fun play(tracks: List<Track>, index: Int? = null, autoplay: Boolean = true, positionMs: Long? = null, preserveQueue: Boolean = false, explicitPosition: Boolean = true) {
        val music = !preserveQueue && tracks.none { it.isPodcast }
        val first = index ?: tracks.indexOfFirst { it.isAvailable }.coerceAtLeast(0)
        if (first !in tracks.indices) return
        val source = catalogSource()
        val all = tracks.toList()
        val range = if (music) musicWindow(all.size, first) else all.indices
        val batch = if (all.size > MUSIC_QUEUE_LIMIT && music) all.slice(range) else all
        val selected = first - range.first
        val heart = if (music && all.size > MUSIC_QUEUE_LIMIT) HeartBatch(repository.selectedLibraryId) else null
        val owner = repository.session.cacheScope()
        val library = repository.selectedLibraryId
        val c = controller ?: return
        val epoch = bumpLocalPlaybackEpoch()
        viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) { batch.mediaItems(repository, heart) }
                if (owner == null || owner != repository.session.cacheScope() || library != repository.selectedLibraryId ||
                    epoch != localPlaybackEpoch || c !== controller) return@launch
                playPrepared(batch, selected, autoplay, positionMs, preserveQueue, items, explicitPosition = explicitPosition) {
                    if (music) catalogPlayback = CatalogPlayback(source, all.size, range.first, batch, items.map { it.mediaId }, all)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (epoch == localPlaybackEpoch && owner == repository.session.cacheScope())
                    notify(friendlyError(error))
            }
        }
    }

    private fun applyHandsetQueueItems(
        c: Player,
        items: List<MediaItem>,
        index: Int,
        startPos: Long,
        preserveQueue: Boolean,
        autoplay: Boolean,
        casting: Boolean,
        incrementEpoch: Boolean,
    ): Boolean {
        if (!preserveQueue && incrementEpoch) queueReplacementGeneration++
        pendingSeekTargetMs = if (startPos > 0L) startPos else null
        pendingSeekAtElapsedMs = if (startPos > 0L) android.os.SystemClock.elapsedRealtime() else 0L
        val previous = (0 until c.mediaItemCount).map { c.getMediaItemAt(it) }
        val previousIndex = c.currentMediaItemIndex
        val position = c.currentPosition
        val previousAutoplay = c.playWhenReady
        try {
            if (preserveQueue) {
                c.pause()
                c.addMediaItems(0, items)
                if (c is com.wildstring.app.playback.AbsolutePlayer) c.seekProgrammatically(0, startPos)
                else c.seekTo(0, startPos)
                c.prepare()
                c.playWhenReady = if (casting) false else autoplay
                refreshPlayer()
                return true
            }
            castSession.queueFill?.cancel()
            catalogPlayback = null
            val batches = items.chunked(100)
            c.pause()
            c.setMediaItems(batches.first(), index.coerceIn(batches.first().indices), startPos)
            batches.drop(1).forEach { c.addMediaItems(it) }
            if (index >= 100) {
                val targetIdx = index.coerceIn(items.indices)
                if (c is com.wildstring.app.playback.AbsolutePlayer) c.seekProgrammatically(targetIdx, startPos)
                else c.seekTo(targetIdx, startPos)
            }
            c.prepare()
            c.playWhenReady = if (casting) false else autoplay
            refreshPlayer()
            return true
        } catch (e: Exception) {
            if (previous.isNotEmpty()) {
                c.setMediaItems(previous.take(100), 0, 0)
                previous.drop(100).chunked(100).forEach { c.addMediaItems(it) }
                c.seekTo(previousIndex, position)
                c.prepare()
                c.playWhenReady = previousAutoplay
            } else c.clearMediaItems()
            notify(AppLanguage.string(R.string.vm_queue_update_failed))
            return false
        }
    }

    private fun playPrepared(
        tracks: List<Track>,
        index: Int?,
        autoplay: Boolean,
        positionMs: Long?,
        preserveQueue: Boolean,
        preparedItems: List<MediaItem>?,
        incrementEpoch: Boolean = true,
        explicitPosition: Boolean = true,
        podcastQueueContext: Boolean = podcastQueues.followsQueue(),
        onCommitted: (() -> Unit)? = null,
    ): Boolean {
        val c = controller ?: return false
        if (tracks.isEmpty()) return false
        val selected = index ?: tracks.indexOfFirst { it.isAvailable }.takeIf { it >= 0 } ?: 0
        val target = tracks.getOrNull(selected) ?: return false
        if (!target.isAvailable) {
            notify(AppLanguage.string(R.string.vm_track_unavailable_format, target.title, target.unavailableReason.orEmpty()))
            return false
        }
        val index = tracks.take(selected).count { it.isAvailable }
        val readyItems = preparedItems?.filterIndexed { i, _ -> tracks[i].isAvailable }
        val tracks = tracks.filter { it.isAvailable }
        require(tracks.size <= 5000) { AppLanguage.string(R.string.vm_queue_limit_exceeded) }
        if (autoplay) {
            bookPlayback.leaveForMusic()
            mutable.update { it.copy(bookBarActive = false) }
        }
        // Media3 transports bundle lists with a retriever; smaller additions also bound each transaction.
        tracks.forEach { repository.rememberPlaybackTrack(it) }
        val casting = cast.state.value.isCasting && autoplay
        val startPos = (positionMs ?: if (casting) castStartPosition(target) else target.podcast?.resumePositionMs ?: 0L)
            .coerceAtLeast(0L)
        val items = (readyItems ?: tracks.mediaItems(repository)).mapIndexed { itemIndex, original ->
            val track = tracks[itemIndex]
            val item = if (track.podcastEpisodeId == null) original else {
                val extras = android.os.Bundle(original.mediaMetadata.extras).apply { putBoolean("podcast_queue_context", podcastQueueContext) }
                original.buildUpon().setMediaMetadata(original.mediaMetadata.buildUpon().setExtras(extras).build()).build()
            }
            if (itemIndex == index && track.podcastEpisodeId != null && positionMs != null) {
                val extras = android.os.Bundle(item.mediaMetadata.extras).apply {
                    if (explicitPosition) {
                        putLong("podcast_requested_position", positionMs)
                    } else {
                        putLong("podcast_fallback_position", positionMs)
                        putBoolean("podcast_restored_entry", true)
                    }
                }
                item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
            } else item
        }
        if (casting) {
            val targetEpisodeId = target.podcastEpisodeId
            val entryStillPresent: (() -> Boolean)? = if (podcastQueueContext && targetEpisodeId != null) {
                { podcastQueues.isEpisodeQueued(targetEpisodeId) }
            } else null
            return cast.selectQueueItem(
                tracks,
                index,
                startPos,
                items.map { it.mediaId },
                entryStillPresent = entryStillPresent,
                requestedMs = if (explicitPosition) positionMs else null,
                onCommitted = {
                    if (applyHandsetQueueItems(c, items, index, startPos, preserveQueue, autoplay, casting = true, incrementEpoch = incrementEpoch)) {
                        onCommitted?.invoke()
                    }
                },
            )
        }
        if (incrementEpoch) bumpLocalPlaybackEpoch()
        val applied = applyHandsetQueueItems(c, items, index, startPos, preserveQueue, autoplay, casting = false, incrementEpoch = incrementEpoch)
        if (applied) onCommitted?.invoke()
        return applied
    }
    fun cancelCollectionPlayback() {
        if (collectionPlaybackJob?.isActive == true) {
            collectionPlaybackJob?.cancel()
            mutable.update { it.copy(collectionRequest = null) }
        }
    }

    /** A media entry ID distinguishes an original row from a manually inserted duplicate. */
    private suspend fun reuseCatalogEntry(c: Player, source: CatalogSource, trackId: String, epoch: Long, onStarted: () -> Unit): Boolean {
        val cached = catalogPlayback?.takeIf { it.source == source && it.local == null } ?: return false
        val selected = cached.tracks.indexOfFirst { it.id == trackId }
        val entryId = cached.entryIds.getOrNull(selected) ?: return false
        val indices = 0 until c.mediaItemCount
        val index = indices.firstOrNull { c.getMediaItemAt(it).mediaId == entryId }
        if (index != null) {
            playQueue(index)
        } else {
            // The user removed this song. Reinsert only the explicit selection in their edited queue.
            val track = cached.tracks[selected]
            return queueAdditionLock.withLock {
                if (source != catalogSource() || epoch != localPlaybackEpoch || c !== controller) return@withLock true
                val originalEntries = cached.entryIds.toHashSet()
                if ((0 until c.mediaItemCount).none { c.getMediaItemAt(it).mediaId in originalEntries }) return@withLock false
                if (!track.isAvailable) { applyQueue(c, emptyList(), true, emptyList()); return@withLock true }
                val heart = c.currentMediaItem.heartBatch()
                val items = withContext(Dispatchers.IO) { listOf(track).mediaItems(repository, heart) }
                if (source != catalogSource() || epoch != localPlaybackEpoch || c !== controller || catalogPlayback != cached) return@withLock true
                if (!applyQueue(c, listOf(track), true, items)) return@withLock true
                val inserted = (0 until c.mediaItemCount).firstOrNull { c.getMediaItemAt(it).mediaId == items.single().mediaId } ?: return@withLock true
                catalogPlayback = cached.copy(entryIds = cached.entryIds.toMutableList().apply { set(selected, items.single().mediaId) })
                playQueue(inserted)
                onStarted()
                true
            }
        }
        onStarted()
        return true
    }

    private suspend fun playbackPage(source: CatalogSource, total: Int, offset: Int): List<Track> {
        val page = repository.playbackPage(source.query, offset, MUSIC_QUEUE_LIMIT)
        require(page.offset == offset && page.total == total && page.items.size == minOf(total - offset, MUSIC_QUEUE_LIMIT)) {
            AppLanguage.string(R.string.repo_collection_changed)
        }
        return page.items.map { it.activeEdition(source.editions) }
    }

    /** Only mutate the edges of this timeline. Media3 keeps the live item, clock and transport state. */
    private fun fillMusicWindow(initial: IntRange? = null) {
        val window = catalogPlayback ?: return
        val c = controller ?: return
        if (castSession.queueFill?.isActive == true) return
        val position = window.position(c.currentMediaItem?.mediaId) ?: return
        val automatic = window.entryIds.toSet()
        val capacity = MUSIC_QUEUE_LIMIT - queueSnapshot.count { it.entryId !in automatic }
        val edge = minOf(10, capacity / 4)
        val target = initial ?: when {
            position - window.range.first <= edge && window.offset > 0 ->
                musicWindow(window.total, position, capacity, backward = true)
            window.range.last - position <= edge && window.range.last < window.total - 1 ->
                musicWindow(window.total, position, capacity)
            else -> return
        }
        if (target == window.range) return
        val source = window.source
        fun current() = window === catalogPlayback && source.owner == repository.session.cacheScope() &&
            source.server == repository.session.requestState() && source.revision == repository.cache.catalogRevision &&
            source.query.libraryId == repository.selectedLibraryId
        if (!current()) return
        val heart = c.currentMediaItem.heartBatch()
        castSession.queueFill = viewModelScope.launch {
            try {
                val tracks = window.local?.slice(target)
                    ?: playbackPage(source, window.total, target.first).take(target.count())
                require(target.all { it !in window.range || tracks[it - target.first].id == window.tracks[it - window.offset].id }) {
                    AppLanguage.string(R.string.repo_collection_changed)
                }
                val missing = target.filterNot { it in window.range }
                val additions = missing.map { tracks[it - target.first] }
                val items = missing.zip(withContext(Dispatchers.IO) { additions.mediaItems(repository, heart) }).toMap()
                if (!current()) return@launch
                val index = window.position(c.currentMediaItem?.mediaId) ?: return@launch
                if (index !in target) return@launch
                val ids = target.map { items[it]?.mediaId ?: window.entryIds[it - window.offset] }
                val expired = automatic - ids.toSet()
                additions.forEach(repository::rememberPlaybackTrack)
                removeMusicEntries(c, queueSnapshot.indices.filter { queueSnapshot[it].entryId in expired })
                val (before, after) = missing.filter { tracks[it - target.first].isAvailable }.partition { it < window.offset }
                if (before.isNotEmpty()) c.addMediaItems(0, before.map(items::getValue))
                if (after.isNotEmpty()) c.addMediaItems(after.map(items::getValue))
                catalogPlayback = window.copy(offset = target.first, tracks = tracks, entryIds = ids)
                rebuildQueue()
                cast.onQueueEdited()
                cast.maybeAdvanceMixedMusicEnd()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (current()) notify(friendlyError(error)) }
        }
    }

    private suspend fun playSearchResult(c: Player, track: Track, source: CatalogSource, epoch: Long): Boolean {
        val insert = c.currentMediaItem != null && !mutable.value.bookBarActive &&
            podcastEpisodeId(c.currentMediaItem?.mediaMetadata?.extras?.getString("track_id")) == null
        val tracks = listOf(track)
        val heart = if (insert) c.currentMediaItem.heartBatch() else null
        val items = withContext(Dispatchers.IO) { listOf(track.mediaItem(repository, heart = heart, searchInsert = insert)) }
        if (source != catalogSource() || epoch != localPlaybackEpoch) return false
        if (!insert || !track.isAvailable) return playPrepared(tracks, 0, true, null, false, items)
        if (!applyQueue(c, tracks, true, items)) return false
        playQueue(c.currentMediaItemIndex + 1)
        return true
    }

    fun playEdition(primary: Track, edition: Track, index: Int) {
        mutable.update { state ->
            val editions = if (primary.id == edition.id) state.albumEditions - primary.id
                else state.albumEditions + (primary.id to edition.id)
            state.copy(albumEditions = editions).withWindow(state.window)
        }
        playCollection(edition.id, index)
    }

    fun playCollection(startId: String? = null, startIndex: Int? = null, onStarted: () -> Unit = {}) {
        if (mutable.value.collecting && collectionPlaybackJob?.isActive != true) return
        cancelCollectionPlayback()
        collectionPlaybackJob = viewModelScope.launch {
            mutable.update { it.copy(collectionRequest = if (startId == null) CollectionRequest.PlayAll else CollectionRequest.PlayTrack(startId)) }
            try {
                val c = controller ?: return@launch
                val source = catalogSource()
                val epoch = bumpLocalPlaybackEpoch()
                val state = mutable.value
                if (state.total == 0) { notify(AppLanguage.string(R.string.vm_collection_empty_music)); return@launch }
                val query = source.query
                val position = if (startId == null) 0 else startIndex ?: state.window.pages.entries.firstNotNullOfOrNull { (base, page) ->
                    page.tracks.indexOfFirst { it.activeEdition(source.editions).id == startId }.takeIf { it >= 0 }?.let { base + it }
                } ?: throw IOException(AppLanguage.string(R.string.repo_collection_changed))
                val visible = state.window.trackAt(position)?.activeEdition(source.editions)
                if (startId != null && visible != null && visible.id != startId) throw IOException(AppLanguage.string(R.string.repo_collection_changed))
                if (startId != null && query.tab == "search" && query.collection == null && query.query.isNotBlank()) {
                    val track = visible ?: playbackPage(source, state.total, position).first()
                    require(track.id == startId) { AppLanguage.string(R.string.repo_collection_changed) }
                    if (playSearchResult(c, track, source, epoch)) onStarted()
                    return@launch
                }
                if (startId != null && query.kind == "tracks" && query.collection != "playlists" && query.sort in listOf("title", "track_number") &&
                    reuseCatalogEntry(c, source, startId, epoch, onStarted)) return@launch
                val target = musicWindow(state.total, position)
                var offset = position
                var end = position
                while (offset > target.first && state.window.trackAt(offset - 1) != null) offset--
                while (end < target.last && state.window.trackAt(end + 1) != null) end++
                val tracks = if (visible != null && (startId != null || offset..end == target)) {
                    (offset..end).map { checkNotNull(state.window.trackAt(it)).activeEdition(source.editions) }
                } else {
                    offset = target.first
                    playbackPage(source, state.total, offset)
                }
                val index = startId?.let { position - offset }
                require(index == null || tracks.getOrNull(index)?.id == startId) { AppLanguage.string(R.string.repo_collection_changed) }
                val heart = if (state.total > MUSIC_QUEUE_LIMIT) HeartBatch(query.libraryId) else null
                val items = withContext(Dispatchers.IO) { tracks.mediaItems(repository, heart) }
                if (source != catalogSource() || epoch != localPlaybackEpoch) return@launch
                if (playPrepared(tracks, index, true, null, false, items) {
                    catalogPlayback = CatalogPlayback(source, state.total, offset, tracks, items.map { it.mediaId })
                    fillMusicWindow(target)
                }) onStarted()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { notify(friendlyError(error)) }
            finally { if (isActive) mutable.update { it.copy(collectionRequest = null) } }
        }
    }

    suspend fun collectTracksForSelection(): List<Track> = repository.collectionTracks(query())

    fun download(tracks: List<Track>) = viewModelScope.launch {
        val owner = repository.session.cacheScope() ?: return@launch
        requestOffline(tracks, owner)
    }

    fun respondToOfflineConfirmation(confirmation: OfflineConfirmation, approved: Boolean) {
        if (!mutableOfflineConfirmation.compareAndSet(confirmation, null) || !approved) return
        viewModelScope.launch {
            requestOffline(confirmation.tracks, confirmation.owner, confirmation.count, confirmation.catalogRevision)
        }
    }

    private suspend fun requestOffline(
        tracks: List<Track>, owner: String, confirmedCount: Int = 100,
        catalogRevision: Long = repository.cache.catalogRevision,
    ) {
        if (!offlineRequestLock.tryLock()) return
        try {
            if (mutableOfflineConfirmation.value != null) return
            requireOwner(owner)
            repository.downloads.awaitPendingPause()
            val result = withContext(Dispatchers.IO) {
                check(catalogRevision == repository.cache.catalogRevision) { AppLanguage.string(R.string.repo_catalog_updated) }
                repository.downloads.enqueueManual(tracks, owner, confirmedCount)
            }
            requireOwner(owner)
            when (result) {
                is OfflineDownloads.ManualEnqueue.Confirm ->
                    mutableOfflineConfirmation.value = OfflineConfirmation(result.count, tracks, owner, catalogRevision)
                OfflineDownloads.ManualEnqueue.Submitted -> {
                    startDownloads()
                    notify(AppLanguage.string(R.string.vm_download_task_enqueued))
                }
                OfflineDownloads.ManualEnqueue.Unchanged -> Unit
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { notify(friendlyError(error)) }
        finally { offlineRequestLock.unlock() }
    }

    fun changeOfflineQueue(restart: Boolean = false, change: OfflineDownloads.(String) -> Unit) = viewModelScope.launch {
        val owner = repository.session.cacheScope() ?: return@launch
        try {
            repository.downloads.awaitPendingPause()
            withContext(Dispatchers.IO) { repository.downloads.change(owner) }
            requireOwner(owner)
            if (restart && repository.downloads.entries.value.any { it.state == "queued" }) startDownloads()
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { notify(friendlyError(error)) }
    }

    fun startDownloads() { ContextCompat.startForegroundService(context, android.content.Intent(context, com.wildstring.app.playback.DownloadService::class.java)) }
    suspend fun allPlaylists(): List<Playlist> {
        val owner = repository.session.cacheScope(); requireOwner(owner)
        val result = mutableListOf<Playlist>(); var offset = 0
        while (true) {
            val page = repository.api().playlists(limit = 100, offset = offset); requireOwner(owner)
            result += page.items; offset += page.items.size
            if (offset >= page.total || page.items.isEmpty()) break
        }
        return result
    }
    fun followPlaylist(playlist: Playlist, enabled: Boolean) = viewModelScope.launch {
        val owner = repository.session.cacheScope() ?: return@launch
        withContext(Dispatchers.IO) { repository.downloads.followPlaylist(playlist.id, enabled, owner) }
        requireOwner(owner)
        notify(if (enabled) AppLanguage.string(R.string.vm_auto_download_enabled) else AppLanguage.string(R.string.vm_auto_download_disabled))
        runCatching { syncOfflinePlaylists() }
    }
    suspend fun syncOfflinePlaylists() {
        if (!offlineSyncLock.tryLock()) return
        try {
            val owner = repository.session.cacheScope(); requireOwner(owner)
            repository.downloads.awaitPendingPause()
            if (!withContext(Dispatchers.IO) { repository.downloads.networkAllowed() }) {
                mutableOfflineSync.value = AppLanguage.string(R.string.vm_waiting_wifi); return
            }
            val selected = withContext(Dispatchers.IO) {
                requireOwner(owner)
                repository.downloads.resumeNetworkWaiting()
                repository.downloads.followedPlaylists()
            }
            if (selected.isNotEmpty()) mutableOfflineSync.value = AppLanguage.string(R.string.vm_syncing_selected_playlists)
            for (id in selected) {
                val tracks = try { repository.collectionTracks(CatalogQuery(collection = "playlists", collectionId = id)) }
                    catch (e: HttpException) { if (e.code() == 404) { requireOwner(owner); withContext(Dispatchers.IO) { repository.downloads.followPlaylist(id, false, owner) }; continue } else throw e }
                requireOwner(owner)
                withContext(Dispatchers.IO) {
                    if (id in repository.downloads.followedPlaylists()) repository.downloads.enqueue(tracks, automatic = true, requestScope = owner)
                }
            }
            requireOwner(owner)
            if (repository.downloads.entries.value.any { it.state == "queued" }) startDownloads()
            mutableOfflineSync.value = if (selected.isEmpty()) "" else AppLanguage.string(R.string.vm_playlists_checked)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { mutableOfflineSync.value = friendlyError(e); throw e }
        finally { offlineSyncLock.unlock() }
    }
    fun downloadCollection() = viewModelScope.launch {
        if (mutable.value.collecting) return@launch
        mutable.update { it.copy(collectionRequest = CollectionRequest.Download) }
        val owner = repository.session.cacheScope()
        try { if (owner != null) requestOffline(repository.collectionTracks(query()), owner) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { notify(friendlyError(e)) }
        finally { mutable.update { it.copy(collectionRequest = null) } }
    }
    fun clearConnectionError() {
        mutable.update { if (it.connected || it.error == null) it else it.copy(error = null) }
    }

    private fun castStartPosition(track: Track?): Long {
        val id = track?.podcastEpisodeId ?: return 0L
        val progress = podcastProgress.positions.value[id] ?: return track.podcast?.resumePositionMs ?: 0L
        return if (progress.completed) 0L else progress.positionSeconds * 1_000L
    }

    private fun currentQueueTracks(): List<Track?> =
        queueSnapshot.map { repository.knownTracks[it.trackId] ?: mutable.value.current?.takeIf { track -> track.id == it.trackId } }

    private fun currentCastQueue() = com.wildstring.app.cast.CastQueue.fromLocal(
        currentQueueTracks(),
        controller?.currentMediaItemIndex ?: 0,
        queueSnapshot.map { it.entryId },
    )

    fun selectCastLocal() {
        if (bookPlayback.state.value.casting) bookPlayback.selectLocal() else restoreMusicOutput()
    }

    private fun restoreMusicOutput() = cast.selectLocalWithQueue(::currentCastQueue) { queue, positionMs ->
        val c = controller
        val entryId = queue.entryIds.getOrNull(queue.index)
        if (c != null && entryId != null && restorePausedCastPosition(c, entryId, positionMs)) {
            bumpLocalPlaybackEpoch()
            refreshPlayer()
        } else {
            play(queue.tracks, queue.index, autoplay = false, positionMs = positionMs, explicitPosition = false)
        }
    }

    fun selectCastBridge(device: CastDevice): Job {
        if (bookPlayback.state.value.casting) bookPlayback.leaveForMusic()
        return cast.selectBridgeDevice(
            device = device,
            queueTracks = currentQueueTracks(),
            activeIndex = controller?.currentMediaItemIndex ?: 0,
            positionMs = mutablePosition.value,
            entryIds = queueSnapshot.map { it.entryId },
        )
    }

    fun selectCastDirect(device: com.wildstring.app.cast.DlnaDevice): Job {
        if (bookPlayback.state.value.casting) bookPlayback.leaveForMusic()
        return cast.selectDirectDevice(
            device = device,
            queueTracks = currentQueueTracks(),
            activeIndex = controller?.currentMediaItemIndex ?: 0,
            positionMs = mutablePosition.value,
            entryIds = queueSnapshot.map { it.entryId },
        )
    }

    fun notify(message: String) { mutable.update { it.copy(mutationMessage = message) } }
    fun acknowledgeMessage(message: String) { mutable.update { if (it.mutationMessage == message) it.copy(mutationMessage = null) else it } }
    fun pausePlayback() { controller?.pause() }
    internal fun retryPlayback(entryId: String?) {
        val current = mutable.value
        if (!cast.state.value.isCasting && current.entryId == entryId && current.playbackError != null) toggle()
    }
    fun toggle() {
        if (bookPlayback.state.value.casting || cast.state.value.bookTrack != null) {
            bookPlayback.leaveForMusic()
            currentCastQueue()?.let { play(it.tracks, it.index, autoplay = true, positionMs = mutablePosition.value) }
            return
        }
        if (cast.state.value.isCasting) {
            cast.toggle(currentQueueTracks(), controller?.currentMediaItemIndex ?: 0, mutablePosition.value, queueSnapshot.map { it.entryId })
            return
        }
        bumpLocalPlaybackEpoch()
        controller?.let {
            val stalled = it.playbackState == Player.STATE_BUFFERING && mutable.value.playbackError != null
            if (it.playWhenReady && it.playerError == null && !stalled) it.pause()
            else {
                bookPlayback.pause()
                mutable.update { s -> s.copy(bookBarActive = false) }
                if (stalled) {
                    buffering.reset()
                    it.stop()
                }
                if (stalled || it.playbackState == Player.STATE_IDLE) it.prepare()
                it.play()
            }
        }
    }
    fun seek(ms: Long) {
        if (cast.state.value.isCasting) {
            cast.seek(ms.coerceAtLeast(0L))
            return
        }
        val target = ms.coerceAtLeast(0L)
        bumpLocalPlaybackEpoch()
        pendingSeekTargetMs = target
        pendingSeekAtElapsedMs = android.os.SystemClock.elapsedRealtime()
        mutablePosition.value = target
        controller?.seekTo(target)
    }
    fun next() {
        if (cast.state.value.isCasting) {
            cast.step(1)
            return
        }
        val c = controller ?: return
        if (podcastEpisodeId(c.currentMediaItem?.mediaMetadata?.extras?.getString("track_id")) != null) {
            skipPodcastEpisode(1)
            return
        }
        bumpLocalPlaybackEpoch()
        if (!c.hasNextMediaItem()) return
        mutable.value.current?.id?.let { id -> val profile = repository.session.cacheScope(); viewModelScope.launch {
            runCatching { repository.api().recommendationFeedback(RecommendationFeedback(trackId = id, action = "skip"), RequestOwner(profile)).close() }
        } }
        c.seekToNextMediaItem()
    }
    fun previous() {
        if (cast.state.value.isCasting) {
            cast.step(-1)
            return
        }
        val c = controller ?: return
        if (podcastEpisodeId(c.currentMediaItem?.mediaMetadata?.extras?.getString("track_id")) != null) {
            skipPodcastEpisode(-1)
            return
        }
        bumpLocalPlaybackEpoch()
        c.seekToPreviousMediaItem()
    }
    fun cycleMode() {
        val player = controller ?: return
        setPlaybackMode(MusicPlayMode.from(player.repeatMode, player.shuffleModeEnabled).advance(1))
    }

    internal fun setPlaybackMode(mode: MusicPlayMode) {
        val player = controller ?: return
        bumpLocalPlaybackEpoch()
        player.repeatMode = mode.repeatMode
        player.shuffleModeEnabled = mode == MusicPlayMode.Shuffle
    }

    suspend fun playAlbumTracks(query: CatalogQuery): Boolean {
        val source = catalogSource()
        val epoch = bumpLocalPlaybackEpoch()
        val page = repository.playbackPage(query, 0, MUSIC_QUEUE_LIMIT)
        val heart = if (page.total > MUSIC_QUEUE_LIMIT) HeartBatch(query.libraryId) else null
        val items = withContext(Dispatchers.IO) { page.items.mediaItems(repository, heart) }
        if (source != catalogSource() || epoch != localPlaybackEpoch) return false
        return playPrepared(page.items, null, true, null, false, items) {
            catalogPlayback = CatalogPlayback(source.copy(query = query, editions = emptyMap()), page.total, page.offset, page.items, items.map { it.mediaId })
        }
    }

    suspend fun enqueueAlbumTracks(query: CatalogQuery, next: Boolean = false): Boolean {
        val source = catalogSource()
        val generation = queueReplacementGeneration
        val page = repository.playbackPage(query, 0, MUSIC_QUEUE_LIMIT)
        if (source != catalogSource() || generation != queueReplacementGeneration) return false
        require(page.total <= MUSIC_QUEUE_LIMIT) { AppLanguage.string(R.string.music_queue_capacity) }
        return enqueueTracks(page.items, next)
    }

    fun addToQueue(tracks: List<Track>, next: Boolean = false, onComplete: (Boolean) -> Unit = {}) = viewModelScope.launch {
        val owner = repository.session.cacheScope()
        try {
            val added = enqueueTracks(tracks, next)
            if (owner != null && owner == repository.session.cacheScope()) onComplete(added)
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            if (owner != null && owner == repository.session.cacheScope()) {
                notify(friendlyError(error))
                onComplete(false)
            }
        }
    }

    private suspend fun enqueueTracks(input: List<Track>, next: Boolean): Boolean {
        val c = controller ?: return false
        val owner = repository.session.cacheScope() ?: return false
        val library = repository.selectedLibraryId
        val generation = queueReplacementGeneration
        if (input.size > MUSIC_QUEUE_LIMIT && input.any { !it.isPodcast }) {
            notify(AppLanguage.string(R.string.music_queue_capacity))
            return false
        }
        val tracks = input.filter { it.isAvailable }
        if (tracks.isEmpty()) return applyQueue(c, tracks, next, emptyList())
        localOnlyPlaybackEpoch++
        castSession.queueFill?.cancel()
        return queueAdditionLock.withLock {
            if (owner != repository.session.cacheScope() || library != repository.selectedLibraryId || c !== controller || generation != queueReplacementGeneration) return@withLock false
            val heart = c.currentMediaItem.heartBatch()
            val items = withContext(Dispatchers.IO) { tracks.mediaItems(repository, heart) }
            if (owner != repository.session.cacheScope() || library != repository.selectedLibraryId || c !== controller || generation != queueReplacementGeneration) return@withLock false
            val hadItems = c.mediaItemCount > 0
            applyQueue(c, tracks, next, items).also { added ->
                if (added && hadItems) {
                    rebuildQueue()
                    cast.onQueueEdited()
                }
            }
        }
    }

    // One timeline change per contiguous run, even when a slide replaces most of the queue.
    private fun removeMusicEntries(c: Player, indices: List<Int>) {
        var i = indices.lastIndex
        while (i >= 0) {
            val end = indices[i] + 1
            while (i > 0 && indices[i - 1] == indices[i] - 1) i--
            c.removeMediaItems(indices[i--], end)
        }
    }

    private fun makeMusicRoom(c: Player, count: Int): Boolean {
        val window = catalogPlayback
        val automatic = window?.entryIds.orEmpty().toSet()
        val removals = musicQueueRemovals(queueSnapshot, c.currentMediaItemIndex, automatic, count) ?: return false
        castSession.queueFill?.cancel()
        if (removals.isNotEmpty() && window != null) {
            // Trimmed source songs are eligible again if playback later slides back over them.
            val evicted = removals.map { queueSnapshot[it].entryId }.toSet()
            val start = window.entryIds.indexOfFirst { it !in evicted }
            val end = window.entryIds.indexOfLast { it !in evicted }
            catalogPlayback = if (start < 0) null else window.copy(offset = window.offset + start,
                tracks = window.tracks.slice(start..end), entryIds = window.entryIds.slice(start..end))
            removeMusicEntries(c, removals.sorted())
        }
        return true
    }

    private fun applyQueue(c: Player, tracks: List<Track>, next: Boolean, items: List<MediaItem>): Boolean {
        if (tracks.isEmpty()) {
            notify(AppLanguage.string(R.string.vm_no_playable_tracks_rescan))
            return false
        }
        val music = tracks.any { !it.isPodcast }
        val fits = if (music) makeMusicRoom(c, tracks.size) else c.mediaItemCount + tracks.size <= PODCAST_QUEUE_LIMIT
        if (!fits) {
            notify(AppLanguage.string(if (music) R.string.music_queue_capacity else R.string.vm_queue_limit_exceeded))
            return false
        }
        if (c.mediaItemCount == 0) {
            return playPrepared(tracks, null, true, null, false, items, incrementEpoch = false)
        }
        tracks.forEach { repository.rememberPlaybackTrack(it) }
        if (next) c.addMediaItems(c.currentMediaItemIndex + 1, items)
        else c.addMediaItems(items)
        return true
    }
    fun addToQueue(track: Track, next: Boolean = false, onComplete: (Boolean) -> Unit = {}) = addToQueue(listOf(track), next, onComplete)
    fun playQueue(index: Int) {
        bumpLocalPlaybackEpoch()
        if (cast.state.value.isCasting) {
            val snapshot = queueSnapshot
            val tracks = snapshot.map { repository.knownTracks[it.trackId] ?: mutable.value.current?.takeIf { track -> track.id == it.trackId } }
            val entryId = snapshot.getOrNull(index)?.entryId
            val entryStillPresent: (() -> Boolean)? = entryId?.let { id ->
                { queueSnapshot.any { it.entryId == id } }
            }
            if (cast.selectQueueItem(tracks, index, castStartPosition(tracks.getOrNull(index)), snapshot.map { it.entryId }, entryStillPresent = entryStillPresent)) return
        }
        controller?.let { it.seekToDefaultPosition(index); it.prepare(); it.play() }
    }
    fun removeQueueEntry(entryId: String): Pair<Int, MediaItem>? {
        val c = controller ?: return null
        if (c.currentMediaItem?.mediaId == entryId) return null
        val index = (0 until c.mediaItemCount).firstOrNull { c.getMediaItemAt(it).mediaId == entryId } ?: return null
        val item = c.getMediaItemAt(index)
        c.removeMediaItem(index)
        rebuildQueue()
        bumpQueueEditEpoch()
        return index to item
    }
    fun restoreQueueEntry(index: Int, item: MediaItem) {
        val c = controller ?: return
        if ((0 until c.mediaItemCount).any { c.getMediaItemAt(it).mediaId == item.mediaId }) return
        if (podcastEpisodeId(item.mediaMetadata.extras?.getString("track_id")) == null && !makeMusicRoom(c, 1)) {
            notify(AppLanguage.string(R.string.music_queue_capacity))
            return
        }
        c.addMediaItem(index.coerceIn(0, c.mediaItemCount), item)
        rebuildQueue()
        bumpQueueEditEpoch()
    }
    fun clearQueue() {
        cast.clearQueue {
            castSession.queueFill?.cancel()
            catalogPlayback = null
            queueReplacementGeneration++
            controller?.let { it.stop(); it.clearMediaItems(); rebuildQueue(); refreshPlayer() }
        }
    }
    fun moveQueue(entryId: String, toIndex: Int) {
        controller?.let { c ->
            val from = (0 until c.mediaItemCount).firstOrNull { c.getMediaItemAt(it).mediaId == entryId } ?: return
            if (toIndex in 0 until c.mediaItemCount && from != toIndex) {
                c.moveMediaItem(from, toIndex)
                rebuildQueue()
                // Publish the new order before the drag preview is released.
                mutable.update { it.copy(queue = queueSnapshot) }
                bumpQueueEditEpoch()
            }
        }
    }
    internal suspend fun refreshSplitCatalog(owner: String?, motherId: String, children: List<String>) {
        invalidateCatalog(owner)
        // Keep the playing master and its queue entry, but update the action offered by its menu.
        repository.knownTracks[motherId]?.let { old ->
            val master = repository.rememberPlaybackTrack(old.copy(splitChildren = children))
            cast.updateRemoteTrack(master)
            mutable.update { if (it.current?.id == motherId) it.copy(current = master) else it }
        }
        load()
    }

    private fun showFavorite(track: Track) {
        val published = repository.publishFavorite(track)
        cast.updateRemoteTrack(published)
        mutable.update { s -> s.copy(current = if (s.current?.id == track.id) published else s.current,
            tracks = s.tracks.map { if (it.id == track.id) it.copy(loved = track.loved) else it }) }
    }
    fun favorite(track: Track) = viewModelScope.launch {
        val profile = repository.session.cacheScope()
        val key = "$profile:${track.id}"
        if (!favoriteJobs.add(key)) return@launch
        val generation = authGeneration
        val previous = repository.knownTracks[track.id] ?: track
        optimisticFavorites[track.id] = !previous.loved
        showFavorite(previous.copy(loved = !previous.loved))
        mutable.update { it.copy(pendingFavorites = it.pendingFavorites + track.id) }
        try {
            val updated = repository.favorite(previous)
            if (generation != authGeneration || profile != repository.session.cacheScope()) return@launch
            showFavorite(updated)
            invalidateCatalog()
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (generation == authGeneration && profile == repository.session.cacheScope()) {
                showFavorite(previous)
                notify(AppLanguage.string(R.string.vm_favorite_not_saved, friendlyError(e)))
            }
        }
        finally {
            favoriteJobs.remove(key)
            if (generation == authGeneration && profile == repository.session.cacheScope()) {
                optimisticFavorites.remove(track.id)
                mutable.update { it.copy(pendingFavorites = it.pendingFavorites - track.id) }
            }
        }
    }
    fun createPlaylist(name: String) = viewModelScope.launch {
        val generation = authGeneration
        val profile = repository.session.cacheScope()
        if (!playlistJobs.add("create")) return@launch
        try {
            repository.api().createPlaylist(PlaylistRequest(name.trim()))
            if (generation == authGeneration && profile == repository.session.cacheScope()) {
                invalidateCatalog()
                mutable.update { it.copy(mutationMessage = AppLanguage.string(R.string.vm_playlist_created)) }
                if (mutable.value.kind == "playlists") load() else {
                    navigation.select("library")
                    navigation.toRoot()
                    show(query().copy(kind = "playlists", libraryId = null))
                }
            }
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (generation == authGeneration && profile == repository.session.cacheScope()) notify(friendlyError(e)) }
        finally { playlistJobs.remove("create") }
    }
    suspend fun createPlaylistAndAdd(name: String, tracks: List<Track>) {
        val owner = repository.session.cacheScope(); requireOwner(owner)
        // Submit both changes in one transaction, with connection retries disabled.
        val created = repository.agentApi().createPlaylist(PlaylistRequest(name.trim(), trackIds = tracks.map { it.id }.distinct()))
        playlistTracksAdded(created, owner)
    }
    private suspend fun playlistTracksAdded(playlist: Playlist, owner: String?) {
        invalidateCatalog(owner)
        if (mutable.value.kind == "playlists" || mutable.value.collection == "playlists") load()
        notify(AppLanguage.string(R.string.vm_added_to_playlist, playlist.name))
    }
    suspend fun confirmPlaylistTracks(playlist: Playlist, tracks: List<Track>): Boolean {
        val owner = repository.session.cacheScope()
        val current = playlistTracks(playlist).mapTo(mutableSetOf()) { it.id }
        if (tracks.any { it.id !in current }) return false
        playlistTracksAdded(playlist, owner)
        return true
    }
    fun renamePlaylist(playlist: Playlist, name: String) = viewModelScope.launch {
        if (!playlistJobs.add(playlist.id)) return@launch
        val generation = authGeneration
        val profile = repository.session.cacheScope()
        fun apply(value: Playlist) {
            if (query().playlist?.id == value.id) navigation.page.query = query().copy(playlist = value, title = value.name)
            mutable.update { s -> s.copy(
            activePlaylist = if (s.activePlaylist?.id == value.id) value else s.activePlaylist,
            title = if (s.activePlaylist?.id == value.id) value.name else s.title,
            playlists = s.playlists.map { if (it.id == value.id) value else it }) } }
        apply(playlist.copy(name = name.trim()))
        try {
            val updated = repository.api().renamePlaylist(repository.url("api", "v1", "playlists", playlist.id), RenamePlaylist(name.trim(), playlist.version))
            if (generation == authGeneration && profile == repository.session.cacheScope()) { apply(updated); invalidateCatalog() }
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (generation == authGeneration && profile == repository.session.cacheScope()) { apply(playlist); notify(AppLanguage.string(R.string.vm_playlist_not_saved, friendlyError(e))) } }
        finally { playlistJobs.remove(playlist.id) }
    }
    suspend fun playlistsForAdd(): List<Playlist> {
        val owner = repository.session.cacheScope(); requireOwner(owner)
        val result = mutableListOf<Playlist>(); var offset = 0
        while (true) { val page = repository.api().playlists(limit = 100, offset = offset); requireOwner(owner); result += page.items.filter { it.kind == "manual" }; offset += page.items.size; if (offset >= page.total || page.items.isEmpty()) break }
        return result
    }
    suspend fun addTracksToPlaylist(tracks: List<Track>, playlist: Playlist) {
        val owner = repository.session.cacheScope(); requireOwner(owner)
        repository.agentApi().addTracks(repository.url("api", "v1", "playlists", playlist.id, "tracks"), AddTracks(playlist.version, tracks.map { it.id }.distinct()))
        playlistTracksAdded(playlist, owner)
    }
    suspend fun savePlaylist(name: String, definition: com.google.gson.JsonObject?, existing: Playlist?) {
        val owner = repository.session.cacheScope(); requireOwner(owner)
        if (existing == null) repository.api().createPlaylist(PlaylistRequest(name, if (definition == null) "manual" else "smart", definition))
        else repository.api().updatePlaylist(repository.url("api", "v1", "playlists", existing.id), PlaylistUpdate(name, existing.version, definition, existing.kind))
        requireOwner(owner); invalidateCatalog(owner); load(); notify(AppLanguage.string(R.string.vm_playlist_saved))
    }
    suspend fun deletePlaylist(playlist: Playlist) {
        val owner = repository.session.cacheScope(); requireOwner(owner)
        repository.api().deletePlaylist(repository.url("api", "v1", "playlists", playlist.id), playlist.version).let { if (!it.isSuccessful) throw HttpException(it) }
        refreshCatalogAfterPlaylistDeletion(playlist.id, owner)
        notify(AppLanguage.string(R.string.vm_playlist_deleted))
    }

    private suspend fun refreshCatalogAfterPlaylistDeletion(id: String, owner: String?) {
        requireOwner(owner)
        withContext(Dispatchers.IO) { repository.downloads.followPlaylist(id, false, owner) }
        invalidateCatalog(owner)
        val origin = navigation.page
        navigation.forgetPlaylist(id)
        if (origin != navigation.page) show(query()) else load()
    }
    suspend fun removePlaylistTrack(track: Track, playlist: Playlist) {
        val owner = repository.session.cacheScope(); requireOwner(owner)
        repository.api().removeTrack(repository.url("api", "v1", "playlists", playlist.id, "tracks", track.id), playlist.version).close()
        refreshPlaylistCatalog(playlist.id, owner)
        notify(AppLanguage.string(R.string.vm_removed_from_playlist))
    }
    internal suspend fun refreshPlaylistCatalog(playlistId: String?, owner: String?) {
        invalidateMissingTracks(owner, playlistId)
        invalidateCatalog(owner)
        load()
        if (playlistId == null) return
        val fresh = repository.api().playlist(repository.url("api", "v1", "playlists", playlistId))
        requireOwner(owner)
        if (query().playlist?.id == playlistId) {
            navigation.page.query = query().copy(playlist = fresh)
            mutable.update { it.copy(activePlaylist = fresh) }
        }
    }
    suspend fun playlistTracks(playlist: Playlist) = repository.collectionTracks(CatalogQuery(collection = "playlists", collectionId = playlist.id))
    suspend fun reorderPlaylist(playlist: Playlist, ids: List<String>) {
        val owner = repository.session.cacheScope(); requireOwner(owner)
        val fresh = repository.api().reorderPlaylist(repository.url("api", "v1", "playlists", playlist.id, "order"), AddTracks(playlist.version, ids))
        requireOwner(owner)
        navigation.page.query = query().copy(playlist = fresh)
        mutable.update { it.copy(activePlaylist = fresh) }; invalidateCatalog(owner); load(); notify(AppLanguage.string(R.string.vm_playlist_order_saved))
    }
    private fun rebuildQueue() {
        val c = controller
        queueSnapshot = if (c == null) emptyList() else (0 until c.mediaItemCount).map { i -> val m = c.getMediaItemAt(i); QueueRow(m.mediaId, m.mediaMetadata.extras?.getString("track_id").orEmpty(), m.mediaMetadata.title?.toString().orEmpty(), m.mediaMetadata.artist?.toString().orEmpty(), i) }
    }
    private fun refreshPlayer() {
        val c = controller ?: return
        val item = c.currentMediaItem
        val id = item?.mediaMetadata?.extras?.getString("track_id")
        val track = id?.let { repository.knownTracks[it] }?.let { t -> optimisticFavorites[t.id]?.let { t.copy(loved = it) } ?: t }
        val queue = queueSnapshot
        val rawPos = c.currentPosition.coerceAtLeast(0L)
        val now = android.os.SystemClock.elapsedRealtime()
        val seekTarget = pendingSeekTargetMs
        val currentEntry = item?.mediaId
        val resolvedPos = when {
            seekTarget != null && now - pendingSeekAtElapsedMs < 1500L && kotlin.math.abs(rawPos - seekTarget) > 500L -> seekTarget
            else -> {
                if (seekTarget != null) pendingSeekTargetMs = null
                val prevPos = mutablePosition.value
                if (currentEntry != null && currentEntry == lastPositionEntryId && c.isPlaying && rawPos < prevPos && prevPos - rawPos < 1500L) prevPos
                else rawPos
            }
        }
        lastPositionEntryId = currentEntry
        mutablePosition.value = resolvedPos
        val effectiveDuration = c.duration.takeIf { d -> d > 0 } ?: track?.durationMs ?: 0L
        val rawBuffered = c.bufferedPosition.coerceAtLeast(0L)
        if (id != null && effectiveDuration > 0L && repository.downloads.isComplete(id)) {
            diskBufferKey = null
            diskBufferedMs = 0L
            diskBufferedFull = false
            diskBufferJob?.cancel()
            mutableBuffered.value = effectiveDuration
        } else if (item != null && effectiveDuration > 0L) {
            val baseUri = item.localConfiguration?.uri
            val effectiveUri = baseUri?.let { candidate ->
                val raw = candidate.toString()
                if (!PlaybackRequest.isAac(raw)) candidate
                else {
                    val plan = playbackResolver.plan(raw)
                    val endpoint = repository.session.endpoint
                    val parsed = raw.toHttpUrlOrNull()
                    if (plan != null && endpoint != null && parsed != null) {
                        runCatching { PlaybackRequest.stream(endpoint, parsed, plan.streamUrl).toString().toUri() }.getOrNull()
                    } else null
                }
            }
            val lookupKey = "${item.mediaId}:${effectiveUri ?: ""}"
            if (lookupKey != diskBufferKey) {
                diskBufferKey = lookupKey
                diskBufferedMs = 0L
                diskBufferedFull = false
                diskBufferJob?.cancel()
            }
            if (diskBufferedFull) {
                mutableBuffered.value = effectiveDuration
            } else {
                mutableBuffered.value = maxOf(rawBuffered, diskBufferedMs).coerceAtMost(effectiveDuration)
                if (effectiveUri != null && diskBufferJob?.isActive != true) {
                    diskBufferJob = viewModelScope.launch(Dispatchers.IO) {
                        val diskMs = audioCache.bufferedPositionMs(effectiveUri, resolvedPos, effectiveDuration)
                        withContext(Dispatchers.Main.immediate) {
                            if (diskBufferKey == lookupKey) {
                                diskBufferedMs = maxOf(diskBufferedMs, diskMs)
                                if (diskMs >= effectiveDuration) diskBufferedFull = true
                                val currentDuration = controller?.duration?.takeIf { d -> d > 0 } ?: effectiveDuration
                                mutableBuffered.value = maxOf(mutableBuffered.value, diskMs).coerceAtMost(currentDuration)
                            }
                        }
                    }
                }
            }
        } else {
            diskBufferKey = null
            diskBufferedMs = 0L
            diskBufferedFull = false
            diskBufferJob?.cancel()
            mutableBuffered.value = rawBuffered
        }
        val bookBarActive = refreshBookBar(mutable.value.bookBarActive, castSession, bookPlayback::pause)
        val waiting = c.playbackState == Player.STATE_BUFFERING
        val stalled = buffering.stalled(currentEntry.takeIf { waiting && c.playWhenReady && !cast.state.value.isCasting },
            rawPos, rawBuffered, now)
        val error = c.playerError?.let { com.wildstring.app.playback.playbackErrorMessage(it, podcast = id?.let(::podcastEpisodeId) != null) }
            ?: if (stalled) AppLanguage.string(R.string.pb_err_buffering) else null
        mutable.update { it.copy(current = track, playing = c.isPlaying, buffering = waiting && !stalled,
            bookBarActive = bookBarActive,
            duration = c.duration.takeIf { d -> d > 0 } ?: track?.durationMs ?: 0,
            queue = queue, heartBatch = item.heartBatch(), playbackQuality = c.mediaMetadata.description?.toString().orEmpty(), entryId = item?.mediaId, repeatMode = c.repeatMode, shuffle = c.shuffleModeEnabled,
            playbackError = error) }
    }
    private fun loadPlaybackLyrics(id: String?) {
        if (id != lyricTrack) {
            lyricTrack = id; lyricJob?.cancel()
            mutable.update { it.copy(lyrics = Lyrics(), lyricsLoading = id != null && podcastEpisodeId(id) == null, lyricsError = null) }
            if (id != null && podcastEpisodeId(id) == null) lyricJob = viewModelScope.launch {
                try {
                    repository.cachedLyrics(id)?.let { cached -> if (lyricTrack == id) mutable.update { it.copy(lyrics = cached, lyricsLoading = false) } }
                    val lyrics = repository.lyrics(id)
                    if (lyricTrack == id) mutable.update { it.copy(lyrics = lyrics) }
                }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (lyricTrack == id) mutable.update { it.copy(lyricsError = if (it.lyrics.lines.isNotEmpty() && e is IOException) null else friendlyError(e)) } }
                finally { if (lyricTrack == id) mutable.update { it.copy(lyricsLoading = false) } }
            }
        }
    }
    override fun onCleared() {
        diskBufferJob?.cancel()
        castSession.coordinator.compareAndSet(cast, null)
        cast.close()
        agentNetworkCallback?.let { callback -> runCatching { context.getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(callback) } }
        bookPlayback.release()
        bookImageLoader.shutdown()
        controller?.removeListener(playerListener); MediaController.releaseFuture(controllerFuture); super.onCleared()
    }
}

internal suspend fun refreshRevertedTrackAssets(
    repository: Repository,
    imageLoader: ImageLoader,
    owner: String?,
    draft: com.google.gson.JsonObject,
    loadedLyricsTrack: () -> String?,
    reloadLyrics: () -> Unit,
) {
    val kind = draft.text("kind")
    if (kind !in setOf("metadata", "metadata_batch", "cover", "lyrics", "lyrics_batch")) return
    val result = draft.objectOrNull("result") ?: return
    val affected = result.getAsJsonArray("track_ids")?.map { it.asString }?.toSet()
        ?: setOfNotNull(result.text("track_id").takeIf(String::isNotBlank))
    if (affected.isEmpty()) return

    if (kind in setOf("metadata", "metadata_batch", "cover")) {
        val urls = affected.mapTo(mutableSetOf()) { repository.cover(it) }
        val cache = repository.cache
        val revisions = cache.coverRevisions.value
        withContext(Dispatchers.IO) { cache.invalidateCovers(urls, owner) }
        if (owner != repository.session.cacheScope()) return
        imageLoader.memoryCache?.let { memory ->
            for (url in urls) {
                val revision = revisions[url] ?: 0L
                memory.remove(coil.memory.MemoryCache.Key("$owner:$url:$revision"))
                memory.remove(coil.memory.MemoryCache.Key("$owner:atmosphere:$url:$revision"))
            }
        }
    }
    withContext(Dispatchers.IO) { repository.cache.invalidateLyrics(affected, owner) }
    if (owner == repository.session.cacheScope() && loadedLyricsTrack() in affected) reloadLyrics()
}

internal fun handleCastSleepTransition(
    sleep: com.wildstring.app.playback.SleepTimer,
    previousEntryId: String?,
    nextEntryId: String?,
    automatic: Boolean,
    onPauseRemote: () -> Unit,
) {
    if (sleep.state.value.endsOnTransition(previousEntryId, nextEntryId, automatic)) {
        onPauseRemote()
        sleep.cancel()
    } else if (sleep.state.value.entryId == previousEntryId && nextEntryId != previousEntryId && !automatic) {
        sleep.cancel()
    }
}

internal fun restorePausedCastPosition(player: Player, entryId: String, positionMs: Long): Boolean {
    val index = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == entryId }
        ?: return false
    player.pause()
    if (player is com.wildstring.app.playback.AbsolutePlayer) {
        player.seekProgrammatically(index, positionMs, restoreEntryId = entryId)
    } else {
        player.seekTo(index, positionMs)
    }
    player.prepare()
    return true
}

internal fun refreshBookBar(bookBarActive: Boolean, castSession: CastSessionBinding, pauseBook: () -> Unit): Boolean {
    if (!bookBarActive || !castSession.isHandsetPlaybackActive) return bookBarActive
    pauseBook()
    return false
}

internal fun shouldRemoveQueueItemForLibraries(
    trackId: String?,
    knownTrack: Track?,
    extraLibraryId: String?,
    allowedLibraries: Set<String>,
    forbiddenTrackIds: Set<String>,
    revoked: Boolean,
): Boolean {
    if (trackId != null && podcastEpisodeId(trackId) != null) return false
    if (trackId != null && trackId in forbiddenTrackIds) return true
    if (knownTrack != null) return !(knownTrack.isPodcast || (knownTrack.libraryId != null && knownTrack.libraryId in allowedLibraries))
    if (extraLibraryId != null) return extraLibraryId !in allowedLibraries
    return revoked
}
