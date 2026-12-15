package com.wildstring.app

import android.app.Notification
import android.app.NotificationManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.os.BundleCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.MusicViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test

class PlaybackNotificationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun playingNotificationFollowsPodcastBookAndSongWithoutPausing() {
        val endpoint = InstrumentationRegistry.getArguments().getString("realBackend")
        assumeNotNull(endpoint)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        val login = compose.runOnIdle {
            vm.repository.session.invalidate()
            vm.sharing.mode("off")
            vm.connect(endpoint!!, "admin", "disposable-browser-test-password", true)
        }
        compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
        val api = vm.repository.api()
        val book = runBlocking { api.books().items.first { it.title == "雨夜电台故事集" } }
        val chapter = runBlocking { api.bookAudio(book.id).chapters.first { !it.hidden } }
        val song = runBlocking { vm.repository.tracks("晴天测试曲").items.first { it.title == "晴天测试曲" } }
        val show = runBlocking { api.podcastDetail("radio-test") }
        val episode = show.episodes.first { it.id == "radio-1" }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val notifications = context.getSystemService(NotificationManager::class.java)

        fun notification(title: String, state: Int = PlaybackState.STATE_PLAYING): Int {
            var id = 0
            compose.waitUntil(8_000) {
                notifications.activeNotifications.any { entry ->
                    val token = BundleCompat.getParcelable(entry.notification.extras, Notification.EXTRA_MEDIA_SESSION,
                        MediaSession.Token::class.java) ?: return@any false
                    val controller = MediaController(context, token)
                    id = entry.id
                    controller.playbackState?.state == state &&
                        controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == title
                }
            }
            println("Media notification $id, state $state: $title")
            return id
        }

        try {
            compose.runOnIdle { vm.playPodcastEpisode(episode, show.podcast, 0L) }
            val podcastId = notification(episode.title)
            compose.runOnIdle { vm.bookPlayback.open(book, targetChapterIndex = chapter.index) }
            val bookId = notification(chapter.title)
            // Refresh the paused service after the book has started, without touching book controls.
            compose.runOnIdle { vm.play(listOf(song), autoplay = false) }
            notification(song.title, PlaybackState.STATE_PAUSED)
            assertEquals(bookId, notification(chapter.title))
            compose.runOnIdle { vm.play(listOf(song)) }
            assertEquals(podcastId, notification(song.title))
            compose.runOnIdle { vm.bookPlayback.open(book) }
            assertEquals(bookId, notification(chapter.title))
            assertNotEquals("A delayed pause must not overwrite the other service's media notification", podcastId, bookId)
        } finally {
            compose.runOnIdle {
                vm.bookPlayback.stopAndClose()
                vm.controller?.clearMediaItems()
                vm.repository.session.invalidate()
            }
        }
    }
}
