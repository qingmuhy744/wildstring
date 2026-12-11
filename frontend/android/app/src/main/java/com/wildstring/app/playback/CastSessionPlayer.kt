@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.wildstring.app.playback

import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.cast.CastUiState
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.data.Track
import com.wildstring.app.data.podcastEpisodeId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow

internal const val LOCAL_MUSIC_CONTROLLER = "wildstring.local_music_controller"

@Singleton
class CastSessionBinding @Inject constructor() {
    internal val coordinator = MutableStateFlow<CastCoordinator?>(null)
    internal var handsetPlayer: Player? = null

    internal val isHandsetPlaybackActive: Boolean
        get() = handsetPlayer?.let { it.isPlaying || (it.playWhenReady && it.playbackState == Player.STATE_BUFFERING) } == true
}

/** Projects remote playback to system controllers while the service keeps its local queue. */
internal class CastSessionPlayer(
    private val local: Player,
    private val binding: CastSessionBinding,
    private val isSystemRequest: () -> Boolean,
    private val trackById: (String) -> Track?,
) : ForwardingSimpleBasePlayer(local) {
    private var castState = CastUiState()

    fun updateCastState(state: CastUiState) {
        castState = state
        invalidateState()
    }

    private fun trackId(index: Int) = local.getMediaItemAt(index).mediaMetadata.extras?.getString("track_id")

    private fun castingMusic() = local.mediaItemCount == 0 ||
        podcastEpisodeId(trackId(local.currentMediaItemIndex)) == null

    fun remoteCommands(): Player.Commands? {
        val target = castState.activeTarget ?: return null
        if (!castingMusic()) return null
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
        val remote = castState.activeState
        if (remote == null || state.timeline.isEmpty || local.playerError != null) return projected.build()
        val playing = remote.state == "playing" || remote.state == "buffering"
        val playbackState = when (remote.state) {
            "buffering" -> Player.STATE_BUFFERING
            "playing", "paused" -> Player.STATE_READY
            "stopped", "error" -> Player.STATE_IDLE
            else -> Player.STATE_IDLE
        }
        val queue = castState.activeQueue?.takeIf { it.index >= 0 }
        val entryId = queue?.entryIds?.getOrNull(queue.index)
        val index = if (entryId != null) {
            (0 until local.mediaItemCount).firstOrNull { local.getMediaItemAt(it).mediaId == entryId }
        } else {
            val remoteId = queue?.tracks?.getOrNull(queue.index)?.id ?: remote.trackId
            val occurrence = queue?.tracks?.take(queue.index)?.count { it.id == remoteId } ?: 0
            (0 until local.mediaItemCount).filter { trackId(it) == remoteId }.getOrNull(occurrence)
        }
        if (index != null) projected.setCurrentMediaItemIndex(index)
        if (remote.state == "error") {
            projected.setPlayerError(PlaybackException(remote.error, null, PlaybackException.ERROR_CODE_REMOTE_ERROR))
        }
        return projected
            .setPlaybackState(playbackState)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setContentPositionMs(remote.positionMs.coerceAtLeast(0))
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val cast = binding.coordinator.value
        if (isSystemRequest() && castingMusic() && cast?.state?.value?.isCasting == true) {
            val tracks = (0 until local.mediaItemCount).map { trackId(it)?.let(trackById) }
            cast.setPlaying(
                playWhenReady, tracks, local.currentMediaItemIndex, local.currentPosition,
                (0 until local.mediaItemCount).map { local.getMediaItemAt(it).mediaId },
            )
            return Futures.immediateVoidFuture()
        }
        return super.handleSetPlayWhenReady(playWhenReady)
    }

    override fun handleStop(): ListenableFuture<*> {
        if (isSystemRequest() && castingMusic() && binding.coordinator.value?.stopFromMediaSession() == true) {
            return Futures.immediateVoidFuture()
        }
        return super.handleStop()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val cast = binding.coordinator.value
        if (isSystemRequest() && castingMusic() && cast?.state?.value?.isCasting == true) {
            if (seekCommand == Player.COMMAND_SEEK_TO_MEDIA_ITEM) {
                val queue = (0 until local.mediaItemCount).map { trackId(it)?.let(trackById) }
                cast.selectQueueItem(queue, mediaItemIndex, positionMs, (0 until local.mediaItemCount).map { local.getMediaItemAt(it).mediaId })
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
