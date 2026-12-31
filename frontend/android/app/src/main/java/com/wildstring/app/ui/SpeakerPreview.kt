package com.wildstring.app.ui

import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import com.wildstring.app.R
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.data.Track
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import kotlin.math.roundToLong

@Composable
internal fun SpeakerPreview(repository: Repository, owner: RequestOwner, episodeId: String, start: Double) {
    var requested by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    if (requested) {
        val startMs = (start * 1000).roundToLong()
        val stream = repository.url("api", "v1", "podcasts", "episodes", episodeId, "stream") + "?proxy=1"
        AudioClip(repository, owner, stream, startMs, startMs + 5_000, speech = true,
            onPlaying = { playing = it }, onStop = { failed = it; requested = false; playing = false })
    }
    FilledTonalButton({ failed = false; requested = !requested; playing = false },
        Modifier.heightIn(min = WildStringSizes.touchTarget).testTag("workbench-preview"), shape = WildStringShapes.control) {
        Icon(if (requested) Icons.Default.Stop else Icons.Default.PlayArrow, null)
        Spacer(Modifier.width(WildStringSpacing.related))
        Text(stringResource(if (requested) R.string.workbench_stop else R.string.workbench_listen),
            Modifier.testTag(if (playing) "workbench-playing" else if (requested) "workbench-buffering" else "workbench-idle"))
    }
    if (failed) Text(stringResource(R.string.workbench_play_failed), color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun SplitPreview(vm: MusicViewModel, track: Track, durationMs: Long, cutMs: Long?, onStop: () -> Unit) {
    var failed by remember { mutableStateOf(false) }
    if (cutMs == null) {
        if (failed) Text(stringResource(R.string.split_preview_failed), color = MaterialTheme.colorScheme.error)
        return
    }
    val repository = vm.repository
    val owner = RequestOwner(repository.session.cacheScope())
    var playing by remember(cutMs) { mutableStateOf(false) }
    val stream = repository.url("api", "v1", "tracks", track.id, "stream")
    AudioClip(repository, owner, stream, maxOf(0, cutMs - 3_000), minOf(durationMs, cutMs + 3_000),
        speech = false, beforePlay = {
            failed = false
            if (vm.bookPlayback.state.value.playing) vm.bookPlayback.pause()
            else if (vm.cast.state.value.activeState?.state == "playing") vm.cast.pauseRemote()
            else if (vm.controller?.playWhenReady == true) vm.pausePlayback()
        },
        onPlaying = { playing = it }, onStop = { failed = it; onStop() })
    Spacer(Modifier.testTag(if (playing) "split-clip-playing" else "split-clip-buffering"))
}

// A short-lived player with no MediaSession, queue registration, cache writer or progress reporter.
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun AudioClip(
    repository: Repository, owner: RequestOwner, stream: String, startMs: Long, endMs: Long, speech: Boolean,
    beforePlay: () -> Unit = {}, onPlaying: (Boolean) -> Unit, onStop: (failed: Boolean) -> Unit,
) {
    val context = LocalContext.current
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { onStop(false) }
    DisposableEffect(owner, stream, startMs, endMs) {
        beforePlay()
        val audio = context.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(PlatformAudioAttributes.Builder()
                .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                .setContentType(if (speech) PlatformAudioAttributes.CONTENT_TYPE_SPEECH else PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setOnAudioFocusChangeListener { if (it < 0) onStop(false) }
            .build()
        val player = if (audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            val client = repository.client.newBuilder().apply {
                interceptors().add(0) { chain ->
                    chain.proceed(chain.request().newBuilder().tag(RequestOwner::class.java, owner).build())
                }
            }.build()
            val clip = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(startMs).setEndPositionMs(endMs).build()
            val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
            ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(client), extractors))
                .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(if (speech) C.AUDIO_CONTENT_TYPE_SPEECH else C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
                .setHandleAudioBecomingNoisy(true)
                .build().apply {
                    addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) = onPlaying(isPlaying)
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == Player.STATE_ENDED) onStop(false)
                        }
                        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                            if (!playWhenReady) onStop(false)
                        }
                        override fun onPlayerError(error: PlaybackException) = onStop(true)
                    })
                    setMediaItem(MediaItem.Builder().setUri(stream).setClippingConfiguration(clip).build())
                    prepare()
                    play()
                }
        } else {
            onStop(true)
            null
        }
        onDispose {
            player?.release()
            audio.abandonAudioFocusRequest(focus)
        }
    }
}
