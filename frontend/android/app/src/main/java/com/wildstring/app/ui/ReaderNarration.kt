package com.wildstring.app.ui

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import java.io.File
import androidx.annotation.OptIn
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.google.gson.JsonParser
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

// Deadlines are checked only on a natural completion, never on a pause, seek or timer tick.
internal data class ParagraphSleep(val minutes: Int, val started: Long) {
    fun stopAtEnd(now: Long) = now - started >= minutes * 60_000L
}

internal data class SpokenBlock(val spine: Int, val block: BookBlock)

internal fun Throwable.paragraphError(): Int = when (this) {
    is CancellationException -> throw this
    is OnDeviceUnavailable -> when (reason) {
        OnDeviceUnavailable.Reason.MissingModel -> R.string.narration_no_model
        OnDeviceUnavailable.Reason.UnsupportedAbi -> R.string.narration_abi
        OnDeviceUnavailable.Reason.Alignment -> R.string.narration_alignment
        else -> R.string.narration_no_engine
    }
    is HttpException -> {
        val code = parseAgentErrorCode(extractHttpErrorDetail(this))
        when {
            code() == 403 && code == "permission_denied" -> R.string.narration_permission_denied
            code() in setOf(401, 403, 404) -> R.string.books_read_denied
            code() == 422 && code == "ebook_block_too_large" -> R.string.narration_block_too_large
            code() == 429 -> R.string.narration_quota
            code() == 503 -> R.string.narration_no_worker
            else -> R.string.narration_failed
        }
    }
    else -> R.string.narration_failed
}

internal class BookVoiceSettings(
    private val compute: ReaderCompute,
    private val store: SharedPreferences,
    book: String,
    defaultMode: ReaderEngine,
    private val scope: CoroutineScope,
) {
    private val key = "voice:$book"
    private val pending = "voice-pending:$book"
    private val engineKey = "engine:$book"
    private val writes = Mutex()
    private var synced by mutableStateOf(runCatching {
        store.getString(key, null)?.let { ReadingPreferences.parse(JsonParser.parseString(it).asJsonObject) }
    }.getOrNull() ?: ReadingPreferences())
    private var mode by mutableStateOf(
        store.getString(engineKey, null)?.let { id -> ReaderEngine.entries.find { it.id == id } } ?: defaultMode,
    )
    val value get() = synced.copy(mode = mode)
    var syncFailed by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set

    suspend fun load() {
        try {
            if (store.getBoolean(pending, false)) {
                save(value)
            } else {
                synced = compute.preferences()
                store.edit { putString(key, synced.json().toString()) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            syncFailed = true
        } finally {
            loaded = true
        }
    }

    fun save(preferences: ReadingPreferences) {
        // Device-only changes must neither send a PUT nor supersede a pending voice update.
        val next = preferences.copy(mode = ReaderEngine.Auto)
        if (preferences.mode != mode) {
            mode = preferences.mode
            store.edit { putString(engineKey, mode.id) }
            if (next == synced) return
        }
        synced = next
        store.edit { putString(key, next.json().toString()); putBoolean(pending, true) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            writes.withLock {
                if (next != synced) return@withLock
                try {
                    compute.save(next)
                    if (next == synced) store.edit { remove(pending) }
                    syncFailed = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Keep the local choice pending so reopening cannot replace it with an older server preset.
                    syncFailed = e !is HttpException || !e.rejectsReaderVoice(next.voice)
                }
            }
        }
    }
}

internal interface NarrationPlayer {
    val playbackState: Int
    fun setMedia(audio: ParagraphAudio)
    fun setSpeed(speed: Float)
    fun prepare()
    fun play()
    fun pause()
    fun stop()
    fun release()
}

@OptIn(UnstableApi::class)
private class ExoNarrationPlayer(context: Context, listener: Player.Listener) : NarrationPlayer {
    private val player = ExoPlayer.Builder(context)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
            true,
        )
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(1_000, 5_000, 150, 500).build())
        .build().also { it.addListener(listener) }

    override val playbackState: Int get() = player.playbackState

    override fun setMedia(audio: ParagraphAudio) {
        when (audio) {
            is ParagraphAudio.Original -> {
                val factory = ProgressiveMediaSource.Factory { ByteArrayDataSource(audio.bytes) }
                player.setMediaSource(factory.createMediaSource(MediaItem.fromUri("memory://paragraph")))
            }
            is ParagraphAudio.Local -> player.setMediaItem(MediaItem.fromUri(Uri.fromFile(audio.file)))
        }
    }

    override fun setSpeed(speed: Float) {
        player.playbackParameters = PlaybackParameters(speed)
    }

    override fun prepare() = player.prepare()
    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun stop() = player.stop()
    override fun release() = player.release()
}

