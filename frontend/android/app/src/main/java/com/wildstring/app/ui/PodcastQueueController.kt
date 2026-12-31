package com.wildstring.app.ui

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.playback.mediaItem
import com.wildstring.app.playback.mediaItems
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class PodcastQueueWork(
    private val scope: CoroutineScope,
    private val owner: () -> String?,
) {
    private class Ticket(val ownerId: String?, val generation: Job) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Ticket>
    }

    private var generation = SupervisorJob(scope.coroutineContext[Job])

    fun launch(block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch(generation + Ticket(owner(), generation)) {
            check()
            block()
        }

    suspend fun check() {
        val context = currentCoroutineContext()
        context.ensureActive()
        val ticket = context[Ticket]
        if (ticket?.ownerId == null || ticket.ownerId != owner() || ticket.generation !== generation) {
            throw CancellationException("Podcast account changed")
        }
    }

    fun reset() {
        generation.cancel()
        generation = SupervisorJob(scope.coroutineContext[Job])
    }
}

data class PodcastQueueRow(
    val episodeId: String,
    val podcastId: String,
    val title: String,
    val showTitle: String,
    val addedAt: String = "",
    val unavailable: Boolean = false,
    val origin: String = "manual",
    val durationSeconds: Int = 0,
)

/** Where the user started playback. Prev/next and the episode after this one stay inside it. */
internal enum class PodcastPlaybackContext { SHOW, QUEUE }

data class PodcastAutoPreviewItem(
    val episodeId: String,
    val podcastId: String,
    val title: String,
    val showTitle: String,
    val durationSeconds: Int = 0,
    val episode: PodcastEpisode,
    val summary: PodcastSummary,
)

data class PodcastQueueConflictState(
    val localItems: List<PodcastQueueItem>,
    val serverVersion: Int,
    val serverItems: List<PodcastQueueItem>,
)

data class PodcastCloudState(
    val queueLoading: Boolean = false,
    val preferencesLoading: Boolean = false,
    val queueError: String? = null,
    val preferencesError: String? = null,
    val syncError: String? = null,
    val notice: String? = null,
    val queueFull: Boolean = false,
    val queue: List<PodcastQueueItem> = emptyList(),
    val queueRows: List<PodcastQueueRow> = emptyList(),
    val autoPreview: List<PodcastAutoPreviewItem> = emptyList(),
    val preferences: PodcastQueuePreferences? = null,
    val conflict: PodcastQueueConflictState? = null,
)

/**
 * Cloud queue and preferences. Show playback never rewrites the queue.
 * Manual queue edits do not start audio and do not replace the loaded episode.
 * Auto-continue is a local preview and is never uploaded.
 */
