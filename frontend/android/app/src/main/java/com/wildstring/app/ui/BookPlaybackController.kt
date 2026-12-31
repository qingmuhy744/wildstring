package com.wildstring.app.ui

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.cast.CastUiState
import com.wildstring.app.data.castChapter
import com.wildstring.app.R
import com.wildstring.app.data.AccountPreferences
import com.wildstring.app.data.BookAlignment
import com.wildstring.app.data.BookAudioChapter
import com.wildstring.app.data.BookAudiobookChapterEntity
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.BookTranscriptHit
import com.wildstring.app.data.nextAudioChapter
import com.wildstring.app.data.BookSync
import com.wildstring.app.data.LongFormHandoff
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.data.Repository
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.selectNextSeriesAudiobook
import com.wildstring.app.playback.BookPlaybackService
import com.wildstring.app.playback.PlaybackBuffering
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

internal val BOOK_PLAYBACK_RATES = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f)

data class BookAudioPosition(val chapter: Int, val positionMs: Long)

data class BookPlaybackState(
    val book: BookSummary? = null,
    val chapters: List<BookAudioChapter> = emptyList(),
    val index: Int = 0,
    val durationMs: Long = 0L,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val loading: Boolean = false,
    val attached: Boolean = false,
    val speed: Float = 1f,
    val seriesAutoplay: Boolean = true,
    val sleepMinutes: Int = 0,
    val error: String? = null,
    internal val retryOpen: (() -> Unit)? = null,
    val syncError: String? = null,
    val syncConflict: Boolean = false,
    val beforeAlignment: BookAudioPosition? = null,
    val casting: Boolean = false,
    val canSeek: Boolean = true,
) {
    val activeChapter: BookAudioChapter? get() = chapters.getOrNull(index)

    internal fun canSeekToTranscript(bookId: String, hit: BookTranscriptHit) =
        book?.id == bookId && !loading && canSeek && chapters.getOrNull(hit.chapter)?.hidden == false
}

internal interface BookMediaTransport {
    val isConnected: Boolean
    val hasActiveSession: Boolean get() = isConnected
    val currentMediaItem: MediaItem?
    val currentMediaItemIndex: Int
    val currentPosition: Long
    val bufferedPosition: Long get() = currentPosition
    val duration: Long
    val playbackSpeed: Float
    val isPlaying: Boolean
    val playWhenReady: Boolean
    val playbackState: Int
    val playerError: androidx.media3.common.PlaybackException?

    fun connect(onResolved: (Boolean) -> Unit)
    fun addListener(listener: Player.Listener)
    fun removeListener(listener: Player.Listener)
    fun setMediaItems(items: List<MediaItem>, startIndex: Int, startPositionMs: Long)
    fun setPlaybackSpeed(speed: Float)
    fun prepare()
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun seekTo(mediaItemIndex: Int, positionMs: Long)
    fun requestSleepMinutes(onResult: (Int) -> Unit)
    fun setSleepMinutes(minutes: Int)
    fun detachForCast() = pause()
    fun stopAndClear()
    fun release()
}

private class MediaControllerBookTransport(private val context: Context) : BookMediaTransport {
    private val token = SessionToken(context, ComponentName(context, BookPlaybackService::class.java))
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var connecting = false
    private val callbacks = mutableListOf<(Boolean) -> Unit>()
    private val listeners = mutableListOf<Player.Listener>()

    override val isConnected: Boolean get() = controller != null
    override val hasActiveSession: Boolean get() = controller != null || BookPlaybackService.isActive
    override val currentMediaItem: MediaItem? get() = controller?.currentMediaItem
    override val currentMediaItemIndex: Int get() = controller?.currentMediaItemIndex ?: 0
    override val currentPosition: Long get() = controller?.currentPosition ?: 0L
    override val bufferedPosition: Long get() = controller?.bufferedPosition ?: 0L
    override val duration: Long get() = controller?.duration ?: 0L
    override val playbackSpeed: Float get() = controller?.playbackParameters?.speed ?: 1f
    override val isPlaying: Boolean get() = controller?.isPlaying == true
    override val playWhenReady: Boolean get() = controller?.playWhenReady == true
    override val playbackState: Int get() = controller?.playbackState ?: Player.STATE_IDLE
    override val playerError: androidx.media3.common.PlaybackException? get() = controller?.playerError

