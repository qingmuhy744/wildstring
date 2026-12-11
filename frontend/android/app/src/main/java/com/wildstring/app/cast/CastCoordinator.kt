package com.wildstring.app.cast

import android.content.Context
import androidx.media3.common.Player
import com.wildstring.app.data.CastCommandRequest
import com.wildstring.app.data.CastDevice
import com.wildstring.app.data.CastNode
import com.wildstring.app.data.CastPlaybackState
import com.wildstring.app.data.CastSnapshot
import com.wildstring.app.data.CreateCastNodeResponse
import com.wildstring.app.data.PlaybackRequest
import com.wildstring.app.data.Repository
import com.wildstring.app.data.Track
import com.wildstring.app.data.friendlyError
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

data class CastUiState(
    val nodes: List<CastNode> = emptyList(),
    val bridgeDevices: List<CastDevice> = emptyList(),
    val directDevices: List<DlnaDevice> = emptyList(),
    val allLocalDevices: List<DlnaDevice> = emptyList(),
    val states: Map<String, CastPlaybackState> = emptyMap(),
    val activeTarget: ActiveCastTarget? = null,
    val activeState: CastPlaybackState? = null,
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
        onReconnected = { refreshBridge(silent = true) },
    )

    private var discoveryJob: Job? = null
    private var dlnaPollJob: Job? = null
    private var lastForwardedKey: String = ""

    fun onSessionActive(connected: Boolean) {
        if (!connected) {
            reset()
            return
        }
        sse.startIfNeeded()
        scope.launch { refreshBridge(silent = true) }
        if (mutable.value.allLocalDevices.isEmpty() && !mutable.value.discoveringLocal) {
            refreshLocalDiscovery()
        }
    }

    fun reset() {
        sse.stop()
        discoveryJob?.cancel()
        dlnaPollJob?.cancel()
        lastForwardedKey = ""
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
                mutable.update { cur ->
                    val deduped = deduplicateDirectDevices(cur.nodes, cur.bridgeDevices, found)
                    cur.copy(
                        allLocalDevices = found,
                        directDevices = deduped,
                        discoveringLocal = false,
                        wifiConnected = true,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.update { it.copy(discoveringLocal = false) }
            }
        }
    }

    fun selectBridgeDevice(
        device: CastDevice,
        queueTracks: List<Track>,
        activeTrackId: String?,
        positionMs: Long,
    ) {
        scope.launch {
            stopPreviousTargetIfDifferent(device.targetId)
            onPauseLocalPlayback()
            val target = ActiveCastTarget.Bridge(device)
            mutable.update {
                it.copy(
                    activeTarget = target,
                    activeState = it.states[device.targetId],
                    error = null,
                    errorCode = null,
                )
            }
            val musicTracks = queueTracks.filter { !it.isPodcast && it.isAvailable }
            val startIndex = activeTrackId?.let { id -> musicTracks.indexOfFirst { it.id == id } }
                ?.takeIf { it >= 0 } ?: 0
            if (musicTracks.isNotEmpty()) {
                lastForwardedKey = "${target.targetKey}:${musicTracks[startIndex].id}"
                dispatchBridgeCommand(
                    CastCommandRequest(
                        nodeId = device.nodeId,
                        deviceId = device.id,
                        action = "play_queue",
                        trackIds = musicTracks.take(100).map { it.id },
                        startIndex = startIndex.coerceAtMost(99),
                        positionMs = positionMs.coerceAtLeast(0L),
                    ),
                )
            } else {
                lastForwardedKey = ""
            }
        }
    }

    fun selectDirectDevice(
        device: DlnaDevice,
        queueTracks: List<Track>,
        activeTrackId: String?,
        positionMs: Long,
    ) {
        scope.launch {
            val nextKey = "${DirectDlnaController.LOCAL_NODE_ID}:${device.normalizedId}"
            stopPreviousTargetIfDifferent(nextKey)
            onPauseLocalPlayback()
            val target = ActiveCastTarget.LocalDlna(device)
            mutable.update {
                it.copy(
                    activeTarget = target,
                    activeState = it.states[target.targetKey],
                    error = null,
                    errorCode = null,
                )
            }
            startDlnaPolling(device)

            val musicTracks = queueTracks.filter { !it.isPodcast && it.isAvailable }
            val startIndex = activeTrackId?.let { id -> musicTracks.indexOfFirst { it.id == id } }
                ?.takeIf { it >= 0 } ?: 0
            if (musicTracks.isNotEmpty()) {
                lastForwardedKey = "${target.targetKey}:${musicTracks[startIndex].id}"
                runDirectAction {
                    dlnaController.playQueue(
                        device = device,
                        tracks = musicTracks,
                        startIndex = startIndex,
                        positionMs = positionMs,
                        sourceFactory = ::proxySourceFor,
                    )
                }
            } else {
                lastForwardedKey = ""
            }
        }
    }

    fun selectLocal() {
        val prev = mutable.value.activeTarget
        lastForwardedKey = ""
        dlnaPollJob?.cancel()
        mutable.update {
            it.copy(activeTarget = null, activeState = null, error = null, errorCode = null)
        }
        if (prev != null) {
            scope.launch {
                runCatching {
                    when (prev) {
                        is ActiveCastTarget.Bridge -> repository.sendCastCommand(
                            CastCommandRequest(prev.device.nodeId, prev.device.id, "stop"),
                        )
                        is ActiveCastTarget.LocalDlna -> dlnaController.stop(prev.device)
                    }
                }
            }
        }
    }

    fun forwardIfCasting(queueTracks: List<Track>, activeTrack: Track?, positionMs: Long = 0L) {
        val target = mutable.value.activeTarget ?: return
        if (activeTrack == null || activeTrack.isPodcast || !activeTrack.isAvailable) return
        val key = "${target.targetKey}:${activeTrack.id}"
        if (lastForwardedKey == key) return
        onPauseLocalPlayback()
        lastForwardedKey = key
        val musicTracks = queueTracks.filter { !it.isPodcast && it.isAvailable }
        val index = musicTracks.indexOfFirst { it.id == activeTrack.id }.takeIf { it >= 0 } ?: 0
        val effectiveQueue = if (musicTracks.isEmpty()) listOf(activeTrack) else musicTracks
        scope.launch {
            when (target) {
                is ActiveCastTarget.Bridge -> dispatchBridgeCommand(
                    CastCommandRequest(
                        nodeId = target.device.nodeId,
                        deviceId = target.device.id,
                        action = "play_queue",
                        trackIds = effectiveQueue.take(100).map { it.id },
                        startIndex = index.coerceAtMost(99),
                        positionMs = positionMs.coerceAtLeast(0L),
                    ),
                )
                is ActiveCastTarget.LocalDlna -> runDirectAction {
                    dlnaController.playQueue(
                        device = target.device,
                        tracks = effectiveQueue,
                        startIndex = index,
                        positionMs = positionMs,
                        sourceFactory = ::proxySourceFor,
                    )
                }
            }
        }
    }

    fun toggle(queueTracks: List<Track>, activeTrack: Track?, positionMs: Long) {
        val playing = mutable.value.activeState?.state in listOf("playing", "buffering")
        setPlaying(!playing, queueTracks, activeTrack, positionMs)
    }

    internal fun setPlaying(playing: Boolean, queueTracks: List<Track>, activeTrack: Track?, positionMs: Long) {
        val target = mutable.value.activeTarget ?: return
        when {
            !playing -> scope.launch { sendTransportAction(target, "pause") }
            mutable.value.activeState?.state == "paused" -> scope.launch { sendTransportAction(target, "resume") }
            mutable.value.activeState?.state in listOf("playing", "buffering") -> Unit
            else -> {
                lastForwardedKey = ""
                forwardIfCasting(queueTracks, activeTrack, positionMs)
            }
        }
    }

    internal fun seekFromMediaSession(command: Int, positionMs: Long): Boolean {
        if (!mutable.value.isCasting) return false
        when (command) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> step(1)
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> step(-1)
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD -> seek(positionMs)
            else -> return false
        }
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
                is ActiveCastTarget.Bridge -> dispatchBridgeCommand(
                    CastCommandRequest(target.device.nodeId, target.device.id, action),
                )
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

    private suspend fun sendTransportAction(target: ActiveCastTarget, action: String) {
        when (target) {
            is ActiveCastTarget.Bridge -> dispatchBridgeCommand(
                CastCommandRequest(target.device.nodeId, target.device.id, action),
            )
            is ActiveCastTarget.LocalDlna -> runDirectAction {
                when (action) {
                    "pause" -> dlnaController.pause(target.device)
                    "resume" -> dlnaController.resume(target.device)
                    "stop" -> dlnaController.stop(target.device)
                    else -> dlnaController.stop(target.device)
                }
            }
        }
    }

    private suspend fun dispatchBridgeCommand(req: CastCommandRequest) {
        mutable.update { it.copy(busy = true, error = null, errorCode = null) }
        try {
            repository.sendCastCommand(req)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutable.update { it.copy(error = friendlyError(e), errorCode = "command_failed") }
        } finally {
            mutable.update { it.copy(busy = false) }
        }
    }

    private suspend fun runDirectAction(block: suspend () -> CastPlaybackState) {
        mutable.update { it.copy(busy = true, error = null, errorCode = null) }
        try {
            val updated = block()
            applyLocalDlnaState(updated)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutable.update {
                it.copy(error = e.message ?: "DLNA error", errorCode = "dlna_failed")
            }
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

    private suspend fun stopPreviousTargetIfDifferent(nextTargetKey: String) {
        val prev = mutable.value.activeTarget ?: return
        if (prev.targetKey == nextTargetKey) return
        dlnaPollJob?.cancel()
        runCatching {
            when (prev) {
                is ActiveCastTarget.Bridge -> repository.sendCastCommand(
                    CastCommandRequest(prev.device.nodeId, prev.device.id, "stop"),
                )
                is ActiveCastTarget.LocalDlna -> dlnaController.stop(prev.device)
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

            if (nextTarget is ActiveCastTarget.Bridge) {
                val activeDev = nextTarget.device
                val nodeStillExists = snapshot.nodes.any { it.id == activeDev.nodeId }
                if (!nodeStillExists) {
                    nextTarget = null
                    nextActiveState = null
                    nextError = null
                    nextErrorCode = null
                    lastForwardedKey = ""
                } else {
                    val stillListed = snapshot.devices.firstOrNull { it.targetId == activeDev.targetId }
                    if (stillListed != null) {
                        nextTarget = ActiveCastTarget.Bridge(stillListed)
                        nextActiveState = snapshot.states[stillListed.targetId]
                        if (nextErrorCode == "device_offline") {
                            nextError = null
                            nextErrorCode = null
                        }
                    } else {
                        nextActiveState = null
                        nextErrorCode = "device_offline"
                        nextError = null
                    }
                }
            }

            cur.copy(
                nodes = snapshot.nodes,
                bridgeDevices = snapshot.devices,
                directDevices = deduped,
                states = cur.states.filterValues { it.nodeId == DirectDlnaController.LOCAL_NODE_ID } + snapshot.states,
                activeTarget = nextTarget,
                activeState = nextActiveState,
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
