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
import com.wildstring.app.data.Repository
import com.wildstring.app.data.Track
import com.wildstring.app.data.extractHttpErrorDetail
import com.wildstring.app.data.friendlyError
import com.wildstring.app.playback.MUSIC_QUEUE_LIMIT
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import retrofit2.HttpException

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

data class CastQueue(val tracks: List<Track>, val index: Int) {
    internal fun reported(state: CastPlaybackState?): CastQueue {
        val id = state?.trackId ?: return this
        val reportedIndex = state.queueIndex
        if (reportedIndex != null && tracks.getOrNull(reportedIndex)?.id == id) return if (index == reportedIndex) this else copy(index = reportedIndex)
        if (tracks.getOrNull(index)?.id == id) return this
        val next = (index + 1 until tracks.size).firstOrNull { tracks[it].id == id }
        return copy(index = next ?: tracks.indexOfLast { it.id == id })
    }

    companion object {
        internal fun fromLocal(tracks: List<Track?>, index: Int): CastQueue? {
            val eligible = tracks.withIndex().filter { it.value?.let { track -> !track.isPodcast && track.isAvailable } == true }
            val start = eligible.indexOfFirst { it.index == index }
            return if (start < 0) null else CastQueue(eligible.mapNotNull { it.value }, start)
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

    private var discoveryJob: Job? = null
    private var dlnaPollJob: Job? = null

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
        sse.stop()
        discoveryJob?.cancel()
        dlnaPollJob?.cancel()
        val previous = mutable.value.activeTarget
        if (previous is ActiveCastTarget.LocalDlna) {
            scope.launch(Dispatchers.IO) { runCatching { dlnaController.stop(previous.device) } }
        }
        mediaProxy.revokeAll()
        mutable.value = CastUiState()
    }

    fun close() {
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
        try {
            val snap = repository.castSnapshot()
            applyBridgeSnapshot(snap)
            if (!silent) {
                mutable.update { it.copy(error = null, errorCode = null) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
        val onWifi = DirectDlnaDiscovery.isOnLanWifi(context)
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

    fun selectBridgeDevice(device: CastDevice, queueTracks: List<Track?>, activeIndex: Int, positionMs: Long) =
        switchTarget(ActiveCastTarget.Bridge(device), queueTracks, activeIndex, positionMs)

    fun selectDirectDevice(device: DlnaDevice, queueTracks: List<Track?>, activeIndex: Int, positionMs: Long) =
        switchTarget(ActiveCastTarget.LocalDlna(device), queueTracks, activeIndex, positionMs)

    private suspend fun captureRemoteQueue(current: CastUiState): Pair<CastQueue, Long>? {
        val target = current.activeTarget ?: return null
        val remote = current.activeState ?: current.states[target.targetKey] ?: return null
        val id = remote.trackId ?: return null
        val queue = current.activeQueue?.reported(remote)?.takeIf { it.index >= 0 } ?: run {
            val track = repository.knownTracks[id] ?: repository.track(id)
            if (!track.isAvailable || track.isPodcast) return null
            CastQueue(listOf(track), 0)
        }
        return queue to remote.positionMs.coerceAtLeast(0L)
    }

    private fun switchTarget(
        target: ActiveCastTarget,
        queueTracks: List<Track?>,
        localIndex: Int,
        localPositionMs: Long,
    ) = scope.launch {
        val current = mutable.value
        val previous = current.activeTarget
        if (previous?.targetKey == target.targetKey) return@launch
        val handoff = try {
            captureRemoteQueue(current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
            return@launch
        }
        if (previous != null && !sendTransportAction(previous, "stop", allowUnavailable = true)) return@launch
        dlnaPollJob?.cancel()
        onPauseLocalPlayback()
        mutable.update {
            it.copy(activeTarget = target, activeState = it.states[target.targetKey], activeQueue = null, error = null, errorCode = null)
        }
        if (target is ActiveCastTarget.LocalDlna) startDlnaPolling(target.device)
        val queue = handoff?.first ?: CastQueue.fromLocal(queueTracks, localIndex)
        if (queue != null) playQueueOnTarget(target, queue, handoff?.second ?: localPositionMs)
    }

    fun selectLocal(onRestore: (CastQueue, Long) -> Unit = { _, _ -> }) = scope.launch {
        val current = mutable.value
        val target = current.activeTarget ?: return@launch
        var restoreError: String? = null
        val handoff = try {
            captureRemoteQueue(current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            restoreError = friendlyError(e)
            null
        }
        if (!sendTransportAction(target, "stop", allowUnavailable = true)) return@launch
        dlnaPollJob?.cancel()
        mutable.update { it.copy(activeTarget = null, activeState = null, activeQueue = null, error = restoreError, errorCode = null) }
        if (handoff != null) onRestore(handoff.first, handoff.second)
    }

    fun clearQueue(onClear: () -> Unit) = scope.launch {
        val target = mutable.value.activeTarget
        if (target != null) {
            if (!sendTransportAction(target, "stop", allowUnavailable = true)) return@launch
            mutable.update { current ->
                val stopped = current.activeState?.copy(state = "stopped", trackId = null, queueIndex = null, positionMs = 0L)
                current.copy(
                    activeQueue = null,
                    activeState = stopped,
                    states = current.states - target.targetKey + listOfNotNull(stopped).associateBy { it.targetId },
                )
            }
        }
        onClear()
    }

    internal fun selectQueueItem(queue: List<Track?>, index: Int, positionMs: Long = 0L): Boolean {
        val target = mutable.value.activeTarget ?: return false
        val selected = queue.getOrNull(index)
        if (selected?.isPodcast == true) return false
        val eligible = CastQueue.fromLocal(queue, index) ?: return true
        onPauseLocalPlayback()
        scope.launch { playQueueOnTarget(target, eligible, positionMs) }
        return true
    }

    private suspend fun playQueueOnTarget(target: ActiveCastTarget, queue: CastQueue, positionMs: Long) {
        when (target) {
            is ActiveCastTarget.Bridge -> {
                val offset = if (queue.index < MUSIC_QUEUE_LIMIT) 0 else queue.index
                val sent = CastQueue(queue.tracks.drop(offset).take(MUSIC_QUEUE_LIMIT), queue.index - offset)
                if (dispatchBridgeCommand(
                    CastCommandRequest(
                        nodeId = target.device.nodeId,
                        deviceId = target.device.id,
                        action = "play_queue",
                        trackIds = sent.tracks.map { it.id },
                        startIndex = sent.index,
                        positionMs = positionMs.coerceAtLeast(0L),
                    ),
                )) mutable.update { it.copy(activeQueue = sent) }
            }
            is ActiveCastTarget.LocalDlna -> if (runDirectAction {
                dlnaController.playQueue(target.device, queue.tracks, queue.index, positionMs, ::proxySourceFor)
            }) mutable.update { it.copy(activeQueue = queue) }
        }
    }

    fun toggle(queueTracks: List<Track?>, activeIndex: Int, positionMs: Long) {
        val playing = mutable.value.activeState?.state in listOf("playing", "buffering")
        setPlaying(!playing, queueTracks, activeIndex, positionMs)
    }

    internal fun setPlaying(playing: Boolean, queueTracks: List<Track?>, activeIndex: Int, positionMs: Long) {
        val target = mutable.value.activeTarget ?: return
        when {
            !playing -> scope.launch { sendTransportAction(target, "pause") }
            mutable.value.activeState?.state == "paused" -> scope.launch { sendTransportAction(target, "resume") }
            mutable.value.activeState?.state in listOf("playing", "buffering") -> Unit
            else -> selectQueueItem(queueTracks, activeIndex, positionMs)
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
        scope.launch { sendTransportAction(target, "stop", allowUnavailable = true) }
        return true
    }

    fun seek(positionMs: Long) {
        val target = mutable.value.activeTarget ?: return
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

    fun step(delta: Int) {
        val target = mutable.value.activeTarget ?: return
        val action = if (delta > 0) "next" else "previous"
        scope.launch {
            when (target) {
                is ActiveCastTarget.Bridge -> {
                    val queue = mutable.value.activeQueue
                    if (dispatchBridgeCommand(CastCommandRequest(target.device.nodeId, target.device.id, action)) && queue != null) {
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
                val current = mutable.value
                val unavailable = current.loaded && (
                    current.nodes.none { it.id == target.device.nodeId && it.online } ||
                    current.bridgeDevices.none { it.targetId == target.targetKey }
                )
                if (allowUnavailable && unavailable) true
                else dispatchBridgeCommand(CastCommandRequest(target.device.nodeId, target.device.id, action), allowUnavailable)
            }
            is ActiveCastTarget.LocalDlna -> runDirectAction {
                when (action) {
                    "pause" -> dlnaController.pause(target.device)
                    "resume" -> dlnaController.resume(target.device)
                    else -> {
                        val current = mutable.value
                        val absent = !current.wifiConnected || current.allLocalDevices.none { it.normalizedId == target.device.normalizedId }
                        dlnaController.stop(target.device, offline = allowUnavailable && absent)
                    }
                }
            }
        }

    private suspend fun dispatchBridgeCommand(req: CastCommandRequest, allowUnavailable: Boolean = false): Boolean {
        mutable.update { it.copy(busy = true, error = null, errorCode = null) }
        return try {
            val ok = repository.sendCastCommand(req).ok
            if (!ok) mutable.update { it.copy(error = AppLanguage.string(R.string.cast_err_command_failed), errorCode = "command_failed") }
            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val unavailable = allowUnavailable && e is HttpException && when (e.code()) {
                404 -> extractHttpErrorDetail(e)?.let { "cast_device_not_found" in it || "cast_node_not_found" in it } == true
                409 -> extractHttpErrorDetail(e)?.contains("cast_node_offline") == true
                502 -> extractHttpErrorDetail(e)?.contains("cast_node_disconnected") == true
                else -> false
            }
            if (!unavailable) mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
            unavailable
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

    private fun applyBridgeSnapshot(snapshot: CastSnapshot) {
        mutable.update { cur ->
            val deduped = deduplicateDirectDevices(snapshot.nodes, snapshot.devices, cur.allLocalDevices)
            var nextTarget = cur.activeTarget
            var nextError = cur.error
            var nextErrorCode = cur.errorCode
            var nextActiveState = cur.activeState
            var offlinePlayback: CastPlaybackState? = null

            if (nextTarget is ActiveCastTarget.Bridge) {
                val activeDev = nextTarget.device
                val stillListed = snapshot.devices.firstOrNull { it.targetId == activeDev.targetId }
                if (stillListed != null && snapshot.nodes.any { it.id == activeDev.nodeId && it.online }) {
                    nextTarget = ActiveCastTarget.Bridge(stillListed)
                    nextActiveState = snapshot.states[stillListed.targetId] ?: cur.activeState
                    if (nextErrorCode == "device_offline") {
                        nextError = null
                        nextErrorCode = null
                    }
                } else {
                    offlinePlayback = cur.activeState ?: cur.states[activeDev.targetId]
                    nextActiveState = null
                    nextErrorCode = "device_offline"
                    nextError = null
                }
            }

            cur.copy(
                nodes = snapshot.nodes,
                bridgeDevices = snapshot.devices,
                directDevices = deduped,
                states = cur.states.filterValues { it.nodeId == DirectDlnaController.LOCAL_NODE_ID } + snapshot.states +
                    listOfNotNull(offlinePlayback).associateBy { it.targetId },
                activeTarget = nextTarget,
                activeState = nextActiveState,
                activeQueue = cur.activeQueue?.reported(nextActiveState),
                loaded = true,
                error = nextError,
                errorCode = nextErrorCode,
            )
        }
    }

    private fun applyBridgeDeviceState(state: CastPlaybackState) {
        mutable.update { cur ->
            val nextStates = cur.states + (state.targetId to state)
            val isForActive = (cur.activeTarget as? ActiveCastTarget.Bridge)?.device?.targetId == state.targetId
            cur.copy(
                states = nextStates,
                activeState = if (isForActive) state else cur.activeState,
                activeQueue = if (isForActive) cur.activeQueue?.reported(state) else cur.activeQueue,
                error = if (isForActive && !state.error.isNullOrBlank()) state.error else cur.error,
                errorCode = if (isForActive && !state.error.isNullOrBlank()) "remote_error" else cur.errorCode,
            )
        }
    }

    private fun applyLocalDlnaState(state: CastPlaybackState) {
        mutable.update { cur ->
            val nextStates = cur.states + (state.targetId to state)
            val isForActive = cur.activeTarget?.targetKey == state.targetId
            cur.copy(
                states = nextStates,
                activeState = if (isForActive) state else cur.activeState,
                activeQueue = if (isForActive) cur.activeQueue?.reported(state) else cur.activeQueue,
                error = if (isForActive && !state.error.isNullOrBlank()) state.error else cur.error,
                errorCode = if (isForActive && !state.error.isNullOrBlank()) "dlna_failed" else cur.errorCode,
            )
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
                volume = 25,
                muted = false,
            )
            val updated = transform(existing)
            cur.copy(
                states = cur.states + (key to updated),
                activeState = if (cur.activeTarget?.targetKey == key) updated else cur.activeState,
            )
        }
    }

    private fun proxySourceFor(track: Track, device: DlnaDevice): ProxySource {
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
        val useAacTranscode = track.format.equals("opus", ignoreCase = true) && "opus" !in device.supportedCodecs
        val streamUrl = if (useAacTranscode) PlaybackRequest.url(original, 320) else original
        val mime = if (useAacTranscode) "audio/mp4" else mimeTypeForTrackFormat(track.format)
        val coverUrl = if (track.mayHaveCover) repository.cover(track.id) else null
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