class PodcastQueueController(
    private val repository: Repository,
    private val settings: AppSettings,
    private val context: Context,
    private val scope: CoroutineScope,
    private val deviceId: () -> String,
    private val player: () -> Player?,
    private val prepareAdvance: () -> Unit,
    private val startPlayback: (tracks: List<Track>, index: Int, positionMs: Long?, autoplay: Boolean, items: List<MediaItem>) -> Unit,
    private val requireOwner: (String?) -> Unit,
    private val positions: () -> Map<String, EpisodeProgress>,
    private val beforeAutomatic: (episodeId: String) -> Unit = {},
    private val activeEpisodeId: () -> String? = { null },
    private val startPlaybackWithContext: (
        tracks: List<Track>,
        index: Int,
        positionMs: Long?,
        autoplay: Boolean,
        items: List<MediaItem>,
        followsQueue: Boolean,
        onCommitted: () -> Unit,
    ) -> Unit = { tracks, index, positionMs, autoplay, items, _, onCommitted ->
        onCommitted()
        startPlayback(tracks, index, positionMs, autoplay, items)
    },
    private val onQueueMutated: () -> Unit = {},
) {
    private val mutex = Mutex()
    private val work = PodcastQueueWork(scope, repository.session::cacheScope)
    private var playRequest: Job? = null
    private val mutable = MutableStateFlow(PodcastCloudState())
    val state: StateFlow<PodcastCloudState> = mutable.asStateFlow()
    private var snapshot = PodcastQueueSnapshot()
    private var loaded = false
    private var diverged = false
    private var preferences = PodcastQueuePreferences()
    private var preferencesLoaded = false
    private var preferenceWrite = 0
    private var retry: (suspend () -> Unit)? = null
    private var lastFinishedEpisode: String? = null
    private var lastFinishedAt = 0L
    private var playbackContext: PodcastPlaybackContext? = null
    private var pendingQueueStartToken = 0L
    private var pendingQueueEpisodeId: String? = null
    private var queueMutationVersion = 0L

    fun isEpisodeQueued(episodeId: String): Boolean = mutable.value.queue.any { it.episodeId == episodeId }

    private fun notifyQueueMutated() {
        if (followsQueue() || pendingQueueEpisodeId != null) onQueueMutated()
    }

    private fun removeQueuedMediaItems(episodeId: String) {
        val c = player() ?: return
        for (i in (c.mediaItemCount - 1) downTo 0) {
            if (i == c.currentMediaItemIndex) continue
            if (podcastEpisodeId(c.getMediaItemAt(i).mediaMetadata.extras?.getString("track_id")) == episodeId) {
                c.removeMediaItem(i)
            }
        }
    }

    /** Reorders/removes/inserts known queue items on the live player synchronously before cast checks. */
    private fun syncQueuedMediaItemsImmediately(items: List<PodcastQueueItem>) {
        val c = player() ?: return
        val current = playingEpisodeId() ?: return
        val currentIndex = c.currentMediaItemIndex
        if (currentIndex !in 0 until c.mediaItemCount) return
        val currentItem = c.getMediaItemAt(currentIndex)
        val currentLoadedId = podcastEpisodeId(currentItem.mediaMetadata.extras?.getString("track_id"))
        if (currentLoadedId != current) return

        val index = items.indexOfFirst { it.episodeId == current }
        val beforeIds = if (index >= 0) items.subList(0, index).map { it.episodeId } else emptyList()
        val afterIds = if (index >= 0) items.subList(index + 1, items.size).map { it.episodeId } else items.map { it.episodeId }

        val remainingCounts = HashMap<String, Int>()
        for (id in beforeIds) remainingCounts[id] = (remainingCounts[id] ?: 0) + 1
        for (id in afterIds) remainingCounts[id] = (remainingCounts[id] ?: 0) + 1
        val removeIndices = mutableListOf<Int>()
        for (i in 0 until c.mediaItemCount) {
            if (i == currentIndex) continue
            val epId = podcastEpisodeId(c.getMediaItemAt(i).mediaMetadata.extras?.getString("track_id"))
            val left = if (epId != null) remainingCounts[epId] ?: 0 else 0
            if (left > 0) {
                remainingCounts[epId!!] = left - 1
            } else {
                removeIndices += i
            }
        }
        for (i in removeIndices.asReversed()) {
            c.removeMediaItem(i)
        }

        var network: String? = null
        fun buildKnownMediaItem(episodeId: String): MediaItem? {
            val endpoint = repository.session.endpoint ?: return null
            val track = repository.knownTracks["podcast_ep_$episodeId"] ?: return null
            val resolvedNetwork = network ?: repository.podcastNetwork().also { network = it }
            val item = track.mediaItem(
                repository,
                entryId = java.util.UUID.randomUUID().toString(),
                podcastNetwork = resolvedNetwork,
                endpoint = endpoint,
            )
            val extras = android.os.Bundle(item.mediaMetadata.extras).apply { putBoolean("podcast_queue_context", true) }
            return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
        }

        var beforePos = 0
        for (epId in beforeIds) {
            val curIdx = c.currentMediaItemIndex
            val existing = (beforePos until c.mediaItemCount).firstOrNull { i ->
                i != curIdx && podcastEpisodeId(c.getMediaItemAt(i).mediaMetadata.extras?.getString("track_id")) == epId
            }
            if (existing != null) {
                if (existing != beforePos) c.moveMediaItem(existing, beforePos)
                beforePos++
            } else {
                buildKnownMediaItem(epId)?.let { built ->
                    c.addMediaItem(beforePos, built)
                    beforePos++
                }
            }
        }

        var placedAfter = 0
        for (epId in afterIds) {
            val curIdx = c.currentMediaItemIndex
            val afterSearchStart = curIdx + 1 + placedAfter
            val existing = (beforePos until curIdx).firstOrNull { i ->
                podcastEpisodeId(c.getMediaItemAt(i).mediaMetadata.extras?.getString("track_id")) == epId
            } ?: (afterSearchStart until c.mediaItemCount).firstOrNull { i ->
                podcastEpisodeId(c.getMediaItemAt(i).mediaMetadata.extras?.getString("track_id")) == epId
            }
            if (existing != null) {
                val target = if (existing < curIdx) curIdx + placedAfter else afterSearchStart
                if (existing != target) c.moveMediaItem(existing, target)
                placedAfter++
            } else {
                buildKnownMediaItem(epId)?.let { built ->
                    c.addMediaItem(afterSearchStart, built)
                    placedAfter++
                }
            }
        }
        prepareAdvance()
    }

    private fun syncLiveQueueOnServerDiff(expected: List<PodcastQueueItem>, actual: List<PodcastQueueItem>) {
        if (actual.map { it.episodeId } == expected.map { it.episodeId }) return
        if (followsQueue()) syncQueuedMediaItemsImmediately(actual)
        notifyQueueMutated()
    }

    fun refresh() = work.launch { refreshNow() }

    fun refreshPreferences() = work.launch {
        val stamp = preferenceWrite
        try {
            val saved = repository.podcastQueuePreferences()
            work.check()
            mutex.withLock { if (stamp == preferenceWrite) applyPreferences(saved) }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            mutable.update { it.copy(preferencesError = podcastListFailure(friendlyError(error))) }
        }
    }

    fun playEpisode(episode: PodcastEpisode, podcast: PodcastSummary, positionMs: Long?) =
        requestPlayback { playShowNow(episode, podcast, positionMs) }

    fun playSpeech(hit: PodcastSpeech, canSeek: () -> Boolean) = requestPlayback {
        val episode = repository.podcastEpisode(hit.episodeId)
        if (!canSeek()) {
            mutable.update { it.copy(notice = context.getString(R.string.pod_speech_no_seek)) }
            return@requestPlayback
        }
        playShowNow(episode, PodcastSummary(episode.podcastId, hit.podcastTitle, feedUrl = ""), hit.startMs)
    }

    fun playHomeEpisode(item: HomeEpisode) = requestPlayback {
        // The home feed carries a summary. Use the full episode and normal bookmark policy.
        val detail = repository.podcastDetail(item.podcastId)
        val episode = detail.episodes.find { it.id == item.id }
        if (episode == null) mutable.update { it.copy(notice = context.getString(R.string.home_episode_missing)) }
        else playShowNow(episode, detail.podcast, null)
    }

    fun playFromQueue(startEpisodeId: String?) = requestPlayback { playQueueNow(startEpisodeId) }

    /** A later selection supersedes any pending show/queue preparation. */
    private fun requestPlayback(block: suspend () -> Unit): Job {
        playRequest?.cancel()
        return work.launch {
            try { block() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(notice = friendlyError(error)) }
            }
        }.also { playRequest = it }
    }

    fun followsQueue(): Boolean = playbackContext?.let { it == PodcastPlaybackContext.QUEUE }
        ?: (player()?.currentMediaItem?.mediaMetadata?.extras?.getBoolean("podcast_queue_context") == true)

    internal val preparingPlayback get() = playRequest?.isActive == true

    internal suspend fun handoffTracks(id: String, fromQueue: Boolean): List<Track> {
        val episode = repository.podcastEpisode(id)
        val detail = repository.podcastDetail(episode.podcastId)
        if (!fromQueue) return showTracks(episode, detail.podcast, detail)
        val items = repository.podcastQueue().items
        if (items.none { it.episodeId == id }) return emptyList()
        return resolveTracks(items, episode to detail.podcast)
    }

    internal fun handoffLoaded(fromQueue: Boolean) {
        playbackContext = if (fromQueue) PodcastPlaybackContext.QUEUE else PodcastPlaybackContext.SHOW
        prepareAdvance()
        if (fromQueue) refresh()
    }

    fun enqueue(episode: PodcastEpisode, next: Boolean) = work.launch {
        try { enqueueNow(episode.id, next) }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { mutable.update { it.copy(queueError = podcastListFailure(friendlyError(error))) } }
    }

    /** Dragging rewrites the list and marks every moved row manual, including a former rule row. */
    fun reorderPending(rows: List<PodcastQueueRow>) = work.launch {
        val items = rows.map { PodcastQueueItem(episodeId = it.episodeId, origin = "manual", addedAt = it.addedAt) }
        mutable.update { it.copy(queue = items, queueRows = rows.map { row -> row.copy(origin = "manual") }) }
        val (synced, version) = mutex.withLock {
            queueMutationVersion++
            val version = queueMutationVersion
            snapshot = snapshot.copy(items = items)
            if (followsQueue()) syncQueuedMediaItemsImmediately(items)
            notifyQueueMutated()
            pushOrKeep(items)
            syncLiveQueueOnServerDiff(items, snapshot.items)
            snapshot.items to version
        }
        if (followsQueue()) syncQueuePlayer(synced, expectedMutationVersion = version)
    }

    fun removeQueued(episodeId: String) = work.launch {
        if (episodeId == playingEpisodeId()) return@launch
        val (items, version) = mutex.withLock {
            queueMutationVersion++
            val version = queueMutationVersion
            val next = podcastQueueRemoveEpisode(snapshot.items, episodeId)
            snapshot = snapshot.copy(items = next)
            mutable.update { it.copy(queue = next, queueRows = it.queueRows.filter { row -> row.episodeId != episodeId }) }
            if (followsQueue()) removeQueuedMediaItems(episodeId)
            notifyQueueMutated()
            if (pendingQueueEpisodeId == episodeId) pendingQueueEpisodeId = null
            pushOrKeep(next)
            syncLiveQueueOnServerDiff(next, snapshot.items)
            snapshot.items to version
        }
        if (followsQueue()) syncQueuePlayer(items, expectedMutationVersion = version)
    }

    fun restoreQueued(row: PodcastQueueRow, index: Int) = work.launch {
        val editedOutcome = mutex.withLock {
            if (snapshot.items.any { it.episodeId == row.episodeId }) null
            else {
                val placed = podcastQueuePlace(snapshot.items, row.episodeId, index)
                if (placed.atLimit) {
                    mutable.update { it.copy(notice = context.getString(R.string.podcast_queue_limit)) }
                    null
                } else {
                    queueMutationVersion++
                    val version = queueMutationVersion
                    val edited = placed.items.map { item ->
                        if (item.episodeId == row.episodeId) item.copy(origin = if (row.origin == "rule") "rule" else "manual", addedAt = row.addedAt) else item
                    }
                    snapshot = snapshot.copy(items = edited)
                    mutable.update { state ->
                        val rows = state.queueRows.toMutableList()
                        if (rows.none { it.episodeId == row.episodeId }) rows.add(index.coerceIn(0, rows.size), row)
                        state.copy(queue = edited, queueRows = rows)
                    }
                    if (followsQueue()) syncQueuedMediaItemsImmediately(edited)
                    notifyQueueMutated()
                    pushOrKeep(edited)
                    syncLiveQueueOnServerDiff(edited, snapshot.items)
                    snapshot.items to version
                }
            }
        }
        if (editedOutcome != null && followsQueue()) {
            syncQueuePlayer(editedOutcome.first, expectedMutationVersion = editedOutcome.second)
        }
    }

    fun updateShow(podcastId: String, action: String, autoLimit: Int = 3) = work.launch {
        val normalized = normalizeDeliveryAction(action)
        if (normalized !in SHOW_ACTIONS || autoLimit !in 0..100) return@launch
        preferenceWrite += 1
        retry = { updateShowNow(podcastId, normalized, autoLimit) }
        updateShowNow(podcastId, normalized, autoLimit)
    }

    fun updateAutoContinue(enabled: Boolean) = work.launch {
        settings.podcastContinuePreference(settings.podcastContinuePreference().copy(autoContinue = enabled))
        preferenceWrite += 1
        mutex.withLock {
            val next = if (preferencesLoaded) podcastPreferencesUpdatingAutoContinue(preferences, enabled) else preferences.copy(autoContinue = enabled)
            applyPreferences(next)
        }
        retry = { updateAutoContinueNow(enabled) }
        updateAutoContinueNow(enabled)
    }

    fun retry() = work.launch {
        val action = retry
        if (action != null) action()
        else if (mutable.value.conflict != null) refreshNow()
    }

    fun resolveConflict(choice: PodcastQueueConflictChoice) = work.launch {
        val conflict = mutable.value.conflict ?: return@launch
        val decision = resolvePodcastQueueConflict(conflict.localItems, conflict.serverVersion, conflict.serverItems, choice)
        if (!decision.upload) {
            val version = mutex.withLock {
                queueMutationVersion++
                snapshot = PodcastQueueSnapshot(version = decision.version, deviceId = deviceId(), items = decision.items)
                loaded = true
                diverged = choice == PodcastQueueConflictChoice.KEEP_LOCAL
                mutable.update { it.copy(queue = decision.items, conflict = if (diverged) conflict else null, syncError = null) }
                if (choice == PodcastQueueConflictChoice.USE_SERVER) {
                    if (followsQueue()) syncQueuedMediaItemsImmediately(decision.items)
                    notifyQueueMutated()
                }
                queueMutationVersion
            }
            if (choice == PodcastQueueConflictChoice.USE_SERVER && followsQueue()) {
                syncQueuePlayer(decision.items, expectedMutationVersion = version)
            }
            publishQueueRows(decision.items)
            return@launch
        }
        val (uploaded, synced, version) = mutex.withLock {
            queueMutationVersion++
            val version = queueMutationVersion
            snapshot = snapshot.copy(version = decision.version, items = decision.items)
            loaded = true
            diverged = false
            if (followsQueue()) syncQueuedMediaItemsImmediately(decision.items)
            notifyQueueMutated()
            val ok = pushOrKeep(decision.items)
            syncLiveQueueOnServerDiff(decision.items, snapshot.items)
            Triple(ok, snapshot.items, version)
        }
        if (uploaded && followsQueue()) {
            syncQueuePlayer(synced, expectedMutationVersion = version)
        }
    }

    fun onEpisodeFinished(episodeId: String, advanceLocally: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastFinishedEpisode == episodeId && now - lastFinishedAt < 1500) return
        lastFinishedEpisode = episodeId
        lastFinishedAt = now
        work.launch {
            try { finishNow(episodeId, advanceLocally) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* Playback already moved on; the queue banner keeps the sync error. */ }
        }
    }

    fun preferenceFor(podcastId: String?): PodcastContinuePreference = podcastContinuePreferenceFor(
        if (preferencesLoaded) preferences else mutable.value.preferences,
        podcastId,
        settings.podcastContinuePreference(),
    )

    fun clearNotice() { mutable.update { it.copy(notice = null) } }

    fun reset() {
        work.reset()
        playRequest?.cancel(); playRequest = null
        snapshot = PodcastQueueSnapshot()
        loaded = false
        diverged = false
        preferences = PodcastQueuePreferences()
        preferencesLoaded = false
        playbackContext = null
        retry = null
        preferenceWrite = 0
        lastFinishedEpisode = null
        lastFinishedAt = 0L
        pendingQueueStartToken++
        pendingQueueEpisodeId = null
        queueMutationVersion++
        mutable.value = PodcastCloudState()
    }

    private suspend fun refreshNow() {
        mutable.update {
            it.copy(
                queueLoading = it.queueRows.isEmpty() && !diverged,
                preferencesLoading = it.preferences == null,
                queueError = if (diverged) it.queueError else null,
            )
        }
        val queueResult = runCatching { repository.podcastQueue() }
        work.check()
        val prefResult = runCatching { repository.podcastQueuePreferences() }
        work.check()
        var queueItems: List<PodcastQueueItem>? = null
        mutex.withLock {
            queueResult.onSuccess { remote ->
                // A successful edit may have overtaken this GET while preferences loaded.
                if (remote.version < snapshot.version) return@onSuccess
                mutable.update { it.copy(queueFull = remote.notice == "queue_full") }
                if (!diverged) {
                    snapshot = remote
                    queueItems = remote.items
                    loaded = true
                    mutable.update { it.copy(queue = remote.items, queueError = null, queueFull = remote.notice == "queue_full") }
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (error !is retrofit2.HttpException || error.code() !in listOf(404, 405)) {
                    mutable.update { it.copy(queueError = podcastListFailure(friendlyError(error))) }
                }
            }
            prefResult.onSuccess { applyPreferences(it) }.onFailure { error ->
                if (error is CancellationException) throw error
                if (error !is retrofit2.HttpException || error.code() !in listOf(404, 405)) {
                    mutable.update { it.copy(preferencesError = podcastListFailure(friendlyError(error))) }
                }
            }
            mutable.update { it.copy(queueLoading = false, preferencesLoading = false) }
        }
        queueItems?.let { publishQueueRows(it) }
    }

    private suspend fun play(
        tracks: List<Track>,
        index: Int,
        positionMs: Long?,
        autoplay: Boolean,
        targetContext: PodcastPlaybackContext,
    ) {
        work.check()
        val owner = repository.session.cacheScope()
        val targetEpisodeId = tracks.getOrNull(index)?.podcastEpisodeId
        val startMutationVersion = queueMutationVersion
        val token = ++pendingQueueStartToken
        pendingQueueEpisodeId = if (targetContext == PodcastPlaybackContext.QUEUE) targetEpisodeId else null
        val items = withContext(Dispatchers.Default) { tracks.mediaItems(repository) }
        requireOwner(owner)
        if (targetContext == PodcastPlaybackContext.QUEUE && targetEpisodeId != null && !isEpisodeQueued(targetEpisodeId)) {
            if (pendingQueueStartToken == token) pendingQueueEpisodeId = null
            return
        }
        startPlaybackWithContext(tracks, index, positionMs, autoplay, items, targetContext == PodcastPlaybackContext.QUEUE) {
            if (repository.session.cacheScope() == owner) {
                if (targetContext == PodcastPlaybackContext.QUEUE && pendingQueueStartToken == token) {
                    pendingQueueEpisodeId = null
                }
                playbackContext = targetContext
                prepareAdvance()
                if (targetContext == PodcastPlaybackContext.QUEUE && queueMutationVersion != startMutationVersion) {
                    work.launch { syncQueuePlayer(mutex.withLock { snapshot.items }) }
                }
            }
        }
    }

    /** Show, episode, search, and favorites. Does not rewrite the cloud queue. */
    private suspend fun playShowNow(episode: PodcastEpisode, podcast: PodcastSummary, positionMs: Long?) {
        val owner = repository.session.cacheScope()
        if (player() == null) {
            mutable.update { it.copy(notice = context.getString(R.string.podcast_player_preparing)) }
            return
        }
        val detail = repository.cachedPodcastDetail(podcast.id) ?: runCatching { repository.podcastDetail(podcast.id) }.getOrNull()
        val tracks = showTracks(episode, detail?.podcast ?: podcast, detail)
        currentCoroutineContext().ensureActive()
        requireOwner(owner)
        val index = tracks.indexOfFirst { podcastEpisodeId(it.id) == episode.id }.coerceAtLeast(0)
        play(tracks, index, positionMs, true, PodcastPlaybackContext.SHOW)
    }

    private suspend fun showTracks(episode: PodcastEpisode, podcast: PodcastSummary, detail: PodcastDetail?): List<Track> {
        val lineup = if (detail == null) listOf(episode) else podcastShowLineup(episode, detail, preferenceFor(podcast.id), positions())
        return withContext(Dispatchers.IO) {
            lineup.map { repository.rememberPodcastEpisode(it, podcast) }
        }
    }

    /** Pending list and play-all. Starts at [startEpisodeId] when that episode is queued. */
    private suspend fun playQueueNow(startEpisodeId: String?) {
        val owner = repository.session.cacheScope()
        if (player() == null) {
            mutable.update { it.copy(notice = context.getString(R.string.podcast_player_preparing)) }
            return
        }
        val items = mutex.withLock {
            if (!loaded && !diverged) {
                runCatching { repository.podcastQueue() }.onSuccess { remote ->
                    snapshot = remote
                    loaded = true
                    mutable.update { it.copy(queue = remote.items, queueError = null, queueFull = remote.notice == "queue_full") }
                }
            }
            snapshot.items
        }
        if (items.isEmpty()) return
        val start = startEpisodeId?.let { id -> items.indexOfFirst { it.episodeId == id }.takeIf { it >= 0 } } ?: 0
        val anchorItem = items[start]
        val anchorEpisode = repository.cachedPodcastEpisode(anchorItem.episodeId) ?: runCatching { repository.podcastEpisode(anchorItem.episodeId) }.getOrNull()
        val anchorSummary = anchorEpisode?.let { episode ->
            repository.cachedPodcastDetail(episode.podcastId)?.podcast
                ?: runCatching { repository.podcastDetail(episode.podcastId).podcast }.getOrNull()
                ?: PodcastSummary(episode.podcastId, episode.title, feedUrl = "")
        }
        val anchor = if (anchorEpisode != null && anchorSummary != null) anchorEpisode to anchorSummary else null
        val tracks = resolveTracks(items, anchor)
        if (tracks.isEmpty()) return
        val liveItems = mutex.withLock { snapshot.items }
        val liveIds = liveItems.mapTo(HashSet()) { it.episodeId }
        val liveTracks = tracks.filter { it.podcastEpisodeId in liveIds }
        val index = liveTracks.indexOfFirst { podcastEpisodeId(it.id) == anchorItem.episodeId }
        if (index < 0) return
        currentCoroutineContext().ensureActive()
        requireOwner(owner)
        play(liveTracks, index, null, true, PodcastPlaybackContext.QUEUE)
    }

    private suspend fun enqueueNow(episodeId: String, next: Boolean) {
        val playing = playingEpisodeId()
        if (next && playing != null && playing == episodeId) return
        val after = playing?.takeIf { next }
        var syncItems: List<PodcastQueueItem>? = null
        var syncVersion = 0L
        val outcome = mutex.withLock {
            val prepared = placeEnqueue(episodeId, next, after, playing)
            when {
                prepared.atLimit -> "limit"
                !prepared.changed -> "unchanged"
                !prepared.remoteRead -> {
                    failSync(prepared.failure, snapshot.items)
                    retry = { enqueueNow(episodeId, next) }
                    "failed"
                }
                else -> {
                    queueMutationVersion++
                    syncVersion = queueMutationVersion
                    if (followsQueue()) syncQueuedMediaItemsImmediately(prepared.items)
                    notifyQueueMutated()
                    val saved = pushOrKeep(prepared.items)
                    syncLiveQueueOnServerDiff(prepared.items, snapshot.items)
                    syncItems = snapshot.items
                    if (saved) "saved"
                    else {
                        retry = { enqueueNow(episodeId, next) }
                        "failed"
                    }
                }
            }
        }
        val items = syncItems
        if (items != null && followsQueue()) {
            syncQueuePlayer(items, expectedMutationVersion = syncVersion)
        }
        when (outcome) {
            "limit" -> mutable.update { it.copy(notice = context.getString(R.string.podcast_queue_limit)) }
            "saved" -> {
                mutable.update { it.copy(notice = context.getString(R.string.podcast_added_queue), queueError = null, syncError = null) }
            }
        }
    }

    private suspend fun finishNow(episodeId: String, advanceLocally: Boolean) {
        work.check()
        val owner = repository.session.cacheScope()
        val wasQueued = mutex.withLock { snapshot.items.any { it.episodeId == episodeId } }
        if (!advanceLocally && followsQueue()) removePlayedMediaItem(episodeId)
        if (wasQueued) {
            mutex.withLock {
                val next = podcastQueueRemoveEpisode(snapshot.items, episodeId)
                pushOrKeep(next)
            }
        }
        if (!advanceLocally || followsQueue()) return
        if (!preferencesLoaded) {
            runCatching { repository.podcastQueuePreferences() }.onSuccess {
                work.check()
                mutex.withLock { applyPreferences(it) }
            }
        }
        val episode = repository.cachedPodcastEpisode(episodeId) ?: runCatching { repository.podcastEpisode(episodeId) }.getOrNull() ?: return
        val detail = repository.cachedPodcastDetail(episode.podcastId) ?: runCatching { repository.podcastDetail(episode.podcastId) }.getOrNull() ?: return
        work.check()
        requireOwner(owner)
        val next = nextEpisode(episode, detail, positions(), preferenceFor(episode.podcastId)) ?: return
        beforeAutomatic(next.id)
        playShowNow(next, detail.podcast, null)
    }

    private suspend fun updateShowNow(podcastId: String, action: String, autoLimit: Int) {
        try {
            val saved = mutex.withLock {
                work.check()
                val current = repository.podcastQueuePreferences()
                val existing = current.shows.orEmpty()[podcastId]
                val base = existing ?: PodcastShowQueuePreference(
                    action = current.defaultAction,
                    autoLimit = current.autoLimit,
                    autoContinue = current.autoContinue,
                )
                val next = podcastPreferencesUpdatingShow(current, podcastId, base.copy(action = action, autoLimit = autoLimit))
                work.check()
                repository.savePodcastQueuePreferences(next)
            }
            work.check()
            mutex.withLock { applyPreferences(saved) }
            mutable.update { it.copy(preferencesError = null, notice = context.getString(R.string.podcast_show_pref_saved)) }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            mutable.update { it.copy(preferencesError = context.getString(R.string.podcast_preferences_failed) + "\n" + friendlyError(error)) }
        }
    }

    private suspend fun updateAutoContinueNow(enabled: Boolean) {
        try {
            val saved = mutex.withLock {
                work.check()
                val current = repository.podcastQueuePreferences()
                work.check()
                repository.savePodcastQueuePreferences(podcastPreferencesUpdatingAutoContinue(current, enabled))
            }
            work.check()
            mutex.withLock { applyPreferences(saved) }
            settings.podcastContinuePreference(settings.podcastContinuePreference().copy(autoContinue = saved.autoContinue))
            mutable.update { it.copy(preferencesError = null) }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            mutable.update { it.copy(preferencesError = podcastListFailure(friendlyError(error))) }
        }
    }

    private data class Placed(
        val items: List<PodcastQueueItem>,
        val remoteRead: Boolean,
        val atLimit: Boolean,
        val failure: Throwable?,
        val changed: Boolean,
    )

    private suspend fun placeEnqueue(episodeId: String, next: Boolean, after: String?, currentEpisodeId: String?): Placed {
        work.check()
        if (diverged) {
            val placement = podcastQueueEnqueue(snapshot.items, episodeId, next, after, currentEpisodeId)
            val changed = placement.items != snapshot.items
            if (changed) {
                snapshot = snapshot.copy(items = placement.items)
                mutable.update { it.copy(queue = placement.items) }
            }
            return Placed(placement.items, remoteRead = true, atLimit = placement.atLimit, failure = null, changed = changed)
        }
        return try {
            val remote = repository.podcastQueue()
            work.check()
            snapshot = remote
            loaded = true
            mutable.update { it.copy(queue = remote.items, queueFull = remote.notice == "queue_full") }
            val placement = podcastQueueEnqueue(remote.items, episodeId, next, after, currentEpisodeId)
            val changed = placement.items != remote.items
            if (changed) {
                snapshot = snapshot.copy(items = placement.items)
                mutable.update { it.copy(queue = placement.items) }
            }
            Placed(placement.items, remoteRead = true, atLimit = placement.atLimit, failure = null, changed = changed)
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            Placed(snapshot.items, remoteRead = false, atLimit = false, failure = error, changed = false)
        }
    }

    /** Caller already holds [mutex]. A 409 keeps [items] and opens the conflict choice. */
    private suspend fun pushOrKeep(items: List<PodcastQueueItem>): Boolean {
        work.check()
        if (!loaded) {
            val remote = try { repository.podcastQueue() } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                failSync(error, items)
                return false
            }
            work.check()
            snapshot = remote
            loaded = true
        }
        if (diverged) {
            mutable.update { state ->
                val conflict = state.conflict ?: PodcastQueueConflictState(items, snapshot.version, snapshot.items)
                state.copy(queue = items, conflict = conflict.copy(localItems = items))
            }
            snapshot = snapshot.copy(items = items)
            return false
        }
        return try {
            val saved = repository.replacePodcastQueue(snapshot.version, deviceId(), items)
            work.check()
            snapshot = saved.copy(deviceId = saved.deviceId.ifBlank { deviceId() })
            loaded = true
            diverged = false
            mutable.update { it.copy(queue = snapshot.items, syncError = null, conflict = null, queueError = null, queueFull = saved.notice == "queue_full") }
            publishQueueRows(snapshot.items)
            true
        } catch (error: PodcastQueueConflictException) {
            work.check()
            diverged = true
            snapshot = snapshot.copy(items = items)
            mutable.update {
                it.copy(queue = items, syncError = null, conflict = PodcastQueueConflictState(items, error.current.version, error.current.items))
            }
            false
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            failSync(error, items)
            false
        }
    }

    private fun failSync(error: Throwable?, items: List<PodcastQueueItem>) {
        snapshot = snapshot.copy(items = items)
        if (error is retrofit2.HttpException && error.code() in listOf(404, 405)) {
            mutable.update { it.copy(queue = items, syncError = null) }
            return
        }
        val reason = error?.let { friendlyError(it) }.orEmpty()
        val message = podcastSyncFailureMessage(reason, context.getString(R.string.podcast_sync_failed))
        mutable.update { it.copy(queue = items, syncError = message) }
    }

    private fun applyPreferences(saved: PodcastQueuePreferences) {
        preferences = saved.forUpload()
        preferencesLoaded = true
        settings.podcastContinuePreference(settings.podcastContinuePreference().copy(autoContinue = preferences.autoContinue))
        mutable.update { it.copy(preferences = preferences, preferencesLoading = false, preferencesError = null) }
    }

    private suspend fun publishQueueRows(items: List<PodcastQueueItem>) {
        val described = describe(items.map { Triple(it.episodeId, "", if (it.addedAt.isNullOrBlank()) "" else it.addedAt) })
        val rows = described.mapIndexed { index, row ->
            val origin = items.getOrNull(index)?.origin
            row.copy(origin = if (origin == "rule") "rule" else "manual")
        }
        val preview = computeAutoPreview()
        work.check()
        mutable.update {
            if (it.queue == items) it.copy(queueRows = rows, queueLoading = false, autoPreview = preview) else it
        }
    }

    fun refreshAutoPreview() = work.launch {
        val preview = computeAutoPreview()
        work.check()
        mutable.update { it.copy(autoPreview = preview) }
    }

    /** Show-line lookahead from the episode that is actually playing. The queue does not choose the show. */
    private suspend fun computeAutoPreview(): List<PodcastAutoPreviewItem> {
        val currentEpId = playingEpisodeId() ?: return emptyList()
        val anchorEpisode = repository.cachedPodcastEpisode(currentEpId) ?: runCatching { repository.podcastEpisode(currentEpId) }.getOrNull() ?: return emptyList()
        val detail = repository.cachedPodcastDetail(anchorEpisode.podcastId) ?: runCatching { repository.podcastDetail(anchorEpisode.podcastId) }.getOrNull() ?: return emptyList()
        val pref = preferenceFor(anchorEpisode.podcastId)
        if (!pref.enabled) return emptyList()

        val previewList = mutableListOf<PodcastAutoPreviewItem>()
        var currentAnchor = anchorEpisode
        var remaining = 3
        while (remaining > 0) {
            remaining -= 1
            val next = nextEpisode(currentAnchor, detail, positions(), pref) ?: break
            if (previewList.none { it.episodeId == next.id }) {
                previewList.add(
                    PodcastAutoPreviewItem(
                        episodeId = next.id,
                        podcastId = next.podcastId,
                        title = next.title,
                        showTitle = detail.podcast.title,
                        durationSeconds = next.durationSeconds,
                        episode = next,
                        summary = detail.podcast,
                    )
                )
            }
            currentAnchor = next
        }
        return previewList
    }

    private suspend fun describe(pairs: List<Triple<String, String, String>>): List<PodcastQueueRow> {
        val rows = mutableListOf<PodcastQueueRow>()
        for (chunk in pairs.chunked(6)) {
            rows += coroutineScope {
                chunk.map { (episodeId, podcastId, addedAt) ->
                    async {
                        val episode = repository.cachedPodcastEpisode(episodeId) ?: runCatching { repository.podcastEpisode(episodeId) }.getOrNull()
                        val fallback = context.getString(R.string.podcast_queue_row_unavailable)
                        if (episode == null) return@async PodcastQueueRow(episodeId, podcastId, fallback, "", addedAt, unavailable = true)
                        val show = repository.cachedPodcastDetail(episode.podcastId)?.podcast?.title
                            ?: runCatching { repository.podcastDetail(episode.podcastId).podcast.title }.getOrNull().orEmpty()
                        PodcastQueueRow(episode.id, episode.podcastId, episode.title.ifBlank { fallback }, show, addedAt, durationSeconds = episode.durationSeconds)
                    }
                }.awaitAll()
            }
        }
        return rows
    }

    private suspend fun resolveTracks(items: List<PodcastQueueItem>, anchor: Pair<PodcastEpisode, PodcastSummary>?): List<Track> {
        val tracks = mutableListOf<Track>()
        var missing = 0
        for (item in items) {
            if (anchor != null && item.episodeId == anchor.first.id) {
                tracks += repository.rememberPodcastEpisode(anchor.first, anchor.second)
                continue
            }
            val episode = repository.cachedPodcastEpisode(item.episodeId) ?: runCatching { repository.podcastEpisode(item.episodeId) }.getOrNull()
            if (episode == null) { missing += 1; continue }
            val summary = repository.cachedPodcastDetail(episode.podcastId)?.podcast
                ?: runCatching { repository.podcastDetail(episode.podcastId).podcast }.getOrNull()
                ?: PodcastSummary(episode.podcastId, episode.title, feedUrl = "")
            tracks += repository.rememberPodcastEpisode(episode, summary)
        }
        if (missing > 0) mutable.update { it.copy(notice = context.getString(R.string.podcast_episode_unavailable)) }
        return tracks
    }

    /** Queue context only. Keeps the loaded episode and does not start a stopped player. */
    private suspend fun syncQueuePlayer(items: List<PodcastQueueItem>, expectedMutationVersion: Long? = null) {
        if (!followsQueue()) return
        if (expectedMutationVersion != null && queueMutationVersion != expectedMutationVersion) return
        val current = playingEpisodeId() ?: return
        val c = player() ?: return
        val currentIndex = c.currentMediaItemIndex
        val currentItem = if (currentIndex in 0 until c.mediaItemCount) c.getMediaItemAt(currentIndex) else null
        val currentLoadedId = podcastEpisodeId(currentItem?.mediaMetadata?.extras?.getString("track_id"))
        val currentInItems = items.any { it.episodeId == current }
        if (!currentInItems && (currentItem == null || currentLoadedId != current)) return
        if (currentItem != null && currentLoadedId == current) {
            val indexInItems = items.indexOfFirst { it.episodeId == current }
            val expectedBefore = if (indexInItems >= 0) items.subList(0, indexInItems).map { it.episodeId } else emptyList()
            val expectedAfter = if (indexInItems >= 0) items.subList(indexInItems + 1, items.size).map { it.episodeId } else items.map { it.episodeId }
            val expectedTotal = expectedBefore.size + 1 + expectedAfter.size
            val exactMatch = currentIndex == expectedBefore.size &&
                c.mediaItemCount == expectedTotal &&
                (!currentInItems || repository.knownTracks.containsKey("podcast_ep_$current")) &&
                expectedBefore.indices.all { i ->
                    podcastEpisodeId(c.getMediaItemAt(i).mediaMetadata.extras?.getString("track_id")) == expectedBefore[i] &&
                        repository.knownTracks.containsKey("podcast_ep_${expectedBefore[i]}")
                } &&
                expectedAfter.indices.all { i ->
                    podcastEpisodeId(c.getMediaItemAt(currentIndex + 1 + i).mediaMetadata.extras?.getString("track_id")) == expectedAfter[i] &&
                        repository.knownTracks.containsKey("podcast_ep_${expectedAfter[i]}")
                }
            if (exactMatch) return
        }
        val tracks = resolveTracks(items, null)
        val index = tracks.indexOfFirst { podcastEpisodeId(it.id) == current }
        if (currentItem != null && currentLoadedId == current) {
            work.check()
            if (expectedMutationVersion != null && queueMutationVersion != expectedMutationVersion) return
            val owner = repository.session.cacheScope()
            val beforeTracks = if (index >= 0) tracks.subList(0, index) else emptyList()
            val afterTracks = if (index >= 0) tracks.subList(index + 1, tracks.size) else tracks
            val existingEntryIds = HashMap<String, ArrayDeque<String>>()
            for (i in 0 until c.mediaItemCount) {
                if (i == currentIndex) continue
                val media = c.getMediaItemAt(i)
                val tid = media.mediaMetadata.extras?.getString("track_id") ?: continue
                existingEntryIds.getOrPut(tid) { ArrayDeque() }.addLast(media.mediaId)
            }
            val (beforeItems, afterItems) = withContext(Dispatchers.Default) {
                fun tagQueue(list: List<Track>): List<MediaItem> {
                    if (list.isEmpty()) return emptyList()
                    val endpoint = repository.requireEndpoint()
                    val network = repository.podcastNetwork()
                    return list.map { track ->
                        val entryId = existingEntryIds[track.id]?.removeFirstOrNull()
                            ?: java.util.UUID.randomUUID().toString()
                        val item = track.mediaItem(
                            repository,
                            entryId = entryId,
                            podcastNetwork = network,
                            endpoint = endpoint,
                        )
                        val extras = android.os.Bundle(item.mediaMetadata.extras).apply { putBoolean("podcast_queue_context", true) }
                        item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
                    }
                }
                tagQueue(beforeTracks) to tagQueue(afterTracks)
            }
            val livePlayer = player() ?: return
            work.check()
            if (expectedMutationVersion != null && queueMutationVersion != expectedMutationVersion) return
            requireOwner(owner)
            val liveIndex = livePlayer.currentMediaItemIndex
            if (liveIndex !in 0 until livePlayer.mediaItemCount ||
                livePlayer.getMediaItemAt(liveIndex).mediaId != currentItem.mediaId) return
            tracks.forEach { repository.rememberPlaybackTrack(it) }
            prepareAdvance()
            if (liveIndex + 1 < livePlayer.mediaItemCount) {
                livePlayer.removeMediaItems(liveIndex + 1, livePlayer.mediaItemCount)
            }
            if (liveIndex > 0) {
                livePlayer.removeMediaItems(0, liveIndex)
            }
            if (beforeItems.isNotEmpty()) {
                beforeItems.chunked(100).fold(0) { offset, chunk ->
                    livePlayer.addMediaItems(offset, chunk)
                    offset + chunk.size
                }
            }
            if (afterItems.isNotEmpty()) {
                afterItems.chunked(100).forEach { chunk -> livePlayer.addMediaItems(chunk) }
            }
            onQueueMutated()
            return
        }
        if (index < 0) return
        play(tracks, index, null, c.playWhenReady, PodcastPlaybackContext.QUEUE)
    }

    private fun removePlayedMediaItem(episodeId: String) {
        val c = player() ?: return
        val index = (0 until c.mediaItemCount).firstOrNull { i ->
            podcastEpisodeId(c.getMediaItemAt(i).mediaMetadata.extras?.getString("track_id")) == episodeId && i != c.currentMediaItemIndex
        } ?: return
        c.removeMediaItem(index)
    }

    private fun playingEpisodeId(): String? =
        activeEpisodeId()?.takeIf { it.isNotBlank() }
            ?: podcastEpisodeId(player()?.currentMediaItem?.mediaMetadata?.extras?.getString("track_id"))

    private companion object {
        val SHOW_ACTIONS = setOf("queue_last", "queue_next", "ignore")
    }
}
