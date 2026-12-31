package com.wildstring.app.cast

import android.content.Context
import android.util.Log
import androidx.media3.common.Player
import com.wildstring.app.AppLanguage
import com.wildstring.app.BuildConfig
import com.wildstring.app.R
import com.wildstring.app.data.CastCommandRequest
import com.wildstring.app.data.CastDevice
import com.wildstring.app.data.CastNode
import com.wildstring.app.data.CastPlaybackState
import com.wildstring.app.data.CastSnapshot
import com.wildstring.app.data.CreateCastNodeResponse
import com.wildstring.app.data.DeferredPodcastPreparation
import com.wildstring.app.data.PlaybackRequest
import com.wildstring.app.data.PodcastProgress
import com.wildstring.app.data.PodcastStart
import com.wildstring.app.data.PreparedPodcastSession
import com.wildstring.app.data.Repository
import com.wildstring.app.data.Track
import com.wildstring.app.data.extractHttpErrorDetail
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.podcastEpisodeId
import com.wildstring.app.playback.MUSIC_QUEUE_LIMIT
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

private val INITIAL_SEEK_WARNINGS = mapOf(
    "dlna_initial_seek_failed" to R.string.cast_initial_seek_failed,
    "dlna_initial_seek_timeout" to R.string.cast_initial_seek_timeout,
)

internal fun directDlnaError(error: Exception, seeking: Boolean = false, starting: Boolean = false): String {
    val cause = if (error is DlnaConnectionException) error.cause else error
    val failure = if (starting) R.string.cast_speaker_start_failed else R.string.cast_err_command_failed
    return AppLanguage.string(when (cause) {
        is ConnectException, is NoRouteToHostException, is UnknownHostException -> R.string.cast_speaker_offline
        is InterruptedIOException -> R.string.cast_speaker_timeout
        is DlnaSoapFaultException -> if (seeking || cause.code in setOf("710", "711")) {
            R.string.cast_speaker_seek_rejected
        } else failure
        is java.io.IOException -> R.string.cast_speaker_disconnected
        else -> failure
    })
}

private enum class BridgeCommandResult { APPLIED, STARTED_WITHOUT_SEEK, UNAVAILABLE, FAILED }

private data class BridgeCommandOutcome(
    val result: BridgeCommandResult,
    val seekErrorCode: String? = null,
)

private data class CapturedHandoff(
    val queue: CastQueue,
    val positionMs: Long,
    val positionKnown: Boolean = false,
)

private data class TargetStateRecord(
    val revision: Long,
    val state: CastPlaybackState,
    val awaitingConfirmation: Boolean,
    val before: CastPlaybackState? = null,
)

private data class PendingManualTransition(
    val trackId: String?,
    val entryId: String?,
) {
    fun matches(reportedTrackId: String?, reportedEntryId: String?): Boolean =
        (trackId == null || trackId == reportedTrackId) &&
            (entryId == null || reportedEntryId == null || entryId == reportedEntryId)
}

data class PendingStopProgressFlush(
    val id: Long,
    val episodeId: String,
    val positionMs: Long,
    val durationMs: Long,
    val sessionId: String,
)

private data class ObservedStoppedSnapshot(
    val episodeId: String,
    val positionMs: Long,
    val durationMs: Long,
    val sessionId: String,
) {
    fun toFlush(id: Long) = PendingStopProgressFlush(id, episodeId, positionMs, durationMs, sessionId)
}

private data class PendingExplicitStop(
    val token: Long,
    val targetKey: String,
    val trackId: String?,
    val sessionId: String?,
    var fallbackPositionMs: Long = 0L,
    var fallbackDurationMs: Long = 0L,
    val allowZeroPosition: Boolean = false,
    var observedStopped: ObservedStoppedSnapshot? = null,
)

internal fun castBridgeWindowOffset(size: Int, index: Int, limit: Int = MUSIC_QUEUE_LIMIT): Int =
    if (size <= limit) 0 else (index - limit / 2).coerceIn(0, size - limit)

internal fun deriveLiveQueue(sent: CastQueue?, live: CastQueue?): CastQueue? {
    if (sent == null) return null
    if (live == null || sent.entryIds.isEmpty() || sent.index !in sent.tracks.indices) return sent
    val activeTrack = sent.tracks[sent.index]
    if (live.tracks.isEmpty()) {
        return CastQueue(listOf(activeTrack), 0, listOfNotNull(sent.entryIds.getOrNull(sent.index)))
    }
    var liveIndex = sent.indexIn(live)
    if (liveIndex < 0) {
        liveIndex = if (live.tracks.getOrNull(live.index)?.id == activeTrack.id) live.index
        else live.tracks.indexOfFirst { it.id == activeTrack.id }
    }
    if (liveIndex < 0) {
        return CastQueue(listOf(activeTrack), 0, listOfNotNull(sent.entryIds.getOrNull(sent.index)))
    }
    return live.copy(index = liveIndex, windowOffset = sent.windowOffset, windowSize = sent.windowSize)
}
private fun CastPlaybackState.matchesCommitted(id: String?, index: Int?, requirePlaying: Boolean) =
    trackId == id && (queueIndex == null || queueIndex == index) &&
        (!requirePlaying || state == "playing" || state == "buffering")

sealed interface ActiveCastTarget {
    data class Bridge(val device: CastDevice) : ActiveCastTarget
    data class LocalDlna(val device: DlnaDevice) : ActiveCastTarget

    val displayName: String
        get() = when (this) {
            is Bridge -> device.name
            is LocalDlna -> device.friendlyName
        }

    val targetKey: String
        get() = when (this) {
            is Bridge -> device.targetId
            is LocalDlna -> "${DirectDlnaController.LOCAL_NODE_ID}:${device.normalizedId}"
        }
}

data class CastQueue(
    val tracks: List<Track>,
    val index: Int,
    internal val entryIds: List<String> = emptyList(),
    internal val windowOffset: Int = 0,
    internal val windowSize: Int = tracks.size,
) {
    internal fun indexIn(live: CastQueue): Int {
        val track = tracks.getOrNull(index) ?: return -1
        val entryId = entryIds.getOrNull(index)
        if (entryId != null && live.entryIds.isNotEmpty()) return live.entryIds.indexOf(entryId)
        val occurrence = tracks.take(index).count { it.id == track.id }
        return live.tracks.indices.filter { live.tracks[it].id == track.id }.getOrElse(occurrence) { -1 }
    }

    internal fun findEntryIndex(trackId: String, entryId: String?): Int {
        if (entryId != null && entryIds.isNotEmpty()) {
            val idx = entryIds.indexOf(entryId)
            return if (idx >= 0 && tracks.getOrNull(idx)?.id == trackId) idx else -1
        }
        return tracks.indexOfFirst { it.id == trackId }
    }

    internal fun firstEligibleCandidateIndex(
        skippedEntries: Set<String>,
        skippedTrackIds: Set<String>,
        startAfter: Int = index,
    ): Int {
        val from = (startAfter + 1).coerceAtLeast(0)
        return (from until tracks.size).firstOrNull { i ->
            val entryId = entryIds.getOrNull(i)
            if (entryId != null) entryId !in skippedEntries
            else tracks[i].id !in skippedTrackIds
        } ?: -1
    }

    internal fun reported(state: CastPlaybackState?): CastQueue {
        val id = state?.trackId ?: return this
        val reportedIndex = state.queueIndex
        if (reportedIndex != null) {
            val fullIndex = windowOffset + reportedIndex
            if (reportedIndex in 0 until windowSize && tracks.getOrNull(fullIndex)?.id == id) {
                return if (index == fullIndex) this else copy(index = fullIndex)
            }
        }
        if (tracks.getOrNull(index)?.id == id) return this
        val next = (index + 1 until tracks.size).firstOrNull { tracks[it].id == id }
        return copy(index = next ?: tracks.indexOfLast { it.id == id })
    }

    companion object {
        internal fun fromLocal(tracks: List<Track?>, index: Int, entryIds: List<String> = emptyList()): CastQueue? {
            val eligible = tracks.withIndex().filter { it.value?.isAvailable == true }
            val start = eligible.indexOfFirst { it.index == index }
            return if (start < 0) null else CastQueue(eligible.mapNotNull { it.value }, start, eligible.mapNotNull { entryIds.getOrNull(it.index) })
        }
    }
}

data class CastUiState(
    val nodes: List<CastNode> = emptyList(),
    val bridgeDevices: List<CastDevice> = emptyList(),
    val directDevices: List<DlnaDevice> = emptyList(),
    val allLocalDevices: List<DlnaDevice> = emptyList(),
    val states: Map<String, CastPlaybackState> = emptyMap(),
    val activeTarget: ActiveCastTarget? = null,
    val activeState: CastPlaybackState? = null,
    val activeQueue: CastQueue? = null,
    internal val podcastSessionId: String? = null,
    val remoteTrack: Track? = null,
    internal val recoveryState: CastPlaybackState? = null,
    // A failed initial seek can produce valid 1s, 2s, ... reports from the start of the file.
    internal val unreachedPodcastBookmarkMs: Long? = null,
    internal val queueCleared: Boolean = false,
    internal val clearedPlayback: CastPlaybackState? = null,
    internal val explicitSeekMs: Long? = null,
    internal val confirmedZeroTrackId: String? = null,
    internal val explicitStop: Boolean = false,
    internal val stopPending: Boolean = false,
    internal val lastTransitionAutomatic: Boolean = true,
    internal val pendingStopProgressFlush: PendingStopProgressFlush? = null,
    val loaded: Boolean = false,
    val discoveringLocal: Boolean = false,
    val wifiConnected: Boolean = true,
    val sseConnected: Boolean = false,
    val busy: Boolean = false,
    internal val startingPlayback: Boolean = false,
    val error: String? = null,
    val errorCode: String? = null,
    internal val retryStart: (() -> Unit)? = null,
) {
    val hasOnlineNodes: Boolean get() = nodes.any { it.online }
    val isCasting: Boolean get() = activeTarget != null
    val hasAvailableTargets: Boolean get() = hasOnlineNodes || directDevices.isNotEmpty() || isCasting

    internal val bookTrack: Track?
        get() = activeQueue?.let { it.tracks.getOrNull(it.index) }?.takeIf { it.bookClip != null }

    internal val waitingForDirectStart: Boolean
        get() = activeTarget is ActiveCastTarget.LocalDlna && startingPlayback

    internal val directPlaybackNotice: String?
        get() = error.takeIf { errorCode == "dlna_failed" && retryStart != null && activeTarget is ActiveCastTarget.LocalDlna }

    internal val remoteTrackId: String?
        get() = activeState?.trackId?.takeIf { isCasting && !queueCleared && !it.startsWith("book_ch_") }

    internal fun displayedTrack(local: Track?): Track? {
        val id = remoteTrackId ?: return local
        return remoteTrack?.takeIf { it.id == id } ?: local?.takeIf { it.id == id }
            ?: activeQueue?.let { it.tracks.getOrNull(it.index)?.takeIf { track -> track.id == id } }
    }
}

private fun CastUiState.isUnavailable(target: ActiveCastTarget) = when (target) {
    is ActiveCastTarget.Bridge -> loaded && (
        nodes.none { it.id == target.device.nodeId && it.online } ||
            bridgeDevices.none { it.targetId == target.targetKey }
    )
    is ActiveCastTarget.LocalDlna -> !wifiConnected
}

private fun String?.playbackInstant(): Instant? = this?.let { runCatching { Instant.parse(it) }.getOrNull() }

private fun CastPlaybackState.hasPlaybackChangeFrom(before: CastPlaybackState?) =
    before == null || trackId != before.trackId || queueIndex != before.queueIndex ||
        state != before.state || positionMs != before.positionMs

private fun CastPlaybackState?.confirmsCommitted(expected: CastPlaybackState, before: CastPlaybackState?) =
    this != null && matchesCommitted(expected.trackId, expected.queueIndex, requirePlaying = true) &&
        hasPlaybackChangeFrom(before)

private fun availableBridgeDevice(nodes: List<CastNode>, devices: List<CastDevice>, targetId: String?) =
    devices.firstOrNull { it.targetId == targetId }?.takeIf { device ->
        nodes.any { it.id == device.nodeId && it.online }
    }

private fun CastUiState.withActivePlayback(
    playback: CastPlaybackState?,
    playbackErrorCode: String? = null,
    postClearSnapshot: Boolean = false,
    manualTransitionMatched: Boolean? = null,
    explicitStop: Boolean = false,
    stopPending: Boolean = this.stopPending,
): CastUiState {
    if (queueCleared) {
        if (playback == null) return this
        if (playback.state == "stopped") {
            return copy(
                activeState = playback,
                activeQueue = null,
                remoteTrack = null,
                clearedPlayback = null,
                explicitSeekMs = null,
                confirmedZeroTrackId = null,
                explicitStop = false,
                stopPending = false,
            )
        }
        if (playback.trackId == null || playback.state !in listOf("playing", "buffering")) return this
        if (clearedPlayback != null && playback.trackId == clearedPlayback.trackId) {
            val reportedAt = playback.updatedAt.playbackInstant()
            val clearedUpdatedAt = clearedPlayback.updatedAt.playbackInstant()
            val fresh = if (reportedAt != null && clearedUpdatedAt != null) reportedAt > clearedUpdatedAt
            else postClearSnapshot && playback.hasPlaybackChangeFrom(clearedPlayback)
            if (!fresh) return this
        }
    }
    val warning = playback?.error?.takeIf { it in INITIAL_SEEK_WARNINGS }
    val reportedError = when (playback?.error) {
        DirectDlnaController.MUSIC_START_STALLED, DirectDlnaController.PODCAST_RESUME_STALLED,
        DirectDlnaController.BOOK_RESUME_STALLED -> AppLanguage.string(R.string.cast_resume_stalled)
        DirectDlnaController.BOOK_SEEK_FAILED -> AppLanguage.string(R.string.cast_book_seek_failed)
        else -> if (playbackErrorCode != null && !playback?.error.isNullOrBlank()) {
            AppLanguage.string(R.string.cast_err_command_failed)
        } else null
    }
    val trackChanged = playback?.trackId != null && (
        activeState?.trackId != playback.trackId ||
            (playback.queueIndex != null && activeState.queueIndex != null && activeState.queueIndex != playback.queueIndex)
        )
    val playbackTrackId = playback?.trackId
    val clearError = trackChanged || (playback?.state == "playing" && activeState?.state != "playing" && playback.error == null)
    val sameZeroTrack = playbackTrackId != null && (
        playbackTrackId == activeState?.trackId ||
            (activeState?.trackId == null && confirmedZeroTrackId == playbackTrackId)
        )
    val explicitZero = sameZeroTrack &&
        (explicitSeekMs == 0L || confirmedZeroTrackId == playbackTrackId)
    val clearExplicitZero = playback == null ||
        !sameZeroTrack ||
        playback.state == "stopped" ||
        playback.state == "error" ||
        (explicitSeekMs == 0L && playback.positionMs > 0L)
    val nextConfirmedZeroTrackId = when {
        playback?.trackId == null -> null
        playback.positionMs > 0L -> null
        confirmedZeroTrackId == playback.trackId -> confirmedZeroTrackId
        explicitSeekMs == 0L && playback.trackId == activeState?.trackId -> playback.trackId
        else -> null
    }
    val nextExplicitStop = when {
        explicitStop && playback?.state == "stopped" && playback.stopReason != "ended" -> true
        this.explicitStop && playback?.state == "stopped" && playback.stopReason != "ended" &&
            playback.trackId == activeState?.trackId -> true
        else -> false
    }
    val nextAutomatic = when {
        manualTransitionMatched != null -> !manualTransitionMatched
        trackChanged -> true
        else -> lastTransitionAutomatic
    }
    val bookmark = unreachedPodcastBookmarkMs?.takeIf {
        playback?.trackId == null || (playback.trackId == recoveryState?.trackId &&
            playback.positionMs < it && playback.stopReason != "ended")
    }
    return copy(
        unreachedPodcastBookmarkMs = bookmark,
        activeState = playback,
        activeQueue = activeQueue?.reported(playback),
        remoteTrack = remoteTrack?.takeIf { it.id == playback?.trackId },
        // A stopped renderer may reset RelTime to zero. Keep the episode bookmark for handoff
        // unless the user explicitly sought to zero.
        recoveryState = when {
            playback?.trackId == null || bookmark != null -> recoveryState
            !explicitZero && playback.state == "stopped" && playback.positionMs == 0L &&
                playback.trackId == recoveryState?.trackId && podcastEpisodeId(playback.trackId) != null -> recoveryState
            else -> playback
        },
        queueCleared = false,
        clearedPlayback = null,
        explicitSeekMs = if (clearExplicitZero) null else explicitSeekMs,
        confirmedZeroTrackId = nextConfirmedZeroTrackId,
        explicitStop = nextExplicitStop,
        stopPending = stopPending,
        lastTransitionAutomatic = nextAutomatic,
        error = warning?.let { AppLanguage.string(INITIAL_SEEK_WARNINGS.getValue(it)) } ?: reportedError ?: error.takeUnless { clearError },
        errorCode = warning ?: playbackErrorCode?.takeIf { reportedError != null } ?: errorCode.takeUnless { clearError },
        retryStart = retryStart.takeUnless { clearError },
    )
}

