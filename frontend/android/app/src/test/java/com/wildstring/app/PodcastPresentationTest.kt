package com.wildstring.app

import com.google.gson.Gson
import com.wildstring.app.data.*
import com.wildstring.app.ui.artworkId
import com.wildstring.app.ui.artworkKind
import com.wildstring.app.ui.designsystem.ArtworkKind
import com.wildstring.app.ui.localizePodcastTaskError
import com.wildstring.app.ui.retryPodcastEpisodes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PodcastPresentationTest {
    private fun episode(position: Int = 85, completed: Boolean = false) = PodcastEpisode(
        id = "episode-1", podcastId = "show-1", guid = "episode-1", title = "本期节目",
        audioUrl = "https://audio.example.com/episode.mp3", durationSeconds = 7200,
        positionSeconds = position, completed = completed,
    )

    @Test fun downloadTaskErrorsExplainKnownCodesAndHideRawServerDetails() {
        val fallback = AppLanguage.string(R.string.pod_dl_default_error)
        assertTrue(fallback.isNotBlank())
        for (raw in listOf(null, "podcast_download_failed", "unknown_code", "下载遇到异常: https://example.invalid/private")) {
            assertEquals(fallback, localizePodcastTaskError(raw))
        }
        for ((code, id) in mapOf(
            "podcast_download_too_large" to R.string.pod_dl_err_size_exceeded,
            "invalid_podcast_audio_url" to R.string.pod_dl_err_invalid_audio,
            "podcast_audio_upstream_failed" to R.string.pod_dl_err_upstream,
            "remote_storage_auth_required" to R.string.pod_dl_err_drive_access,
        )) assertEquals(AppLanguage.string(id), localizePodcastTaskError(code))
    }

    @Test fun personalDownloadRetryContinuesAfterIndividualFailuresButStopsOnCancellation() = runBlocking {
        val ids = listOf("first", "second", "third")
        val tasks = ids.map { PodcastDownloadTaskItem(episodeId = it) }
        val attempted = mutableListOf<String>()
        val errors = retryPodcastEpisodes(tasks) { id ->
            attempted += id
            if (id != "second") throw java.io.IOException()
        }
        assertEquals(ids, attempted)
        assertEquals(setOf("first", "third"), errors.keys)
        assertTrue(errors.values.all { it.isNotBlank() })
        attempted.clear()
        val cancelled = runCatching {
            retryPodcastEpisodes(tasks) { attempted += it; throw kotlinx.coroutines.CancellationException() }
        }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(listOf("first"), attempted)
    }

    @Test fun restoredTrackKeepsItsPodcastIdentityAndArtwork() {
        val show = PodcastSummary("show-1", "声东击西", author = "ETW Studio", feedUrl = "https://example.com/rss", coverUrl = "https://example.com/cover.jpg")
        val gson = Gson()
        val restored = gson.fromJson(gson.toJson(episode().toTrack(show)), Track::class.java)
        assertTrue(restored.isPodcast)
        assertEquals("episode-1", restored.podcastEpisodeId)
        assertEquals(ArtworkKind.Podcast, restored.artworkKind)
        assertEquals(show.id, restored.artworkId)
        assertEquals("episode-1", restored.copy(podcast = null).artworkId)
        assertEquals("show-1", restored.podcast?.podcastId)
        assertEquals("https://example.com/cover.jpg", restored.podcast?.coverUrl)
        assertEquals(85_000L, restored.podcast?.resumePositionMs)
        assertEquals(0L, episode(completed = true).toTrack(show).podcast?.resumePositionMs)
        assertTrue(restored.hasCover)
        // Queues saved by an older app can still identify the episode and rehydrate it.
        assertEquals("episode-1", gson.fromJson("""{"id":"podcast_ep_episode-1","title":"old"}""", Track::class.java).podcastEpisodeId)
        assertNull(podcastEpisodeId("music-id"))
    }

    @Test fun timeLinksSupportLongEpisodesAndRejectInvalidOrOutOfRangeTimes() {
        val article = "开场 [03:52]；转折 01:03:36；结尾 107:02。错误 01:70:03、3:65；片尾 02:00:00"
        val times = podcastTimestamps(article, 7200_000)
        assertEquals(listOf(232_000L, 3816_000L, 6422_000L), times.map { it.positionMs })
        assertEquals(listOf("03:52", "01:03:36", "107:02"), times.map { article.substring(it.start, it.end) })
        assertEquals(0L, podcastTimestamps("00:00", 60_000).single().positionMs)
    }

    @Test fun resumeUsesSavedPositionAndCompletedEpisodesRestart() {
        assertEquals(85_000L, podcastResumePosition(episode()))
        assertEquals(0L, podcastResumePosition(episode(completed = true)))
        assertEquals(0L, podcastResumePosition(episode(position = -1)))
        assertEquals(7200_000L, podcastResumePosition(episode(position = 9999)))
    }

    @Test fun podcastPlaybackRemainsOriginalWhenMusicQualityChanges() {
        val url = "https://music.example.com/api/v1/podcasts/episodes/episode-1/stream?proxy=1&cache=1&network=wifi"
        assertEquals(url, PlaybackRequest.url(url, 320, 85_000))
        assertFalse(PlaybackRequest.isAac(PlaybackRequest.url(url, 192)))
        assertTrue(PlaybackRequest.isAac(PlaybackRequest.url("https://music.example.com/api/v1/tracks/music-1/stream", 192)))
    }

    @Test fun invalidPodcastLinksAreRejected() {
        listOf("javascript:alert(1)", "file:///data/private", "https://user:password@example.com/image").forEach { assertNull(podcastArtworkUrl(it)) }
    }

    @Test fun publicationSortUsesTheDateInsteadOfTheWeekdayString() {
        val old = podcastPublishedMillis("Wed, 31 Jan 2018 00:00:00 GMT")
        val new = podcastPublishedMillis("Thu, 22 Oct 2026 00:00:00 GMT")
        assertTrue(new > old)
        assertEquals(new, podcastPublishedMillis("2026-10-22T00:00:00Z"))
        assertEquals(0L, podcastPublishedMillis("not a date"))
    }
}
