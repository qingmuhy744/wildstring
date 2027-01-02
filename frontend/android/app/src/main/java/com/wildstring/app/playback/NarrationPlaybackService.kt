@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.wildstring.app.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.*
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.wildstring.app.AppLanguage
import com.wildstring.app.MainActivity
import com.wildstring.app.WildStringApplication
import com.wildstring.app.ui.NarrationHost
import kotlinx.coroutines.*

internal const val NARRATION_NOTIFICATION_ID = 1003
private const val NOTIFICATION_INTERVAL_MS = 300L

internal val narrationCommands = Player.Commands.Builder().addAll(
    Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA,
    Player.COMMAND_GET_TIMELINE, Player.COMMAND_PLAY_PAUSE, Player.COMMAND_RELEASE,
    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_NEXT,
    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
).build()

/** The item is the book. Short-lived paragraph files have no seekable book timeline. */
internal class ParagraphPlayer(private val host: NarrationHost) : SimpleBasePlayer(Looper.getMainLooper()) {
    override fun getState(): State {
        val book = host.session ?: return State.Builder().build()
        val voice = book.settings.value
        val reader = book.narration
        val chapter = reader.current?.let { book.manifest?.chapters?.getOrNull(it.spine)?.title }
        val subtitle = listOfNotNull(chapter, AppLanguage.string(voice.voice.label), "${voice.speed}×").joinToString(" · ")
        val metadata = MediaMetadata.Builder().setTitle(book.title).setArtist(subtitle)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK).build()
        val media = MediaItem.Builder().setMediaId(book.id).setMediaMetadata(metadata).build()
        val item = MediaItemData.Builder(book.id).setMediaItem(media).setMediaMetadata(metadata).build()
        return State.Builder().setAvailableCommands(narrationCommands).setPlaylist(listOf(item))
            .setPlayWhenReady(reader.active, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (reader.loading || reader.buffering) Player.STATE_BUFFERING else Player.STATE_READY)
            .build()
    }

    suspend fun observe() {
        snapshotFlow { getState() }.collect { invalidateState() }
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val reader = host.session?.narration
        if (reader != null && reader.active != playWhenReady) {
            if (playWhenReady) reader.current?.let { reader.toggle(it.spine, it.block.index) }
            else reader.pause()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        host.session?.narration?.skip(seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS ||
            seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        return Futures.immediateVoidFuture()
    }
}

class NarrationPlaybackService : MediaSessionService() {
    private val host get() = (application as WildStringApplication).narration
    private val main = Handler(Looper.getMainLooper())
    private val refresh = Runnable { triggerNotificationUpdate() }
    private var nextUpdate = 0L
    private lateinit var player: ParagraphPlayer
    private lateinit var session: MediaSession
    private lateinit var observe: Job

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).setNotificationId(NARRATION_NOTIFICATION_ID).build(),
        )
        val activity = PendingIntent.getActivity(this, 0, MainActivity.resumeIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        player = ParagraphPlayer(host)
        session = MediaSession.Builder(this, player).setId("narration").setSessionActivity(activity).build()
        addSession(session)
        observe = host.scope.launch { player.observe() }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onUpdateNotificationAsync(
        session: MediaSession,
        startInForegroundRequired: Boolean,
    ): ListenableFuture<Void?> {
        main.removeCallbacks(refresh)
        val now = SystemClock.uptimeMillis()
        if (now < nextUpdate) {
            main.postAtTime(refresh, nextUpdate)
            return Futures.immediateVoidFuture()
        }
        nextUpdate = now + NOTIFICATION_INTERVAL_MS
        return super.onUpdateNotificationAsync(session, startInForegroundRequired)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (host.active) return
        host.session?.narration?.close()
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(refresh)
        observe.cancel()
        session.release()
        player.release()
        super.onDestroy()
    }
}
