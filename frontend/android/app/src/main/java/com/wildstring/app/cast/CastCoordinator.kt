package com.wildstring.app.cast

import android.content.Context
import androidx.media3.common.Player
import com.wildstring.app.AppLanguage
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

private enum class BridgeCommandResult { APPLIED, STARTED_WITHOUT_SEEK, UNAVAILABLE, FAILED }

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

private data class PendingExplicitStop(
    val token: Long,
    val targetKey: String,
    val trackId: String?,
    val sessionId: String?,
    var observedStopped: CastPlaybackState? = null,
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

    internal fun findCandidateIndex(trackId: String, entryId: String?, afterIndex: Int): Int {
        if (entryId != null && entryIds.isNotEmpty()) {
            val idx = entryIds.indexOf(entryId)
            return if (idx > afterIndex && tracks.getOrNull(idx)?.id == trackId) idx else -1
        }
        return ((afterIndex + 1).coerceAtLeast(0) until tracks.size).firstOrNull { tracks[it].id == trackId } ?: -1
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
    internal val queueCleared: Boolean = false,
    internal val clearedPlayback: CastPlaybackState? = null,
    internal val explicitSeekMs: Long? = null,
    internal val confirmedZeroTrackId: String? = null,
    internal val explicitStop: Boolean = false,
    internal val stopPending: Boolean = false,
    internal val lastTransitionAutomatic: Boolean = true,
    val loaded: Boolean = false,
    val discoveringLocal: Boolean = false,
    val wifiConnected: Boolean = true,
    val sseConnected: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val errorCode: String? = null,
) {
    val hasOnlineNodes: Boolean get() = nodes.any { it.online }
    val isCasting: Boolean get() = activeTarget != null
    val hasAvailableTargets: Boolean get() = hasOnlineNodes || directDevices.isNotEmpty() || isCasting

    internal val remoteTrackId: String?
        get() = activeState?.trackId?.takeIf { isCasting && !queueCleared }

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
    val reportedError = playback?.error?.takeUnless { it.isBlank() || playbackErrorCode == null }
    val trackChanged = playback?.trackId != null && (
        activeState?.trackId != playback.trackId ||
            (playback.queueIndex != null && activeState.queueIndex != null && activeState.queueIndex != playback.queueIndex)
        )
    val explicitZero = (explicitSeekMs == 0L || (confirmedZeroTrackId != null && confirmedZeroTrackId == playback?.trackId)) &&
        playback?.trackId == activeState?.trackId
    val clearExplicitZero = playback?.trackId == null ||
        playback.trackId != activeState?.trackId ||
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
    return copy(
        activeState = playback,
        activeQueue = activeQueue?.reported(playback),
        remoteTrack = remoteTrack?.takeIf { it.id == playback?.trackId },
        // A stopped renderer may reset RelTime to zero. Keep the episode bookmark for handoff
        // unless the user explicitly sought to zero.
        recoveryState = when {
            playback?.trackId == null -> recoveryState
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
        error = warning?.let { AppLanguage.string(INITIAL_SEEK_WARNINGS.getValue(it)) } ?: reportedError ?: error,
        errorCode = warning ?: playbackErrorCode?.takeIf { reportedError != null } ?: errorCode,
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
    private val onPauseLocalPlayback: () -> Unit,
) {
    private val directHttp = createDirectDlnaHttpClient()
    private val soapClient = UpnpSoapClient(directHttp)
    private val mediaProxy = LocalMediaProxy()
    private val dlnaController = DirectDlnaController(
        soap = soapClient,
        proxy = mediaProxy,
        lanIpProvider = { DirectDlnaDiscovery.findLanIpv4(context) },
    )

    private val mutable = MutableStateFlow(CastUiState())
    val state: StateFlow<CastUiState> = mutable.asStateFlow()

    private val sse = BridgeEventStream(
        repository = repository,
        scope = scope,
        onCastDevices = { snapshot -> applyBridgeSnapshot(snapshot) },
        onCastState = { state -> applyBridgeDeviceState(state) },
        onConnectionChange = { connected ->
            mutable.update { it.copy(sseConnected = connected) }
        },
        refreshSnapshot = { refreshBridge(silent = true) },
    )

    private val outputMutex = Mutex()
    private val stopLock = Any()
    private var preparingPodcast: Job? = null
    private var preparingPodcastIsAuto = false
    private var preparingAutoCandidate: Pair<String, String?>? = null
    private var preparingStillValid: (() -> Boolean)? = null
    private var autoAdvanceReevaluate = false
    private var pausedSeekMs: Long? = null
    internal var queueRevision = 0L
        set(value) {
            field = value
            autoAdvanceReevaluate = false
            preparingPodcast?.cancel()
        }
    internal var queueEditRevision = 0L
        private set
    private var preemptEpoch = 0L
    private var stopPreemptEpoch = 0L
    @Volatile private var inFlightPlayTarget: ActiveCastTarget? = null
    @Volatile private var inFlightSeekTarget: ActiveCastTarget? = null
    private var snapshotEpoch = 0L
    private var deviceListEpoch = 0L
    private var stateRevision = 0L
    private val latestTargetStates = mutableMapOf<String, TargetStateRecord>()
    private var pendingHandoff: CapturedHandoff? = null
    private var musicEndHandled = false
    private var pendingManualTransition: PendingManualTransition? = null
    private var stopCommandToken = 0L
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
        if (preparingPodcastIsAuto) {
            val (trackId, entryId) = preparingAutoCandidate ?: return
            val live = effectiveActiveQueue(mutable.value)
            if (live != null && live.index >= 0 && live.findCandidateIndex(trackId, entryId, live.index) < 0) {
                autoAdvanceReevaluate = true
                job.cancel()
            }
        } else if (preparingStillValid?.invoke() == false) {
            job.cancel()
        }
    }

    private fun clearPendingStop() {
        synchronized(stopLock) {
            pendingExplicitStop = null
            if (mutable.value.stopPending) {
                mutable.update { if (it.stopPending) it.copy(stopPending = false) else it }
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
        synchronized(stopLock) { pendingExplicitStop = null }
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
                mutable.update { if (it.errorCode in INITIAL_SEEK_WARNINGS) it else it.copy(error = null, errorCode = null) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (epoch != snapshotEpoch) return
            if (!silent) {
                mutable.update { it.copy(error = friendlyError(e), errorCode = "bridge_failed", loaded = true) }
            } else {
                mutable.update { it.copy(loaded = true) }
            }
        }
    }

    fun refreshNodeDevices(nodeId: String) {
        scope.launch {
            mutable.update { it.copy(busy = true, error = null, errorCode = null) }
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
                mutable.update { it.copy(busy = false) }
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

    private fun switchTarget(target: ActiveCastTarget, liveQueue: CastQueue?, localPositionMs: Long) = scope.launch {
        if (mutable.value.activeTarget?.targetKey != target.targetKey) preparingPodcast?.cancel()
        outputMutex.withLock {
            val current = mutable.value
            val previous = current.activeTarget
            if (previous?.targetKey == target.targetKey) return@withLock
            val startPreemptEpoch = preemptEpoch
            val handoff = try {
                captureRemoteQueue(current, liveQueue) ?: liveQueue?.let {
                    CapturedHandoff(it, localPositionMs, positionKnown = localPositionMs > 0L)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
                return@withLock
            }
            if (previous != null) {
                clearPendingStop()
                if (!sendTransportAction(previous, "stop", allowUnavailable = true, stillValid = { preemptEpoch == startPreemptEpoch }) ||
                    preemptEpoch != startPreemptEpoch) {
                    return@withLock
                }
            }
            if (preemptEpoch != startPreemptEpoch) return@withLock
            dlnaPollJob?.cancel()
            onPauseLocalPlayback()
            pausedSeekMs = null
            pendingHandoff = handoff
            musicEndHandled = false
            pendingManualTransition = null
            clearPendingStop()
            mutable.update {
                val reported = it.states[target.targetKey].takeUnless {
                    handoff != null && previous != null
                }
                it.copy(
                    activeTarget = target, activeState = reported, activeQueue = null, remoteTrack = null,
                    podcastSessionId = null,
                    recoveryState = reported?.takeIf { state -> state.trackId != null },
                    queueCleared = false, clearedPlayback = null,
                    explicitSeekMs = null, confirmedZeroTrackId = null, explicitStop = false, stopPending = false,
                    lastTransitionAutomatic = false,
                    error = null, errorCode = null,
                )
            }
            if (target is ActiveCastTarget.LocalDlna) startDlnaPolling(target.device)
            if (handoff != null) {
                playQueueOnTarget(
                    target = target,
                    queue = handoff.queue,
                    positionMs = handoff.positionMs,
                    start = PodcastStart.HANDOFF,
                    fallbackKnown = handoff.positionKnown,
                    stillValid = {
                        preemptEpoch == startPreemptEpoch &&
                            mutable.value.activeTarget?.targetKey == target.targetKey &&
                            !mutable.value.queueCleared
                    },
                )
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
        clearPendingStop()
        mutable.update {
            it.copy(
                activeTarget = null, activeState = null, activeQueue = null, podcastSessionId = null,
                recoveryState = null, remoteTrack = null,
                queueCleared = false, clearedPlayback = null,
                explicitSeekMs = null, confirmedZeroTrackId = null, explicitStop = false, stopPending = false,
                lastTransitionAutomatic = true,
                error = null, errorCode = null,
            )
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
        clearPendingStop()
        mutable.update { current ->
            val stopped = current.activeState?.copy(state = "stopped", trackId = null, queueIndex = null, positionMs = 0L)
            current.copy(
                activeQueue = null,
                remoteTrack = null,
                podcastSessionId = null,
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
        val stopEpoch = ++preemptEpoch
        stopPreemptEpoch++
        clearPendingStop()
        return scope.launch {
            suspend fun runClear() {
                if (queueRevision != revision || preemptEpoch != stopEpoch) return
                val target = mutable.value.activeTarget
                if (target != null) {
                    val stillValid = { queueRevision == revision && preemptEpoch == stopEpoch }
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
        val stillValid = {
            queueRevision == revision &&
                preemptEpoch == startPreemptEpoch &&
                entryStillPresent?.invoke() != false &&
                mutable.value.activeTarget?.targetKey == target.targetKey
        }
        scope.launch {
            outputMutex.withLock {
                if (!stillValid()) return@withLock
                onPauseLocalPlayback()
                playQueueOnTarget(
                    target = target,
                    queue = eligible,
                    positionMs = positionMs,
                    start = start,
                    requestedMs = requestedMs,
                    fallbackKnown = positionKnown,
                    stillValid = stillValid,
                    onCommitted = onCommitted,
                )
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

    /** Only explicit selections/seeks supply requestedMs. Renderer positions are offline fallbacks. */
    private suspend fun prepareDeferred(
        track: Track,
        fallback: Long,
        start: PodcastStart,
        requestedMs: Long?,
        fallbackKnown: Boolean = false,
        autoCandidate: Pair<String, String?>? = null,
        stillValid: (() -> Boolean)? = null,
    ): CoordinatorPrepareResult {
        val id = track.podcastEpisodeId ?: return CoordinatorPrepareResult.Ready(null)
        val progress = podcastProgress ?: return CoordinatorPrepareResult.Aborted
        val parentJob = kotlinx.coroutines.currentCoroutineContext()[Job]
        val prepareJob = Job(parentJob)
        preparingPodcast = prepareJob
        preparingPodcastIsAuto = autoCandidate != null
        preparingAutoCandidate = autoCandidate
        preparingStillValid = stillValid
        autoAdvanceReevaluate = false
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
            if (autoCandidate != null && autoAdvanceReevaluate && parentJob?.isActive != false) {
                autoAdvanceReevaluate = false
                CoordinatorPrepareResult.Reevaluate
            } else {
                throw error
            }
        } catch (_: Exception) {
            progress.playbackProblem()
            CoordinatorPrepareResult.Aborted
        } finally {
            prepareJob.cancel()
            if (preparingPodcast === prepareJob) {
                preparingPodcast = null
                preparingPodcastIsAuto = false
                preparingAutoCandidate = null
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
        stillValid: () -> Boolean = { true },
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
                val initialPosition = prep.session?.positionMs ?: positionMs.coerceAtLeast(0L)
                sendPreparedQueue(
                    target = target,
                    queue = queue,
                    initialPosition = initialPosition,
                    prepared = prep.session,
                    automatic = start == PodcastStart.AUTOMATIC,
                    stillValid = stillValid,
                    onCommitted = onCommitted,
                )
            }
        }
    }

    private suspend fun sendPreparedQueue(
        target: ActiveCastTarget,
        queue: CastQueue,
        initialPosition: Long,
        prepared: PreparedPodcastSession? = null,
        automatic: Boolean = false,
        stillValid: () -> Boolean = { true },
        onCommitted: (() -> Unit)? = null,
    ): Boolean {
        if (!stillValid()) return false
        val before = mutable.value.states[target.targetKey]
        val beforeReport = latestTargetStates[target.targetKey]
        val track = queue.tracks[queue.index]
        val manualEntry = if (automatic) null else PendingManualTransition(track.id, queue.entryIds.getOrNull(queue.index))
        if (manualEntry != null) pendingManualTransition = manualEntry
        var seekFailed = false
        var windowOffset = 0
        var windowSize = queue.tracks.size
        var windowStartIndex = queue.index
        inFlightPlayTarget = target
        try {
            when (target) {
                is ActiveCastTarget.Bridge -> {
                    windowOffset = castBridgeWindowOffset(queue.tracks.size, queue.index)
                    val windowTracks = queue.tracks.drop(windowOffset).take(MUSIC_QUEUE_LIMIT)
                    windowSize = windowTracks.size
                    windowStartIndex = queue.index - windowOffset
                    val result = dispatchBridgeCommand(
                        CastCommandRequest(
                            nodeId = target.device.nodeId,
                            deviceId = target.device.id,
                            action = "play_queue",
                            trackIds = windowTracks.map { it.id },
                            startIndex = windowStartIndex,
                            positionMs = initialPosition,
                        ),
                        clearBusy = false,
                        stillValid = stillValid,
                    )
                    if (!stillValid() || result == BridgeCommandResult.FAILED) {
                        if (manualEntry != null && pendingManualTransition == manualEntry) pendingManualTransition = null
                        return false
                    }
                    seekFailed = result == BridgeCommandResult.STARTED_WITHOUT_SEEK
                }
                is ActiveCastTarget.LocalDlna -> {
                    val ok = runDirectAction(clearBusy = false, stillValid = stillValid) {
                        dlnaController.playQueue(target.device, queue.tracks, queue.index, initialPosition, ::proxySourceFor)
                    }
                    if (!stillValid() || !ok) {
                        if (manualEntry != null && pendingManualTransition == manualEntry) pendingManualTransition = null
                        return false
                    }
                }
            }
            if (!stillValid()) {
                if (manualEntry != null && pendingManualTransition == manualEntry) pendingManualTransition = null
                return false
            }
            val sessionId = when {
                prepared != null -> podcastProgress?.commitPrepared(prepared, stillValid)
                !track.isPodcast -> {
                    podcastProgress?.leave()
                    null
                }
                else -> track.podcastEpisodeId?.let { podcastProgress?.sessionId(it) }
            }
            if (!stillValid()) {
                if (manualEntry != null && pendingManualTransition == manualEntry) pendingManualTransition = null
                return false
            }
            pausedSeekMs = null
            pendingHandoff = null
            musicEndHandled = false
            clearPendingStop()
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
            }
            val committed = reported ?: CastPlaybackState(
                nodeId = (target as? ActiveCastTarget.Bridge)?.device?.nodeId ?: DirectDlnaController.LOCAL_NODE_ID,
                deviceId = (target as? ActiveCastTarget.Bridge)?.device?.id ?: (target as ActiveCastTarget.LocalDlna).device.normalizedId,
                targetId = target.targetKey,
                state = if (seekFailed) "playing" else "stopped",
                trackId = track.id,
                queueIndex = windowStartIndex,
                positionMs = if (seekFailed) 0L else initialPosition,
                durationMs = track.durationMs,
                volume = lastState?.volume,
                muted = lastState?.muted,
                error = mutable.value.errorCode.takeIf { seekFailed },
            )
            latestTargetStates[target.targetKey] = TargetStateRecord(
                ++stateRevision, committed, awaitingConfirmation = reported == null, before = before,
            )
            mutable.update { current ->
                current.copy(
                    // Never associate the previous episode's paused/ended snapshot with a fresh session.
                    activeState = reported ?: when {
                        seekFailed -> committed
                        track.isPodcast -> null
                        else -> current.activeState
                    },
                    activeQueue = fullSent,
                    podcastSessionId = sessionId,
                    states = if (seekFailed && reported == null) current.states + (target.targetKey to committed) else current.states,
                    recoveryState = committed, queueCleared = false, clearedPlayback = null,
                    explicitSeekMs = null,
                    confirmedZeroTrackId = null,
                    explicitStop = false,
                    stopPending = false,
                    lastTransitionAutomatic = automatic,
                    busy = false,
                )
            }
            onCommitted?.invoke()
            return true
        } finally {
            if (inFlightPlayTarget?.targetKey == target.targetKey) inFlightPlayTarget = null
            if (stillValid()) mutable.update { it.copy(busy = false) }
        }
    }

    fun toggle(queueTracks: List<Track?>, activeIndex: Int, positionMs: Long, entryIds: List<String> = emptyList()) {
        val playing = mutable.value.activeState?.state in listOf("playing", "buffering")
        setPlaying(!playing, queueTracks, activeIndex, positionMs, entryIds)
    }

    internal fun setPlaying(
        playing: Boolean, queueTracks: List<Track?>, activeIndex: Int, positionMs: Long, entryIds: List<String> = emptyList(),
        onStarting: (() -> (() -> Boolean))? = null,
    ) {
        val initial = mutable.value
        val target = initial.activeTarget ?: return
        if (playing && pendingHandoff != null) {
            val entryStillPresent = onStarting?.invoke()
            val revision = ++queueRevision
            clearPendingStop()
            scope.launch {
                outputMutex.withLock {
                    val startPreemptEpoch = preemptEpoch
                    val stillValid = {
                        queueRevision == revision &&
                            preemptEpoch == startPreemptEpoch &&
                            entryStillPresent?.invoke() != false &&
                            pendingHandoff != null &&
                            mutable.value.activeTarget?.targetKey == target.targetKey &&
                            !mutable.value.queueCleared
                    }
                    if (!stillValid()) return@withLock
                    val handoff = captureRemoteQueue(mutable.value, CastQueue.fromLocal(queueTracks, activeIndex, entryIds))
                    if (handoff != null) {
                        playQueueOnTarget(
                            target = target,
                            queue = handoff.queue,
                            positionMs = handoff.positionMs,
                            start = PodcastStart.HANDOFF,
                            fallbackKnown = handoff.positionKnown,
                            stillValid = stillValid,
                        )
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
                val stillValid = {
                    queueRevision == revision &&
                        preemptEpoch == startPreemptEpoch &&
                        entryStillPresent?.invoke() != false &&
                        mutable.value.activeTarget?.targetKey == target.targetKey &&
                        !mutable.value.queueCleared
                }
                scope.launch {
                    outputMutex.withLock {
                        val current = mutable.value
                        if (!stillValid()) return@withLock
                        val queue = current.activeQueue ?: pausedQueue ?: CastQueue.fromLocal(queueTracks, activeIndex, entryIds)
                        val resumeQueue = deriveLiveQueue(
                            queue?.reported(paused),
                            liveQueueProvider() ?: CastQueue.fromLocal(queueTracks, activeIndex, entryIds),
                        )?.takeIf { it.index >= 0 }
                            ?: current.remoteTrack?.takeIf { it.isPodcast && it.id == paused.trackId }?.let { CastQueue(listOf(it), 0) }
                        val id = podcastEpisodeId(paused.trackId)
                        var prepared: PreparedPodcastSession? = null
                        val pausedKnown = paused.positionMs > 0L ||
                            current.explicitSeekMs == 0L ||
                            current.confirmedZeroTrackId == paused.trackId ||
                            pausedSeekMs == 0L
                        val position = if (id == null) paused.positionMs else {
                            val track = resumeQueue?.let { it.tracks[it.index] } ?: return@withLock
                            when (val prep = prepareDeferred(track, paused.positionMs, PodcastStart.RESUME, pausedSeekMs, fallbackKnown = pausedKnown, stillValid = stillValid)) {
                                CoordinatorPrepareResult.Aborted, CoordinatorPrepareResult.Reevaluate -> return@withLock
                                CoordinatorPrepareResult.Completed -> {
                                    if (stillValid()) podcastProgress?.completed()
                                    return@withLock
                                }
                                is CoordinatorPrepareResult.Ready -> {
                                    prepared = prep.session
                                    prep.session?.positionMs ?: paused.positionMs
                                }
                            }
                        }
                        val latest = mutable.value.activeState ?: return@withLock
                        if (!stillValid() || (id != null && latest.trackId != paused.trackId) ||
                            latest.state !in listOf("paused", "stopped")) return@withLock
                        if (latest.state == "paused" && (id == null || kotlin.math.abs(position - latest.positionMs) < 1_000L)) {
                            try {
                                val resumed = sendTransportAction(target, "resume", clearBusy = false, stillValid = stillValid)
                                if (resumed && stillValid()) {
                                    val sessionId = prepared?.let { podcastProgress?.commitPrepared(it, stillValid) }
                                    if (!stillValid()) return@withLock
                                    pausedSeekMs = null
                                    musicEndHandled = false
                                    clearPendingStop()
                                    if (id != null) {
                                        mutable.update {
                                            it.copy(
                                                activeQueue = resumeQueue,
                                                podcastSessionId = sessionId ?: it.podcastSessionId,
                                                explicitSeekMs = null,
                                                explicitStop = false,
                                                stopPending = false,
                                                lastTransitionAutomatic = false,
                                                busy = false,
                                            )
                                        }
                                    } else {
                                        mutable.update { it.copy(explicitStop = false, stopPending = false, busy = false) }
                                    }
                                    return@withLock
                                }
                            } finally {
                                if (stillValid()) mutable.update { it.copy(busy = false) }
                            }
                            // Direct DLNA already retried Play with its current URI under one command budget.
                            if (!stillValid() || target is ActiveCastTarget.LocalDlna) return@withLock
                        }
                        if (resumeQueue != null && stillValid()) {
                            sendPreparedQueue(target, resumeQueue, position, prepared = prepared, automatic = false, stillValid = stillValid)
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
        val stopToken = ++stopCommandToken
        val pending: PendingExplicitStop?
        synchronized(stopLock) {
            val previousPending = pendingExplicitStop?.takeIf {
                it.targetKey == target.targetKey && it.sessionId == initial.podcastSessionId
            }
            val confirmable = !initial.isUnavailable(target) && (
                previousPending != null ||
                    initial.activeState?.state in listOf("playing", "paused", "buffering")
                )
            pending = if (confirmable) {
                PendingExplicitStop(
                    token = stopToken,
                    targetKey = target.targetKey,
                    trackId = previousPending?.trackId
                        ?: initial.activeState?.trackId
                        ?: initial.activeQueue?.let { it.tracks.getOrNull(it.index)?.id },
                    sessionId = initial.podcastSessionId,
                    observedStopped = previousPending?.observedStopped,
                )
            } else null
            pendingExplicitStop = pending
            mutable.update { cur ->
                if (cur.activeTarget?.targetKey != target.targetKey) cur
                else cur.copy(stopPending = pending != null, explicitStop = false)
            }
        }
        val stillValid = { preemptEpoch == stopEpoch && queueRevision == revision }
        scope.launch {
            var confirmed = false
            try {
                confirmed = when (target) {
                    is ActiveCastTarget.Bridge -> sendTransportActionResult(
                        target,
                        "stop",
                        allowUnavailable = true,
                        clearBusy = false,
                        stillValid = stillValid,
                    ) == BridgeCommandResult.APPLIED
                    is ActiveCastTarget.LocalDlna -> {
                        var confirmedOnWire = pending != null
                        val ok = runDirectAction(clearBusy = false, stillValid = stillValid) {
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
                    if (ownsPending) pendingExplicitStop = null
                    val stillCurrent = stillValid()
                    if (stillCurrent && confirmed && ownsPending) {
                        var synthesizedStopped: CastPlaybackState? = null
                        mutable.update { cur ->
                            synthesizedStopped = null
                            if (cur.activeTarget?.targetKey != target.targetKey) cur.copy(busy = false)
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
                                            .copy(busy = false)
                                    }
                                    sameSession && matchesTrack &&
                                        prev.state == "stopped" && prev.stopReason != "ended" -> {
                                        cur.copy(explicitStop = true, stopPending = false, busy = false)
                                    }
                                    else -> cur.copy(stopPending = false, explicitStop = false, busy = false)
                                }
                            }
                        }
                        synthesizedStopped?.let { stopped ->
                            latestTargetStates[target.targetKey] =
                                TargetStateRecord(++stateRevision, stopped, awaitingConfirmation = false)
                        }
                    } else if (stillCurrent) {
                        mutable.update { cur ->
                            if (cur.activeTarget?.targetKey != target.targetKey) cur.copy(busy = false)
                            else cur.copy(stopPending = false, explicitStop = false, busy = false)
                        }
                    } else if (ownsPending) {
                        mutable.update { cur ->
                            if (cur.stopPending) cur.copy(stopPending = false) else cur
                        }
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
        clearPendingStop()
        scope.launch { sendTransportAction(target, "pause") }
    }

    fun seek(positionMs: Long) {
        val initial = mutable.value
        val target = initial.activeTarget ?: return
        val playback = initial.activeState
        val clamped = positionMs.coerceAtLeast(0L)
        if (playback?.state == "paused" && podcastEpisodeId(playback.trackId) != null) {
            queueRevision++
            pausedSeekMs = null
        }
        clearPendingStop()
        val startPreemptEpoch = preemptEpoch
        val stillValid = {
            preemptEpoch == startPreemptEpoch &&
                mutable.value.activeTarget?.targetKey == target.targetKey &&
                !mutable.value.queueCleared
        }
        scope.launch {
            outputMutex.withLock {
                if (!stillValid()) return@withLock
                inFlightSeekTarget = target
                try {
                    val ok = when (target) {
                        is ActiveCastTarget.Bridge -> dispatchBridgeCommand(
                            CastCommandRequest(
                                nodeId = target.device.nodeId,
                                deviceId = target.device.id,
                                action = "seek",
                                positionMs = clamped,
                            ),
                            clearBusy = false,
                            stillValid = stillValid,
                        ) != BridgeCommandResult.FAILED
                        is ActiveCastTarget.LocalDlna -> runDirectAction(clearBusy = false, stillValid = stillValid) {
                            dlnaController.seek(target.device, clamped)
                        }
                    }
                    if (!ok || !stillValid()) {
                        if (stillValid()) pausedSeekMs = null
                        return@withLock
                    }
                    val latest = mutable.value
                    val latestState = latest.activeState
                    val sameEpisode = latestState?.trackId != null && (playback?.trackId == null || latestState.trackId == playback.trackId)
                    val activeTrack = latest.activeQueue?.let { it.tracks.getOrNull(it.index) }
                    val episodeId = podcastEpisodeId(latestState?.trackId) ?: activeTrack?.podcastEpisodeId
                    if (sameEpisode && latestState.state == "paused" && episodeId != null) {
                        pausedSeekMs = clamped
                    }
                    if (target is ActiveCastTarget.Bridge && sameEpisode) {
                        val updatedState = latestState.copy(positionMs = clamped)
                        latestTargetStates[target.targetKey] = TargetStateRecord(++stateRevision, updatedState, awaitingConfirmation = false)
                        mutable.update { cur ->
                            if (cur.activeTarget?.targetKey != target.targetKey) cur
                            else cur.copy(
                                activeState = updatedState,
                                recoveryState = updatedState,
                                states = cur.states + (target.targetKey to updatedState),
                                explicitSeekMs = clamped,
                                confirmedZeroTrackId = if (clamped == 0L) latestState.trackId else null,
                                explicitStop = false,
                                stopPending = false,
                                busy = false,
                            )
                        }
                    } else {
                        mutable.update { cur ->
                            if (cur.activeTarget?.targetKey != target.targetKey) cur
                            else cur.copy(
                                explicitSeekMs = clamped,
                                confirmedZeroTrackId = if (clamped == 0L && sameEpisode) latestState.trackId else null,
                                explicitStop = false,
                                stopPending = false,
                                busy = false,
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
                    if (stillValid()) mutable.update { it.copy(busy = false) }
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
        scope.launch {
            outputMutex.withLock {
                var currentQueue = queue
                var firstStart = startIndex
                val skippedCompletedEntries = HashSet<String>()
                val skippedCompletedTrackIds = HashSet<String>()
                var skippedCompleted = false
                while (true) {
                    if (!autoStillValid()) return@withLock
                    val latestBefore = effectiveActiveQueue(mutable.value)
                    if (latestBefore != null && latestBefore.index >= 0) {
                        currentQueue = latestBefore
                        firstStart = latestBefore.index + 1
                    }
                    val searchFrom = maxOf(currentQueue.index + 1, firstStart)
                    val candidateIndex = (searchFrom until currentQueue.tracks.size).firstOrNull { i ->
                        val track = currentQueue.tracks[i]
                        val entryId = currentQueue.entryIds.getOrNull(i)
                        if (entryId != null) entryId !in skippedCompletedEntries
                        else track.id !in skippedCompletedTrackIds
                    } ?: break
                    val candidate = currentQueue.tracks[candidateIndex]
                    val candidateEntryId = currentQueue.entryIds.getOrNull(candidateIndex)
                    if (!candidate.isPodcast) {
                        sendPreparedQueue(
                            target = target,
                            queue = currentQueue.copy(index = candidateIndex),
                            initialPosition = 0L,
                            prepared = null,
                            automatic = true,
                            stillValid = autoStillValid,
                        )
                        return@withLock
                    }
                    when (
                        val prep = prepareDeferred(
                            candidate,
                            0L,
                            PodcastStart.AUTOMATIC,
                            null,
                            autoCandidate = candidate.id to candidateEntryId,
                            stillValid = autoStillValid,
                        )
                    ) {
                        CoordinatorPrepareResult.Aborted -> return@withLock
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
                                val verifiedIndex = latestAfter.findCandidateIndex(candidate.id, candidateEntryId, latestAfter.index)
                                if (verifiedIndex < 0) {
                                    currentQueue = latestAfter
                                    firstStart = latestAfter.index + 1
                                    continue
                                }
                                dispatchQueue = latestAfter
                                dispatchIndex = verifiedIndex
                            } else {
                                dispatchQueue = currentQueue
                                dispatchIndex = candidateIndex
                            }
                            val initialPosition = prep.session?.positionMs ?: 0L
                            sendPreparedQueue(
                                target = target,
                                queue = dispatchQueue.copy(index = dispatchIndex),
                                initialPosition = initialPosition,
                                prepared = prep.session,
                                automatic = true,
                                stillValid = autoStillValid,
                            )
                            return@withLock
                        }
                    }
                }
                if (skippedCompleted && autoStillValid()) podcastProgress?.completed()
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
                    val track = active.tracks.getOrNull(index) ?: return@withLock
                    if (track.isPodcast) {
                        onPauseLocalPlayback()
                        playQueueOnTarget(
                            target = target,
                            queue = active.copy(index = index),
                            positionMs = 0L,
                            start = PodcastStart.SELECT,
                            stillValid = stepStillValid,
                        )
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
                        playQueueOnTarget(
                            target = target,
                            queue = active.copy(index = index),
                            positionMs = 0L,
                            start = PodcastStart.SELECT,
                            stillValid = stepStillValid,
                        )
                        return@withLock
                    }
                }
                val action = if (delta > 0) "next" else "previous"
                val targetTrack = active?.tracks?.getOrNull(active.index + delta)
                val targetEntryId = active?.entryIds?.getOrNull(active.index + delta)
                val pending = PendingManualTransition(targetTrack?.id, targetEntryId)
                pendingManualTransition = pending
                try {
                    when (target) {
                        is ActiveCastTarget.Bridge -> {
                            val queue = mutable.value.activeQueue?.takeIf { it.index >= 0 }
                            val result = dispatchBridgeCommand(
                                CastCommandRequest(target.device.nodeId, target.device.id, action),
                                clearBusy = false,
                                stillValid = transportStillValid,
                            )
                            if (!transportStillValid() || result == BridgeCommandResult.FAILED) {
                                if (pendingManualTransition == pending) pendingManualTransition = null
                                return@withLock
                            }
                            if (result == BridgeCommandResult.APPLIED && queue != null) {
                                mutable.update {
                                    val index = queue.index + delta
                                    val expected = queue.tracks.getOrNull(index)
                                    val matches = expected != null && it.activeQueue?.tracks === queue.tracks &&
                                        (it.activeQueue === queue ||
                                            (it.activeState?.queueIndex == null && it.activeState?.trackId == expected.id))
                                    if (matches) it.copy(activeQueue = queue.copy(index = index), lastTransitionAutomatic = false, busy = false)
                                    else it.copy(lastTransitionAutomatic = false, busy = false)
                                }
                            }
                        }
                        is ActiveCastTarget.LocalDlna -> {
                            val ok = runDirectAction(clearBusy = false, stillValid = transportStillValid) {
                                if (delta > 0) dlnaController.next(target.device, ::proxySourceFor)
                                else dlnaController.previous(target.device, ::proxySourceFor)
                            }
                            if ((!transportStillValid() || !ok) && pendingManualTransition == pending) {
                                pendingManualTransition = null
                            }
                        }
                    }
                } finally {
                    if (transportStillValid()) mutable.update { it.copy(busy = false) }
                }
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
        clearBusy: Boolean = true,
        stillValid: () -> Boolean = { true },
    ): Boolean = when (target) {
        is ActiveCastTarget.Bridge ->
            sendTransportActionResult(target, action, allowUnavailable, clearBusy, stillValid) != BridgeCommandResult.FAILED
        is ActiveCastTarget.LocalDlna -> runDirectAction(clearBusy = clearBusy, stillValid = stillValid) {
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

    private suspend fun sendTransportActionResult(
        target: ActiveCastTarget.Bridge,
        action: String,
        allowUnavailable: Boolean = false,
        clearBusy: Boolean = true,
        stillValid: () -> Boolean = { true },
    ): BridgeCommandResult =
        if (allowUnavailable && mutable.value.isUnavailable(target)) BridgeCommandResult.UNAVAILABLE
        else dispatchBridgeCommand(
            CastCommandRequest(target.device.nodeId, target.device.id, action),
            allowUnavailable = allowUnavailable,
            clearBusy = clearBusy,
            stillValid = stillValid,
        )

    private suspend fun dispatchBridgeCommand(
        req: CastCommandRequest,
        allowUnavailable: Boolean = false,
        clearBusy: Boolean = true,
        stillValid: () -> Boolean = { true },
    ): BridgeCommandResult {
        mutable.update { it.copy(busy = true, error = null, errorCode = null) }
        return try {
            val response = repository.sendCastCommand(req)
            if (!stillValid()) BridgeCommandResult.FAILED
            else if (response.ok) BridgeCommandResult.APPLIED else {
                mutable.update { it.copy(error = AppLanguage.string(R.string.cast_err_command_failed), errorCode = "command_failed") }
                BridgeCommandResult.FAILED
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!stillValid()) return BridgeCommandResult.FAILED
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
                unavailable -> BridgeCommandResult.UNAVAILABLE
                seekWarning != null -> {
                    val message = AppLanguage.string(INITIAL_SEEK_WARNINGS.getValue(seekWarning))
                    if (req.action == "resume") mutable.value.activeTarget?.let { target ->
                        optimisticUpdateState(target) { it.copy(state = "playing", error = seekWarning) }
                    }
                    mutable.update { it.copy(error = message, errorCode = seekWarning) }
                    BridgeCommandResult.STARTED_WITHOUT_SEEK
                }
                else -> {
                    mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
                    BridgeCommandResult.FAILED
                }
            }
        } finally {
            if (clearBusy && stillValid()) mutable.update { it.copy(busy = false) }
        }
    }

    private suspend fun runDirectAction(
        clearBusy: Boolean = true,
        stillValid: () -> Boolean = { true },
        block: suspend () -> CastPlaybackState,
    ): Boolean {
        mutable.update { it.copy(busy = true, error = null, errorCode = null) }
        return try {
            val updated = block()
            if (!stillValid()) return false
            applyLocalDlnaState(updated)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (stillValid()) {
                mutable.update {
                    it.copy(error = e.message ?: "DLNA error", errorCode = "dlna_failed")
                }
            }
            false
        } finally {
            if (clearBusy && stillValid()) mutable.update { it.copy(busy = false) }
        }
    }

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
            mutable.update { cur ->
                keepPending = false
                matchedStopped = null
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
                    return@update updated.copy(activeState = null, stopPending = false, explicitStop = false, error = null, errorCode = "device_offline")
                }
                val postClearSnapshot = startStateRevision != null && activeKey !in latestTargetStates
                val online = if (cur.errorCode == "device_offline") updated.copy(error = null, errorCode = null) else updated
                val playback = effectiveStates[activeKey]
                keepPending = matchesPendingStop(snapshotPending, activeKey, playback, cur.podcastSessionId)
                matchedStopped = if (keepPending && playback?.state == "stopped") playback else null
                online.copy(activeTarget = ActiveCastTarget.Bridge(available))
                    .withActivePlayback(
                        playback,
                        postClearSnapshot = postClearSnapshot,
                        manualTransitionMatched = resolveManualTransition(cur, playback),
                        explicitStop = false,
                        stopPending = keepPending,
                    )
            }
            if (snapshotPending != null && pendingExplicitStop?.token == snapshotPending.token &&
                (mutable.value.activeTarget as? ActiveCastTarget.Bridge)?.targetKey == snapshotPending.targetKey) {
                if (keepPending) {
                    snapshotPending.observedStopped = matchedStopped
                } else {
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
            mutable.update { cur ->
                keepPending = false
                matchedStopped = null
                updatedActive = false
                val updated = cur.copy(states = cur.states + (state.targetId to state))
                if (cur.activeTarget?.targetKey == state.targetId) {
                    updatedActive = true
                    keepPending = matchesPendingStop(snapshotPending, state.targetId, state, cur.podcastSessionId)
                    matchedStopped = if (keepPending && state.state == "stopped") state else null
                    updated.withActivePlayback(
                        state,
                        errorCode,
                        manualTransitionMatched = resolveManualTransition(cur, state),
                        explicitStop = false,
                        stopPending = keepPending,
                    )
                } else updated
            }
            if (updatedActive && snapshotPending != null && pendingExplicitStop?.token == snapshotPending.token) {
                if (keepPending) {
                    snapshotPending.observedStopped = matchedStopped
                } else {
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

    private fun maybeAdvanceMixedMusicEnd() {
        val current = mutable.value
        val target = current.activeTarget ?: return
        val playback = current.activeState ?: return
        if (playback.state in listOf("playing", "buffering")) {
            musicEndHandled = false
            return
        }
        if (current.queueCleared || musicEndHandled) return
        if (latestTargetStates[target.targetKey]?.awaitingConfirmation == true) return
        val trackId = playback.trackId ?: return
        if (playback.state != "stopped" || playback.stopReason != "ended" || podcastEpisodeId(trackId) != null) return
        val active = effectiveActiveQueue(current, playback) ?: return
        if (active.index < 0 || active.tracks.getOrNull(active.index)?.id != trackId) return
        val nextIndex = active.index + 1
        val nextTrack = active.tracks.getOrNull(nextIndex) ?: return
        val windowEnd = current.activeQueue?.let { it.windowOffset + it.windowSize } ?: Int.MAX_VALUE
        if (!nextTrack.isPodcast && nextIndex < windowEnd) return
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
        val offlineFile = repository.downloads.file(track.id)
        if (offlineFile != null) {
            val offlineFormat = repository.downloads.entries.value
                .firstOrNull { it.track.id == track.id }
                ?.audioFormat
                ?: track.format
            val mime = mimeTypeForTrackFormat(offlineFormat)
            return ProxySource.LocalFile(
                file = offlineFile,
                mimeType = mime,
                dlnaFeatures = dlnaFeaturesForMime(mime),
            )
        }

        val original = repository.originalStream(track.id)
        val useAacTranscode = !track.isPodcast && track.format.equals("opus", ignoreCase = true) && "opus" !in device.supportedCodecs
        val streamUrl = if (useAacTranscode) PlaybackRequest.url(original, 320) else original
        val mime = if (useAacTranscode) "audio/mp4" else mimeTypeForTrackFormat(track.format)
        val coverUrl = when {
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
