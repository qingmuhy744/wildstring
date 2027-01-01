package com.wildstring.app.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.google.gson.JsonObject
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException

internal fun MusicState.canSplit(track: Track): Boolean =
    !track.isPodcast && track.bookClip == null && track.status == "available" &&
        libraries.any { it.id == track.libraryId && it.enabled && it.role == LibraryRole.Manager && it.storageBackend == "local" }

internal val Track.isSplit: Boolean get() = splitSourceId != null || splitChildren.isNotEmpty()

internal fun Track.needsSplitReencodeHint(segments: List<SplitSegment>): Boolean =
    segments.any { it.fadeInMs > 0 || it.fadeOutMs > 0 } && when (codec.orEmpty().ifBlank { format }.lowercase()) {
        "mp3", "m4a", "mp4", "aac", "ogg", "vorbis", "opus" -> true
        else -> false
    }

internal val SplitSegment.invalidFade: Boolean
    get() = fadeInMs !in 0L..15_000L || fadeOutMs !in 0L..15_000L ||
        fadeInMs + fadeOutMs > (endMs - startMs).coerceAtLeast(0)

// A shared boundary has two owners. The two ends of a silent gap move independently.
internal data class SplitCut(val timeMs: Long, val left: Int?, val right: Int?, val range: LongRange) {
    fun move(parts: List<SplitSegment>, target: Long): List<SplitSegment> {
        val time = target.coerceIn(range)
        return parts.toMutableList().apply {
            if (left != null) this[left] = this[left].copy(endMs = time)
            if (right != null) this[right] = this[right].copy(startMs = time)
        }
    }
}

internal fun splitCuts(parts: List<SplitSegment>, duration: Long): List<SplitCut> = buildList {
    for ((index, part) in parts.withIndex()) {
        val previous = parts.getOrNull(index - 1)
        val next = parts.getOrNull(index + 1)
        if (part.startMs in 1 until duration && previous?.endMs != part.startMs) {
            val range = (previous?.endMs ?: 0L)..(part.endMs - 5_000)
            if (!range.isEmpty()) add(SplitCut(part.startMs, null, index, range))
        }
        if (part.endMs in 1 until duration) {
            val shared = next != null && next.startMs == part.endMs
            val limit = if (shared) next.endMs - 5_000 else next?.startMs ?: duration
            val range = (part.startMs + 5_000)..limit
            if (!range.isEmpty()) add(SplitCut(part.endMs, index, if (shared) index + 1 else null, range))
        }
    }
}

internal fun validSplit(segments: List<SplitSegment>, durationMs: Long): Boolean {
    if (segments.size !in 2..12) return false
    var previousEnd = 0L
    for (part in segments) {
        val title = part.title.trim()
        val version = part.version.orEmpty().trim()
        if (part.startMs < previousEnd || part.endMs > durationMs || part.endMs - part.startMs < 5_000 || part.invalidFade ||
            title.isBlank() || title.codePointCount(0, title.length) > 1_000 || version.codePointCount(0, version.length) > 80
        ) return false
        previousEnd = part.endMs
    }
    return true
}

internal fun splitError(error: Exception): String {
    if (error !is HttpException) return friendlyError(error)
    val message = when (parseAgentErrorCode(extractHttpErrorDetail(error))) {
        "remote_storage_read_only" -> R.string.split_remote
        "managed_copy_required" -> R.string.split_copy
        "managed_copy_unavailable" -> R.string.split_unavailable
        "split_track_number_occupied" -> R.string.split_occupied
        "track_already_split" -> R.string.split_already
        "split_analysis_failed" -> R.string.split_analysis_failed
        "track_not_split", "split_group_changed" -> R.string.split_changed
        "split_format_unsupported" -> R.string.split_format
        "invalid_split_fade" -> R.string.track_split_invalid_fade
        "split_encode_failed", "split_tags_failed", "split_verification_failed" -> R.string.split_failed
        "invalid_split", "invalid_split_segment", "invalid_split_number" -> R.string.track_split_invalid
        else -> if (error.code() in listOf(403, 404)) R.string.split_denied else return friendlyError(error)
    }
    return AppLanguage.string(message)
}

internal suspend fun MusicViewModel.analyzeSplit(track: Track, expectedParts: Int?): SplitAnalysis {
    val body = JsonObject().apply { expectedParts?.let { addProperty("expected_parts", it) } }
    return repository.api().analyzeSplit(track.id, requireNotNull(track.libraryId), RequestOwner(repository.session.cacheScope()), body)
}

internal suspend fun MusicViewModel.submitSplit(track: Track, numbering: String, segments: List<SplitSegment>) {
    val owner = repository.session.cacheScope()
    val result = repository.api().splitTrack(track.id, requireNotNull(track.libraryId), RequestOwner(owner),
        splitBody(numbering, segments))
    refreshSplitCatalog(owner, result.motherTrackId, result.items.map { it.id })
    notify(AppLanguage.string(R.string.split_created, result.items.size))
}

@Composable
internal fun UnsplitDialog(vm: MusicViewModel, track: Track, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.unsplit_title)) },
        text = {
            Text(error ?: stringResource(R.string.unsplit_explain, track.title),
                color = if (error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
        },
        dismissButton = {
            TextButton(onDismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            Button({
                if (busy) return@Button
                busy = true
                val owner = vm.repository.session.cacheScope()
                scope.launch {
                    try {
                        val result = vm.repository.api().unsplitTrack(track.id, requireNotNull(track.libraryId), RequestOwner(owner))
                        vm.refreshSplitCatalog(owner, result.motherTrackId, emptyList())
                        vm.notify(AppLanguage.string(R.string.unsplit_done, result.removed))
                        onDismiss()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = splitError(e)
                    } finally {
                        busy = false
                    }
                }
            }, Modifier.testTag("unsplit-confirm"), enabled = !busy) { Text(stringResource(R.string.unsplit_title)) }
        },
    )
}
