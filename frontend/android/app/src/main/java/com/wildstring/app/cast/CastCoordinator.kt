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
import com.wildstring.app.data.PlaybackRequest
import com.wildstring.app.data.PodcastPreparation
import com.wildstring.app.data.PodcastProgress
import com.wildstring.app.data.PodcastStart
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

private enum class BridgeCommandResult { APPLIED, STARTED_WITHOUT_SEEK, FAILED }

private data class TargetStateRecord(
    val revision: Long,
    val state: CastPlaybackState,
    val awaitingConfirmation: Boolean,
    val before: CastPlaybackState? = null,
)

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
) {
    internal fun indexIn(live: CastQueue): Int {
        val track = tracks.getOrNull(index) ?: return -1
        val entryId = entryIds.getOrNull(index)
        if (entryId != null && live.entryIds.isNotEmpty()) return live.entryIds.indexOf(entryId)
        val occurrence = tracks.take(index).count { it.id == track.id }
        return live.tracks.indices.filter { live.tracks[it].id == track.id }.getOrElse(occurrence) { -1 }
    }

    internal fun reported(state: CastPlaybackState?): CastQueue {
        val id = state?.trackId ?: return this
        val reportedIndex = state.queueIndex
        if (reportedIndex != null && tracks.getOrNull(reportedIndex)?.id == id) return if (index == reportedIndex) this else copy(index = reportedIndex)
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
): CastUiState {
    if (queueCleared) {
        if (playback == null) return this
        if (playback.state == "stopped") {
            return copy(activeState = playback, activeQueue = null, remoteTrack = null, clearedPlayback = null)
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
    return copy(
        activeState = playback,
        activeQueue = activeQueue?.reported(playback),
        remoteTrack = remoteTrack?.takeIf { it.id == playback?.trackId },
        // A stopped renderer may reset RelTime to zero. Keep the episode bookmark for handoff.
        recoveryState = when {
            playback?.trackId == null -> recoveryState
            playback.state == "stopped" && playback.positionMs == 0L &&
                playback.trackId == recoveryState?.trackId && podcastEpisodeId(playback.trackId) != null -> recoveryState
            else -> playback
        },
        queueCleared = false,
        clearedPlayback = null,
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
    private var preparingPodcast: Job? = null
    private var pausedSeekMs: Long? = null
    internal var queueRevision = 0L
        set(value) {
            field = value
            preparingPodcast?.cancel()
        }
    private var snapshotEpoch = 0L
    private var deviceListEpoch = 0L
    private var stateRevision = 0L
    private val latestTargetStates = mutableMapOf<String, TargetStateRecord>()
    private var pendingHandoff: Pair<CastQueue, Long>? = null
    private var discoveryJob: Job? = null
    private var dlnaPollJob: Job? = null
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

    internal fun updateRemoteTrack(track: Track) {
        mutable.update { if (it.remoteTrackId == track.id) it.copy(remoteTrack = track) else it }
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
        mutable.value = CastUiState()
    }

    fun close() {
        preparingPodcast?.cancel()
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

    private suspend fun captureRemoteQueue(current: CastUiState, liveQueue: CastQueue?): Pair<CastQueue, Long>? {
        if (current.queueCleared) return null
        val captured = pendingHandoff ?: run {
            val remote = current.recoveryState ?: return null
            val id = remote.trackId ?: return null
            val queue = current.activeQueue?.reported(remote)?.takeIf { it.index >= 0 } ?: run {
                val liveOccurrence = liveQueue?.reported(remote)?.takeIf { it.index >= 0 }
                if (liveOccurrence != null) return liveOccurrence to remote.positionMs.coerceAtLeast(0L)
                val track = repository.knownTracks[id] ?: repository.track(id)
                require(track.id == id && track.isAvailable) {
                    AppLanguage.string(R.string.cast_err_command_failed)
                }
                CastQueue(listOf(track), 0)
            }
            queue to remote.positionMs.coerceAtLeast(0L)
        }
        if (liveQueue == null) return captured
        val (queue, position) = captured
        val liveIndex = queue.indexIn(liveQueue)
        return when {
            liveIndex >= 0 -> liveQueue.copy(index = liveIndex) to position
            queue.entryIds.isNotEmpty() -> liveQueue to 0L
            else -> captured
        }
    }

    private fun switchTarget(target: ActiveCastTarget, liveQueue: CastQueue?, localPositionMs: Long) = scope.launch {
        if (mutable.value.activeTarget?.targetKey != target.targetKey) preparingPodcast?.cancel()
        outputMutex.withLock {
            val current = mutable.value
            val previous = current.activeTarget
            if (previous?.targetKey == target.targetKey) return@withLock
            val handoff = try {
                captureRemoteQueue(current, liveQueue) ?: liveQueue?.let { it to localPositionMs }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
                return@withLock
            }
            if (previous != null && !sendTransportAction(previous, "stop", allowUnavailable = true)) return@withLock
            dlnaPollJob?.cancel()
            onPauseLocalPlayback()
            pendingHandoff = handoff
            mutable.update {
                val reported = it.states[target.targetKey].takeUnless {
                    handoff != null && previous != null
                }
                it.copy(
                    activeTarget = target, activeState = reported, activeQueue = null, remoteTrack = null,
                    recoveryState = reported?.takeIf { state -> state.trackId != null },
                    queueCleared = false, clearedPlayback = null,
                    error = null, errorCode = null,
                )
            }
            if (target is ActiveCastTarget.LocalDlna) startDlnaPolling(target.device)
            if (handoff != null) playQueueOnTarget(target, handoff.first, handoff.second)
        }
    }

    fun selectLocal(onRestore: (CastQueue, Long) -> Unit = { _, _ -> }) =
        selectLocalWithQueue({ null }, onRestore)

    internal fun selectLocalWithQueue(
        liveQueue: () -> CastQueue?,
        onRestore: (CastQueue, Long) -> Unit,
    ) = scope.launch {
        preparingPodcast?.cancel()
        outputMutex.withLock {
            val current = mutable.value
            val target = current.activeTarget ?: return@withLock
            val handoff = try {
                captureRemoteQueue(current, liveQueue())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!mutable.value.isUnavailable(target)) {
                    mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
                    return@withLock
                }
                null
            }
            if (!sendTransportAction(target, "stop", allowUnavailable = true)) return@withLock
            dlnaPollJob?.cancel()
            pendingHandoff = null
            mutable.update {
                it.copy(
                    activeTarget = null, activeState = null, activeQueue = null, recoveryState = null, remoteTrack = null,
                    queueCleared = false, clearedPlayback = null, error = null, errorCode = null,
                )
            }
            if (handoff != null) onRestore(handoff.first, handoff.second)
        }
    }

    internal fun clearQueue(onClear: () -> Unit): Job {
        val revision = ++queueRevision
        return scope.launch {
            outputMutex.withLock {
                if (queueRevision != revision) return@withLock
                val target = mutable.value.activeTarget
                if (target != null) {
                    if (!sendTransportAction(target, "stop", allowUnavailable = true) || queueRevision != revision) return@withLock
                    snapshotEpoch++
                    latestTargetStates.remove(target.targetKey)
                    pendingHandoff = null
                    mutable.update { current ->
                        val stopped = current.activeState?.copy(state = "stopped", trackId = null, queueIndex = null, positionMs = 0L)
                        current.copy(
                            activeQueue = null,
                            remoteTrack = null,
                            activeState = stopped,
                            recoveryState = null,
                            queueCleared = true,
                            clearedPlayback = when {
                                current.queueCleared -> current.clearedPlayback
                                current.activeState?.state == "stopped" -> null
                                else -> current.activeState?.takeIf { it.trackId != null } ?: current.recoveryState
                            },
                            states = current.states - target.targetKey + listOfNotNull(stopped).associateBy { it.targetId },
                        )
                    }
                }
                onClear()
            }
        }
    }

    internal fun selectQueueItem(
        queue: List<Track?>, index: Int, positionMs: Long = 0L, entryIds: List<String> = emptyList(),
        entryStillPresent: (() -> Boolean)? = null,
        requestedMs: Long? = null,
        start: PodcastStart = PodcastStart.SELECT,
    ): Boolean {
        val target = mutable.value.activeTarget ?: return false
        val eligible = CastQueue.fromLocal(queue, index, entryIds) ?: return true
        val revision = ++queueRevision
        scope.launch {
            outputMutex.withLock {
                if (queueRevision != revision || entryStillPresent?.invoke() == false ||
                    mutable.value.activeTarget?.targetKey != target.targetKey) return@withLock
                onPauseLocalPlayback()
                playQueueOnTarget(target, eligible, positionMs, start, requestedMs)
            }
        }
        return true
    }

    /** Only explicit selections/seeks supply requestedMs. Renderer positions are offline fallbacks. */
    private suspend fun preparePosition(track: Track, fallback: Long, start: PodcastStart, requestedMs: Long?): Long? {
        val id = track.podcastEpisodeId ?: return fallback.coerceAtLeast(0L)
        val progress = podcastProgress ?: return null
        preparingPodcast = kotlinx.coroutines.currentCoroutineContext()[Job]
        return try {
            val prepared = progress.prepare(id, track.title, track.durationMs, requestedMs,
                automatic = start == PodcastStart.AUTOMATIC,
                fallbackMs = fallback.takeIf { it > 0L } ?: track.podcast?.resumePositionMs?.takeIf { it > 0L },
                explicitRestart = start == PodcastStart.SELECT && requestedMs == 0L, start = start)
            if (prepared == PodcastPreparation.Completed) progress.completed()
            (prepared as? PodcastPreparation.Play)?.positionMs
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            progress.playbackProblem()
            null
        } finally {
            preparingPodcast = null
        }
    }

    private suspend fun playQueueOnTarget(
        target: ActiveCastTarget, queue: CastQueue, positionMs: Long,
        start: PodcastStart = PodcastStart.SELECT, requestedMs: Long? = null,
    ) {
        val position = preparePosition(queue.tracks[queue.index], positionMs, start, requestedMs) ?: return
        sendPreparedQueue(target, queue, position)
    }

    private suspend fun sendPreparedQueue(target: ActiveCastTarget, queue: CastQueue, initialPosition: Long) {
        pausedSeekMs = null
        val before = mutable.value.states[target.targetKey]
        val beforeReport = latestTargetStates[target.targetKey]
        var seekFailed = false
        val sent = when (target) {
            is ActiveCastTarget.Bridge -> {
                val offset = if (queue.index < MUSIC_QUEUE_LIMIT) 0 else queue.index
                val window = CastQueue(
                    queue.tracks.drop(offset).take(MUSIC_QUEUE_LIMIT), queue.index - offset,
                    queue.entryIds.drop(offset).take(MUSIC_QUEUE_LIMIT),
                )
                val result = dispatchBridgeCommand(
                    CastCommandRequest(
                        nodeId = target.device.nodeId,
                        deviceId = target.device.id,
                        action = "play_queue",
                        trackIds = window.tracks.map { it.id },
                        startIndex = window.index,
                        positionMs = initialPosition,
                    ),
                )
                if (result == BridgeCommandResult.FAILED) return
                seekFailed = result == BridgeCommandResult.STARTED_WITHOUT_SEEK
                window
            }
            is ActiveCastTarget.LocalDlna -> {
                val ok = runDirectAction {
                    dlnaController.playQueue(target.device, queue.tracks, queue.index, initialPosition, ::proxySourceFor)
                }
                if (!ok) return
                queue
            }
        }
        pendingHandoff = null
        val track = sent.tracks[sent.index]
        val latestReport = latestTargetStates[target.targetKey]
        val lastState = mutable.value.states[target.targetKey]
        val reported = lastState?.takeIf {
            it.matchesCommitted(track.id, sent.index, seekFailed) &&
                (it.hasPlaybackChangeFrom(before) ||
                    (latestReport !== beforeReport && latestReport != null && !it.hasPlaybackChangeFrom(latestReport.state)))
        }
        val committed = reported ?: CastPlaybackState(
            nodeId = (target as? ActiveCastTarget.Bridge)?.device?.nodeId ?: DirectDlnaController.LOCAL_NODE_ID,
            deviceId = (target as? ActiveCastTarget.Bridge)?.device?.id ?: (target as ActiveCastTarget.LocalDlna).device.normalizedId,
            targetId = target.targetKey,
            state = if (seekFailed) "playing" else "stopped",
            trackId = track.id,
            queueIndex = sent.index,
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
                activeQueue = sent,
                podcastSessionId = track.podcastEpisodeId?.let { podcastProgress?.sessionId(it) },
                states = if (seekFailed && reported == null) current.states + (target.targetKey to committed) else current.states,
                recoveryState = committed, queueCleared = false, clearedPlayback = null,
            )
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
            scope.launch {
                outputMutex.withLock {
                    if (queueRevision != revision || entryStillPresent?.invoke() == false ||
                        pendingHandoff == null || mutable.value.activeTarget?.targetKey != target.targetKey) return@withLock
                    val handoff = captureRemoteQueue(mutable.value, CastQueue.fromLocal(queueTracks, activeIndex, entryIds))
                    if (handoff != null) playQueueOnTarget(target, handoff.first, handoff.second)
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
                scope.launch {
                    outputMutex.withLock {
                        val current = mutable.value
                        if (queueRevision != revision || current.activeTarget?.targetKey != target.targetKey || current.queueCleared) return@withLock
                        val queue = current.activeQueue ?: pausedQueue ?: CastQueue.fromLocal(queueTracks, activeIndex, entryIds)
                        val resumeQueue = queue?.reported(paused)?.takeIf { it.index >= 0 }
                            ?: current.remoteTrack?.takeIf { it.isPodcast && it.id == paused.trackId }?.let { CastQueue(listOf(it), 0) }
                        val id = podcastEpisodeId(paused.trackId)
                        val position = if (id == null) paused.positionMs else {
                            val track = resumeQueue?.let { it.tracks[it.index] } ?: return@withLock
                            preparePosition(track, paused.positionMs, PodcastStart.RESUME, pausedSeekMs) ?: return@withLock
                        }
                        val latest = mutable.value.activeState ?: return@withLock
                        if (queueRevision != revision || entryStillPresent?.invoke() == false || (id != null && latest.trackId != paused.trackId) ||
                            latest.state !in listOf("paused", "stopped")) return@withLock
                        pausedSeekMs = null
                        if (latest.state == "paused" && (id == null || kotlin.math.abs(position - latest.positionMs) < 1_000L)) {
                            if (id != null) mutable.update {
                                it.copy(activeQueue = resumeQueue, podcastSessionId = podcastProgress?.sessionId(id))
                            }
                            // Direct DLNA already retried Play with its current URI under one command budget.
                            if (sendTransportAction(target, "resume") || target is ActiveCastTarget.LocalDlna) return@withLock
                        }
                        if (resumeQueue != null && queueRevision == revision && entryStillPresent?.invoke() != false)
                            sendPreparedQueue(target, resumeQueue, position)
                    }
                }
            }
            initial.activeState?.state in listOf("playing", "buffering") -> Unit
            else -> if (queueTracks.getOrNull(activeIndex) != null) {
                val resume = initial.recoveryState?.takeIf {
                    initial.activeState?.state == "stopped" && it.trackId == queueTracks[activeIndex]?.id
                }
                selectQueueItem(queueTracks, activeIndex, resume?.positionMs ?: positionMs, entryIds, onStarting?.invoke(),
                    start = if (resume != null) PodcastStart.RESUME else PodcastStart.SELECT)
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
        val target = mutable.value.activeTarget ?: return false
        queueRevision++
        scope.launch { sendTransportAction(target, "stop", allowUnavailable = true) }
        return true
    }

    internal fun pauseRemote() {
        val target = mutable.value.activeTarget ?: return
        queueRevision++
        scope.launch { sendTransportAction(target, "pause") }
    }

    fun seek(positionMs: Long) {
        val target = mutable.value.activeTarget ?: return
        val playback = mutable.value.activeState
        if (playback?.state == "paused" && podcastEpisodeId(playback.trackId) != null) {
            queueRevision++
            pausedSeekMs = positionMs.coerceAtLeast(0L)
        }
        scope.launch {
            when (target) {
                is ActiveCastTarget.Bridge -> dispatchBridgeCommand(
                    CastCommandRequest(
                        nodeId = target.device.nodeId,
                        deviceId = target.device.id,
                        action = "seek",
                        positionMs = positionMs.coerceAtLeast(0L),
                    ),
                )
                is ActiveCastTarget.LocalDlna -> runDirectAction {
                    dlnaController.seek(target.device, positionMs.coerceAtLeast(0L))
                }
            }
        }
    }

    fun step(delta: Int, automatic: Boolean = false) {
        val target = mutable.value.activeTarget ?: return
        if (mutable.value.queueCleared) return
        val active = mutable.value.activeQueue
        if (active != null && active.index >= 0) {
            val index = active.index + delta
            val track = active.tracks.getOrNull(index)
            if (track?.isPodcast == true) {
                selectQueueItem(active.tracks, index, track.podcast?.resumePositionMs ?: 0L, active.entryIds,
                    start = if (automatic) PodcastStart.AUTOMATIC else PodcastStart.SELECT)
                return
            }
            if (automatic || (track == null && active.tracks[active.index].isPodcast)) return
        } else if (automatic) return
        val action = if (delta > 0) "next" else "previous"
        scope.launch {
            outputMutex.withLock {
                if (mutable.value.queueCleared || mutable.value.activeTarget?.targetKey != target.targetKey) return@withLock
                when (target) {
                    is ActiveCastTarget.Bridge -> {
                        val queue = mutable.value.activeQueue?.takeIf { it.index >= 0 }
                        val result = dispatchBridgeCommand(CastCommandRequest(target.device.nodeId, target.device.id, action))
                        if (result == BridgeCommandResult.APPLIED && queue != null) {
                            mutable.update {
                                val index = queue.index + delta
                                val expected = queue.tracks.getOrNull(index)
                                val matches = expected != null && it.activeQueue?.tracks === queue.tracks &&
                                    (it.activeQueue === queue ||
                                        (it.activeState?.queueIndex == null && it.activeState?.trackId == expected.id))
                                if (matches) it.copy(activeQueue = queue.copy(index = index)) else it
                            }
                        }
                    }
                    is ActiveCastTarget.LocalDlna -> runDirectAction {
                        if (delta > 0) dlnaController.next(target.device, ::proxySourceFor)
                        else dlnaController.previous(target.device, ::proxySourceFor)
                    }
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

    private suspend fun sendTransportAction(target: ActiveCastTarget, action: String, allowUnavailable: Boolean = false): Boolean =
        when (target) {
            is ActiveCastTarget.Bridge -> {
                if (allowUnavailable && mutable.value.isUnavailable(target)) true
                else dispatchBridgeCommand(CastCommandRequest(target.device.nodeId, target.device.id, action), allowUnavailable) != BridgeCommandResult.FAILED
            }
            is ActiveCastTarget.LocalDlna -> runDirectAction {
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

    private suspend fun dispatchBridgeCommand(req: CastCommandRequest, allowUnavailable: Boolean = false): BridgeCommandResult {
        mutable.update { it.copy(busy = true, error = null, errorCode = null) }
        return try {
            if (repository.sendCastCommand(req).ok) BridgeCommandResult.APPLIED else {
                mutable.update { it.copy(error = AppLanguage.string(R.string.cast_err_command_failed), errorCode = "command_failed") }
                BridgeCommandResult.FAILED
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
                unavailable -> BridgeCommandResult.APPLIED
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
            mutable.update { it.copy(busy = false) }
        }
    }

    private suspend fun runDirectAction(block: suspend () -> CastPlaybackState): Boolean {
        mutable.update { it.copy(busy = true, error = null, errorCode = null) }
        return try {
            val updated = block()
            applyLocalDlnaState(updated)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutable.update {
                it.copy(error = e.message ?: "DLNA error", errorCode = "dlna_failed")
            }
            false
        } finally {
            mutable.update { it.copy(busy = false) }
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
        mutable.update { cur ->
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
                return@update updated.copy(activeState = null, error = null, errorCode = "device_offline")
            }
            val postClearSnapshot = startStateRevision != null && activeKey !in latestTargetStates
            val online = if (cur.errorCode == "device_offline") updated.copy(error = null, errorCode = null) else updated
            online.copy(activeTarget = ActiveCastTarget.Bridge(available))
                .withActivePlayback(effectiveStates[activeKey], postClearSnapshot = postClearSnapshot)
        }
    }

    private fun applyBridgeDeviceState(state: CastPlaybackState) = applyDeviceState(state, "remote_error")

    private fun applyLocalDlnaState(state: CastPlaybackState) = applyDeviceState(state, "dlna_failed")

    private fun applyDeviceState(state: CastPlaybackState, errorCode: String) {
        latestTargetStates[state.targetId] = TargetStateRecord(++stateRevision, state, awaitingConfirmation = false)
        mutable.update { cur ->
            val updated = cur.copy(states = cur.states + (state.targetId to state))
            if (cur.activeTarget?.targetKey == state.targetId) updated.withActivePlayback(state, errorCode) else updated
        }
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
