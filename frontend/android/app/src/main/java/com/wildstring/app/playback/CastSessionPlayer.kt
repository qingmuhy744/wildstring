@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.wildstring.app.playback

import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.cast.CastUiState
import com.wildstring.app.data.Track
import com.wildstring.app.data.podcastEpisodeId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow

internal const val LOCAL_MUSIC_CONTROLLER = "wildstring.local_music_controller"

@Singleton
class CastSessionBinding @Inject constructor() {
    internal val coordinator = MutableStateFlow<CastCoordinator?>(null)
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

    private fun castingMusic() = local.mediaItemCount > 0 &&
        podcastEpisodeId(trackId(local.currentMediaItemIndex)) == null

    override fun getState(): State {
        val state = super.getState()
        val remote = castState.activeState ?: return state
        if (!castState.isCasting || !castingMusic() || state.timeline.isEmpty || local.playerError != null) return state
        val playing = remote.state == "playing" || remote.state == "buffering"
        val commands = state.availableCommands.buildUpon()
            .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_BACK)
            .add(Player.COMMAND_SEEK_FORWARD)
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()
        return state.buildUpon()
            .setAvailableCommands(commands)
            .setPlaybackState(if (remote.state == "buffering") Player.STATE_BUFFERING else Player.STATE_READY)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setContentPositionMs(remote.positionMs.coerceAtLeast(0))
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val cast = binding.coordinator.value
        if (isSystemRequest() && castingMusic() && cast?.state?.value?.isCasting == true) {
            val tracks = (0 until local.mediaItemCount).mapNotNull { trackId(it)?.let(trackById) }
            val track = trackId(local.currentMediaItemIndex)?.let(trackById)
            cast.setPlaying(playWhenReady, tracks, track, local.currentPosition)
            return Futures.immediateVoidFuture()
        }
        return super.handleSetPlayWhenReady(playWhenReady)
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (isSystemRequest() && castingMusic() &&
            binding.coordinator.value?.seekFromMediaSession(seekCommand, positionMs) == true
        ) return Futures.immediateVoidFuture()
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }
}