    override fun connect(onResolved: (Boolean) -> Unit) {
        if (controller != null) {
            onResolved(true)
            return
        }
        callbacks.add(onResolved)
        if (connecting) return
        connecting = true
        val future = MediaController.Builder(context, token).buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future) {
                MediaController.releaseFuture(future)
                return@addListener
            }
            val next = runCatching { future.get() }.getOrNull()
            connecting = false
            if (next != null) {
                controller = next
                listeners.forEach { next.addListener(it) }
            } else {
                controllerFuture = null
            }
            val pending = callbacks.toList()
            callbacks.clear()
            pending.forEach { it(next != null) }
        }, ContextCompat.getMainExecutor(context))
    }

    override fun addListener(listener: Player.Listener) {
        if (listener !in listeners) {
            listeners.add(listener)
            controller?.addListener(listener)
        }
    }

    override fun removeListener(listener: Player.Listener) {
        listeners.remove(listener)
        controller?.removeListener(listener)
    }

    override fun setMediaItems(items: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        controller?.setMediaItems(items, startIndex, startPositionMs)
    }

    override fun setPlaybackSpeed(speed: Float) {
        controller?.setPlaybackSpeed(speed)
    }

    override fun prepare() {
        controller?.prepare()
    }

    override fun play() {
        controller?.play()
    }

    override fun pause() {
        controller?.pause()
    }

    override fun seekTo(positionMs: Long) {
        controller?.seekTo(positionMs)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        controller?.seekTo(mediaItemIndex, positionMs)
    }

    override fun requestSleepMinutes(onResult: (Int) -> Unit) {
        val c = controller ?: return
        val future = runCatching {
            c.sendCustomCommand(SessionCommand(BookPlaybackService.SLEEP_STATUS, Bundle.EMPTY), Bundle.EMPTY)
        }.getOrNull() ?: return
        future.addListener({
            runCatching { future.get().extras.getInt("minutes", 0) }.onSuccess(onResult)
        }, ContextCompat.getMainExecutor(context))
    }

    override fun setSleepMinutes(minutes: Int) {
        val c = controller ?: return
        c.sendCustomCommand(
            SessionCommand(BookPlaybackService.SLEEP, Bundle.EMPTY),
            Bundle().apply { putInt("minutes", minutes) },
        )
    }

    override fun detachForCast() {
        controller?.sendCustomCommand(SessionCommand(BookPlaybackService.DETACH_CAST, Bundle.EMPTY), Bundle.EMPTY)
    }

    override fun stopAndClear() {
        val c = controller
        val oldFuture = controllerFuture
        listeners.forEach { c?.removeListener(it) }
        controller = null
        controllerFuture = null
        connecting = false
        val pending = callbacks.toList()
        callbacks.clear()
        pending.forEach { it(false) }
        if (c == null) {
            if (oldFuture != null) MediaController.releaseFuture(oldFuture)
            return
        }
        val commandFuture = runCatching {
            c.sendCustomCommand(SessionCommand(BookPlaybackService.STOP_CLEAR, Bundle.EMPTY), Bundle.EMPTY)
        }.getOrNull()
        if (commandFuture != null && oldFuture != null) {
            commandFuture.addListener({
                MediaController.releaseFuture(oldFuture)
            }, ContextCompat.getMainExecutor(context))
        } else if (oldFuture != null) {
            MediaController.releaseFuture(oldFuture)
        }
    }

    override fun release() {
        val c = controller
        val oldFuture = controllerFuture
        listeners.forEach { c?.removeListener(it) }
        listeners.clear()
        controller = null
        controllerFuture = null
        connecting = false
        val pending = callbacks.toList()
        callbacks.clear()
        pending.forEach { it(false) }
        if (oldFuture != null) MediaController.releaseFuture(oldFuture)
    }
}