internal fun normalizeCastDlnaId(raw: String): String {
    val trimmed = raw.trim()
    val withoutPrefix = trimmed.removePrefix("dlna:").removePrefix("uuid:")
    return "dlna:$withoutPrefix"
}

/**
 * Deduplicate local DLNA devices against online Bridge devices by UPnP UDN (preferring Bridge).
 * When a Bridge node is offline, its speakers reappear under local direct DLNA automatically.
 */
fun deduplicateDirectDevices(
    bridgeNodes: List<CastNode>,
    bridgeDevices: List<CastDevice>,
    localDevices: List<DlnaDevice>,
): List<DlnaDevice> {
    val onlineNodeIds = bridgeNodes.filter { it.online }.mapTo(HashSet()) { it.id }
    val onlineBridgeDlna = bridgeDevices.filter {
        it.nodeId in onlineNodeIds && it.protocol.equals("dlna", ignoreCase = true)
    }
    val onlineIds = onlineBridgeDlna.mapTo(HashSet()) { normalizeCastDlnaId(it.id) }
    val onlineHosts = onlineBridgeDlna
        .filter { it.host.isNotBlank() && it.port > 0 }
        .mapTo(HashSet()) { "${it.host.lowercase(Locale.US)}:${it.port}" }

    return localDevices.filter { local ->
        val idMatch = normalizeCastDlnaId(local.normalizedId) in onlineIds ||
            normalizeCastDlnaId(local.udn) in onlineIds
        val hostMatch = "${local.host.lowercase(Locale.US)}:${local.port}" in onlineHosts
        !(idMatch || hostMatch)
    }
}

