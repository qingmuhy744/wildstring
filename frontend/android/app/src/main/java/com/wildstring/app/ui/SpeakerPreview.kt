package com.wildstring.app.ui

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
import androidx.lifecycle.compose.LifecycleResumeEffect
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
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import kotlin.math.roundToLong

// A transient focus request lets the main player resume without replacing its queue or session.
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun SpeakerPreview(repository: Repository, owner: RequestOwner, episodeId: String, start: Double) {
    val context = LocalContext.current
    var requested by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    if (requested) {
        LifecycleResumeEffect(episodeId, start) {
            val audio = context.getSystemService(AudioManager::class.java)
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener { if (it < 0) requested = false }
                .build()
            val player = if (audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                val client = repository.client.newBuilder().apply {
                    interceptors().add(0) { chain ->
                        chain.proceed(chain.request().newBuilder().tag(RequestOwner::class.java, owner).build())
                    }
                }.build()
                val stream = repository.url("api", "v1", "podcasts", "episodes", episodeId, "stream") + "?proxy=1"
                val startMs = (start * 1000).roundToLong()
                val clip = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs).setEndPositionMs(startMs + 5_000).build()
                val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
                ExoPlayer.Builder(context)
                    .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(client), extractors))
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), false)
                    .setHandleAudioBecomingNoisy(true)
                    .build().apply {
                        addListener(object : Player.Listener {
                            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
                            override fun onPlaybackStateChanged(playbackState: Int) {
                                if (playbackState == Player.STATE_ENDED) requested = false
                            }
                            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                                if (!playWhenReady) requested = false
                            }
                            override fun onPlayerError(error: PlaybackException) { failed = true; requested = false }
                        })
                        setMediaItem(MediaItem.Builder().setUri(stream).setClippingConfiguration(clip).build())
                        prepare()
                        play()
                    }
            } else {
                requested = false
                failed = true
                null
            }
            onPauseOrDispose {
                player?.release()
                audio.abandonAudioFocusRequest(focus)
                playing = false
                requested = false
            }
        }
    }
    FilledTonalButton({ failed = false; requested = !requested },
        Modifier.heightIn(min = WildStringSizes.touchTarget).testTag("workbench-preview"), shape = WildStringShapes.control) {
        Icon(if (requested) Icons.Default.Stop else Icons.Default.PlayArrow, null)
        Spacer(Modifier.width(WildStringSpacing.related))
        Text(stringResource(if (requested) R.string.workbench_stop else R.string.workbench_listen),
            Modifier.testTag(if (playing) "workbench-playing" else if (requested) "workbench-buffering" else "workbench-idle"))
    }
    if (failed) Text(stringResource(R.string.workbench_play_failed), color = MaterialTheme.colorScheme.error)
}
