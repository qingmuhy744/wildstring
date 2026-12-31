@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.wildstring.app.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.cast.CastUiState
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.data.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow

internal const val LOCAL_MUSIC_CONTROLLER = "wildstring.local_music_controller"

@Singleton
class CastSessionBinding @Inject constructor() {
    internal val coordinator = MutableStateFlow<CastCoordinator?>(null)
    internal var handsetPlayer: Player? = null
    internal var queueFill: kotlinx.coroutines.Job? = null

    internal val isHandsetPlaybackActive: Boolean
        get() = handsetPlayer?.let { it.isPlaying || (it.playWhenReady && it.playbackState == Player.STATE_BUFFERING) } == true
}

/** Projects remote playback to system controllers while the service keeps its local queue. */
internal class CastSessionPlayer(
    private val local: Player,
    private val binding: CastSessionBinding,
    private val isSystemRequest: () -> Boolean,
    private val bookArtwork: (String) -> String? = { null },
    private val trackById: (String) -> Track?,
) : ForwardingSimpleBasePlayer(local) {
    private var castState = CastUiState()

    fun updateCastState(state: CastUiState) {
        castState = state
        invalidateState()
    }

    private fun trackId(index: Int) = local.getMediaItemAt(index).mediaMetadata.extras?.getString("track_id")

    fun remoteCommands(): Player.Commands? {
        val target = castState.activeTarget ?: return null
        val commands = Player.Commands.Builder()
            .addAllReadOnlyCommands()
            .addIf(Player.COMMAND_PLAY_PAUSE, target !is ActiveCastTarget.Bridge || target.device.capabilities.canPause)
            .addAll(Player.COMMAND_STOP, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        if (!castState.queueCleared) commands.addAll(*QUEUE_STEP_COMMANDS)
        if (target !is ActiveCastTarget.Bridge || target.device.capabilities.canSeek) {
            commands.addAll(
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
            )
        }
        return commands.build()
    }

    public override fun getState(): State {
        val state = super.getState()
        val remoteCommands = remoteCommands() ?: return state
        val commands = state.availableCommands.buildUpon().addAll(remoteCommands)
        if (castState.queueCleared) commands.removeAll(*QUEUE_STEP_COMMANDS)
        val projected = state.buildUpon().setAvailableCommands(commands.build())
            .setPlaybackParameters(androidx.media3.common.PlaybackParameters.DEFAULT)
        val remote = castState.activeState
        if (remote == null ||
            (state.timeline.isEmpty && remote.trackId == null && remote.state != "error")) return projected.build()
        val playing = remote.state == "playing" || remote.state == "buffering"
        val playbackState = when (remote.state) {
            "buffering" -> Player.STATE_BUFFERING
            "playing", "paused" -> Player.STATE_READY
            "stopped", "error" -> Player.STATE_IDLE
            else -> Player.STATE_IDLE
        }
        val index = localIndexForRemote()
        val remoteId = remote.trackId
        if (index != null) {
            projected.setCurrentMediaItemIndex(index)
        } else if (remoteId != null && remote.state != "stopped") {
            val chapter = remoteId.startsWith("book_ch_")
            val track = if (chapter) castState.bookTrack?.takeIf { it.id == remoteId }
                else castState.remoteTrack?.takeIf { it.id == remoteId } ?: trackById(remoteId)
            val metadata = MediaMetadata.Builder()
                .setTitle(track?.title ?: if (chapter) AppLanguage.string(R.string.books_audiobook) else remoteId)
                .setArtist(track?.artist)
                .setAlbumTitle(track?.album)
                .setArtworkUri(track?.takeIf { it.hasCover }?.bookClip?.bookId?.let(bookArtwork)?.let(Uri::parse))
                .setDurationMs((remote.durationMs ?: track?.durationMs)?.takeIf { it > 0 })
                .setExtras(Bundle().apply { putString("track_id", remoteId) })
                .build()
            val item = MediaItem.Builder().setMediaId(remoteId).setMediaMetadata(metadata).build()
            projected.setPlaylist(listOf(
                MediaItemData.Builder(item.mediaId)
                    .setMediaItem(item)
                    .setMediaMetadata(metadata)
                    .setDurationUs(Util.msToUs(metadata.durationMs ?: C.TIME_UNSET))
                    .build(),
            )).setCurrentMediaItemIndex(0)
        }
        return projected
            .setPlaybackState(playbackState)
            .setIsLoading(remote.state == "buffering")
            .setPlayerError(if (remote.state == "error") {
                PlaybackException(remote.error, null, PlaybackException.ERROR_CODE_REMOTE_ERROR)
            } else null)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setContentPositionMs(remote.positionMs.coerceAtLeast(0))
            .build()
    }

    private fun localIndexForRemote(): Int? {
        val remoteId = castState.activeState?.trackId ?: return null
        val queue = castState.activeQueue?.takeIf { it.tracks.getOrNull(it.index)?.id == remoteId }
        val entryId = queue?.entryIds?.getOrNull(queue.index)
        if (entryId != null) {
            return (0 until local.mediaItemCount).firstOrNull {
                local.getMediaItemAt(it).mediaId == entryId && trackId(it) == remoteId
            }
        }
        val occurrence = queue?.tracks?.take(queue.index)?.count { it.id == remoteId } ?: 0
        return (0 until local.mediaItemCount).filter { trackId(it) == remoteId }.getOrNull(occurrence)
    }

    private fun captureSelection(index: Int): () -> Boolean {
        if (index !in 0 until local.mediaItemCount) return { true }
        val entryId = local.getMediaItemAt(index).mediaId
        val selectedTrack = trackId(index)
        return {
            (0 until local.mediaItemCount).any {
                local.getMediaItemAt(it).mediaId == entryId && trackId(it) == selectedTrack
            }
        }
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val cast = binding.coordinator.value
        if (isSystemRequest() && cast?.state?.value?.isCasting == true) {
            val tracks = (0 until local.mediaItemCount).map { trackId(it)?.let(trackById) }
            cast.setPlaying(
                playWhenReady, tracks, local.currentMediaItemIndex, local.currentPosition,
                (0 until local.mediaItemCount).map { local.getMediaItemAt(it).mediaId },
                onStarting = { captureSelection(local.currentMediaItemIndex) },
            )
            return Futures.immediateVoidFuture()
        }
        return super.handleSetPlayWhenReady(playWhenReady)
    }

    override fun handleStop(): ListenableFuture<*> {
        if (isSystemRequest() && binding.coordinator.value?.stopFromMediaSession() == true) {
            return Futures.immediateVoidFuture()
        }
        return super.handleStop()
    }

    public override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val cast = binding.coordinator.value
        if (isSystemRequest() && cast?.state?.value?.isCasting == true) {
            if (seekCommand == Player.COMMAND_SEEK_TO_MEDIA_ITEM) {
                if (castState.activeState?.trackId != null && localIndexForRemote() == null) {
                    cast.seekFromMediaSession(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, positionMs)
                } else if (mediaItemIndex in 0 until local.mediaItemCount) {
                    val queue = (0 until local.mediaItemCount).map { trackId(it)?.let(trackById) }
                    cast.selectQueueItem(
                        queue, mediaItemIndex, positionMs, (0 until local.mediaItemCount).map { local.getMediaItemAt(it).mediaId },
                        entryStillPresent = captureSelection(mediaItemIndex),
                    )
                }
            } else {
                cast.seekFromMediaSession(seekCommand, positionMs)
            }
            return Futures.immediateVoidFuture()
        }
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }
}

private val QUEUE_STEP_COMMANDS = intArrayOf(
    Player.COMMAND_SEEK_TO_NEXT,
    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
    Player.COMMAND_SEEK_TO_PREVIOUS,
    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
)
