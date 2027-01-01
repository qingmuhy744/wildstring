package com.wildstring.app.ui

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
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
                } catch (_: Exception) {
                    syncFailed = true
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
internal class ReaderNarration(
    private val context: Context,
    private val scope: CoroutineScope,
    private val compute: ReaderCompute,
    private val settings: BookVoiceSettings,
    private val order: List<Int>,
    private val chapter: suspend (Int) -> List<BookBlock>,
) : Player.Listener {
    var current by mutableStateOf<SpokenBlock?>(null)
        private set
    var following by mutableStateOf(true)
    var sleep by mutableStateOf<ParagraphSleep?>(null)
    var playing by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    private var player: ExoPlayer? = null
    private var job: Job? = null
    private var finished = false

    fun start(spine: Int, index: Int) {
        job?.cancel()
        player?.pause()
        player?.stop()
        finished = false
        error = null
        loading = true
        job = scope.launch {
            try {
                for (page in sequenceOf(spine) + order.asSequence().filter { it > spine }) {
                    val block = chapter(page).firstOrNull {
                        (page != spine || it.index >= index) && it.imageKey == null && it.text.isNotBlank()
                    } ?: continue
                    current = SpokenBlock(page, block)
                    val audio = compute.audio(page, block, settings.value)
                    ensureActive()
                    val playback = player ?: ExoPlayer.Builder(context)
                        .setAudioAttributes(
                            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                            true,
                        ).setHandleAudioBecomingNoisy(true).build().also {
                            it.addListener(this@ReaderNarration)
                            player = it
                        }
                    when (audio) {
                        is ParagraphAudio.Original -> {
                            val factory = ProgressiveMediaSource.Factory { ByteArrayDataSource(audio.bytes) }
                            playback.setMediaSource(factory.createMediaSource(MediaItem.fromUri("memory://paragraph")))
                        }
                        is ParagraphAudio.Local -> playback.setMediaItem(MediaItem.fromUri(Uri.fromFile(audio.file)))
                    }
                    playback.playbackParameters = PlaybackParameters(settings.value.speed)
                    playback.prepare()
                    playback.play()
                    return@launch
                }
                finished = true
                sleep = null
                if (current == null) error = R.string.narration_empty
            } catch (e: Exception) {
                error = e.paragraphError()
            } finally {
                if (isActive) loading = false
            }
        }
    }

    fun pause() {
        job?.cancel()
        loading = false
        player?.pause()
    }

    fun update(next: ReadingPreferences) {
        val previous = settings.value
        if (next == previous) return
        settings.save(next)
        player?.playbackParameters = PlaybackParameters(next.speed)
        val active = current ?: return
        if (previous.voice != next.voice || previous.mode != next.mode) {
            error = null
            if (playing || loading) start(active.spine, active.block.index)
            else player?.stop()
        }
    }

    fun toggle(spine: Int, index: Int) {
        val active = current
        val playback = player
        when {
            loading -> {
                job?.cancel()
                loading = false
            }
            playing -> playback?.pause()
            active == null || finished -> start(spine, index)
            playback == null || playback.playbackState == Player.STATE_IDLE || error != null ->
                start(active.spine, active.block.index)
            playback.playbackState == Player.STATE_ENDED -> start(active.spine, active.block.index + 1)
            else -> playback.play()
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        playing = playWhenReady
    }

    override fun onPlayerError(error: PlaybackException) {
        player?.pause()
        this.error = R.string.narration_failed
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState != Player.STATE_ENDED) return
        player?.pause()
        if (sleep?.stopAtEnd(SystemClock.elapsedRealtime()) == true) {
            sleep = null
            return
        }
        current?.let { start(it.spine, it.block.index + 1) }
    }

    fun close() {
        job?.cancel()
        player?.release()
        player = null
        current = null
        playing = false
        loading = false
        error = null
        sleep = null
        following = true
    }
}