@OptIn(UnstableApi::class)
internal class ReaderNarration(
    private val context: Context,
    private val scope: CoroutineScope,
    private val compute: ReaderCompute,
    private val settings: BookVoiceSettings,
    var order: List<Int>,
    private val playerFactory: (Player.Listener) -> NarrationPlayer = { ExoNarrationPlayer(context, it) },
    private val onStart: () -> Unit = {},
    private val onClose: () -> Unit = {},
    private val onSpoken: (SpokenBlock) -> Unit = {},
    private val chapter: suspend (Int) -> List<BookBlock>,
) : Player.Listener {
    private companion object {
        const val LOOKAHEAD_BLOCKS = 2
    }

    private data class LocalPrefetchKey(val spine: Int, val blockIndex: Int, val voice: ReaderVoice)
    private class InFlightPrefetch(val key: LocalPrefetchKey, val deferred: Deferred<Result<File>>)

    var current by mutableStateOf<SpokenBlock?>(null)
        private set
    var following by mutableStateOf(true)
    private var sleepState by mutableStateOf<ParagraphSleep?>(null)
    var sleep: ParagraphSleep?
        get() = sleepState
        set(value) {
            sleepState = value
            if (value?.minutes == 0) cancelPrefetch()
        }
    var playing by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    val active get() = loading || playing
    var buffering by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    private var player: NarrationPlayer? = null
    private var job: Job? = null
    private var finished = false
    private val prefetchLock = Any()
    private var prefetchJob: Job? = null
    private var inFlightPrefetch: InFlightPrefetch? = null
    private var activePrefetchVoice: ReaderVoice? = null
    private val prefetchQueue = ArrayDeque<Pair<LocalPrefetchKey, BookBlock>>()
    private val completedPrefetchKeys = mutableSetOf<LocalPrefetchKey>()

    private fun cancelPrefetch() {
        val (activeJob, activeDeferred) = synchronized(prefetchLock) {
            val pair = prefetchJob to inFlightPrefetch?.deferred
            prefetchJob = null
            inFlightPrefetch = null
            activePrefetchVoice = null
            prefetchQueue.clear()
            completedPrefetchKeys.clear()
            pair
        }
        activeDeferred?.cancel()
        activeJob?.cancel()
    }

    private fun takeInFlightPrefetch(key: LocalPrefetchKey): Deferred<Result<File>>? =
        synchronized(prefetchLock) {
            val current = inFlightPrefetch
            if (current != null && current.key == key && current.deferred.isActive) current.deferred else null
        }

    private fun isAfter(candidate: LocalPrefetchKey, target: LocalPrefetchKey): Boolean {
        val candidateOrder = order.indexOf(candidate.spine)
        val targetOrder = order.indexOf(target.spine)
        val spineCmp = if (candidateOrder >= 0 && targetOrder >= 0) {
            candidateOrder.compareTo(targetOrder)
        } else {
            candidate.spine.compareTo(target.spine)
        }
        return if (spineCmp != 0) spineCmp > 0 else candidate.blockIndex > target.blockIndex
    }

    private fun canPreservePrefetch(target: LocalPrefetchKey): Boolean =
        synchronized(prefetchLock) {
            if (activePrefetchVoice != target.voice || target !in completedPrefetchKeys) return@synchronized false
            val running = inFlightPrefetch?.key ?: return@synchronized true
            isAfter(running, target)
        }

    private suspend fun upcomingBlocks(after: SpokenBlock, limit: Int): List<Pair<SpokenBlock, BookBlock>> {
        val results = mutableListOf<Pair<SpokenBlock, BookBlock>>()
        val pages = sequenceOf(after.spine) + order.asSequence().filter { it > after.spine }
        for (page in pages) {
            val blocks = chapter(page)
            for (block in blocks) {
                if (page == after.spine && block.index <= after.block.index) continue
                if (block.imageKey != null || block.text.isBlank()) continue
                results += SpokenBlock(page, block) to block
                if (results.size >= limit) return results
            }
        }
        return results
    }

    private fun scheduleLocalPrefetch(after: SpokenBlock, prefs: ReadingPreferences) {
        if (sleepState?.minutes == 0) {
            cancelPrefetch()
            return
        }
        val voice = prefs.voice
        scope.launch {
            val upcoming = try {
                upcomingBlocks(after, LOOKAHEAD_BLOCKS)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            if (upcoming.isEmpty() || sleepState?.minutes == 0 || settings.value.voice != voice) return@launch
            // Guard against stale schedule calls after the user paused or jumped elsewhere.
            val active = current
            if (active == null || active.spine != after.spine || active.block.index != after.block.index) return@launch
            val items = upcoming.map { (spoken, block) -> LocalPrefetchKey(spoken.spine, spoken.block.index, voice) to block }
            val desiredKeys = items.mapTo(mutableSetOf()) { it.first }
            val currentKey = LocalPrefetchKey(after.spine, after.block.index, voice)
            val shouldStart = synchronized(prefetchLock) {
                if (activePrefetchVoice != voice) {
                    prefetchJob?.cancel()
                    inFlightPrefetch?.deferred?.cancel()
                    prefetchJob = null
                    inFlightPrefetch = null
                    prefetchQueue.clear()
                    completedPrefetchKeys.clear()
                    activePrefetchVoice = voice
                }
                val inFlightKey = inFlightPrefetch?.key
                prefetchQueue.clear()
                for (item in items) {
                    if (item.first != inFlightKey && item.first !in completedPrefetchKeys) {
                        prefetchQueue.addLast(item)
                    }
                }
                completedPrefetchKeys.retainAll(buildSet {
                    add(currentKey)
                    addAll(desiredKeys)
                    if (inFlightKey != null) add(inFlightKey)
                })
                if (prefetchJob?.isActive != true && prefetchQueue.isNotEmpty()) {
                    true
                } else false
            }
            if (!shouldStart) return@launch
            lateinit var runner: Job
            runner = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (isActive) {
                        val next = synchronized(prefetchLock) {
                            if (prefetchJob !== runner) null
                            else prefetchQueue.removeFirstOrNull() ?: run {
                                prefetchJob = null
                                null
                            }
                        } ?: break
                        val (key, block) = next
                        val deferred = async(start = CoroutineStart.LAZY) {
                            try {
                                Result.success(compute.prefetchLocal(block, key.voice))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                        }
                        val registered = synchronized(prefetchLock) {
                            if (prefetchJob !== runner) false
                            else {
                                inFlightPrefetch = InFlightPrefetch(key, deferred)
                                true
                            }
                        }
                        if (!registered) {
                            deferred.cancel()
                            break
                        }
                        deferred.start()
                        try {
                            val result = deferred.await()
                            if (result.isSuccess) {
                                synchronized(prefetchLock) {
                                    if (prefetchJob === runner) completedPrefetchKeys.add(key)
                                }
                            }
                        } finally {
                            synchronized(prefetchLock) {
                                if (inFlightPrefetch?.deferred === deferred) inFlightPrefetch = null
                            }
                        }
                    }
                } finally {
                    synchronized(prefetchLock) {
                        if (prefetchJob === runner) prefetchJob = null
                    }
                }
            }
            val startRunner = synchronized(prefetchLock) {
                if (activePrefetchVoice == voice && prefetchJob?.isActive != true && prefetchQueue.isNotEmpty()) {
                    prefetchJob = runner
                    true
                } else false
            }
            if (startRunner) runner.start() else runner.cancel()
        }
    }

    fun skip(previous: Boolean) {
        val position = current ?: return
        val index = position.block.index
        start(position.spine, if (previous) index - 1 else index + 1, previous)
    }

    private suspend fun findParagraph(spine: Int, index: Int, previous: Boolean): SpokenBlock? {
        val rest = if (previous) order.asReversed().asSequence().filter { it < spine }
            else order.asSequence().filter { it > spine }
        for (page in sequenceOf(spine) + rest) {
            val blocks = chapter(page)
            val candidates = if (previous) blocks.asReversed() else blocks
            for (block in candidates) {
                if (page == spine && (if (previous) block.index > index else block.index < index)) continue
                if (block.imageKey == null && block.text.isNotBlank()) return SpokenBlock(page, block)
            }
        }
        // Previous at the start of the book replays the first paragraph.
        return if (previous) current else null
    }

    fun start(spine: Int, index: Int, previous: Boolean = false) {
        onStart()
        job?.cancel()
        player?.pause()
        player?.stop()
        finished = false
        error = null
        loading = true
        job = scope.launch {
            try {
                val target = findParagraph(spine, index, previous)
                if (target == null) {
                    finished = true
                    sleep = null
                    cancelPrefetch()
                    if (current == null) error = R.string.narration_empty
                    return@launch
                }
                val (page, block) = target
                current = target
                val prefs = settings.value
                val key = LocalPrefetchKey(page, block.index, prefs.voice)
                val joined = if (prefs.mode == ReaderEngine.Local) takeInFlightPrefetch(key) else null
                val audio = when {
                    joined != null -> ParagraphAudio.Local(joined.await().getOrThrow())
                    else -> {
                        if (prefs.mode != ReaderEngine.Local || !canPreservePrefetch(key)) {
                            cancelPrefetch()
                        }
                        compute.audio(page, block, prefs)
                    }
                }
                ensureActive()
                val playback = player ?: playerFactory(this@ReaderNarration).also { player = it }
                playback.setMedia(audio)
                playback.setSpeed(settings.value.speed)
                playback.prepare()
                playback.play()
                onSpoken(target)
                if (audio is ParagraphAudio.Local) {
                    scheduleLocalPrefetch(target, settings.value)
                } else {
                    cancelPrefetch()
                }
            } catch (e: Exception) {
                error = e.paragraphError()
            } finally {
                if (isActive) loading = false
            }
        }
    }

    fun pause() {
        job?.cancel()
        cancelPrefetch()
        loading = false
        player?.pause()
    }

    fun update(next: ReadingPreferences) {
        val previous = settings.value
        if (next == previous) return
        settings.save(next)
        player?.setSpeed(next.speed)
        val active = current ?: return
        if (previous.voice != next.voice || previous.mode != next.mode) {
            cancelPrefetch()
            error = null
            if (playing || loading) start(active.spine, active.block.index)
            else player?.stop()
        }
    }

    fun toggle(spine: Int, index: Int) {
        val active = current
        val playback = player
        when {
            loading || playing -> pause()
            active == null || finished -> start(spine, index)
            playback == null || playback.playbackState == Player.STATE_IDLE || error != null ->
                start(active.spine, active.block.index)
            playback.playbackState == Player.STATE_ENDED -> start(active.spine, active.block.index + 1)
            else -> {
                onStart()
                playback.play()
            }
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        playing = playWhenReady
        if (!playing && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) cancelPrefetch()
    }

    override fun onPlayerError(error: PlaybackException) {
        cancelPrefetch()
        player?.pause()
        this.error = R.string.narration_failed
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        buffering = playbackState == Player.STATE_BUFFERING
        if (playbackState != Player.STATE_ENDED) return
        player?.pause()
        if (sleep?.stopAtEnd(SystemClock.elapsedRealtime()) == true) {
            cancelPrefetch()
            sleep = null
            return
        }
        current?.let { start(it.spine, it.block.index + 1) }
    }

    fun close() {
        job?.cancel()
        cancelPrefetch()
        player?.release()
        player = null
        current = null
        playing = false
        loading = false
        error = null
        sleep = null
        following = true
        buffering = false
        onClose()
    }
}
