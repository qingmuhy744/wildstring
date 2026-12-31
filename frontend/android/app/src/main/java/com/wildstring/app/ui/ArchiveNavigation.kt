package com.wildstring.app.ui

import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException

data class ArchiveAnchor(val spine: Int, val block: Int = 0, val offset: Int = 0)

internal fun MusicState.canUseWorkbench(): Boolean =
    account?.isOwner == true || libraries.any { it.role == LibraryRole.Manager } ||
        sharing.data?.spaces.orEmpty().any {
            when (it.kind) {
                "music" -> it.role == LibraryRole.Manager
                "book", "podcast" -> it.role.mayEdit
                else -> false
            }
        }

internal fun JsonObject.archiveMedia() = when (val kind = text("kind")) {
    "note" -> text("format")
    "ebook" -> if (text("format") == "pdf") "pdf" else "ebook"
    else -> kind
}

internal fun JsonObject.archivePositionMs(): Long? =
    if (text("kind") == "lyrics") number("start_ms", -1).takeIf { it >= 0 }
    else text("start_sec").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 1000).roundToLong() }

internal fun JsonObject.archiveAnchor() = if (archiveMedia() == "pdf") ArchiveAnchor(number("page").toInt())
    else ArchiveAnchor(number("spine_index").toInt(), number("block_index").toInt(), number("char_offset").toInt())

/** Resolve the current object online. A saved reply is never an access grant. */
internal fun MusicViewModel.openArchiveHit(hit: JsonObject) = viewModelScope.launch {
    val owner = repository.session.cacheScope() ?: return@launch
    val position = hit.archivePositionMs()
    val denied = AppLanguage.string(R.string.archive_access_denied)
    try {
        when (val media = hit.archiveMedia()) {
            "lyrics" -> {
                val track = repository.previewTrack(hit.text("track_id"))
                if (owner != repository.session.cacheScope()) return@launch
                play(listOf(track), positionMs = position)
            }
            "podcast" -> {
                val episode = repository.podcastEpisode(hit.text("episode_id"))
                if (owner != repository.session.cacheScope()) return@launch
                if (position != null && !cast.state.value.activeTarget.canSeekSpeech()) {
                    notify(AppLanguage.string(R.string.pod_speech_no_seek))
                    return@launch
                }
                playPodcastEpisode(episode, PodcastSummary(episode.podcastId, hit.text("podcast_title"), feedUrl = ""), position)
            }
            "audiobook", "ebook", "pdf" -> {
                val book = repository.api().book(hit.text("book_id"))
                if (owner != repository.session.cacheScope()) return@launch
                if (media == "audiobook") {
                    if (!book.hasAudiobook) return@launch notify(denied)
                    bookPlayback.open(book, targetChapterIndex = hit.number("chapter_index").toInt(),
                        targetPositionMs = position ?: 0)
                    navigation.layers.add(LibraryLayer.BookPlayer(false))
                } else {
                    if (!book.hasEbook) return@launch notify(denied)
                    if (navigation.screen == LibraryLayer.Assistant) navigation.pop()
                    shelf.bookDetails[book.id] = book
                    openBookDetail(book.id, resumeReading = true, anchor = hit.archiveAnchor())
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (owner == repository.session.cacheScope()) {
            notify(if (error is HttpException && error.code() in setOf(403, 404)) denied else friendlyError(error))
        }
    }
}
