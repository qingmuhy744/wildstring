@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.wildstring.app.playback

import android.os.Bundle
import androidx.core.net.toUri
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ForwardingTimeline
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.PlaybackRequest
import com.wildstring.app.data.podcastEpisodeId

/** Exposes a whole-song timeline to both the app and lock-screen controllers. */
internal class AbsolutePlayer(private val engine: ExoPlayer, private val resolver: PlaybackResolver) : ForwardingSimpleBasePlayer(engine) {
    private var refreshing = false
    private data class MusicMode(val repeat: Int, val shuffle: Boolean)
    private var searchMode: MusicMode? = null
    internal var suppressUserSeek = false
    internal var onProgrammaticRestore: ((String) -> Unit)? = null
    var onPlayWhenReadyRequested: ((Boolean) -> Boolean)? = null

    internal fun seekProgrammatically(index: Int, positionMs: Long, restoreEntryId: String? = null) {
        suppressUserSeek = true
        try {
            if (restoreEntryId != null) onProgrammaticRestore?.invoke(restoreEntryId)
            seekTo(index, positionMs)
            if (restoreEntryId != null) onProgrammaticRestore?.invoke(restoreEntryId)
        } finally {
            suppressUserSeek = false
        }
    }
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (onPlayWhenReadyRequested?.invoke(playWhenReady) == true) return Futures.immediateVoidFuture()
        return super.handleSetPlayWhenReady(playWhenReady)
    }
    // An explicit mode change during the insertion takes precedence over the saved choice.
    private fun restoreSearchMode() {
        val mode = searchMode ?: return
        searchMode = null
        engine.repeatMode = mode.repeat
        engine.shuffleModeEnabled = mode.shuffle
    }
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        restoreSearchMode()
        return super.handleSetRepeatMode(repeatMode)
    }
    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        restoreSearchMode()
        return super.handleSetShuffleModeEnabled(shuffleModeEnabled)
    }
    init {
        engine.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // Bypass shuffle and single-repeat for this entry only, including natural completion.
                if (mediaItem?.mediaMetadata?.extras?.getBoolean("search_insert") != true) restoreSearchMode()
                else if (engine.shuffleModeEnabled || engine.repeatMode == Player.REPEAT_MODE_ONE) {
                    searchMode = MusicMode(engine.repeatMode, engine.shuffleModeEnabled)
                    engine.shuffleModeEnabled = false
                    if (engine.repeatMode == Player.REPEAT_MODE_ONE) engine.repeatMode = Player.REPEAT_MODE_OFF
                }
                if (reason in listOf(Player.MEDIA_ITEM_TRANSITION_REASON_AUTO, Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) &&
                    mediaItem != null && offset(mediaItem) > 0) rebase(engine.currentMediaItemIndex, 0)
            }
        })
    }
    private fun uri(item: MediaItem) = item.localConfiguration?.uri?.toString().orEmpty()
    private fun requested(item: MediaItem) = uri(item).takeIf { it.isNotEmpty() }?.let(PlaybackRequest::isAac) == true
    private fun offset(item: MediaItem): Long {
        if (!requested(item)) return 0
        val wanted = PlaybackRequest.offset(uri(item))
        val plan = resolver.plan(uri(item)) ?: return wanted
        if (plan.mode == "original" && wanted > 0 && engine.currentPosition < wanted) return wanted
        return plan.startMs
    }
    private fun duration(item: MediaItem): Long = resolver.plan(uri(item))?.durationMs?.takeIf { it > 0 }
        ?: item.mediaMetadata.durationMs?.takeIf { it > 0 }
        ?: item.mediaMetadata.extras?.getLong("duration_ms") ?: 0L
    private fun transcode(item: MediaItem) = requested(item) && resolver.plan(uri(item))?.mode != "original"

    fun refreshResolution() {
        val item = engine.currentMediaItem ?: return
        val plan = resolver.plan(uri(item))
        val wanted = if (requested(item)) PlaybackRequest.offset(uri(item)) else 0
        if (!refreshing && plan?.mode == "original" && wanted > 0 && engine.currentPosition < wanted) {
            refreshing = true
            val wasSuppressed = suppressUserSeek
            suppressUserSeek = true
            try {
                engine.seekTo(wanted)
            } finally {
                suppressUserSeek = wasSuppressed
                refreshing = false
            }
        }
        invalidateState()
    }
    override fun getState(): State {
        val state = super.getState()
        if (state.timeline.isEmpty) return state
        val item = engine.currentMediaItem ?: return state
        val offset = offset(item)
        val total = duration(item)
        val plan = resolver.plan(uri(item))
        val label = if (plan?.mode == "transcode") "AAC · ${plan.output.bitrateKbps} kbps"
            else AppLanguage.string(R.string.abs_player_quality_original) + (plan?.output?.codec ?: item.mediaMetadata.extras?.getString("format"))?.takeIf { it.isNotBlank() }?.let { " · ${it.uppercase()}" }.orEmpty()
        // A chunked AAC response has no container duration until encoding finishes.
        // SystemUI reads standard metadata; our private duration_ms extra is invisible there.
        val metadata = state.currentMetadata.buildUpon().setDurationMs(total.takeIf { it > 0 }
            ?: state.currentMetadata.durationMs).setDescription(label)
            .setExtras(Bundle(state.currentMetadata.extras ?: Bundle()).apply { putString("playback_label", label) }).build()
        val builder = state.buildUpon()
        searchMode?.let { builder.setRepeatMode(it.repeat).setShuffleModeEnabled(it.shuffle) }
        if (!transcode(item)) return builder.setPlaylist(state.timeline, state.currentTracks, metadata).build()
        val timeline = object : ForwardingTimeline(state.timeline) {
            override fun getWindow(index: Int, window: Timeline.Window, defaultPositionProjectionUs: Long): Timeline.Window {
                super.getWindow(index, window, defaultPositionProjectionUs)
                if (transcode(window.mediaItem)) {
                    duration(window.mediaItem).takeIf { it > 0 }?.let { window.durationUs = it * 1000 }
                    window.isSeekable = true; window.isDynamic = false
                    // These are finite songs even while the encoder streams without Content-Length.
                    // isDynamic=false alone does not clear Timeline.Window.isLive.
                    window.liveConfiguration = null
                }
                return window
            }
            override fun getPeriod(index: Int, period: Timeline.Period, setIds: Boolean): Timeline.Period {
                super.getPeriod(index, period, setIds)
                val window = state.timeline.getWindow(period.windowIndex, Timeline.Window())
                if (transcode(window.mediaItem)) duration(window.mediaItem).takeIf { it > 0 }?.let { period.durationUs = it * 1000 }
                return period
            }
        }
        builder.setPlaylist(timeline, state.currentTracks, metadata)
            .setContentPositionMs(PositionSupplier { (offset + state.contentPositionMsSupplier.get()).let { if (total > 0) it.coerceAtMost(total) else it } })
            .setContentBufferedPositionMs(PositionSupplier { (offset + state.contentBufferedPositionMsSupplier.get()).let { if (total > 0) it.coerceAtMost(total) else it } })
        if (transcode(item)) builder.setAvailableCommands(state.availableCommands.buildUpon()
            .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM).add(Player.COMMAND_SEEK_BACK).add(Player.COMMAND_SEEK_FORWARD).build())
        if (state.hasPositionDiscontinuity) builder.setPositionDiscontinuity(state.positionDiscontinuityReason, state.discontinuityPositionMs + offset)
        return builder.build()
    }
    private fun rebase(index: Int, position: Long) {
        if (index !in 0 until engine.mediaItemCount) return
        val item = engine.getMediaItemAt(index)
        val current = uri(item)
        val bitrate = current.toUri().getQueryParameter("bitrate_kbps")?.toIntOrNull() ?: return
        val target = duration(item).takeIf { it > 0 }?.let { position.coerceIn(0, it - 1) } ?: position.coerceAtLeast(0)
        val next = item.buildUpon().setUri(PlaybackRequest.url(current, bitrate, target)).build()
        engine.replaceMediaItem(index, next)
        val wasSuppressed = suppressUserSeek
        suppressUserSeek = true
        try {
            engine.seekTo(index, 0)
        } finally {
            suppressUserSeek = wasSuppressed
        }
        if (engine.playbackState == Player.STATE_IDLE || engine.playbackState == Player.STATE_ENDED) engine.prepare()
    }
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (searchMode?.shuffle == true) {
            val target = when (seekCommand) {
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> engine.previousMediaItemIndex
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> engine.nextMediaItemIndex
                else -> C.INDEX_UNSET
            }
            if (target != C.INDEX_UNSET) return handleSeek(target, C.TIME_UNSET, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        }
        // System controllers send SEEK_TO_PREVIOUS, which otherwise restarts a song past three seconds.
        if (seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS &&
            podcastEpisodeId(engine.currentMediaItem?.mediaMetadata?.extras?.getString("track_id")) == null) {
            val previous = previousMediaItemIndex
            if (previous == C.INDEX_UNSET) return Futures.immediateVoidFuture()
            return handleSeek(previous, C.TIME_UNSET, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }
        if (mediaItemIndex in 0 until engine.mediaItemCount && transcode(engine.getMediaItemAt(mediaItemIndex))) {
            rebase(mediaItemIndex, if (positionMs == C.TIME_UNSET) 0 else positionMs)
            return Futures.immediateVoidFuture()
        }
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        val index = startIndex.takeIf { it in mediaItems.indices } ?: 0
        val position = startPositionMs.takeIf { it > 0 } ?: 0
        val items = mediaItems.toMutableList()
        if (index in items.indices && requested(items[index]) && position > 0) {
            val item = items[index]
            val bitrate = uri(item).toUri().getQueryParameter("bitrate_kbps")!!.toInt()
            items[index] = item.buildUpon().setUri(PlaybackRequest.url(uri(item), bitrate, position)).build()
            return super.handleSetMediaItems(items, index, 0)
        }
        return super.handleSetMediaItems(mediaItems, startIndex, startPositionMs)
    }
    fun quality(bitrate: Int) {
        if (engine.mediaItemCount == 0) return
        val index = engine.currentMediaItemIndex
        val position = currentPosition.coerceAtLeast(0)
        val autoplay = engine.playWhenReady
        val items = (0 until engine.mediaItemCount).map { i ->
            val item = engine.getMediaItemAt(i)
            val original = item.mediaMetadata.extras?.getString("original_stream") ?: uri(item)
            item.buildUpon().setUri(PlaybackRequest.url(original, bitrate, if (i == index) position else 0)).build()
        }
        engine.setMediaItems(items, index, if (requested(items[index])) 0 else position)
        engine.prepare(); engine.playWhenReady = autoplay
    }
}