internal class BookPlaybackController(
    private val repository: Repository,
    private val scope: CoroutineScope,
    private val context: Context,
    private val onPlayStarted: () -> Unit,
    private val onSessionCleared: () -> Unit,
    private val transport: BookMediaTransport = MediaControllerBookTransport(context),
    private val cast: CastCoordinator? = null,
) {
    private val gson = Gson()
    private fun seriesAutoplayPrefs() = AccountPreferences.forAccount(
        context,
        "book-playback",
        repository.session.activeServerId,
        repository.session.account?.id,
        setOf("series_autoplay"),
    )
    private fun savedSeriesAutoplay(): Boolean = seriesAutoplayPrefs().getBoolean("series_autoplay", true)

    private val mutableState = MutableStateFlow(BookPlaybackState(seriesAutoplay = savedSeriesAutoplay()))
    val state = mutableState.asStateFlow()

    private val mutablePositionMs = MutableStateFlow(0L)
    val positionMs = mutablePositionMs.asStateFlow()

    private var preparedItems: List<MediaItem> = emptyList()
    private val buffering = PlaybackBuffering(repository.client.readTimeoutMillis)
    private var loadJob: Job? = null
    private var pollJob: Job? = null
    private var conflictJob: Job? = null
    private var profileJob: Job? = null
    private var continueJob: Job? = null
    private var sleepTick = 0
    private var loadEpoch = 0L
    private var playbackRevision = 0L
    internal val handoffEpoch get() = loadEpoch + playbackRevision
    internal val idleForHandoff get() = !state.value.run { playing || buffering || loading || casting } &&
        !transport.isPlaying && !transport.playWhenReady && !(transport.hasActiveSession && !transport.isConnected)
    private var endedBookEpoch = -1L
    private var listeningSync: BookSync? = null
    private var castJob: Job? = null
    private var castAttachedToRemote = false
    private var castSleepEndMs = 0L
    private var lastCastSaveMs = 0L
    private var endedChapterId: String? = null

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) playbackRevision++
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) onPlayStarted()
            syncFromController()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            syncFromController()
            if (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) {
                endedBookEpoch = -1L
            }
            if (playbackState == Player.STATE_ENDED) {
                maybeContinueSeries()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            syncFromController()
        }

        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            syncFromController()
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            syncFromController()
        }
    }

    init {
        if (transport.hasActiveSession) {
            transport.connect { connected ->
                if (connected) {
                    transport.addListener(listener)
                    syncFromController(reconcileService = true)
                }
            }
        }

        profileJob = scope.launch {
            repository.session.profiles.collect {
                val enabled = savedSeriesAutoplay()
                mutableState.update { if (it.seriesAutoplay == enabled) it else it.copy(seriesAutoplay = enabled) }
            }
        }

        conflictJob = scope.launch {
            repository.bookSyncConflict.collect { conflictedId ->
                mutableState.update { prev ->
                    val activeId = prev.book?.id
                    val hasConflict = activeId != null && conflictedId == activeId
                    if (prev.syncConflict == hasConflict) prev else prev.copy(syncConflict = hasConflict)
                }
            }
        }

        castJob = cast?.let { coordinator ->
            scope.launch { coordinator.state.collect(::syncFromCast) }
        }
        pollJob = scope.launch {
            while (isActive) {
                if (state.value.casting) {
                    val now = SystemClock.elapsedRealtime()
                    if (state.value.playing && now - lastCastSaveMs >= 10_000L) saveCastPosition()
                    if (castSleepEndMs > 0L) {
                        val remaining = ((castSleepEndMs - now).coerceAtLeast(0L) + 59_999L) / 60_000L
                        mutableState.update { it.copy(sleepMinutes = remaining.toInt()) }
                        if (remaining == 0L) {
                            castSleepEndMs = 0L
                            pause()
                        }
                    }
                } else syncFromController()
                delay(350)
            }
        }
    }

    private suspend fun awaitTransport(): BookMediaTransport? {
        if (transport.isConnected) {
            transport.addListener(listener)
            return transport
        }
        return suspendCancellableCoroutine { cont ->
            transport.connect { ok ->
                if (ok) transport.addListener(listener)
                if (cont.isActive) cont.resume(if (ok) transport else null)
            }
        }
    }

    private fun syncFromController(reconcileService: Boolean = false) {
        if (state.value.casting || state.value.retryOpen != null || !transport.isConnected) return
        val item = transport.currentMediaItem
        val extras = item?.mediaMetadata?.extras
        val itemBookId = extras?.getString("bookId")
        val itemOwner = extras?.getString("owner")
        val profile = repository.session.cacheScope()
        val currentBook = mutableState.value.book

        if (itemBookId == null || itemOwner == null || itemOwner != profile) {
            if (mutableState.value.attached && !mutableState.value.loading) {
                mutableState.update { it.copy(playing = false, buffering = false, attached = false) }
            }
            return
        }

        if (currentBook == null || (reconcileService && currentBook.id != itemBookId)) {
            if (loadJob?.isActive != true) {
                restoreAttachedSession(itemBookId)
            }
            return
        }

        if (currentBook.id != itemBookId) {
            mutableState.update { it.copy(playing = false, buffering = false, attached = false) }
            return
        }

        val activeIndex = transport.currentMediaItemIndex.coerceIn(0, (mutableState.value.chapters.lastIndex).coerceAtLeast(0))
        val chapterDuration = mutableState.value.chapters.getOrNull(activeIndex)?.resolvedDurationMs
            ?: extras.getLong("duration", 0L).coerceAtLeast(0L)
        val rawPos = transport.currentPosition.coerceAtLeast(0L)
        val playerDuration = transport.duration.takeIf { it > 0L } ?: chapterDuration
        val speed = BOOK_PLAYBACK_RATES.minByOrNull { abs(it - transport.playbackSpeed) } ?: transport.playbackSpeed
        val isPlaying = transport.isPlaying
        val isBuffering = transport.playbackState == Player.STATE_BUFFERING
        val stalled = buffering.stalled(item.mediaId.takeIf { isBuffering && transport.playWhenReady },
            rawPos, transport.bufferedPosition, SystemClock.elapsedRealtime())
        val playerError = when {
            transport.playerError != null -> context.getString(R.string.pb_err_book_generic)
            stalled -> context.getString(R.string.pb_err_buffering)
            else -> null
        }

        if (isPlaying) {
            onPlayStarted()
        }

        mutablePositionMs.value = if (chapterDuration > 0L) rawPos.coerceAtMost(chapterDuration) else rawPos
        mutableState.update { prev ->
            prev.copy(
                index = activeIndex,
                durationMs = playerDuration,
                playing = isPlaying,
                buffering = isBuffering && !stalled,
                attached = true,
                speed = speed,
                error = playerError,
            )
        }
        sleepTick = (sleepTick + 1) % 6
        if (sleepTick == 0 || reconcileService) {
            refreshSleepStatus()
        }
    }

    private fun refreshSleepStatus() {
        transport.requestSleepMinutes { mins ->
            mutableState.update { if (it.book != null && !it.casting) it.copy(sleepMinutes = mins) else it }
        }
    }

    private fun restoreAttachedSession(bookId: String) {
        val owner = repository.session.storageScope()
        val profile = repository.session.cacheScope() ?: return
        val epoch = ++loadEpoch
        endedBookEpoch = -1L
        continueJob?.cancel()
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                val summary = repository.api().book(bookId)
                val chapters = loadChapters(summary.id, owner)
                if (epoch != loadEpoch || profile != repository.session.cacheScope()) return@launch
                val extras = transport.currentMediaItem?.mediaMetadata?.extras
                val token = extras?.getString("syncToken") ?: java.util.UUID.randomUUID().toString()
                val sync = repository.listeningSync(token) {
                    BookSync(repository, bookId, "listening", extras?.getInt("baseVersion"))
                }
                listeningSync = sync
                preparedItems = buildMediaItems(summary, profile, chapters, sync.currentVersion(), "resume", token)
                val activeIdx = transport.currentMediaItemIndex.coerceIn(0, chapters.lastIndex.coerceAtLeast(0))
                mutableState.value = BookPlaybackState(
                    book = summary,
                    chapters = chapters,
                    index = activeIdx,
                    durationMs = chapters.getOrNull(transport.currentMediaItemIndex)?.resolvedDurationMs ?: 0L,
                    playing = transport.isPlaying,
                    buffering = transport.playbackState == Player.STATE_BUFFERING,
                    loading = false,
                    attached = true,
                    speed = BOOK_PLAYBACK_RATES.minByOrNull { abs(it - transport.playbackSpeed) } ?: 1f,
                    seriesAutoplay = savedSeriesAutoplay(),
                    syncConflict = repository.bookSyncConflict.value == summary.id,
                )
                refreshSleepStatus()
                if (transport.isPlaying) onPlayStarted()
            } catch (_: Exception) {
                // Best-effort restore from lingering background service.
            }
        }
    }

    private suspend fun loadChapters(bookId: String, owner: String?): List<BookAudioChapter> = try {
        repository.api().bookAudio(bookId).chapters.also { fresh ->
            if (owner != null) {
                repository.database.books().replaceAudioChapters(
                    owner, bookId, fresh.map { BookAudiobookChapterEntity(owner, bookId, it.index, gson.toJson(it)) },
                )
            }
        }
    } catch (cause: IOException) {
        val cached = owner?.let { repository.database.books().audioChapters(it, bookId) }.orEmpty()
        if (cached.isEmpty()) throw cause
        cached.map { gson.fromJson(it.payload, BookAudioChapter::class.java) }
    }

    private fun buildMediaItems(
        book: BookSummary,
        profile: String,
        chapters: List<BookAudioChapter>,
        baseVersion: Int,
        intent: String,
        syncToken: String,
    ): List<MediaItem> {
        val coverUri = if (book.hasCover) repository.bookArtwork(book.id)?.let(Uri::parse) else null
        return chapters.map { entry ->
            val extras = Bundle().apply {
                putString("bookId", book.id)
                putString("owner", profile)
                putInt("chapter", entry.index)
                putLong("duration", entry.resolvedDurationMs)
                putInt("fileIndex", entry.fileIndex)
                putLong("start", entry.start)
                putLong("end", entry.end)
                putBoolean("hidden", entry.hidden)
                putInt("baseVersion", baseVersion)
                putString("intent", intent)
                putString("syncToken", syncToken)
            }
            MediaItem.Builder()
                .setMediaId("book:${book.id}:${entry.index}")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(entry.title)
                        .setAlbumTitle(book.title)
                        .setArtworkUri(coverUri)
                        .setExtras(extras)
                        .build(),
                )
                .build()
        }
    }

    /** Read online only. BookSync.load() can retry an offline write or fall back to a cached chapter. */
    suspend fun loadHandoff(offer: LongFormHandoff, profile: String, recheck: suspend () -> Unit) {
        val api = repository.api()
        val book = api.book(offer.contentId)
        val chapters = api.bookAudio(book.id).chapters
        val checkpoint = api.bookProgress(book.id, "listening", RequestOwner(profile))
        val chapter = chapters.getOrNull(checkpoint.chapter)
        if (!book.hasAudiobook || chapter == null || chapter.hidden || chapter.index != offer.chapterIndex ||
            checkpoint.completed || checkpoint.version.toLong() != offer.version ||
            checkpoint.position !in 0L..chapter.resolvedDurationMs) {
            throw IOException(context.getString(R.string.vm_other_device_updated))
        }
        api.checkStream(repository.url("api", "v1", "books", book.id, "audiobook", "files", chapter.fileIndex.toString(), "stream"), RequestOwner(profile))
        val t = awaitTransport() ?: throw IOException(context.getString(R.string.vm_player_not_connected))
        val token = java.util.UUID.randomUUID().toString()
        val items = buildMediaItems(book, profile, chapters, checkpoint.version, "resume", token)
        recheck()
        loadEpoch++
        endedBookEpoch = -1L
        continueJob?.cancel()
        listeningSync = repository.listeningSync(token) { BookSync(repository, book.id, "listening", checkpoint.version) }
        preparedItems = items
        t.setMediaItems(items, checkpoint.chapter, checkpoint.position)
        t.setPlaybackSpeed(checkpoint.speed)
        mutablePositionMs.value = checkpoint.position
        mutableState.value = BookPlaybackState(
            book = book, chapters = chapters, index = checkpoint.chapter, durationMs = chapter.resolvedDurationMs,
            attached = true, speed = checkpoint.speed, seriesAutoplay = savedSeriesAutoplay(),
        )
        refreshSleepStatus()
    }

    fun open(
        book: BookSummary,
        autoplay: Boolean = true,
        targetChapterIndex: Int? = null,
        forceReload: Boolean = false,
        alignment: BookAlignment? = null,
        targetPositionMs: Long = 0L,
    ) {
        if (!book.hasAudiobook) return
        val current = mutableState.value
        if (autoplay && !current.casting && cast?.state?.value?.isCasting == true) {
            scope.launch {
                cast.selectLocal().join()
                if (!cast.state.value.isCasting) open(book, autoplay, targetChapterIndex, forceReload, alignment, targetPositionMs)
            }
            return
        }
        if (
            !forceReload &&
            !current.syncConflict &&
            book.listeningProgress?.completed != true &&
            current.book?.id == book.id &&
            !current.loading &&
            current.error == null &&
            preparedItems.isNotEmpty()
        ) {
            if (alignment != null) {
                val previous = BookAudioPosition(current.index, mutablePositionMs.value)
                selectChapter(alignment.index, autoplay, alignment.offset, previous)
            } else if (targetChapterIndex != null) {
                selectChapter(targetChapterIndex, autoplay, targetPositionMs)
            } else if (autoplay && !current.playing) {
                togglePlay()
            } else {
                onPlayStarted()
            }
            return
        }

        val owner = repository.session.storageScope()
        val profile = repository.session.cacheScope() ?: return
        buffering.reset()
        castAttachedToRemote = false
        val epoch = ++loadEpoch
        endedBookEpoch = -1L
        continueJob?.cancel()
        loadJob?.cancel()
        loadJob = scope.launch {
            mutablePositionMs.value = 0L
            mutableState.value = BookPlaybackState(
                book = book,
                loading = true,
                speed = current.speed,
                seriesAutoplay = savedSeriesAutoplay(),
                syncConflict = !forceReload && repository.bookSyncConflict.value == book.id,
            )
            onPlayStarted()
            try {
                val t = awaitTransport() ?: throw IOException("Audiobook service unavailable")
                val chapters = loadChapters(book.id, owner)
                if (epoch != loadEpoch || profile != repository.session.cacheScope()) return@launch
                if (chapters.isEmpty()) throw IOException("No audiobook chapters")

                val intent = if (book.listeningProgress?.completed == true) "restart" else "resume"
                val sync = BookSync(repository, book.id, "listening", initialIntent = intent)
                val checkpoint = sync.load()
                if (epoch != loadEpoch || profile != repository.session.cacheScope()) return@launch
                if (!sync.conflict && repository.bookSyncConflict.value == book.id) {
                    repository.bookSyncConflict.value = null
                }

                val initialChapter = if (checkpoint.version == 0 || intent == "restart") chapters.nextAudioChapter(-1)?.index else null
                val startIndex = (alignment?.index ?: targetChapterIndex ?: initialChapter ?: checkpoint.chapter).coerceIn(0, chapters.lastIndex)
                val startChapter = chapters[startIndex]
                val maxDur = startChapter.resolvedDurationMs
                val startPosMs = when {
                    alignment != null -> alignment.offset
                    targetChapterIndex != null -> targetPositionMs
                    intent == "restart" -> 0L
                    else -> checkpoint.position
                }.coerceIn(0L, maxDur)
                val resolvedSpeed = BOOK_PLAYBACK_RATES.minByOrNull {
                    abs(it - (if (checkpoint.speed > 0f) checkpoint.speed else 1f))
                } ?: 1f

                val token = java.util.UUID.randomUUID().toString()
                listeningSync = repository.listeningSync(token) { sync }
                val items = buildMediaItems(book, profile, chapters, sync.currentVersion(), intent, token)
                preparedItems = items
                mutablePositionMs.value = startPosMs

                val remote = cast?.state?.value?.activeTarget?.takeIf { current.casting }
                val shouldAttach = remote == null && (forceReload || autoplay || !t.isPlaying)
                if (shouldAttach) {
                    t.setMediaItems(items, startIndex, startPosMs)
                    t.setPlaybackSpeed(resolvedSpeed)
                    if (autoplay) {
                        onPlayStarted()
                        if (t.playbackState == Player.STATE_IDLE) t.prepare()
                        t.play()
                    }
                }
                mutableState.value = BookPlaybackState(
                    book = book,
                    chapters = chapters,
                    index = startIndex,
                    durationMs = maxDur,
                    playing = autoplay,
                    buffering = false,
                    loading = false,
                    attached = shouldAttach,
                    casting = remote != null,
                    sleepMinutes = if (remote != null) current.sleepMinutes else 0,
                    speed = resolvedSpeed,
                    seriesAutoplay = savedSeriesAutoplay(),
                    syncConflict = sync.conflict || repository.bookSyncConflict.value == book.id,
                    beforeAlignment = when {
                        alignment == null -> null
                        checkpoint.version == 0 -> BookAudioPosition(initialChapter ?: 0, 0L)
                        else -> BookAudioPosition(checkpoint.chapter, checkpoint.position)
                    },
                )
                if (remote != null) playOnSpeaker(remote, autoplay) else refreshSleepStatus()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                if (epoch == loadEpoch && profile == repository.session.cacheScope()) {
                    mutableState.update {
                        it.copy(
                            loading = false, playing = false,
                            error = if (cause is retrofit2.HttpException) friendlyError(cause)
                                else context.getString(R.string.books_audio_list_load_failed),
                            retryOpen = { open(book, true, targetChapterIndex, forceReload, alignment, targetPositionMs) },
                        )
                    }
                }
            }
        }
    }

    fun selectOutput(target: ActiveCastTarget) {
        if (state.value.loading || state.value.activeChapter == null) return
        if (state.value.casting && cast?.state?.value?.activeTarget?.targetKey == target.targetKey) return
        castAttachedToRemote = false
        if (!state.value.casting) {
            syncFromController()
            val autoplay = state.value.playing || transport.playWhenReady
            castSleepEndMs = if (state.value.sleepMinutes > 0) SystemClock.elapsedRealtime() + state.value.sleepMinutes * 60_000L else 0L
            mutableState.update { it.copy(casting = true, attached = false) }
            transport.detachForCast()
            playOnSpeaker(target, autoplay)
        } else {
            playOnSpeaker(target, state.value.playing)
        }
    }

    private fun playOnSpeaker(target: ActiveCastTarget, autoplay: Boolean) {
        buffering.reset()
        onPlayStarted()
        val current = state.value
        val chapter = current.activeChapter ?: return
        val track = current.book?.castChapter(chapter) ?: return
        castAttachedToRemote = false
        endedChapterId = null
        val canSeek = target !is ActiveCastTarget.Bridge || target.device.capabilities.canSeek
        // During a direct start the periodic saver must not publish the requested
        // chapter until the speaker confirms it is playing.
        mutableState.update {
            it.copy(casting = true, canSeek = canSeek, playing = autoplay && target !is ActiveCastTarget.LocalDlna,
                buffering = autoplay, error = null)
        }
        cast?.playBook(target, track, mutablePositionMs.value, autoplay)
    }

    private fun syncFromCast(remote: CastUiState) {
        val current = state.value
        if (!current.casting || remote.busy) return
        val target = remote.activeTarget
        val chapter = current.activeChapter ?: return
        val id = "book_ch_${current.book?.id}_${chapter.index}"
        val remoteBook = remote.bookTrack
        val activeId = remote.activeState?.trackId
        // During a handoff the queue can be empty until the first play_queue acknowledgement.
        if (target != null && remoteBook?.id == id) {
            castAttachedToRemote = true
        } else if (castAttachedToRemote ||
            (target != null && remoteBook == null && activeId != null && !activeId.startsWith("book_ch_"))) {
            leaveForMusic()
            return
        }
        val canSeek = target !is ActiveCastTarget.Bridge || target.device.capabilities.canSeek
        if (current.canSeek != canSeek) mutableState.update { it.copy(canSeek = canSeek) }
        if (remote.errorCode != null && remote.activeState?.trackId != id) {
            mutableState.update { it.copy(playing = false, buffering = false) }
            return
        }
        val report = remote.activeState?.takeIf { it.trackId == id && castAttachedToRemote } ?: return
        val position = report.positionMs.coerceIn(0L, chapter.resolvedDurationMs)
        val playing = report.state == "playing" || report.state == "buffering"
        val changed = mutablePositionMs.value != position || current.playing != playing
        mutablePositionMs.value = position
        mutableState.update { it.copy(playing = playing, buffering = report.state == "buffering") }
        if (report.state == "stopped" && report.stopReason == "ended") {
            if (endedChapterId == id) return
            endedChapterId = id
            mutablePositionMs.value = chapter.resolvedDurationMs
            val next = current.chapters.nextAudioChapter(current.index)
            if (next != null) {
                saveCastPosition()
                selectChapter(next.index, autoplay = true)
            } else saveCastPosition(completed = true)
        } else if ((changed && (!playing || remote.explicitSeekMs == position)) || (current.buffering && report.state == "playing")) {
            saveCastPosition()
        }
    }

    private fun saveCastPosition(completed: Boolean = false) {
        val sync = listeningSync ?: return
        val current = state.value
        val chapter = current.activeChapter ?: return
        if (current.syncConflict) return
        val remote = cast?.state?.value
        if (remote?.activeTarget is ActiveCastTarget.LocalDlna) {
            val report = remote.activeState ?: return
            if (remote.waitingForDirectStart || (report.state == "stopped" && report.error != null)) return
        }
        val fields = JsonObject().apply {
            addProperty("chapter_index", chapter.index)
            addProperty("chapter_position_ms", mutablePositionMs.value)
            addProperty("playback_rate", 1f)
            addProperty("completed", completed)
        }
        lastCastSaveMs = SystemClock.elapsedRealtime()
        scope.launch {
            try {
                sync.save(fields)
                if (completed && !sync.conflict && listeningSync === sync && state.value.casting &&
                    state.value.index == chapter.index && !state.value.playing) {
                    maybeContinueSeries()
                }
            } catch (_: IOException) {
                // BookSync has retained the offline checkpoint.
            } catch (cause: retrofit2.HttpException) {
                if (cause.code() != 409 && listeningSync === sync) mutableState.update { it.copy(syncError = friendlyError(cause)) }
            }
        }
    }

    fun selectLocal() {
        val coordinator = cast ?: return
        val current = state.value
        if (!current.casting) return
        castAttachedToRemote = false
        val position = mutablePositionMs.value
        val epoch = loadEpoch
        saveCastPosition()
        scope.launch {
            coordinator.selectLocal().join()
            if (coordinator.state.value.isCasting || epoch != loadEpoch) return@launch
            val t = awaitTransport() ?: return@launch
            mutablePositionMs.value = position
            t.setMediaItems(preparedItems, current.index, position)
            t.setPlaybackSpeed(current.speed)
            t.setSleepMinutes(current.sleepMinutes)
            castSleepEndMs = 0L
            mutableState.update { it.copy(casting = false, attached = true, canSeek = true, playing = current.playing, buffering = false) }
            if (current.playing) {
                t.prepare()
                t.play()
            } else t.pause()
        }
    }

    fun leaveForMusic() {
        castAttachedToRemote = false
        if (!state.value.casting) return pause()
        saveCastPosition()
        castSleepEndMs = 0L
        mutableState.update { it.copy(casting = false, canSeek = true, playing = false, buffering = false, sleepMinutes = 0) }
    }

    fun reloadFromServer(autoplay: Boolean? = null) {
        val current = mutableState.value
        val book = current.book ?: return
        if (repository.bookSyncConflict.value == book.id) {
            repository.bookSyncConflict.value = null
        }
        open(
            book = book,
            autoplay = autoplay ?: current.playing,
            targetChapterIndex = null,
            forceReload = true,
        )
    }

    fun retryPlayback(failed: BookPlaybackState) {
        val current = state.value
        if (cast?.state?.value?.isCasting != true && current.error != null &&
            current.book?.id == failed.book?.id && current.index == failed.index) togglePlay()
    }

    fun togglePlay() {
        val s = mutableState.value
        val book = s.book ?: return
        s.retryOpen?.let { return it() }
        if (!transport.isConnected) return
        if (!s.casting && cast?.state?.value?.isCasting == true) {
            open(book, autoplay = true)
            return
        }
        if (s.casting) {
            val target = cast?.state?.value?.activeTarget ?: return
            val chapter = s.activeChapter ?: return
            if (s.playing) pause()
            else if (cast.state.value.activeState?.state == "paused") {
                cast.setPlaying(true, listOf(book.castChapter(chapter)), 0, mutablePositionMs.value)
            } else {
                if (mutablePositionMs.value >= s.durationMs) mutablePositionMs.value = 0L
                playOnSpeaker(target, true)
            }
            return
        }
        val attached = transport.currentMediaItem?.mediaMetadata?.extras?.getString("bookId") == book.id
        val stalled = transport.playbackState == Player.STATE_BUFFERING && s.error != null
        if (attached && transport.playerError == null && !stalled && (transport.isPlaying || transport.playWhenReady)) {
            transport.pause()
        } else {
            onPlayStarted()
            if ((!attached || stalled) && preparedItems.isNotEmpty()) {
                buffering.reset()
                val targetIndex = s.index.coerceIn(preparedItems.indices)
                transport.setMediaItems(preparedItems, targetIndex, mutablePositionMs.value)
                transport.setPlaybackSpeed(s.speed)
            }
            if (transport.playbackState == Player.STATE_IDLE) transport.prepare()
            transport.play()
        }
        syncFromController()
    }

    fun nextChapter() {
        val current = mutableState.value
        val next = current.chapters.nextAudioChapter(current.index)
        if (next != null) {
            selectChapter(next.index, current.playing)
        } else if (current.index < current.chapters.lastIndex) {
            val chapter = current.activeChapter ?: return
            pause()
            seekTo(chapter.resolvedDurationMs)
        }
    }

    fun seekToTranscript(owner: RequestOwner, bookId: String, hit: BookTranscriptHit): Boolean {
        val current = state.value
        if (owner.profile == null || owner.profile != repository.session.cacheScope() ||
            !transport.isConnected || !current.canSeekToTranscript(bookId, hit)) return false
        val previous = current.beforeAlignment ?: BookAudioPosition(current.index, positionMs.value)
        selectChapter(hit.chapter, current.playing, hit.positionMs, previous)
        return true
    }

    fun returnFromAlignment() {
        val current = mutableState.value
        val previous = current.beforeAlignment ?: return
        selectChapter(previous.chapter, current.playing, previous.positionMs)
    }

    fun selectChapter(
        chapterIndex: Int,
        autoplay: Boolean = true,
        positionMs: Long = 0,
        beforeAlignment: BookAudioPosition? = null,
    ) {
        if (!transport.isConnected) return
        val s = mutableState.value
        val book = s.book ?: return
        val chapter = s.chapters.getOrNull(chapterIndex) ?: return
        val position = positionMs.coerceIn(0L, chapter.resolvedDurationMs)
        if (s.casting) {
            val target = cast?.state?.value?.activeTarget ?: return
            mutablePositionMs.value = position
            mutableState.update { it.copy(index = chapterIndex, beforeAlignment = beforeAlignment, durationMs = chapter.resolvedDurationMs) }
            playOnSpeaker(target, autoplay)
            return
        }
        val activeBookId = transport.currentMediaItem?.mediaMetadata?.extras?.getString("bookId")
        val attached = activeBookId == book.id
        if (autoplay) onPlayStarted()
        if (attached) {
            transport.seekTo(chapterIndex, position)
            if (autoplay) {
                if (transport.playbackState == Player.STATE_IDLE) transport.prepare()
                transport.play()
            }
        } else if (preparedItems.isNotEmpty()) {
            transport.setMediaItems(preparedItems, chapterIndex.coerceIn(preparedItems.indices), position)
            transport.setPlaybackSpeed(s.speed)
            if (autoplay) {
                transport.prepare()
                transport.play()
            }
        }
        mutablePositionMs.value = position
        mutableState.update {
            it.copy(
                index = chapterIndex,
                beforeAlignment = beforeAlignment,
                durationMs = chapter.resolvedDurationMs,
                attached = true,
                playing = autoplay || it.playing,
                error = null,
            )
        }
    }

    fun seekTo(positionMs: Long) {
        if (!transport.isConnected) return
        val s = mutableState.value
        val book = s.book ?: return
        val duration = s.durationMs.takeIf { it > 0L } ?: s.activeChapter?.resolvedDurationMs ?: Long.MAX_VALUE
        val target = positionMs.coerceIn(0L, duration)
        if (s.casting) {
            if (s.canSeek) cast?.seek(target)
            return
        }
        mutablePositionMs.value = target
        val activeBookId = transport.currentMediaItem?.mediaMetadata?.extras?.getString("bookId")
        if (activeBookId == book.id) {
            transport.seekTo(target)
        } else if (preparedItems.isNotEmpty()) {
            transport.setMediaItems(preparedItems, s.index.coerceIn(preparedItems.indices), target)
            transport.setPlaybackSpeed(s.speed)
        }
    }

    fun seekBy(deltaMs: Long) {
        seekTo(mutablePositionMs.value + deltaMs)
    }

    fun setSpeed(rate: Float) {
        if (state.value.casting || !transport.isConnected) return
        val s = mutableState.value
        val book = s.book ?: return
        if (transport.currentMediaItem?.mediaMetadata?.extras?.getString("bookId") == book.id) {
            transport.setPlaybackSpeed(rate)
        }
        mutableState.update { it.copy(speed = rate) }
    }

    fun setSeriesAutoplay(enabled: Boolean) {
        seriesAutoplayPrefs().edit { putBoolean("series_autoplay", enabled) }
        mutableState.update { it.copy(seriesAutoplay = enabled) }
    }

    private fun maybeContinueSeries() {
        val current = mutableState.value
        val finished = current.book ?: return
        if (!current.seriesAutoplay || endedBookEpoch == loadEpoch || (!current.casting && transport.playerError != null)) return
        if (finished.seriesName.isNullOrBlank() || finished.seriesIndex == null) return
        val currentIndex = if (current.casting) current.index else transport.currentMediaItemIndex
        if (current.chapters.isEmpty() || current.chapters.nextAudioChapter(currentIndex) != null) return

        val activeEpoch = loadEpoch
        val profile = repository.session.cacheScope()
        endedBookEpoch = activeEpoch
        continueJob?.cancel()
        continueJob = scope.launch {
            try {
                val candidates = mutableListOf<BookSummary>()
                var offset = 0
                while (true) {
                    val page = repository.api().books(
                        libraryId = finished.libraryId,
                        seriesName = finished.seriesName,
                        limit = 100,
                        offset = offset,
                    ).items
                    candidates += page
                    if (page.size < 100) break
                    offset += page.size
                }
                if (loadEpoch != activeEpoch || profile != repository.session.cacheScope()) return@launch
                if (!mutableState.value.seriesAutoplay || mutableState.value.book?.id != finished.id) return@launch
                val nextBook = selectNextSeriesAudiobook(finished, candidates) ?: return@launch
                open(
                    book = nextBook,
                    autoplay = true,
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (_: Exception) {
                // Stop quietly when series lookup fails at book completion.
            }
        }
    }

    fun setSleep(minutes: Int) {
        if (!transport.isConnected) return
        val clamped = minutes.coerceIn(0, 60)
        if (state.value.casting) {
            castSleepEndMs = if (clamped > 0) SystemClock.elapsedRealtime() + clamped * 60_000L else 0L
        } else transport.setSleepMinutes(clamped)
        mutableState.update { it.copy(sleepMinutes = clamped) }
    }

    fun renameChapter(chapterIndex: Int, title: String) {
        mutableState.update { prev ->
            prev.copy(
                chapters = prev.chapters.map { ch ->
                    if (ch.index == chapterIndex) ch.copy(title = title) else ch
                },
            )
        }
    }

    fun refreshBookSummary(updated: BookSummary) {
        if (mutableState.value.book?.id == updated.id) {
            mutableState.update { it.copy(book = updated) }
        }
    }

    fun pause() {
        if (state.value.casting) {
            if (state.value.playing) cast?.pauseRemote()
            return
        }
        if (!transport.isConnected) return
        val book = mutableState.value.book ?: return
        if (transport.currentMediaItem?.mediaMetadata?.extras?.getString("bookId") == book.id && (transport.isPlaying || transport.playWhenReady)) {
            transport.pause()
        }
        mutableState.update { it.copy(playing = false, buffering = false) }
    }

    fun stopAndClose() {
        castAttachedToRemote = false
        if (state.value.casting) {
            saveCastPosition()
            cast?.selectLocal()
        }
        listeningSync = null
        castSleepEndMs = 0L
        loadEpoch++
        endedBookEpoch = -1L
        continueJob?.cancel()
        loadJob?.cancel()
        preparedItems = emptyList()
        mutablePositionMs.value = 0L
        transport.stopAndClear()
        mutableState.value = BookPlaybackState(seriesAutoplay = savedSeriesAutoplay())
        onSessionCleared()
    }

    fun release() {
        castJob?.cancel()
        profileJob?.cancel()
        conflictJob?.cancel()
        pollJob?.cancel()
        continueJob?.cancel()
        loadJob?.cancel()
        transport.removeListener(listener)
        transport.release()
    }
}