class CastCoordinator(
    private val context: Context,
    private val repository: Repository,
    private val scope: CoroutineScope,
    private val podcastProgress: PodcastProgress? = null,
    private val liveQueueProvider: () -> CastQueue? = { null },
    private val onShouldStopAfterTrack: (entryId: String?) -> Boolean = { false },
    private val onPlaybackChanged: () -> Unit = {},
    private val onPauseLocalPlayback: () -> Unit,
) {
    private val directHttp = createDirectDlnaHttpClient()
    private val soapClient = UpnpSoapClient(directHttp)
    private val mediaProxy = LocalMediaProxy()
    private val dlnaController = DirectDlnaController(
        soap = soapClient,
        proxy = mediaProxy,
        trace = { if (BuildConfig.DEBUG) Log.d("WildStringDLNA", it) },
        lanIpProvider = { DirectDlnaDiscovery.findLanIpv4(context) },
    )

    private val mutable = MutableStateFlow(CastUiState())
    val state: StateFlow<CastUiState> = mutable.asStateFlow()

    private val sse = BridgeEventStream(
        repository = repository,
        scope = scope,
        onPlaybackChanged = onPlaybackChanged,
        onCastDevices = { snapshot -> applyBridgeSnapshot(snapshot) },
        onCastState = { state -> applyBridgeDeviceState(state) },
        onConnectionChange = { connected ->
            mutable.update { it.copy(sseConnected = connected) }
        },
        refreshSnapshot = { refreshBridge(silent = true) },
    )

    private val outputMutex = Mutex()
    private val stopLock = Any()
    private val busyLock = Any()
    private var nextBusyToken = 0L
    private var activeBusyToken = 0L
    private var preparingPodcast: Job? = null
    private var preparingPodcastIsAuto = false
    private var preparingStillValid: (() -> Boolean)? = null
    private var autoAdvanceReevaluate = false
    private var pausedSeekMs: Long? = null
    internal var queueRevision = 0L
        set(value) {
            field = value
            autoAdvanceReevaluate = false
            preparingPodcast?.cancel()
            mutable.update { if (it.retryStart == null) it else it.copy(error = null, errorCode = null, retryStart = null) }
        }
    @Volatile internal var queueEditRevision = 0L
        private set
    private var preemptEpoch = 0L
    private var stopPreemptEpoch = 0L
    @Volatile private var inFlightPlayTarget: ActiveCastTarget? = null
    @Volatile private var inFlightSeekTarget: ActiveCastTarget? = null
    @Volatile private var unreconciledPlayback: UnreconciledPlayback? = null
    private var snapshotEpoch = 0L
    private var deviceListEpoch = 0L
    private var stateRevision = 0L
    private val latestTargetStates = mutableMapOf<String, TargetStateRecord>()
    private var pendingHandoff: CapturedHandoff? = null
    private var musicEndHandled = false
    private var pendingManualTransition: PendingManualTransition? = null
    private var stopCommandToken = 0L
    private var stopFlushId = 0L
    private var pendingExplicitStop: PendingExplicitStop? = null
    private var discoveryJob: Job? = null
    private var dlnaPollJob: Job? = null
    private val sessionRebindJob = podcastProgress?.let { progress ->
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            progress.sessionRebindings.collect { (episodeId, previousSessionId, nextSessionId) ->
                syncPodcastSession(episodeId, previousSessionId, nextSessionId)
            }
        }
    }
    private val remoteTrackJob = scope.launch {
        state.map { it.activeTarget?.targetKey to it.remoteTrackId }.distinctUntilChanged()
            .collectLatest { (target, id) ->
                if (target == null || id == null) return@collectLatest
                val track = repository.knownTracks[id]
                    ?: state.value.activeQueue?.tracks?.firstOrNull { it.id == id }
                    ?: try {
                        repository.track(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        return@collectLatest
                    }
                if (mutable.value.activeTarget?.targetKey == target) updateRemoteTrack(track)
            }
    }

    internal fun onQueueEdited() {
        queueEditRevision++
        val job = preparingPodcast ?: return
        if (preparingStillValid?.invoke() == false) {
            if (preparingPodcastIsAuto) autoAdvanceReevaluate = true
            job.cancel()
        }
    }

    private fun beginBusy(clearError: Boolean = true, startingPlayback: Boolean = false): Long = synchronized(busyLock) {
        val token = ++nextBusyToken
        activeBusyToken = token
        mutable.update {
            if (clearError) it.copy(busy = true, startingPlayback = startingPlayback, error = null, errorCode = null, retryStart = null)
            else it.copy(busy = true, startingPlayback = startingPlayback)
        }
        token
    }

    private fun releaseBusy(token: Long?) {
        if (token == null) return
        synchronized(busyLock) {
            if (activeBusyToken == token) {
                activeBusyToken = 0L
                mutable.update { if (it.busy) it.copy(busy = false, startingPlayback = false) else it }
            }
        }
    }

    private fun finishBusy(token: Long?, update: (CastUiState) -> CastUiState) {
        if (token == null) {
            mutable.update(update)
            return
        }
        synchronized(busyLock) {
            val owns = activeBusyToken == token
            if (owns) activeBusyToken = 0L
            mutable.update { cur ->
                val next = update(cur)
                if (owns) next.copy(busy = false, startingPlayback = false) else next
            }
        }
    }

    private fun updateObservedPendingStop(
        pending: PendingExplicitStop,
        matchedStopped: CastPlaybackState?,
        playback: CastPlaybackState?,
    ) {
        if (mutable.value.unreachedPodcastBookmarkMs != null) return
        if (matchedStopped != null) {
            val episodeId = podcastEpisodeId(matchedStopped.trackId) ?: podcastEpisodeId(pending.trackId)
            val sessionId = pending.sessionId
            val pos = matchedStopped.positionMs.takeIf { it > 0L }
                ?: pending.observedStopped?.positionMs?.takeIf { it > 0L }
                ?: pending.fallbackPositionMs
            val dur = matchedStopped.durationMs?.takeIf { it > 0L }
                ?: pending.observedStopped?.durationMs?.takeIf { it > 0L }
                ?: pending.fallbackDurationMs
            if (episodeId != null && sessionId != null && (pos > 0L || pending.allowZeroPosition)) {
                pending.observedStopped = ObservedStoppedSnapshot(episodeId, pos, dur, sessionId)
            }
        } else {
            val pos = playback?.positionMs ?: 0L
            if (pos > 0L) pending.fallbackPositionMs = pos
            val dur = playback?.durationMs ?: 0L
            if (dur > 0L) pending.fallbackDurationMs = dur
            pending.observedStopped = null
        }
    }

    private fun clearPendingStop() {
        synchronized(stopLock) {
            val pending = pendingExplicitStop
            pendingExplicitStop = null
            val observed = pending?.observedStopped
            if (pending != null) pending.observedStopped = null
            val flush = observed?.toFlush(++stopFlushId)
            if (mutable.value.stopPending || flush != null) {
                mutable.update { cur ->
                    if (!cur.stopPending && flush == null) cur
                    else cur.copy(
                        stopPending = false,
                        pendingStopProgressFlush = flush ?: cur.pendingStopProgressFlush,
                    )
                }
            }
        }
    }

    private fun matchesPendingStop(
        pending: PendingExplicitStop?,
        targetKey: String,
        playback: CastPlaybackState?,
        sessionId: String?,
    ): Boolean {
        if (pending == null || pending.targetKey != targetKey || playback == null) return false
        if (playback.state == "error" || (playback.state == "stopped" && playback.stopReason == "ended")) return false
        if (pending.sessionId != sessionId) return false
        return pending.trackId == null || playback.trackId == null || playback.trackId == pending.trackId
    }

    internal fun updateRemoteTrack(track: Track) {
        mutable.update { if (it.remoteTrackId == track.id) it.copy(remoteTrack = track) else it }
    }

    internal fun syncPodcastSession(episodeId: String, previousSessionId: String, nextSessionId: String) {
        mutable.update { cur ->
            if (!cur.isCasting) return@update cur
            val activeEpisode = cur.activeQueue?.let { it.tracks.getOrNull(it.index)?.podcastEpisodeId }
                ?: podcastEpisodeId(cur.activeState?.trackId)
            if (activeEpisode == episodeId && cur.podcastSessionId == previousSessionId) {
                cur.copy(podcastSessionId = nextSessionId)
            } else cur
        }
    }

    fun onSessionActive(connected: Boolean) {
        if (!connected) {
            reset()
            return
        }
        sse.startIfNeeded()
        if (mutable.value.allLocalDevices.isEmpty() && !mutable.value.discoveringLocal) {
            refreshLocalDiscovery()
        }
    }

    fun reset() {
        preemptEpoch++
        stopPreemptEpoch++
        queueRevision++
        pausedSeekMs = null
        snapshotEpoch++
        deviceListEpoch++
        latestTargetStates.clear()
        sse.stop()
        discoveryJob?.cancel()
        dlnaPollJob?.cancel()
        val previous = mutable.value.activeTarget
        if (previous is ActiveCastTarget.LocalDlna) {
            scope.launch(Dispatchers.IO) { runCatching { dlnaController.stop(previous.device) } }
        }
        mediaProxy.revokeAll()
        pendingHandoff = null
        musicEndHandled = false
        pendingManualTransition = null
        inFlightPlayTarget = null
        inFlightSeekTarget = null
        unreconciledPlayback = null
        synchronized(stopLock) { pendingExplicitStop = null }
        synchronized(busyLock) { activeBusyToken = 0L }
        mutable.value = CastUiState()
    }

    fun close() {
        preparingPodcast?.cancel()
        sessionRebindJob?.cancel()
        remoteTrackJob.cancel()
        sse.stop()
        discoveryJob?.cancel()
        dlnaPollJob?.cancel()
        mediaProxy.stop()
        runCatching { directHttp.dispatcher.executorService.shutdown() }
        runCatching { directHttp.connectionPool.evictAll() }
    }

    suspend fun listNodes(): List<CastNode> = repository.castNodes()

    suspend fun createNode(name: String): CreateCastNodeResponse {
        val created = repository.createCastNode(name)
        refreshBridge(silent = true)
        return created
    }

    suspend fun revokeNode(nodeId: String) {
        repository.revokeCastNode(nodeId)
        refreshBridge(silent = true)
    }

    suspend fun refreshBridge(silent: Boolean = false) {
        val epoch = ++snapshotEpoch
        val startDeviceListEpoch = deviceListEpoch
        val startStateRevision = stateRevision
        try {
            val snap = repository.castSnapshot()
            if (epoch != snapshotEpoch) return
            applyBridgeSnapshot(snap, startStateRevision, startDeviceListEpoch)
            if (!silent) {
                mutable.update { if (it.errorCode == "bridge_failed") it.copy(error = null, errorCode = null) else it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (epoch != snapshotEpoch) return
            if (!silent) {
                mutable.update {
                    if (it.directPlaybackNotice != null) it.copy(loaded = true)
                    else it.copy(error = friendlyError(e), errorCode = "bridge_failed", loaded = true)
                }
            } else {
                mutable.update { it.copy(loaded = true) }
            }
        }
    }

    fun refreshNodeDevices(nodeId: String) {
        scope.launch {
            val busyToken = beginBusy(clearError = true)
            try {
                repository.sendCastCommand(
                    CastCommandRequest(nodeId = nodeId, deviceId = "*", action = "refresh_devices"),
                )
                refreshBridge(silent = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
            } finally {
                releaseBusy(busyToken)
            }
        }
    }

    fun refreshLocalDiscovery() {
        val onWifi = DirectDlnaDiscovery.findLanIpv4(context) != null
        mutable.update { it.copy(wifiConnected = onWifi) }
        if (!onWifi) {
            mutable.update {
                it.copy(
                    discoveringLocal = false,
                    allLocalDevices = emptyList(),
                    directDevices = emptyList(),
                )
            }
            return
        }
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch {
            mutable.update { it.copy(discoveringLocal = true) }
            try {
                val found = DirectDlnaDiscovery.discover(context, soapClient, directHttp)
                applyLocalDiscovery(found)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.update { it.copy(discoveringLocal = false) }
            }
        }
    }

    internal fun applyLocalDiscovery(found: List<DlnaDevice>) {
        mutable.update { cur ->
            cur.copy(
                allLocalDevices = found,
                directDevices = deduplicateDirectDevices(cur.nodes, cur.bridgeDevices, found),
                discoveringLocal = false,
                wifiConnected = true,
            )
        }
    }

    fun selectBridgeDevice(
        device: CastDevice, queueTracks: List<Track?>, activeIndex: Int, positionMs: Long,
        entryIds: List<String> = emptyList(),
    ) = switchTarget(ActiveCastTarget.Bridge(device), CastQueue.fromLocal(queueTracks, activeIndex, entryIds), positionMs)

    fun selectDirectDevice(
        device: DlnaDevice, queueTracks: List<Track?>, activeIndex: Int, positionMs: Long,
        entryIds: List<String> = emptyList(),
    ) = switchTarget(ActiveCastTarget.LocalDlna(device), CastQueue.fromLocal(queueTracks, activeIndex, entryIds), positionMs)

    private suspend fun captureRemoteQueue(current: CastUiState, liveQueue: CastQueue?): CapturedHandoff? {
        if (current.queueCleared) return null
        val captured = pendingHandoff ?: run {
            val remote = current.recoveryState ?: return null
            val id = remote.trackId ?: return null
            if (id.startsWith("book_ch_")) return null
            val pos = remote.positionMs.coerceAtLeast(0L)
            val known = pos > 0L ||
                current.explicitSeekMs == 0L ||
                current.confirmedZeroTrackId == id ||
                (pausedSeekMs == 0L && current.activeState?.trackId == id)
            val queue = current.activeQueue?.reported(remote)?.takeIf { it.index >= 0 } ?: run {
                val liveOccurrence = liveQueue?.reported(remote)?.takeIf { it.index >= 0 }
                if (liveOccurrence != null) return CapturedHandoff(liveOccurrence, pos, known)
                val track = repository.knownTracks[id] ?: repository.track(id)
                require(track.id == id && track.isAvailable) {
                    AppLanguage.string(R.string.cast_err_command_failed)
                }
                CastQueue(listOf(track), 0)
            }
            CapturedHandoff(queue, pos, known)
        }
        if (liveQueue == null) return captured
        val liveIndex = captured.queue.indexIn(liveQueue)
        return when {
            liveIndex >= 0 -> captured.copy(queue = liveQueue.copy(index = liveIndex))
            captured.queue.entryIds.isNotEmpty() -> CapturedHandoff(liveQueue, 0L, positionKnown = false)
            else -> captured
        }
    }

    internal fun playBook(target: ActiveCastTarget, chapter: Track, positionMs: Long, autoplay: Boolean) =
        switchTarget(target, CastQueue(listOf(chapter), 0), positionMs, bookAutoplay = autoplay)

    private fun switchTarget(
        target: ActiveCastTarget,
        liveQueue: CastQueue?,
        localPositionMs: Long,
        bookAutoplay: Boolean? = null,
    ) = scope.launch {
        if (mutable.value.activeTarget?.targetKey != target.targetKey) preparingPodcast?.cancel()
        outputMutex.withLock {
            val current = mutable.value
            val previous = current.activeTarget
            val sameTarget = previous?.targetKey == target.targetKey
            if (sameTarget && bookAutoplay == null && (current.bookTrack == null || liveQueue == null)) return@withLock
            val startPreemptEpoch = preemptEpoch
            val handoff = try {
                if (bookAutoplay != null) CapturedHandoff(checkNotNull(liveQueue), localPositionMs, true)
                else captureRemoteQueue(current, liveQueue) ?: liveQueue?.let {
                    CapturedHandoff(it, localPositionMs, positionKnown = localPositionMs > 0L)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
                return@withLock
            }
            if (previous != null && !sameTarget) {
                clearPendingStop()
                if (!sendTransportAction(previous, "stop", allowUnavailable = true, stillValid = { preemptEpoch == startPreemptEpoch }) ||
                    preemptEpoch != startPreemptEpoch) {
                    return@withLock
                }
                unreconciledPlayback = null
            }
            if (preemptEpoch != startPreemptEpoch) return@withLock
            dlnaPollJob?.cancel()
            onPauseLocalPlayback()
            pausedSeekMs = null
            pendingHandoff = handoff
            musicEndHandled = false
            pendingManualTransition = null
            unreconciledPlayback = null
            clearPendingStop()
            mutable.update {
                val reported = it.states[target.targetKey].takeUnless {
                    handoff != null && (previous != null || bookAutoplay != null)
                }
                it.copy(
                    activeTarget = target, activeState = reported, activeQueue = null, remoteTrack = null,
                    podcastSessionId = null, unreachedPodcastBookmarkMs = null,
                    recoveryState = reported?.takeIf { state -> state.trackId != null },
                    queueCleared = false, clearedPlayback = null,
                    explicitSeekMs = null, confirmedZeroTrackId = null, explicitStop = false, stopPending = false,
                    lastTransitionAutomatic = false,
                    error = null, errorCode = null, retryStart = null,
                )
            }
            if (target is ActiveCastTarget.LocalDlna) startDlnaPolling(target.device)
            if (handoff != null) {
                val switchStillOwned = {
                    preemptEpoch == startPreemptEpoch &&
                        mutable.value.activeTarget?.targetKey == target.targetKey &&
                        !mutable.value.queueCleared
                }
                val started = playQueueOnTarget(
                    target = target,
                    queue = handoff.queue,
                    positionMs = handoff.positionMs,
                    start = PodcastStart.HANDOFF,
                    pauseAfterStart = bookAutoplay == false,
                    fallbackKnown = handoff.positionKnown,
                    stillValid = switchStillOwned,
                    stillOwned = switchStillOwned,
                    entryStillValid = { true },
                )
                if (target is ActiveCastTarget.Bridge && started && bookAutoplay == false && switchStillOwned()) {
                    sendTransportAction(target, "pause", stillValid = switchStillOwned)
                }
            }
        }
    }

    fun selectLocal(onRestore: (CastQueue, Long) -> Unit = { _, _ -> }) =
        selectLocalWithQueue({ null }, onRestore)

    private fun finishSelectLocal(handoff: CapturedHandoff?, onRestore: (CastQueue, Long) -> Unit) {
        dlnaPollJob?.cancel()
        pausedSeekMs = null
        pendingHandoff = null
        musicEndHandled = false
        pendingManualTransition = null
        unreconciledPlayback = null
        clearPendingStop()
        synchronized(busyLock) {
            activeBusyToken = 0L
            mutable.update {
                it.copy(
                    activeTarget = null, activeState = null, activeQueue = null, podcastSessionId = null, unreachedPodcastBookmarkMs = null,
                    recoveryState = null, remoteTrack = null,
                    queueCleared = false, clearedPlayback = null,
                    explicitSeekMs = null, confirmedZeroTrackId = null, explicitStop = false, stopPending = false,
                    lastTransitionAutomatic = true,
                    busy = false, startingPlayback = false,
                    error = null, errorCode = null, retryStart = null,
                )
            }
        }
        if (handoff != null) onRestore(handoff.queue, handoff.positionMs)
    }

    internal fun selectLocalWithQueue(
        liveQueue: () -> CastQueue?,
        onRestore: (CastQueue, Long) -> Unit,
    ): Job {
        preparingPodcast?.cancel()
        val stopEpoch = ++preemptEpoch
        stopPreemptEpoch++
        queueRevision++
        unreconciledPlayback = null
        clearPendingStop()
        return scope.launch {
            suspend fun runSelectLocal() {
                if (preemptEpoch != stopEpoch) return
                val current = mutable.value
                val target = current.activeTarget ?: return
                val handoff = try {
                    captureRemoteQueue(current, liveQueue())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!mutable.value.isUnavailable(target)) {
                        mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
                        return
                    }
                    null
                }
                if (!sendTransportAction(target, "stop", allowUnavailable = true, stillValid = { preemptEpoch == stopEpoch }) ||
                    preemptEpoch != stopEpoch ||
                    mutable.value.activeTarget?.targetKey != target.targetKey) return
                finishSelectLocal(handoff, onRestore)
            }
            if (outputMutex.tryLock()) {
                try {
                    runSelectLocal()
                } finally {
                    outputMutex.unlock()
                }
            } else if ((inFlightPlayTarget ?: inFlightSeekTarget)?.targetKey == mutable.value.activeTarget?.targetKey) {
                runSelectLocal()
            } else {
                outputMutex.withLock { runSelectLocal() }
            }
        }
    }

    private fun applyClearedQueueState(target: ActiveCastTarget) {
        snapshotEpoch++
        latestTargetStates.remove(target.targetKey)
        pausedSeekMs = null
        pendingHandoff = null
        musicEndHandled = false
        pendingManualTransition = null
        unreconciledPlayback = null
        clearPendingStop()
        mutable.update { current ->
            val stopped = current.activeState?.copy(state = "stopped", trackId = null, queueIndex = null, positionMs = 0L)
            current.copy(
                activeQueue = null,
                remoteTrack = null,
                podcastSessionId = null, unreachedPodcastBookmarkMs = null,
                activeState = stopped,
                recoveryState = null,
                queueCleared = true,
                explicitSeekMs = null,
                confirmedZeroTrackId = null,
                explicitStop = false,
                stopPending = false,
                clearedPlayback = when {
                    current.queueCleared -> current.clearedPlayback
                    current.activeState?.state == "stopped" -> null
                    else -> current.activeState?.takeIf { it.trackId != null } ?: current.recoveryState
                },
                states = current.states - target.targetKey + listOfNotNull(stopped).associateBy { it.targetId },
            )
        }
    }

    internal fun clearQueue(onClear: () -> Unit): Job {
        val revision = ++queueRevision
        val editRevision = queueEditRevision
        val stopEpoch = ++preemptEpoch
        stopPreemptEpoch++
        unreconciledPlayback = null
        clearPendingStop()
        return scope.launch {
            suspend fun runClear() {
                val stillValid = {
                    queueRevision == revision &&
                        queueEditRevision == editRevision &&
                        preemptEpoch == stopEpoch
                }
                if (!stillValid()) return
                val target = mutable.value.activeTarget
                if (target != null) {
                    if (!sendTransportAction(target, "stop", allowUnavailable = true, stillValid = stillValid) || !stillValid()) return
                    applyClearedQueueState(target)
                }
                onClear()
            }
            if (outputMutex.tryLock()) {
                try {
                    runClear()
                } finally {
                    outputMutex.unlock()
                }
            } else if ((inFlightPlayTarget ?: inFlightSeekTarget)?.targetKey == mutable.value.activeTarget?.targetKey) {
                runClear()
            } else {
                outputMutex.withLock { runClear() }
            }
        }
    }

    internal fun selectQueueItem(
        queue: List<Track?>, index: Int, positionMs: Long = 0L, entryIds: List<String> = emptyList(),
        entryStillPresent: (() -> Boolean)? = null,
        requestedMs: Long? = null,
        start: PodcastStart = PodcastStart.SELECT,
        positionKnown: Boolean = false,
        onCommitted: (() -> Unit)? = null,
    ): Boolean {
        val target = mutable.value.activeTarget ?: return false
        val eligible = CastQueue.fromLocal(queue, index, entryIds) ?: return true
        val revision = ++queueRevision
        val startPreemptEpoch = ++preemptEpoch
        clearPendingStop()
        val dispatchOwned = {
            queueRevision == revision &&
                preemptEpoch == startPreemptEpoch &&
                mutable.value.activeTarget?.targetKey == target.targetKey
        }
        val entryStillValid: () -> Boolean = { entryStillPresent?.invoke() != false }
        val stillValid = {
            dispatchOwned() && entryStillValid()
        }
        scope.launch {
            outputMutex.withLock {
                if (!dispatchOwned()) return@withLock
                if (!stillValid()) {
                    reconcileUnreconciledPlayback(target, dispatchOwned)
                    return@withLock
                }
                onPauseLocalPlayback()
                val started = playQueueOnTarget(
                    target = target,
                    queue = eligible,
                    positionMs = positionMs,
                    start = start,
                    requestedMs = requestedMs,
                    fallbackKnown = positionKnown,
                    stillValid = stillValid,
                    stillOwned = dispatchOwned,
                    entryStillValid = entryStillValid,
                    onCommitted = onCommitted,
                )
                if (!started && dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
            }
        }
        return true
    }

    private sealed interface CoordinatorPrepareResult {
        data class Ready(val session: PreparedPodcastSession?) : CoordinatorPrepareResult
        object Completed : CoordinatorPrepareResult
        object Aborted : CoordinatorPrepareResult
        object Reevaluate : CoordinatorPrepareResult
    }

    private sealed interface UnreconciledPlayback {
        val target: ActiveCastTarget
        val entryStillValid: () -> Boolean
        val stopEpochAtStart: Long
        val allowCleared: Boolean

        data class Queue(
            override val target: ActiveCastTarget,
            val queue: CastQueue,
            val initialPosition: Long,
            val windowOffset: Int,
            val windowSize: Int,
            val windowStartIndex: Int,
            val seekFailed: Boolean,
            val seekErrorCode: String?,
            val prepared: PreparedPodcastSession?,
            val automatic: Boolean,
            val before: CastPlaybackState?,
            val beforeReport: TargetStateRecord?,
            val localDlnaState: CastPlaybackState?,
            override val entryStillValid: () -> Boolean,
            val onCommitted: (() -> Unit)?,
            override val stopEpochAtStart: Long,
            override val allowCleared: Boolean = false,
        ) : UnreconciledPlayback

        data class Resume(
            override val target: ActiveCastTarget,
            val resumeQueue: CastQueue?,
            val episodeId: String?,
            val prepared: PreparedPodcastSession?,
            val pausedPositionMs: Long,
            val seekErrorCode: String? = null,
            val localDlnaState: CastPlaybackState? = null,
            override val entryStillValid: () -> Boolean,
            override val stopEpochAtStart: Long,
        ) : UnreconciledPlayback {
            override val allowCleared: Boolean get() = false
        }
    }

    /** Only explicit selections/seeks supply requestedMs. Renderer positions are offline fallbacks. */
    private suspend fun prepareDeferred(
        track: Track,
        fallback: Long,
        start: PodcastStart,
        requestedMs: Long?,
        fallbackKnown: Boolean = false,
        isAuto: Boolean = false,
        stillValid: (() -> Boolean)? = null,
    ): CoordinatorPrepareResult {
        val id = track.podcastEpisodeId ?: return CoordinatorPrepareResult.Ready(null)
        val progress = podcastProgress ?: return CoordinatorPrepareResult.Aborted
        val parentJob = kotlinx.coroutines.currentCoroutineContext()[Job]
        val prepareJob = Job(parentJob)
        preparingPodcast = prepareJob
        preparingPodcastIsAuto = isAuto
        preparingStillValid = stillValid
        autoAdvanceReevaluate = false
        val readingBookmark = if (mutable.value.activeTarget is ActiveCastTarget.LocalDlna &&
            (start == PodcastStart.RESUME || start == PodcastStart.HANDOFF)
        ) beginBusy(startingPlayback = true) else null
        return try {
            val prepared = kotlinx.coroutines.withContext(prepareJob) {
                val liveFallbackMs = fallback.takeIf { it > 0L || fallbackKnown }
                val metadataFallbackMs = track.podcast?.resumePositionMs?.takeIf { it > 0L }
                progress.prepareDeferred(
                    id = id,
                    title = track.title,
                    durationMs = track.durationMs,
                    requestedMs = requestedMs,
                    automatic = start == PodcastStart.AUTOMATIC,
                    fallbackMs = liveFallbackMs,
                    metadataFallbackMs = metadataFallbackMs,
                    explicitRestart = start == PodcastStart.SELECT && requestedMs == 0L,
                    start = start,
                )
            }
            when (prepared) {
                null -> CoordinatorPrepareResult.Aborted
                is DeferredPodcastPreparation.Completed -> CoordinatorPrepareResult.Completed
                is DeferredPodcastPreparation.Ready -> CoordinatorPrepareResult.Ready(prepared.session)
            }
        } catch (error: CancellationException) {
            if (isAuto && autoAdvanceReevaluate && parentJob?.isActive != false) {
                autoAdvanceReevaluate = false
                CoordinatorPrepareResult.Reevaluate
            } else if (parentJob?.isActive != false) {
                CoordinatorPrepareResult.Aborted
            } else {
                throw error
            }
        } catch (_: Exception) {
            progress.playbackProblem()
            CoordinatorPrepareResult.Aborted
        } finally {
            releaseBusy(readingBookmark)
            prepareJob.cancel()
            if (preparingPodcast === prepareJob) {
                preparingPodcast = null
                preparingPodcastIsAuto = false
                preparingStillValid = null
            }
        }
    }

    private suspend fun playQueueOnTarget(
        target: ActiveCastTarget,
        queue: CastQueue,
        positionMs: Long,
        start: PodcastStart = PodcastStart.SELECT,
        requestedMs: Long? = null,
        fallbackKnown: Boolean = false,
        pauseAfterStart: Boolean = false,
        stillValid: () -> Boolean = { true },
        stillOwned: () -> Boolean = stillValid,
        entryStillValid: () -> Boolean = { true },
        resolveDispatchQueue: (CastQueue) -> CastQueue = { it },
        onCommitted: (() -> Unit)? = null,
    ): Boolean {
        val track = queue.tracks[queue.index]
        return when (val prep = prepareDeferred(track, positionMs, start, requestedMs, fallbackKnown = fallbackKnown, stillValid = stillValid)) {
            CoordinatorPrepareResult.Aborted, CoordinatorPrepareResult.Reevaluate -> false
            CoordinatorPrepareResult.Completed -> {
                if (stillValid()) podcastProgress?.completed()
                false
            }
            is CoordinatorPrepareResult.Ready -> {
                if (!stillValid()) return false
                val dispatchQueue = resolveDispatchQueue(queue)
                val initialPosition = prep.session?.positionMs ?: positionMs.coerceAtLeast(0L)
                sendPreparedQueue(
                    target = target,
                    queue = dispatchQueue,
                    initialPosition = initialPosition,
                    prepared = prep.session,
                    pauseAfterStart = pauseAfterStart,
                    automatic = start == PodcastStart.AUTOMATIC,
                    stillValid = stillValid,
                    stillOwned = stillOwned,
                    entryStillValid = entryStillValid,
                    onCommitted = onCommitted,
                )
            }
        }
    }

    private suspend fun reconcileDiscardedPlayback(
        target: ActiveCastTarget,
        busyToken: Long,
        stillOwned: () -> Boolean,
    ) {
        if (!stillOwned()) return
        sendTransportAction(
            target = target,
            action = "stop",
            allowUnavailable = true,
            busyToken = busyToken,
            stillValid = stillOwned,
        )
    }

    private suspend fun handleDiscardedStartedPlayback(
        target: ActiveCastTarget,
        busyToken: Long,
        stillOwned: () -> Boolean,
        startStopEpoch: Long,
        unreconciled: UnreconciledPlayback,
    ) {
        if (stillOwned()) {
            unreconciledPlayback = null
            reconcileDiscardedPlayback(target, busyToken, stillOwned)
        } else if (
            stopPreemptEpoch == startStopEpoch &&
            mutable.value.activeTarget?.targetKey == target.targetKey &&
            (!mutable.value.queueCleared || unreconciled.allowCleared)
        ) {
            unreconciledPlayback = unreconciled
        } else {
            unreconciledPlayback = null
        }
    }

    private enum class ReconcileOutcome { NONE, COMMITTED, STOPPED }

    private suspend fun reconcileUnreconciledPlayback(
        target: ActiveCastTarget,
        stillOwned: () -> Boolean,
    ): ReconcileOutcome {
        if (!stillOwned()) return ReconcileOutcome.NONE
        val pending = unreconciledPlayback?.takeIf { it.target.targetKey == target.targetKey } ?: return ReconcileOutcome.NONE
        unreconciledPlayback = null
        fun stillReconcilable(item: UnreconciledPlayback) =
            stopPreemptEpoch == item.stopEpochAtStart &&
                mutable.value.activeTarget?.targetKey == target.targetKey &&
                (!mutable.value.queueCleared || item.allowCleared)
        if (!stillReconcilable(pending)) return ReconcileOutcome.NONE
        val busyToken = beginBusy(clearError = false)
        try {
            if (pending.entryStillValid()) {
                val commitStillValid = { stillOwned() && pending.entryStillValid() }
                val committed = when (pending) {
                    is UnreconciledPlayback.Queue -> commitStartedQueue(
                        target = target,
                        queue = pending.queue,
                        initialPosition = pending.initialPosition,
                        windowOffset = pending.windowOffset,
                        windowSize = pending.windowSize,
                        windowStartIndex = pending.windowStartIndex,
                        seekFailed = pending.seekFailed,
                        seekErrorCode = pending.seekErrorCode,
                        prepared = pending.prepared,
                        automatic = pending.automatic,
                        before = pending.before,
                        beforeReport = pending.beforeReport,
                        localDlnaState = pending.localDlnaState,
                        manualEntry = if (pending.automatic) null else PendingManualTransition(
                            pending.queue.tracks[pending.queue.index].id,
                            pending.queue.entryIds.getOrNull(pending.queue.index),
                        ),
                        busyToken = busyToken,
                        stillValid = commitStillValid,
                        onCommitted = pending.onCommitted,
                    )
                    is UnreconciledPlayback.Resume -> commitStartedResume(
                        target = target,
                        resumeQueue = pending.resumeQueue,
                        episodeId = pending.episodeId,
                        prepared = pending.prepared,
                        seekErrorCode = pending.seekErrorCode,
                        localDlnaState = pending.localDlnaState,
                        busyToken = busyToken,
                        stillValid = commitStillValid,
                    )
                }
                if (committed) return ReconcileOutcome.COMMITTED
                if (!stillOwned()) {
                    if (stillReconcilable(pending)) unreconciledPlayback = pending
                    return ReconcileOutcome.NONE
                }
            }
            if (!stillOwned()) {
                if (stillReconcilable(pending)) unreconciledPlayback = pending
                return ReconcileOutcome.NONE
            }
            reconcileDiscardedPlayback(target, busyToken, stillOwned)
            return ReconcileOutcome.STOPPED
        } finally {
            releaseBusy(busyToken)
        }
    }

    private suspend fun commitStartedQueue(
        target: ActiveCastTarget,
        queue: CastQueue,
        initialPosition: Long,
        windowOffset: Int,
        windowSize: Int,
        windowStartIndex: Int,
        seekFailed: Boolean,
        seekErrorCode: String?,
        prepared: PreparedPodcastSession?,
        automatic: Boolean,
        before: CastPlaybackState?,
        beforeReport: TargetStateRecord?,
        localDlnaState: CastPlaybackState?,
        manualEntry: PendingManualTransition?,
        busyToken: Long,
        stillValid: () -> Boolean,
        onCommitted: (() -> Unit)?,
    ): Boolean {
        if (!stillValid()) return false
        val track = queue.tracks[queue.index]
        val sessionId = when {
            prepared != null -> podcastProgress?.commitPrepared(prepared, stillValid)
            !track.isPodcast -> {
                podcastProgress?.leave()
                null
            }
            else -> track.podcastEpisodeId?.let { podcastProgress?.sessionId(it) }
        }
        if (!stillValid() || (prepared != null && podcastProgress != null && sessionId == null)) return false
        pausedSeekMs = null
        pendingHandoff = null
        musicEndHandled = false
        clearPendingStop()
        val warningCode = seekErrorCode?.takeIf { it in INITIAL_SEEK_WARNINGS }
            ?: mutable.value.errorCode?.takeIf { seekFailed && it in INITIAL_SEEK_WARNINGS }
        val warningMessage = warningCode?.let { AppLanguage.string(INITIAL_SEEK_WARNINGS.getValue(it)) }
        if (localDlnaState != null) {
            val currentRemote = mutable.value.states[target.targetKey]
            val fresherMatches = currentRemote != null &&
                currentRemote !== localDlnaState &&
                currentRemote.matchesCommitted(track.id, windowStartIndex, requirePlaying = true) &&
                currentRemote.hasPlaybackChangeFrom(before)
            if (currentRemote !== localDlnaState && !fresherMatches) {
                applyLocalDlnaState(localDlnaState)
            }
        }
        val fullSent = queue.copy(windowOffset = windowOffset, windowSize = windowSize)
        val latestReport = latestTargetStates[target.targetKey]
        val lastState = mutable.value.states[target.targetKey]
        val reported = lastState?.takeIf {
            it.matchesCommitted(track.id, windowStartIndex, seekFailed) &&
                (it.hasPlaybackChangeFrom(before) ||
                    (latestReport !== beforeReport && latestReport != null && !it.hasPlaybackChangeFrom(latestReport.state)))
        }
        if (reported != null && manualEntry != null && pendingManualTransition == manualEntry) {
            pendingManualTransition = null
        } else if (reported == null && manualEntry != null) {
            pendingManualTransition = manualEntry
        }
        val committed = reported ?: CastPlaybackState(
            nodeId = (target as? ActiveCastTarget.Bridge)?.device?.nodeId ?: DirectDlnaController.LOCAL_NODE_ID,
            deviceId = (target as? ActiveCastTarget.Bridge)?.device?.id ?: (target as ActiveCastTarget.LocalDlna).device.normalizedId,
            targetId = target.targetKey,
            state = if (seekFailed || track.bookClip != null) "playing" else "stopped",
            trackId = track.id,
            queueIndex = windowStartIndex,
            positionMs = if (seekFailed) 0L else initialPosition,
            durationMs = track.durationMs,
            volume = lastState?.volume,
            muted = lastState?.muted,
            error = warningCode.takeIf { seekFailed },
        )
        val bookmark = initialPosition.takeIf { track.isPodcast && seekFailed && it > committed.positionMs }
        latestTargetStates[target.targetKey] = TargetStateRecord(
            ++stateRevision, committed, awaitingConfirmation = reported == null && track.bookClip == null, before = before,
        )
        finishBusy(busyToken) { current ->
            current.copy(
                // Never associate the previous episode's paused/ended snapshot with a fresh session.
                activeState = reported ?: when {
                    seekFailed || track.bookClip != null -> committed
                    track.isPodcast -> null
                    else -> current.activeState
                },
                activeQueue = fullSent,
                podcastSessionId = sessionId,
                states = if ((seekFailed || track.bookClip != null) && reported == null) current.states + (target.targetKey to committed) else current.states,
                recoveryState = if (bookmark != null) committed.copy(positionMs = bookmark) else committed,
                unreachedPodcastBookmarkMs = bookmark,
                queueCleared = false, clearedPlayback = null,
                explicitSeekMs = null,
                confirmedZeroTrackId = null,
                explicitStop = false,
                stopPending = false,
                lastTransitionAutomatic = automatic,
                error = if (seekFailed && warningMessage != null) warningMessage else current.error,
                errorCode = if (seekFailed && warningCode != null) warningCode else current.errorCode,
            )
        }
        onCommitted?.invoke()
        return true
    }

    private suspend fun commitStartedResume(
        target: ActiveCastTarget,
        resumeQueue: CastQueue?,
        episodeId: String?,
        prepared: PreparedPodcastSession?,
        seekErrorCode: String?,
        localDlnaState: CastPlaybackState?,
        busyToken: Long,
        stillValid: () -> Boolean,
    ): Boolean {
        if (!stillValid()) return false
        val sessionId = prepared?.let { podcastProgress?.commitPrepared(it, stillValid) }
        if (!stillValid() || (prepared != null && podcastProgress != null && sessionId == null)) return false
        pausedSeekMs = null
        musicEndHandled = false
        clearPendingStop()
        val warningCode = seekErrorCode?.takeIf { it in INITIAL_SEEK_WARNINGS }
        val warningMessage = warningCode?.let { AppLanguage.string(INITIAL_SEEK_WARNINGS.getValue(it)) }
        if (target is ActiveCastTarget.Bridge && mutable.value.bookTrack != null) {
            val current = mutable.value.activeState
            if (current != null) applyBridgeDeviceState(current.copy(
                state = "playing", error = warningCode, positionMs = if (warningCode == null) current.positionMs else 0L,
            ))
        }
        if (localDlnaState != null && mutable.value.states[target.targetKey] !== localDlnaState) {
            applyLocalDlnaState(localDlnaState)
        }
        if (episodeId != null) {
            finishBusy(busyToken) {
                val bookmark = prepared?.positionMs?.takeIf { position ->
                    warningCode != null && position > (it.activeState?.positionMs ?: 0L)
                }
                it.copy(
                    activeQueue = resumeQueue,
                    podcastSessionId = sessionId ?: it.podcastSessionId,
                    unreachedPodcastBookmarkMs = bookmark,
                    recoveryState = if (bookmark == null) it.recoveryState else it.recoveryState?.copy(positionMs = bookmark),
                    explicitSeekMs = null,
                    explicitStop = false,
                    stopPending = false,
                    lastTransitionAutomatic = false,
                    error = warningMessage ?: it.error,
                    errorCode = warningCode ?: it.errorCode,
                )
            }
        } else {
            finishBusy(busyToken) {
                it.copy(
                    explicitStop = false,
                    stopPending = false,
                    error = warningMessage ?: it.error,
                    errorCode = warningCode ?: it.errorCode,
                )
            }
        }
        return true
    }

    private suspend fun sendPreparedQueue(
        target: ActiveCastTarget,
        queue: CastQueue,
        initialPosition: Long,
        prepared: PreparedPodcastSession? = null,
        pauseAfterStart: Boolean = false,
        automatic: Boolean = false,
        stillValid: () -> Boolean = { true },
        stillOwned: () -> Boolean = stillValid,
        entryStillValid: () -> Boolean = { true },
        onCommitted: (() -> Unit)? = null,
    ): Boolean {
        if (!stillValid()) return false
        val startStopEpoch = stopPreemptEpoch
        val startedWhileCleared = mutable.value.queueCleared
        val before = mutable.value.states[target.targetKey]
        val beforeReport = latestTargetStates[target.targetKey]
        val track = queue.tracks[queue.index]
        val manualEntry = if (automatic) null else PendingManualTransition(track.id, queue.entryIds.getOrNull(queue.index))
        if (manualEntry != null) pendingManualTransition = manualEntry
        var seekFailed = false
        var seekErrorCode: String? = null
        var localDlnaState: CastPlaybackState? = null
        var windowOffset = 0
        var windowSize = queue.tracks.size
        var windowStartIndex = queue.index
        inFlightPlayTarget = target
        val busyToken = beginBusy(startingPlayback = true)
        try {
            val deviceStarted = when (target) {
                is ActiveCastTarget.Bridge -> {
                    windowOffset = castBridgeWindowOffset(queue.tracks.size, queue.index)
                    val windowTracks = queue.tracks.drop(windowOffset).take(MUSIC_QUEUE_LIMIT)
                    windowSize = windowTracks.size
                    windowStartIndex = queue.index - windowOffset
                    val outcome = dispatchBridgeCommandOutcome(
                        CastCommandRequest(
                            nodeId = target.device.nodeId,
                            deviceId = target.device.id,
                            action = "play_queue",
                            trackIds = windowTracks.map { it.id },
                            startIndex = windowStartIndex,
                            positionMs = initialPosition,
                        ),
                        busyToken = busyToken,
                        stillValid = stillValid,
                    )
                    seekFailed = outcome.result == BridgeCommandResult.STARTED_WITHOUT_SEEK
                    seekErrorCode = outcome.seekErrorCode
                    outcome.result == BridgeCommandResult.APPLIED || outcome.result == BridgeCommandResult.STARTED_WITHOUT_SEEK
                }
                is ActiveCastTarget.LocalDlna -> {
                    val updated = runDirectStart(busyToken, stillValid, queue, retry = {
                        // The local queue still belongs to the previous item until the speaker confirms Play.
                        if (track.bookClip != null) playBook(target, track, initialPosition, !pauseAfterStart)
                        else selectQueueItem(
                            queue.tracks, queue.index, initialPosition, queue.entryIds, entryStillValid,
                            requestedMs = initialPosition, start = PodcastStart.RESUME, positionKnown = true,
                            onCommitted = onCommitted,
                        )
                    }) {
                        dlnaController.playQueue(target.device, queue.tracks, queue.index, initialPosition, pauseAfterStart, ::proxySourceFor)
                    }
                    // Keep the initial book load busy through Pause. Publishing a playing
                    // chapter between the two commands would create a spurious checkpoint.
                    localDlnaState = if (updated != null && pauseAfterStart && stillValid()) {
                        runDirectActionState(busyToken, stillValid) { dlnaController.pause(target.device) } ?: updated
                    } else updated
                    val warning = updated?.error?.takeIf { it in INITIAL_SEEK_WARNINGS }
                    if (warning != null) {
                        seekFailed = true
                        seekErrorCode = warning
                    }
                    updated != null
                }
            }
            if (!deviceStarted) {
                if (manualEntry != null && pendingManualTransition == manualEntry) pendingManualTransition = null
                return false
            }
            val fullSent = queue.copy(windowOffset = windowOffset, windowSize = windowSize)
            val pendingQueue = UnreconciledPlayback.Queue(
                target = target,
                queue = fullSent,
                initialPosition = initialPosition,
                windowOffset = windowOffset,
                windowSize = windowSize,
                windowStartIndex = windowStartIndex,
                seekFailed = seekFailed,
                seekErrorCode = seekErrorCode,
                prepared = prepared,
                automatic = automatic,
                before = before,
                beforeReport = beforeReport,
                localDlnaState = localDlnaState,
                entryStillValid = entryStillValid,
                onCommitted = onCommitted,
                stopEpochAtStart = startStopEpoch,
                allowCleared = startedWhileCleared,
            )
            if (stillValid()) {
                unreconciledPlayback = null
                if (commitStartedQueue(
                        target = target,
                        queue = fullSent,
                        initialPosition = initialPosition,
                        windowOffset = windowOffset,
                        windowSize = windowSize,
                        windowStartIndex = windowStartIndex,
                        seekFailed = seekFailed,
                        seekErrorCode = seekErrorCode,
                        prepared = prepared,
                        automatic = automatic,
                        before = before,
                        beforeReport = beforeReport,
                        localDlnaState = localDlnaState,
                        manualEntry = manualEntry,
                        busyToken = busyToken,
                        stillValid = stillValid,
                        onCommitted = onCommitted,
                    )
                ) {
                    return true
                }
            }
            if (manualEntry != null && pendingManualTransition == manualEntry) pendingManualTransition = null
            handleDiscardedStartedPlayback(
                target = target,
                busyToken = busyToken,
                stillOwned = stillOwned,
                startStopEpoch = startStopEpoch,
                unreconciled = pendingQueue,
            )
            return false
        } finally {
            if (inFlightPlayTarget?.targetKey == target.targetKey) inFlightPlayTarget = null
            releaseBusy(busyToken)
        }
    }

    fun toggle(queueTracks: List<Track?>, activeIndex: Int, positionMs: Long, entryIds: List<String> = emptyList()) {
        val current = mutable.value
        val playing = current.activeState?.state in listOf("playing", "buffering")
        if (!playing && current.retryStart != null) return retryStart(current.retryStart)
        setPlaying(!playing, queueTracks, activeIndex, positionMs, entryIds)
    }

    internal fun setPlaying(
        playing: Boolean, queueTracks: List<Track?>, activeIndex: Int, positionMs: Long, entryIds: List<String> = emptyList(),
        onStarting: (() -> (() -> Boolean))? = null,
    ) {
        val initial = mutable.value
        val target = initial.activeTarget ?: return
        if (playing && initial.waitingForDirectStart) return
        if (playing && pendingHandoff != null) {
            val entryStillPresent = onStarting?.invoke()
            val revision = ++queueRevision
            clearPendingStop()
            scope.launch {
                outputMutex.withLock {
                    val startPreemptEpoch = preemptEpoch
                    val dispatchOwned = {
                        queueRevision == revision &&
                            preemptEpoch == startPreemptEpoch &&
                            mutable.value.activeTarget?.targetKey == target.targetKey &&
                            !mutable.value.queueCleared
                    }
                    val entryStillValid: () -> Boolean = { entryStillPresent?.invoke() != false }
                    val stillValid = {
                        dispatchOwned() &&
                            pendingHandoff != null &&
                            entryStillValid()
                    }
                    if (!dispatchOwned()) return@withLock
                    if (!stillValid()) {
                        reconcileUnreconciledPlayback(target, dispatchOwned)
                        return@withLock
                    }
                    val handoff = captureRemoteQueue(mutable.value, CastQueue.fromLocal(queueTracks, activeIndex, entryIds))
                    if (handoff != null) {
                        val started = playQueueOnTarget(
                            target = target,
                            queue = handoff.queue,
                            positionMs = handoff.positionMs,
                            start = PodcastStart.HANDOFF,
                            fallbackKnown = handoff.positionKnown,
                            stillValid = stillValid,
                            stillOwned = dispatchOwned,
                            entryStillValid = entryStillValid,
                        )
                        if (!started && dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
                    } else if (dispatchOwned()) {
                        reconcileUnreconciledPlayback(target, dispatchOwned)
                    }
                }
            }
            return
        }
        when {
            !playing -> pauseRemote()
            initial.activeState?.state == "paused" -> {
                val paused = initial.activeState
                val pausedQueue = initial.activeQueue
                val entryStillPresent = onStarting?.invoke()
                val revision = ++queueRevision
                val startPreemptEpoch = ++preemptEpoch
                clearPendingStop()
                val dispatchOwned = {
                    queueRevision == revision &&
                        preemptEpoch == startPreemptEpoch &&
                        mutable.value.activeTarget?.targetKey == target.targetKey &&
                        !mutable.value.queueCleared
                }
                val entryStillValid: () -> Boolean = { entryStillPresent?.invoke() != false }
                val stillValid = {
                    dispatchOwned() && entryStillValid()
                }
                scope.launch {
                    outputMutex.withLock {
                        val current = mutable.value
                        if (!dispatchOwned()) return@withLock
                        if (!stillValid()) {
                            reconcileUnreconciledPlayback(target, dispatchOwned)
                            return@withLock
                        }
                        val queue = current.activeQueue ?: pausedQueue ?: CastQueue.fromLocal(queueTracks, activeIndex, entryIds)
                        val resumeQueue = deriveLiveQueue(
                            queue?.reported(paused),
                            liveQueueProvider() ?: CastQueue.fromLocal(queueTracks, activeIndex, entryIds),
                        )?.takeIf { it.index >= 0 }
                            ?: current.remoteTrack?.takeIf { it.isPodcast && it.id == paused.trackId }?.let { CastQueue(listOf(it), 0) }
                        val id = podcastEpisodeId(paused.trackId)
                        var prepared: PreparedPodcastSession? = null
                        val resumeMs = current.unreachedPodcastBookmarkMs ?: paused.positionMs
                        val pausedKnown = resumeMs > 0L ||
                            current.explicitSeekMs == 0L ||
                            current.confirmedZeroTrackId == paused.trackId ||
                            pausedSeekMs == 0L
                        val position = if (id == null) paused.positionMs else {
                            val track = resumeQueue?.let { it.tracks[it.index] } ?: run {
                                if (dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
                                return@withLock
                            }
                            when (val prep = prepareDeferred(track, resumeMs, PodcastStart.RESUME, pausedSeekMs, fallbackKnown = pausedKnown, stillValid = stillValid)) {
                                CoordinatorPrepareResult.Aborted, CoordinatorPrepareResult.Reevaluate -> {
                                    if (dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
                                    return@withLock
                                }
                                CoordinatorPrepareResult.Completed -> {
                                    if (stillValid()) podcastProgress?.completed()
                                    if (dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
                                    return@withLock
                                }
                                is CoordinatorPrepareResult.Ready -> {
                                    prepared = prep.session
                                    prep.session?.positionMs ?: paused.positionMs
                                }
                            }
                        }
                        val latest = mutable.value.activeState ?: run {
                            if (dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
                            return@withLock
                        }
                        if (!stillValid() || (id != null && latest.trackId != paused.trackId) ||
                            latest.state !in listOf("paused", "stopped")) {
                            if (dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
                            return@withLock
                        }
                        if (latest.state == "paused" && (id == null || kotlin.math.abs(position - latest.positionMs) < 1_000L)) {
                            val startStopEpoch = stopPreemptEpoch
                            var seekErrorCode: String? = null
                            var localDlnaState: CastPlaybackState? = null
                            val busyToken = beginBusy(startingPlayback = true)
                            try {
                                val resumed = when (target) {
                                    is ActiveCastTarget.Bridge -> {
                                        val outcome = sendTransportActionOutcome(target, "resume", busyToken = busyToken, stillValid = stillValid)
                                        seekErrorCode = outcome.seekErrorCode
                                        outcome.result != BridgeCommandResult.FAILED
                                    }
                                    is ActiveCastTarget.LocalDlna -> {
                                        val updated = runDirectStart(busyToken, stillValid, resumeQueue, retry = {
                                            setPlaying(true, queueTracks, activeIndex, position, entryIds, onStarting)
                                        }) {
                                            dlnaController.resume(target.device)
                                        }
                                        localDlnaState = updated
                                        seekErrorCode = updated?.error?.takeIf { it in INITIAL_SEEK_WARNINGS }
                                        updated != null
                                    }
                                }
                                if (resumed) {
                                    val pendingResume = UnreconciledPlayback.Resume(
                                        target = target,
                                        resumeQueue = resumeQueue,
                                        episodeId = id,
                                        prepared = prepared,
                                        pausedPositionMs = paused.positionMs,
                                        seekErrorCode = seekErrorCode,
                                        localDlnaState = localDlnaState,
                                        entryStillValid = entryStillValid,
                                        stopEpochAtStart = startStopEpoch,
                                    )
                                    if (stillValid()) {
                                        unreconciledPlayback = null
                                        if (commitStartedResume(
                                                target = target,
                                                resumeQueue = resumeQueue,
                                                episodeId = id,
                                                prepared = prepared,
                                                seekErrorCode = seekErrorCode,
                                                localDlnaState = localDlnaState,
                                                busyToken = busyToken,
                                                stillValid = stillValid,
                                            )
                                        ) {
                                            return@withLock
                                        }
                                    }
                                    handleDiscardedStartedPlayback(
                                        target = target,
                                        busyToken = busyToken,
                                        stillOwned = dispatchOwned,
                                        startStopEpoch = startStopEpoch,
                                        unreconciled = pendingResume,
                                    )
                                    return@withLock
                                }
                            } finally {
                                releaseBusy(busyToken)
                            }
                            // Direct DLNA already retried Play with its current URI under one command budget.
                            if (!stillValid() || target is ActiveCastTarget.LocalDlna) {
                                if (dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
                                return@withLock
                            }
                        }
                        if (resumeQueue != null && stillValid()) {
                            val started = sendPreparedQueue(
                                target,
                                resumeQueue,
                                position,
                                prepared = prepared,
                                automatic = false,
                                stillValid = stillValid,
                                stillOwned = dispatchOwned,
                                entryStillValid = entryStillValid,
                            )
                            if (!started && dispatchOwned()) reconcileUnreconciledPlayback(target, dispatchOwned)
                        } else if (dispatchOwned()) {
                            reconcileUnreconciledPlayback(target, dispatchOwned)
                        }
                    }
                }
            }
            initial.activeState?.state in listOf("playing", "buffering") -> Unit
            else -> if (queueTracks.getOrNull(activeIndex) != null) {
                val resume = initial.recoveryState?.takeIf {
                    initial.activeState?.state == "stopped" && it.trackId == queueTracks[activeIndex]?.id
                }
                val resumeKnown = resume != null && (
                    resume.positionMs > 0L ||
                        initial.confirmedZeroTrackId == resume.trackId
                    )
                selectQueueItem(queueTracks, activeIndex, resume?.positionMs ?: positionMs, entryIds, onStarting?.invoke(),
                    start = PodcastStart.RESUME, positionKnown = resumeKnown)
            }
        }
    }

    internal fun seekFromMediaSession(command: Int, positionMs: Long): Boolean {
        if (!mutable.value.isCasting) return false
        when (command) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> step(1)
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> step(-1)
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD -> seek(positionMs)
            else -> return false
        }
        return true
    }

    internal fun stopFromMediaSession(): Boolean {
        val initial = mutable.value
        val target = initial.activeTarget ?: return false
        val revision = ++queueRevision
        val stopEpoch = ++preemptEpoch
        stopPreemptEpoch++
        unreconciledPlayback = null
        val stopToken = ++stopCommandToken
        val pending: PendingExplicitStop?
        synchronized(stopLock) {
            val oldPending = pendingExplicitStop
            val previousPending = oldPending?.takeIf {
                it.targetKey == target.targetKey && it.sessionId == initial.podcastSessionId
            }
            val confirmable = !initial.isUnavailable(target) && (
                previousPending != null ||
                    initial.activeState?.state in listOf("playing", "paused", "buffering")
                )
            val activeTrack = initial.activeQueue?.let { it.tracks.getOrNull(it.index) }
            val resolvedTrackId = previousPending?.trackId
                ?: initial.activeState?.trackId
                ?: activeTrack?.id
            val fallbackPositionMs = initial.activeState?.positionMs?.takeIf { it > 0L }
                ?: initial.recoveryState?.positionMs?.takeIf { it > 0L }
                ?: previousPending?.fallbackPositionMs
                ?: 0L
            val fallbackDurationMs = initial.activeState?.durationMs?.takeIf { it > 0L }
                ?: initial.recoveryState?.durationMs?.takeIf { it > 0L }
                ?: activeTrack?.durationMs?.takeIf { it > 0L }
                ?: previousPending?.fallbackDurationMs
                ?: 0L
            val allowZeroPosition = previousPending?.allowZeroPosition == true ||
                initial.explicitSeekMs == 0L ||
                (resolvedTrackId != null && initial.confirmedZeroTrackId == resolvedTrackId)
            val inheritedObserved = if (confirmable) previousPending?.observedStopped else null
            val uninheritedObserved = oldPending?.observedStopped?.takeIf { it !== inheritedObserved }
            val flush = uninheritedObserved?.toFlush(++stopFlushId)
            pending = if (confirmable) {
                PendingExplicitStop(
                    token = stopToken,
                    targetKey = target.targetKey,
                    trackId = resolvedTrackId,
                    sessionId = initial.podcastSessionId,
                    fallbackPositionMs = fallbackPositionMs,
                    fallbackDurationMs = fallbackDurationMs,
                    allowZeroPosition = allowZeroPosition,
                    observedStopped = inheritedObserved,
                )
            } else null
            pendingExplicitStop = pending
            if (uninheritedObserved != null) oldPending.observedStopped = null
            mutable.update { cur ->
                val withFlush = if (flush != null) cur.copy(pendingStopProgressFlush = flush) else cur
                if (withFlush.activeTarget?.targetKey != target.targetKey) withFlush
                else withFlush.copy(stopPending = pending != null, explicitStop = false)
            }
        }
        val stillValid = { preemptEpoch == stopEpoch && queueRevision == revision }
        scope.launch {
            val needsWire = when (target) {
                is ActiveCastTarget.Bridge -> !mutable.value.isUnavailable(target)
                is ActiveCastTarget.LocalDlna -> true
            }
            val busyToken = if (needsWire) beginBusy(clearError = true) else null
            var confirmed = false
            try {
                confirmed = when (target) {
                    is ActiveCastTarget.Bridge -> sendTransportActionResult(
                        target,
                        "stop",
                        allowUnavailable = true,
                        busyToken = busyToken,
                        stillValid = stillValid,
                    ) == BridgeCommandResult.APPLIED
                    is ActiveCastTarget.LocalDlna -> {
                        var confirmedOnWire = pending != null
                        val ok = runDirectAction(busyToken = busyToken, stillValid = stillValid) {
                            val current = mutable.value
                            val discovered = current.allLocalDevices.firstOrNull { it.normalizedId == target.device.normalizedId }
                            when {
                                current.isUnavailable(target) -> {
                                    confirmedOnWire = false
                                    dlnaController.stop(target.device, offline = true)
                                }
                                discovered == null -> try {
                                    dlnaController.stop(target.device, timeoutMs = 2_000L)
                                } catch (_: DlnaConnectionException) {
                                    confirmedOnWire = false
                                    dlnaController.stop(target.device, offline = true)
                                }
                                else -> dlnaController.stop(discovered)
                            }
                        }
                        ok && confirmedOnWire
                    }
                }
            } finally {
                synchronized(stopLock) {
                    val ownsPending = pending != null && pendingExplicitStop?.token == stopToken
                    val consumedObserved = if (ownsPending) {
                        pendingExplicitStop = null
                        pending.observedStopped.also { pending.observedStopped = null }
                    } else null
                    val stillCurrent = stillValid()
                    if (stillCurrent && confirmed && ownsPending) {
                        var synthesizedStopped: CastPlaybackState? = null
                        finishBusy(busyToken) { cur ->
                            synthesizedStopped = null
                            if (cur.activeTarget?.targetKey != target.targetKey) cur
                            else {
                                val prev = cur.activeState
                                val sameSession = !cur.queueCleared && cur.podcastSessionId == pending.sessionId
                                val matchesTrack = prev != null &&
                                    (prev.trackId == null || pending.trackId == null || prev.trackId == pending.trackId)
                                when {
                                    sameSession && matchesTrack &&
                                        prev.state in listOf("playing", "paused", "buffering") -> {
                                        val stopped = prev.copy(state = "stopped", queueIndex = null, stopReason = null)
                                        synthesizedStopped = stopped
                                        cur.copy(states = cur.states + (target.targetKey to stopped))
                                            .withActivePlayback(stopped, explicitStop = true, stopPending = false)
                                    }
                                    sameSession && matchesTrack &&
                                        prev.state == "stopped" && prev.stopReason != "ended" -> {
                                        cur.copy(explicitStop = true, stopPending = false)
                                    }
                                    else -> cur.copy(stopPending = false, explicitStop = false)
                                }
                            }
                        }
                        synthesizedStopped?.let { stopped ->
                            latestTargetStates[target.targetKey] =
                                TargetStateRecord(++stateRevision, stopped, awaitingConfirmation = false)
                        }
                    } else if (stillCurrent) {
                        val flush = consumedObserved?.toFlush(++stopFlushId)
                        finishBusy(busyToken) { cur ->
                            if (cur.activeTarget?.targetKey != target.targetKey) {
                                if (flush != null) cur.copy(pendingStopProgressFlush = flush) else cur
                            } else {
                                cur.copy(
                                    stopPending = false,
                                    explicitStop = false,
                                    pendingStopProgressFlush = flush ?: cur.pendingStopProgressFlush,
                                )
                            }
                        }
                    } else if (ownsPending) {
                        val flush = consumedObserved?.toFlush(++stopFlushId)
                        finishBusy(busyToken) { cur ->
                            if (!cur.stopPending && flush == null) cur
                            else cur.copy(
                                stopPending = false,
                                pendingStopProgressFlush = flush ?: cur.pendingStopProgressFlush,
                            )
                        }
                    } else {
                        releaseBusy(busyToken)
                    }
                }
            }
        }
        return true
    }

    internal fun pauseRemote() {
        val target = mutable.value.activeTarget ?: return
        preemptEpoch++
        stopPreemptEpoch++
        queueRevision++
        unreconciledPlayback = null
        clearPendingStop()
        scope.launch { sendTransportAction(target, "pause") }
    }

    fun seek(positionMs: Long) {
        val initial = mutable.value
        val target = initial.activeTarget ?: return
        val playback = initial.activeState
        val clamped = positionMs.coerceAtLeast(0L)
        val expectedTrackId = playback?.trackId ?: initial.activeQueue?.let { it.tracks.getOrNull(it.index)?.id }
        val expectedSessionId = initial.podcastSessionId
        val revision = if (playback?.state == "paused" && podcastEpisodeId(playback.trackId) != null) {
            pausedSeekMs = null
            ++queueRevision
        } else null
        clearPendingStop()
        val startPreemptEpoch = preemptEpoch
        val seekOwned = {
            preemptEpoch == startPreemptEpoch &&
                (revision == null || queueRevision == revision) &&
                mutable.value.activeTarget?.targetKey == target.targetKey &&
                !mutable.value.queueCleared
        }
        scope.launch {
            outputMutex.withLock {
                if (!seekOwned()) return@withLock
                val outcome = reconcileUnreconciledPlayback(target, seekOwned)
                if (outcome == ReconcileOutcome.STOPPED || !seekOwned()) return@withLock
                val current = mutable.value
                val currentQueueTrackId = current.activeQueue?.let { it.tracks.getOrNull(it.index)?.id }
                val currentTrackId = current.activeState?.trackId
                    ?: currentQueueTrackId
                    ?: current.recoveryState?.trackId
                val switchedTrack = expectedTrackId != null && (
                    (currentTrackId != null && currentTrackId != expectedTrackId) ||
                        (currentQueueTrackId != null && currentQueueTrackId != expectedTrackId)
                    )
                val switchedSession = expectedSessionId != null && current.podcastSessionId != expectedSessionId
                if (switchedTrack || switchedSession) return@withLock
                inFlightSeekTarget = target
                val busyToken = beginBusy(clearError = true)
                try {
                    val ok = when (target) {
                        is ActiveCastTarget.Bridge -> dispatchBridgeCommand(
                            CastCommandRequest(
                                nodeId = target.device.nodeId,
                                deviceId = target.device.id,
                                action = "seek",
                                positionMs = clamped,
                            ),
                            busyToken = busyToken,
                            stillValid = seekOwned,
                        ) != BridgeCommandResult.FAILED
                        is ActiveCastTarget.LocalDlna -> runDirectActionState(busyToken, seekOwned, seeking = true) {
                            dlnaController.seek(target.device, clamped)
                        } != null
                    }
                    if (!ok || !seekOwned()) {
                        if (seekOwned()) pausedSeekMs = null
                        return@withLock
                    }
                    val latest = mutable.value
                    val latestState = latest.activeState
                    val activeTrack = latest.activeQueue?.let { it.tracks.getOrNull(it.index) }
                    val latestTrackId = latestState?.trackId ?: activeTrack?.id ?: latest.recoveryState?.trackId
                    val matchesExpected = (expectedTrackId == null || (
                        (latestState?.trackId == null || latestState.trackId == expectedTrackId) &&
                            (activeTrack == null || activeTrack.id == expectedTrackId) &&
                            latestTrackId == expectedTrackId
                        )) && (expectedSessionId == null || latest.podcastSessionId == expectedSessionId)
                    if (!matchesExpected) return@withLock
                    val sameEpisode = latestState?.trackId != null &&
                        (expectedTrackId == null || latestState.trackId == expectedTrackId)
                    val confirmedTrackId = latestTrackId
                    val episodeId = podcastEpisodeId(latestState?.trackId) ?: activeTrack?.podcastEpisodeId
                    if (sameEpisode && latestState.state == "paused" && episodeId != null) {
                        pausedSeekMs = clamped
                    }
                    if (target is ActiveCastTarget.Bridge && sameEpisode) {
                        val updatedState = latestState.copy(positionMs = clamped)
                        latestTargetStates[target.targetKey] = TargetStateRecord(++stateRevision, updatedState, awaitingConfirmation = false)
                        finishBusy(busyToken) { cur ->
                            if (cur.activeTarget?.targetKey != target.targetKey) cur
                            else cur.copy(
                                activeState = updatedState,
                                recoveryState = updatedState,
                                states = cur.states + (target.targetKey to updatedState),
                                explicitSeekMs = clamped, unreachedPodcastBookmarkMs = null,
                                confirmedZeroTrackId = if (clamped == 0L) latestState.trackId else null,
                                explicitStop = false,
                                stopPending = false,
                            )
                        }
                    } else {
                        if (target is ActiveCastTarget.Bridge && confirmedTrackId != null) {
                            synchronized(stopLock) {
                                val existing = latestTargetStates[target.targetKey]
                                if (existing != null && existing.awaitingConfirmation && existing.state.trackId == confirmedTrackId) {
                                    latestTargetStates[target.targetKey] = existing.copy(
                                        revision = ++stateRevision,
                                        state = existing.state.copy(positionMs = clamped),
                                    )
                                }
                            }
                        }
                        finishBusy(busyToken) { cur ->
                            if (cur.activeTarget?.targetKey != target.targetKey) cur
                            else cur.copy(
                                recoveryState = if (confirmedTrackId != null && cur.recoveryState?.trackId == confirmedTrackId) {
                                    cur.recoveryState.copy(positionMs = clamped)
                                } else cur.recoveryState,
                                explicitSeekMs = clamped, unreachedPodcastBookmarkMs = null,
                                confirmedZeroTrackId = if (clamped == 0L && confirmedTrackId != null) confirmedTrackId else null,
                                explicitStop = false,
                                stopPending = false,
                            )
                        }
                    }
                    if (episodeId != null) {
                        val sessionId = mutable.value.podcastSessionId
                        if (sessionId != null && podcastProgress?.sessionId(episodeId) == sessionId) {
                            val durationMs = latestState?.durationMs?.takeIf { it > 0L } ?: activeTrack?.durationMs ?: 0L
                            podcastProgress.checkpoint(episodeId, clamped, durationMs, "seek", force = true)
                        }
                    }
                } finally {
                    if (inFlightSeekTarget?.targetKey == target.targetKey) inFlightSeekTarget = null
                    releaseBusy(busyToken)
                }
            }
        }
    }

    private fun effectiveActiveQueue(current: CastUiState, playback: CastPlaybackState? = null): CastQueue? =
        deriveLiveQueue(if (playback != null) current.activeQueue?.reported(playback) else current.activeQueue, liveQueueProvider())

    private fun advanceAutomatically(target: ActiveCastTarget, queue: CastQueue, startIndex: Int) {
        val revision = ++queueRevision
        val startPreemptEpoch = ++preemptEpoch
        clearPendingStop()
        val autoStillValid = {
            queueRevision == revision &&
                preemptEpoch == startPreemptEpoch &&
                mutable.value.activeTarget?.targetKey == target.targetKey &&
                !mutable.value.queueCleared
        }
        val originTrackId = queue.tracks.getOrNull(queue.index)?.id
        val originEntryId = queue.entryIds.getOrNull(queue.index)
        val initialOffset = (startIndex - queue.index - 1).coerceAtLeast(0)
        scope.launch {
            outputMutex.withLock {
                var currentQueue = queue
                var firstIteration = true
                val skippedCompletedEntries = HashSet<String>()
                val skippedCompletedTrackIds = HashSet<String>()
                var skippedCompleted = false

                fun resolveAnchorIndex(live: CastQueue): Int {
                    if (originEntryId != null && live.entryIds.isNotEmpty()) {
                        val idx = live.entryIds.indexOf(originEntryId)
                        if (idx >= 0) return idx
                    }
                    if (originTrackId != null) {
                        if (live.tracks.getOrNull(live.index)?.id == originTrackId) return live.index
                        val idx = live.tracks.indexOfFirst { it.id == originTrackId }
                        if (idx >= 0) return idx
                    }
                    return live.index
                }

                fun firstEligibleIndex(live: CastQueue, applyInitialOffset: Boolean = false): Int {
                    val anchor = resolveAnchorIndex(live)
                    val startAfter = if (applyInitialOffset && anchor >= 0) anchor + initialOffset else anchor
                    return live.firstEligibleCandidateIndex(skippedCompletedEntries, skippedCompletedTrackIds, startAfter)
                }

                fun matchesCandidate(live: CastQueue, idx: Int, trackId: String, entryId: String?): Boolean {
                    if (idx !in live.tracks.indices || live.tracks[idx].id != trackId) return false
                    if (entryId == null) return true
                    val liveEntryId = live.entryIds.getOrNull(idx)
                    return liveEntryId == null || liveEntryId == entryId
                }

                while (true) {
                    if (!autoStillValid()) return@withLock
                    val latestBefore = effectiveActiveQueue(mutable.value)
                    if (latestBefore != null && latestBefore.index >= 0) {
                        currentQueue = latestBefore
                    }
                    val candidateIndex = firstEligibleIndex(currentQueue, applyInitialOffset = firstIteration)
                    firstIteration = false
                    if (candidateIndex < 0) break
                    val candidate = currentQueue.tracks[candidateIndex]
                    val candidateEntryId = currentQueue.entryIds.getOrNull(candidateIndex)
                    val candidateEntryStillValid: () -> Boolean = {
                        val live = effectiveActiveQueue(mutable.value)
                        live == null || matchesCandidate(live, firstEligibleIndex(live), candidate.id, candidateEntryId)
                    }
                    val candidateStillFirst = {
                        autoStillValid() && candidateEntryStillValid()
                    }
                    if (!candidate.isPodcast) {
                        val sent = sendPreparedQueue(
                            target = target,
                            queue = currentQueue.copy(index = candidateIndex),
                            initialPosition = 0L,
                            prepared = null,
                            automatic = true,
                            stillValid = candidateStillFirst,
                            stillOwned = autoStillValid,
                            entryStillValid = candidateEntryStillValid,
                        )
                        if (sent) return@withLock
                        if (autoStillValid() && !candidateStillFirst()) continue
                        if (autoStillValid()) reconcileUnreconciledPlayback(target, autoStillValid)
                        return@withLock
                    }
                    when (
                        val prep = prepareDeferred(
                            candidate,
                            0L,
                            PodcastStart.AUTOMATIC,
                            null,
                            isAuto = true,
                            stillValid = candidateStillFirst,
                        )
                    ) {
                        CoordinatorPrepareResult.Aborted -> {
                            if (autoStillValid()) reconcileUnreconciledPlayback(target, autoStillValid)
                            return@withLock
                        }
                        CoordinatorPrepareResult.Reevaluate -> continue
                        CoordinatorPrepareResult.Completed -> {
                            skippedCompleted = true
                            if (candidateEntryId != null) skippedCompletedEntries.add(candidateEntryId)
                            else skippedCompletedTrackIds.add(candidate.id)
                        }
                        is CoordinatorPrepareResult.Ready -> {
                            if (!autoStillValid()) return@withLock
                            val latestAfter = effectiveActiveQueue(mutable.value)
                            val dispatchQueue: CastQueue
                            val dispatchIndex: Int
                            if (latestAfter != null && latestAfter.index >= 0) {
                                val firstIdx = firstEligibleIndex(latestAfter)
                                if (!matchesCandidate(latestAfter, firstIdx, candidate.id, candidateEntryId)) {
                                    currentQueue = latestAfter
                                    continue
                                }
                                dispatchQueue = latestAfter
                                dispatchIndex = firstIdx
                            } else {
                                dispatchQueue = currentQueue
                                dispatchIndex = candidateIndex
                            }
                            val initialPosition = prep.session?.positionMs ?: 0L
                            val sent = sendPreparedQueue(
                                target = target,
                                queue = dispatchQueue.copy(index = dispatchIndex),
                                initialPosition = initialPosition,
                                prepared = prep.session,
                                automatic = true,
                                stillValid = candidateStillFirst,
                                stillOwned = autoStillValid,
                                entryStillValid = candidateEntryStillValid,
                            )
                            if (sent) return@withLock
                            if (autoStillValid() && !candidateStillFirst()) continue
                            if (autoStillValid()) reconcileUnreconciledPlayback(target, autoStillValid)
                            return@withLock
                        }
                    }
                }
                if (skippedCompleted && autoStillValid()) podcastProgress?.completed()
                if (autoStillValid()) reconcileUnreconciledPlayback(target, autoStillValid)
            }
        }
    }

    fun step(delta: Int, automatic: Boolean = false) {
        val current = mutable.value
        val target = current.activeTarget ?: return
        if (current.queueCleared || delta == 0) return
        if (automatic) {
            val active = effectiveActiveQueue(current)
            if (active != null && active.index >= 0 && delta > 0) {
                val startIndex = active.index + delta
                if (startIndex in active.tracks.indices) {
                    advanceAutomatically(target, active, startIndex)
                }
            }
            return
        }
        val revision = ++queueRevision
        val startPreemptEpoch = ++preemptEpoch
        val startStopEpoch = stopPreemptEpoch
        clearPendingStop()
        val stepStillValid = {
            queueRevision == revision &&
                preemptEpoch == startPreemptEpoch &&
                !mutable.value.queueCleared &&
                mutable.value.activeTarget?.targetKey == target.targetKey
        }
        val transportStillValid = {
            stopPreemptEpoch == startStopEpoch &&
                !mutable.value.queueCleared &&
                mutable.value.activeTarget?.targetKey == target.targetKey
        }
        scope.launch {
            outputMutex.withLock {
                val latest = mutable.value
                if (!stepStillValid()) return@withLock
                val sent = latest.activeQueue
                val active = effectiveActiveQueue(latest)
                if (active != null && active.index >= 0) {
                    val index = active.index + delta
                    val track = active.tracks.getOrNull(index) ?: run {
                        reconcileUnreconciledPlayback(target, stepStillValid)
                        return@withLock
                    }
                    val targetEntryId = active.entryIds.getOrNull(index)
                    val hadLiveQueue = liveQueueProvider() != null
                    val entryStillValid: () -> Boolean = {
                        val live = liveQueueProvider()
                        if (live != null) live.findEntryIndex(track.id, targetEntryId) >= 0 else !hadLiveQueue
                    }
                    val targetStillValid = {
                        stepStillValid() && entryStillValid()
                    }
                    val resolveDispatchQueue: (CastQueue) -> CastQueue = { fallbackQueue ->
                        val live = liveQueueProvider()
                        val liveIdx = live?.findEntryIndex(track.id, targetEntryId) ?: -1
                        if (live != null && liveIdx >= 0) live.copy(index = liveIdx) else fallbackQueue
                    }
                    if (track.isPodcast) {
                        onPauseLocalPlayback()
                        val started = playQueueOnTarget(
                            target = target,
                            queue = active.copy(index = index),
                            positionMs = 0L,
                            start = PodcastStart.SELECT,
                            stillValid = targetStillValid,
                            stillOwned = stepStillValid,
                            entryStillValid = entryStillValid,
                            resolveDispatchQueue = resolveDispatchQueue,
                        )
                        if (!started && stepStillValid()) reconcileUnreconciledPlayback(target, stepStillValid)
                        return@withLock
                    }
                    val windowEnd = (sent?.windowOffset ?: 0) + (sent?.windowSize ?: 0)
                    val sentTarget = sent?.tracks?.getOrNull(sent.index + delta)
                    val diverged = sent == null ||
                        index !in (sent.windowOffset until windowEnd) ||
                        sentTarget?.id != track.id ||
                        sentTarget.isPodcast ||
                        sent.tracks.size != active.tracks.size ||
                        active.tracks.indices.any { sent.tracks.getOrNull(it)?.id != active.tracks[it].id }
                    if (active.tracks[active.index].isPodcast || diverged) {
                        onPauseLocalPlayback()
                        val started = playQueueOnTarget(
                            target = target,
                            queue = active.copy(index = index),
                            positionMs = 0L,
                            start = PodcastStart.SELECT,
                            stillValid = targetStillValid,
                            stillOwned = stepStillValid,
                            entryStillValid = entryStillValid,
                            resolveDispatchQueue = resolveDispatchQueue,
                        )
                        if (!started && stepStillValid()) reconcileUnreconciledPlayback(target, stepStillValid)
                        return@withLock
                    }
                }
                val action = if (delta > 0) "next" else "previous"
                val targetTrack = active?.tracks?.getOrNull(active.index + delta)
                val targetEntryId = active?.entryIds?.getOrNull(active.index + delta)
                val pending = PendingManualTransition(targetTrack?.id, targetEntryId)
                pendingManualTransition = pending
                var bareStepFailed = false
                val busyToken = beginBusy(startingPlayback = true)
                try {
                    when (target) {
                        is ActiveCastTarget.Bridge -> {
                            val queue = mutable.value.activeQueue?.takeIf { it.index >= 0 }
                            val result = dispatchBridgeCommand(
                                CastCommandRequest(target.device.nodeId, target.device.id, action),
                                busyToken = busyToken,
                                stillValid = transportStillValid,
                            )
                            if (!transportStillValid() || result == BridgeCommandResult.FAILED) {
                                if (pendingManualTransition == pending) pendingManualTransition = null
                                bareStepFailed = result == BridgeCommandResult.FAILED
                            } else {
                                unreconciledPlayback = null
                                if (result == BridgeCommandResult.APPLIED && queue != null) {
                                    finishBusy(busyToken) {
                                        val index = queue.index + delta
                                        val expected = queue.tracks.getOrNull(index)
                                        val matches = expected != null && it.activeQueue?.tracks === queue.tracks &&
                                            (it.activeQueue === queue ||
                                                (it.activeState?.queueIndex == null && it.activeState?.trackId == expected.id))
                                        if (matches) it.copy(activeQueue = queue.copy(index = index), lastTransitionAutomatic = false)
                                        else it.copy(lastTransitionAutomatic = false)
                                    }
                                }
                            }
                        }
                        is ActiveCastTarget.LocalDlna -> {
                            val nextQueue = active?.let { it.copy(index = it.index + delta) }
                            val started = runDirectStart(busyToken, transportStillValid, nextQueue, retry = {
                                if (nextQueue != null) selectQueueItem(nextQueue.tracks, nextQueue.index, entryIds = nextQueue.entryIds)
                                else step(delta)
                            }) {
                                if (delta > 0) dlnaController.next(target.device, ::proxySourceFor)
                                else dlnaController.previous(target.device, ::proxySourceFor)
                            }
                            if (!transportStillValid() || started == null) {
                                if (pendingManualTransition == pending) pendingManualTransition = null
                                bareStepFailed = started == null
                            } else {
                                unreconciledPlayback = null
                            }
                        }
                    }
                } finally {
                    releaseBusy(busyToken)
                }
                if (bareStepFailed && stepStillValid()) reconcileUnreconciledPlayback(target, stepStillValid)
            }
        }
    }

    fun setVolume(volumePct: Int) {
        val target = mutable.value.activeTarget ?: return
        val clamped = volumePct.coerceIn(0, 100)
        optimisticUpdateState(target) { it.copy(volume = clamped) }
        scope.launch {
            when (target) {
                is ActiveCastTarget.Bridge -> dispatchBridgeCommand(
                    CastCommandRequest(
                        nodeId = target.device.nodeId,
                        deviceId = target.device.id,
                        action = "set_volume",
                        volume = clamped,
                    ),
                )
                is ActiveCastTarget.LocalDlna -> runDirectAction {
                    dlnaController.setVolume(target.device, clamped)
                }
            }
        }
    }

    fun setMute(muted: Boolean) {
        val target = mutable.value.activeTarget ?: return
        optimisticUpdateState(target) { it.copy(muted = muted) }
        scope.launch {
            when (target) {
                is ActiveCastTarget.Bridge -> dispatchBridgeCommand(
                    CastCommandRequest(
                        nodeId = target.device.nodeId,
                        deviceId = target.device.id,
                        action = "set_mute",
                        muted = muted,
                    ),
                )
                is ActiveCastTarget.LocalDlna -> runDirectAction {
                    dlnaController.setMute(target.device, muted)
                }
            }
        }
    }

    private suspend fun sendTransportAction(
        target: ActiveCastTarget,
        action: String,
        allowUnavailable: Boolean = false,
        busyToken: Long? = null,
        stillValid: () -> Boolean = { true },
    ): Boolean = when (target) {
        is ActiveCastTarget.Bridge -> {
            val success = sendTransportActionResult(target, action, allowUnavailable, busyToken, stillValid) != BridgeCommandResult.FAILED
            val current = mutable.value
            if (success && action == "pause" && stillValid() && current.bookTrack != null &&
                current.activeTarget?.targetKey == target.targetKey && current.activeState?.state == "playing") {
                applyBridgeDeviceState(current.activeState.copy(state = "paused"))
            }
            success
        }
        is ActiveCastTarget.LocalDlna -> runDirectAction(busyToken = busyToken, stillValid = stillValid) {
            when (action) {
                "pause" -> dlnaController.pause(target.device)
                "resume" -> dlnaController.resume(target.device)
                else -> {
                    val current = mutable.value
                    val discovered = current.allLocalDevices.firstOrNull { it.normalizedId == target.device.normalizedId }
                    when {
                        allowUnavailable && current.isUnavailable(target) -> dlnaController.stop(target.device, offline = true)
                        allowUnavailable && discovered == null -> try {
                            dlnaController.stop(target.device, timeoutMs = 2_000L)
                        } catch (_: DlnaConnectionException) {
                            dlnaController.stop(target.device, offline = true)
                        }
                        else -> dlnaController.stop(discovered ?: target.device)
                    }
                }
            }
        }
    }

    private suspend fun sendTransportActionOutcome(
        target: ActiveCastTarget.Bridge,
        action: String,
        allowUnavailable: Boolean = false,
        busyToken: Long? = null,
        stillValid: () -> Boolean = { true },
    ): BridgeCommandOutcome =
        if (allowUnavailable && mutable.value.isUnavailable(target)) BridgeCommandOutcome(BridgeCommandResult.UNAVAILABLE)
        else dispatchBridgeCommandOutcome(
            CastCommandRequest(target.device.nodeId, target.device.id, action),
            allowUnavailable = allowUnavailable,
            busyToken = busyToken,
            stillValid = stillValid,
        )

    private suspend fun sendTransportActionResult(
        target: ActiveCastTarget.Bridge,
        action: String,
        allowUnavailable: Boolean = false,
        busyToken: Long? = null,
        stillValid: () -> Boolean = { true },
    ): BridgeCommandResult =
        sendTransportActionOutcome(target, action, allowUnavailable, busyToken, stillValid).result

    private suspend fun dispatchBridgeCommand(
        req: CastCommandRequest,
        allowUnavailable: Boolean = false,
        busyToken: Long? = null,
        stillValid: () -> Boolean = { true },
    ): BridgeCommandResult = dispatchBridgeCommandOutcome(
        req = req,
        allowUnavailable = allowUnavailable,
        busyToken = busyToken,
        stillValid = stillValid,
    ).result

    private suspend fun dispatchBridgeCommandOutcome(
        req: CastCommandRequest,
        allowUnavailable: Boolean = false,
        busyToken: Long? = null,
        stillValid: () -> Boolean = { true },
    ): BridgeCommandOutcome {
        val ownedToken = if (busyToken == null) beginBusy(clearError = true) else null
        return try {
            val response = repository.sendCastCommand(req)
            if (response.ok) BridgeCommandOutcome(BridgeCommandResult.APPLIED) else {
                if (stillValid()) {
                    mutable.update { it.copy(error = AppLanguage.string(R.string.cast_err_command_failed), errorCode = "command_failed") }
                }
                BridgeCommandOutcome(BridgeCommandResult.FAILED)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = (e as? HttpException)?.let(::extractHttpErrorDetail)
            val unavailable = allowUnavailable && e is HttpException && when (e.code()) {
                404 -> detail?.let { "cast_device_not_found" in it || "cast_node_not_found" in it } == true
                409 -> detail?.contains("cast_node_offline") == true
                502 -> detail?.contains("cast_node_disconnected") == true
                else -> false
            }
            val seekWarning = if (req.action in listOf("play_queue", "resume") && e is HttpException && e.code() == 502) {
                INITIAL_SEEK_WARNINGS.keys.firstOrNull { detail?.contains("\"$it\"") == true }
            } else null
            when {
                unavailable -> BridgeCommandOutcome(BridgeCommandResult.UNAVAILABLE)
                seekWarning != null -> {
                    if (stillValid()) {
                        val message = AppLanguage.string(INITIAL_SEEK_WARNINGS.getValue(seekWarning))
                        if (req.action == "resume") mutable.value.activeTarget?.let { target ->
                            optimisticUpdateState(target) {
                                val lostPosition = it.state == "paused" && podcastEpisodeId(it.trackId) != null
                                it.copy(state = "playing", positionMs = if (lostPosition) 0L else it.positionMs, error = seekWarning)
                            }
                        }
                        mutable.update { it.copy(error = message, errorCode = seekWarning) }
                    }
                    BridgeCommandOutcome(BridgeCommandResult.STARTED_WITHOUT_SEEK, seekWarning)
                }
                else -> {
                    if (stillValid()) {
                        mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
                    }
                    BridgeCommandOutcome(BridgeCommandResult.FAILED)
                }
            }
        } finally {
            releaseBusy(ownedToken)
        }
    }

    // A completed SOAP request can still return a stopped renderer. Keep its retry
    // context, but never claim the episode or dispatch the successful-start callback.
    private suspend fun runDirectStart(
        busyToken: Long,
        stillValid: () -> Boolean,
        queue: CastQueue?,
        retry: () -> Unit,
        block: suspend () -> CastPlaybackState,
    ): CastPlaybackState? {
        val state = runDirectActionState(busyToken, stillValid, block = block)
        if (state?.state == "playing" || state?.state == "buffering") return state
        if (stillValid()) {
            if (state != null) unreconciledPlayback = null
            mutable.update {
                val failed = if (state == null) it else it.copy(activeQueue = queue, podcastSessionId = null)
                failed.copy(retryStart = retry)
            }
        }
        return null
    }

    internal fun retryStart(action: () -> Unit) {
        val current = mutable.value
        if (current.busy || current.retryStart !== action || current.directPlaybackNotice == null) return
        mutable.value = current.copy(error = null, errorCode = null, retryStart = null)
        action()
    }

    private suspend fun runDirectActionState(
        busyToken: Long? = null,
        stillValid: () -> Boolean = { true },
        seeking: Boolean = false,
        block: suspend () -> CastPlaybackState,
    ): CastPlaybackState? {
        val ownedToken = if (busyToken == null) beginBusy(clearError = true) else null
        return try {
            val updated = block()
            if (stillValid()) applyLocalDlnaState(updated)
            updated
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (stillValid()) {
                mutable.update {
                    it.copy(error = directDlnaError(e, seeking, it.startingPlayback), errorCode = "dlna_failed")
                }
            }
            null
        } finally {
            releaseBusy(ownedToken)
        }
    }

    private suspend fun runDirectAction(
        busyToken: Long? = null,
        stillValid: () -> Boolean = { true },
        block: suspend () -> CastPlaybackState,
    ): Boolean = runDirectActionState(busyToken = busyToken, stillValid = stillValid, block = block) != null

    private fun startDlnaPolling(device: DlnaDevice) {
        dlnaPollJob?.cancel()
        dlnaPollJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val target = mutable.value.activeTarget
                if (target !is ActiveCastTarget.LocalDlna || target.device.normalizedId != device.normalizedId) {
                    break
                }
                val updated = runCatching { dlnaController.pollOnce(device, ::proxySourceFor) }.getOrNull()
                if (updated != null) {
                    applyLocalDlnaState(updated)
                    // Automatic music advances run in the poller, outside runDirectStart.
                    if (updated.error == DirectDlnaController.MUSIC_START_STALLED || updated.error == "dlna_advance_failed") {
                        mutable.update { current ->
                            val queue = current.activeQueue
                            if (current.activeState != updated || queue == null) return@update current
                            val index = if (updated.state == "error") queue.index + 1 else queue.index
                            current.copy(retryStart = { selectQueueItem(queue.tracks, index, entryIds = queue.entryIds) })
                        }
                    }
                }
            }
        }
    }

    internal fun applyBridgeSnapshot(
        snapshot: CastSnapshot,
        startStateRevision: Long? = null,
        startDeviceListEpoch: Long? = null,
    ) {
        synchronized(stopLock) {
            val states = snapshot.states.toMutableMap()
            if (startStateRevision != null) {
                // Only reports and commands committed after this REST read started take precedence.
                latestTargetStates.entries.removeAll { it.value.revision <= startStateRevision }
                for ((key, record) in latestTargetStates) {
                    if (record.state.nodeId != DirectDlnaController.LOCAL_NODE_ID) states[key] = record.state
                }
            } else {
                deviceListEpoch++
                val activeKey = (mutable.value.activeTarget as? ActiveCastTarget.Bridge)?.targetKey
                val record = latestTargetStates[activeKey]
                if (activeKey != null && record?.awaitingConfirmation == true &&
                    availableBridgeDevice(snapshot.nodes, snapshot.devices, activeKey) != null &&
                    !states[activeKey].confirmsCommitted(record.state, record.before)) {
                    // An unconfirmed device event must leave a post-ACK REST read in flight.
                    states[activeKey] = record.state
                } else {
                    snapshotEpoch++
                    latestTargetStates.clear()
                }
            }
            // A device event can supersede the list without confirming playback.
            val keepLiveDevices = startDeviceListEpoch != null && startDeviceListEpoch != deviceListEpoch
            val snapshotPending = pendingExplicitStop
            var keepPending = false
            var matchedStopped: CastPlaybackState? = null
            var latestPlayback: CastPlaybackState? = null
            var consumeForFlush = false
            var allocatedFlush: PendingStopProgressFlush? = null
            mutable.update { cur ->
                keepPending = false
                matchedStopped = null
                latestPlayback = null
                consumeForFlush = false
                val effectiveNodes = if (keepLiveDevices) cur.nodes else snapshot.nodes
                val effectiveDevices = if (keepLiveDevices) cur.bridgeDevices else snapshot.devices
                val effectiveStates = if (keepLiveDevices) {
                    val liveTargets = effectiveDevices.mapTo(HashSet()) { it.targetId }
                    states.filterKeys { it in liveTargets }
                } else states
                val updated = cur.copy(
                    nodes = effectiveNodes,
                    bridgeDevices = effectiveDevices,
                    directDevices = deduplicateDirectDevices(effectiveNodes, effectiveDevices, cur.allLocalDevices),
                    states = cur.states.filterValues { it.nodeId == DirectDlnaController.LOCAL_NODE_ID } + effectiveStates,
                    loaded = true,
                )
                if (cur.activeTarget !is ActiveCastTarget.Bridge) return@update updated
                val activeKey = cur.activeTarget.targetKey
                val available = availableBridgeDevice(effectiveNodes, effectiveDevices, activeKey)
                if (available == null) {
                    val flush = if (snapshotPending != null && snapshotPending.targetKey == activeKey &&
                        snapshotPending.observedStopped != null
                    ) {
                        consumeForFlush = true
                        allocatedFlush ?: snapshotPending.observedStopped!!.toFlush(++stopFlushId).also { allocatedFlush = it }
                    } else null
                    return@update updated.copy(
                        activeState = null,
                        stopPending = false,
                        explicitStop = false,
                        error = null,
                        errorCode = "device_offline",
                        pendingStopProgressFlush = flush ?: updated.pendingStopProgressFlush,
                    )
                }
                val postClearSnapshot = startStateRevision != null && activeKey !in latestTargetStates
                val online = if (cur.errorCode == "device_offline") updated.copy(error = null, errorCode = null) else updated
                val playback = effectiveStates[activeKey]
                latestPlayback = playback
                val stoppedPlayback = playback?.takeIf { it.state == "stopped" }
                keepPending = matchesPendingStop(snapshotPending, activeKey, playback, cur.podcastSessionId)
                matchedStopped = if (keepPending) stoppedPlayback else null
                val ended = stoppedPlayback?.stopReason == "ended"
                val flush = if (!keepPending && !ended && snapshotPending != null &&
                    snapshotPending.targetKey == activeKey && snapshotPending.observedStopped != null
                ) {
                    consumeForFlush = true
                    allocatedFlush ?: snapshotPending.observedStopped!!.toFlush(++stopFlushId).also { allocatedFlush = it }
                } else null
                online.copy(activeTarget = ActiveCastTarget.Bridge(available))
                    .withActivePlayback(
                        playback,
                        postClearSnapshot = postClearSnapshot,
                        manualTransitionMatched = resolveManualTransition(cur, playback),
                        explicitStop = false,
                        stopPending = keepPending,
                    )
                    .let { next ->
                        if (flush != null) next.copy(pendingStopProgressFlush = flush) else next
                    }
            }
            if (snapshotPending != null && pendingExplicitStop?.token == snapshotPending.token &&
                (mutable.value.activeTarget as? ActiveCastTarget.Bridge)?.targetKey == snapshotPending.targetKey) {
                if (keepPending) {
                    updateObservedPendingStop(snapshotPending, matchedStopped, latestPlayback)
                } else {
                    if (consumeForFlush) snapshotPending.observedStopped = null
                    pendingExplicitStop = null
                }
            }
        }
        maybeAdvanceMixedMusicEnd()
    }

    private fun applyBridgeDeviceState(state: CastPlaybackState) = applyDeviceState(state, "remote_error")

    private fun applyLocalDlnaState(state: CastPlaybackState) = applyDeviceState(state, "dlna_failed")

    private fun applyDeviceState(state: CastPlaybackState, errorCode: String) {
        synchronized(stopLock) {
            latestTargetStates[state.targetId] = TargetStateRecord(++stateRevision, state, awaitingConfirmation = false)
            val snapshotPending = pendingExplicitStop
            var keepPending = false
            var matchedStopped: CastPlaybackState? = null
            var updatedActive = false
            var consumeForFlush = false
            var allocatedFlush: PendingStopProgressFlush? = null
            mutable.update { cur ->
                keepPending = false
                matchedStopped = null
                updatedActive = false
                consumeForFlush = false
                val updated = cur.copy(states = cur.states + (state.targetId to state))
                if (cur.activeTarget?.targetKey == state.targetId) {
                    updatedActive = true
                    keepPending = matchesPendingStop(snapshotPending, state.targetId, state, cur.podcastSessionId)
                    matchedStopped = if (keepPending && state.state == "stopped") state else null
                    val ended = state.state == "stopped" && state.stopReason == "ended"
                    val flush = if (!keepPending && !ended && snapshotPending != null &&
                        snapshotPending.targetKey == state.targetId && snapshotPending.observedStopped != null
                    ) {
                        consumeForFlush = true
                        allocatedFlush ?: snapshotPending.observedStopped!!.toFlush(++stopFlushId).also { allocatedFlush = it }
                    } else null
                    updated.withActivePlayback(
                        state,
                        errorCode,
                        manualTransitionMatched = resolveManualTransition(cur, state),
                        explicitStop = false,
                        stopPending = keepPending,
                    ).let { next ->
                        if (flush != null) next.copy(pendingStopProgressFlush = flush) else next
                    }
                } else updated
            }
            if (updatedActive && snapshotPending != null && pendingExplicitStop?.token == snapshotPending.token) {
                if (keepPending) {
                    updateObservedPendingStop(snapshotPending, matchedStopped, state)
                } else {
                    if (consumeForFlush) snapshotPending.observedStopped = null
                    pendingExplicitStop = null
                }
            }
        }
        maybeAdvanceMixedMusicEnd()
    }

    private fun resolveManualTransition(cur: CastUiState, playback: CastPlaybackState?): Boolean? {
        val trackId = playback?.trackId ?: return null
        val prev = cur.activeState
        val changed = prev?.trackId != trackId ||
            (playback.queueIndex != null && prev.queueIndex != null && prev.queueIndex != playback.queueIndex)
        if (!changed) return null
        val pending = pendingManualTransition ?: return false
        val nextQueue = cur.activeQueue?.reported(playback)
        val nextEntryId = nextQueue?.entryIds?.getOrNull(nextQueue.index)
        return if (pending.matches(trackId, nextEntryId)) {
            pendingManualTransition = null
            true
        } else false
    }

    internal fun maybeAdvanceMixedMusicEnd() {
        val current = mutable.value
        val target = current.activeTarget ?: return
        val playback = current.activeState ?: return
        if (playback.state in listOf("playing", "buffering")) {
            musicEndHandled = false
            return
        }
        if (current.queueCleared || musicEndHandled || current.bookTrack != null) return
        if (latestTargetStates[target.targetKey]?.awaitingConfirmation == true) return
        val trackId = playback.trackId ?: return
        if (playback.state != "stopped" || playback.stopReason != "ended" || podcastEpisodeId(trackId) != null) return
        val active = effectiveActiveQueue(current, playback) ?: return
        if (active.index < 0 || active.tracks.getOrNull(active.index)?.id != trackId) return
        val nextIndex = active.index + 1
        val nextTrack = active.tracks.getOrNull(nextIndex) ?: return
        val sent = current.activeQueue?.reported(playback) ?: return
        if (!nextTrack.isPodcast && sent.index + 1 < sent.windowOffset + sent.windowSize) return
        musicEndHandled = true
        if (onShouldStopAfterTrack(active.entryIds.getOrNull(active.index))) return
        step(1, automatic = true)
    }

    private fun optimisticUpdateState(target: ActiveCastTarget, transform: (CastPlaybackState) -> CastPlaybackState) {
        mutable.update { cur ->
            val key = target.targetKey
            val existing = cur.states[key] ?: CastPlaybackState(
                nodeId = when (target) {
                    is ActiveCastTarget.Bridge -> target.device.nodeId
                    is ActiveCastTarget.LocalDlna -> DirectDlnaController.LOCAL_NODE_ID
                },
                deviceId = when (target) {
                    is ActiveCastTarget.Bridge -> target.device.id
                    is ActiveCastTarget.LocalDlna -> target.device.normalizedId
                },
                targetId = key,
            )
            val updated = transform(existing)
            cur.copy(
                states = cur.states + (key to updated),
                activeState = if (cur.activeTarget?.targetKey == key) cur.activeState?.let(transform) else cur.activeState,
            )
        }
    }

    internal fun proxySourceFor(track: Track, device: DlnaDevice): ProxySource {
        val clip = track.bookClip
        val offlineId = clip?.fileId?.takeIf { repository.downloads.isComplete(it) } ?: track.id
        val offlineFile = repository.downloads.file(offlineId)
        if (offlineFile != null) {
            val offlineFormat = repository.downloads.entries.value
                .firstOrNull { it.track.id == offlineId }
                ?.audioFormat
                ?: track.format
            val mime = mimeTypeForTrackFormat(offlineFormat)
            return ProxySource.LocalFile(
                file = offlineFile,
                mimeType = mime,
                dlnaFeatures = dlnaFeaturesForMime(mime),
            )
        }

        val original = clip?.streamUrl(repository.requireEndpoint())?.toString() ?: repository.originalStream(track.id)
        val useAacTranscode = clip == null && !track.isPodcast && track.format.equals("opus", ignoreCase = true) && "opus" !in device.supportedCodecs
        val streamUrl = if (useAacTranscode) PlaybackRequest.url(original, 320) else original
        val mime = if (useAacTranscode) "audio/mp4" else mimeTypeForTrackFormat(track.format)
        val coverUrl = when {
            clip != null -> if (track.hasCover) repository.bookArtwork(clip.bookId) else null
            track.isPodcast -> track.podcast?.takeIf { track.hasCover }?.let { repository.podcastArtwork(it.podcastId) }
            track.mayHaveCover -> repository.cover(track.id)
            else -> null
        }
        return ProxySource.UpstreamTrack(
            streamUrl = streamUrl,
            coverUrl = coverUrl,
            mimeType = mime,
            dlnaFeatures = dlnaFeaturesForMime(mime),
            upstreamClient = repository.client,
            requestOwner = repository.session.cacheScope(),
        )
    }
}
