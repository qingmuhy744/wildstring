package com.wildstring.app.cast

import com.wildstring.app.data.CastPlaybackState
import com.wildstring.app.data.Track
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

typealias TrackSourceFactory = (Track, DlnaDevice) -> ProxySource

class DirectDlnaController(
    private val soap: UpnpSoapClient,
    private val proxy: LocalMediaProxy,
    private val lanIpProvider: () -> String?,
) {
    private data class PreloadedTrack(val index: Int, val streamUrl: String)

    private data class DeviceSession(
        var queue: List<Track> = emptyList(),
        var currentIndex: Int = 0,
        var preloadedNext: PreloadedTrack? = null,
        val activeTokens: MutableList<String> = mutableListOf(),
        var lastTransport: TransportState? = null,
        var pausedByController: Boolean = false,
        var state: String = "stopped",
        var positionMs: Long = 0L,
        var maxPositionMs: Long = 0L,
        var durationMs: Long? = null,
        var volume: Int? = null,
        var muted: Boolean? = null,
    ) {
        fun toPlaybackState(device: DlnaDevice, error: String? = null): CastPlaybackState {
            val currentTrack = queue.getOrNull(currentIndex)
            return CastPlaybackState(
                nodeId = LOCAL_NODE_ID,
                deviceId = device.normalizedId,
                targetId = "$LOCAL_NODE_ID:${device.normalizedId}",
                state = state,
                trackId = currentTrack?.id,
                queueIndex = currentIndex.takeIf { currentTrack != null && state != "stopped" },
                positionMs = positionMs,
                durationMs = durationMs ?: currentTrack?.durationMs,
                volume = volume,
                muted = muted,
                error = error,
            )
        }
    }

    private val mutex = Mutex()
    private val sessions = LinkedHashMap<String, DeviceSession>()
    private val nextUriUnsupported = HashSet<String>()
    private var lastSourceFactory: TrackSourceFactory? = null

    suspend fun playQueue(
        device: DlnaDevice,
        tracks: List<Track>,
        startIndex: Int,
        positionMs: Long = 0L,
        sourceFactory: TrackSourceFactory,
    ): CastPlaybackState = withContext(Dispatchers.IO) {
        if (tracks.isEmpty()) throw IllegalArgumentException("Queue must contain at least one track")
        val clamped = startIndex.coerceIn(0, tracks.lastIndex)
        lastSourceFactory = sourceFactory
        loadAndPlay(device, tracks, clamped, positionMs, sourceFactory)
    }

    suspend fun pause(device: DlnaDevice): CastPlaybackState = withContext(Dispatchers.IO) {
        soap.pause(device.avTransportControlUrl)
        mutex.withLock {
            val sess = sessions.getOrPut(device.normalizedId) { DeviceSession() }
            // Keep pausedByController so Xiaomi/XiaoAi speakers reporting STOPPED after Pause stay paused.
            sess.pausedByController = true
            sess.state = "paused"
            sess.lastTransport = TransportState.PAUSED_PLAYBACK
            sess.toPlaybackState(device)
        }
    }

    suspend fun resume(device: DlnaDevice): CastPlaybackState = withContext(Dispatchers.IO) {
        soap.play(device.avTransportControlUrl)
        mutex.withLock {
            val sess = sessions.getOrPut(device.normalizedId) { DeviceSession() }
            sess.pausedByController = false
            sess.state = "playing"
            sess.lastTransport = TransportState.PLAYING
            sess.toPlaybackState(device)
        }
    }

    suspend fun seek(device: DlnaDevice, positionMs: Long): CastPlaybackState = withContext(Dispatchers.IO) {
        val target = positionMs.coerceAtLeast(0L)
        soap.seekRelTime(device.avTransportControlUrl, target)
        mutex.withLock {
            val sess = sessions.getOrPut(device.normalizedId) { DeviceSession() }
            sess.positionMs = target
            sess.maxPositionMs = target
            sess.toPlaybackState(device)
        }
    }

    suspend fun next(device: DlnaDevice, sourceFactory: TrackSourceFactory? = lastSourceFactory): CastPlaybackState =
        withContext(Dispatchers.IO) {
            val factory = sourceFactory ?: throw IOException("No track source configured")
            val (queue, nextIndex) = mutex.withLock {
                val sess = sessions[device.normalizedId] ?: throw IOException("No active DLNA queue")
                val candidate = sess.currentIndex + 1
                if (candidate >= sess.queue.size) throw IOException("Already at end of queue")
                sess.queue to candidate
            }
            loadAndPlay(device, queue, nextIndex, 0L, factory)
        }

    suspend fun previous(device: DlnaDevice, sourceFactory: TrackSourceFactory? = lastSourceFactory): CastPlaybackState =
        withContext(Dispatchers.IO) {
            val factory = sourceFactory ?: throw IOException("No track source configured")
            val (queue, prevIndex) = mutex.withLock {
                val sess = sessions[device.normalizedId] ?: throw IOException("No active DLNA queue")
                if (sess.currentIndex <= 0) throw IOException("Already at start of queue")
                sess.queue to (sess.currentIndex - 1)
            }
            loadAndPlay(device, queue, prevIndex, 0L, factory)
        }

    suspend fun setVolume(device: DlnaDevice, volume: Int): CastPlaybackState = withContext(Dispatchers.IO) {
        val rcUrl = device.renderingControlUrl ?: throw IOException("Device does not expose RenderingControl")
        val clamped = volume.coerceIn(0, 100)
        soap.setVolume(rcUrl, clamped)
        mutex.withLock {
            val sess = sessions.getOrPut(device.normalizedId) { DeviceSession() }
            sess.volume = clamped
            sess.toPlaybackState(device)
        }
    }

    suspend fun setMute(device: DlnaDevice, muted: Boolean): CastPlaybackState = withContext(Dispatchers.IO) {
        val rcUrl = device.renderingControlUrl ?: throw IOException("Device does not expose RenderingControl")
        soap.setMute(rcUrl, muted)
        mutex.withLock {
            val sess = sessions.getOrPut(device.normalizedId) { DeviceSession() }
            sess.muted = muted
            sess.toPlaybackState(device)
        }
    }

    suspend fun stop(
        device: DlnaDevice,
        offline: Boolean = false,
        timeoutMs: Long? = null,
    ): CastPlaybackState = withContext(Dispatchers.IO) {
        if (!offline) soap.stop(device.avTransportControlUrl, timeoutMs)
        mutex.withLock {
            val sess = sessions.getOrPut(device.normalizedId) { DeviceSession() }
            revokeSessionTokens(sess)
            sess.preloadedNext = null
            sess.pausedByController = false
            sess.state = "stopped"
            sess.lastTransport = TransportState.STOPPED
            sess.positionMs = 0L
            sess.maxPositionMs = 0L
            sess.toPlaybackState(device)
        }
    }

    suspend fun pollOnce(
        device: DlnaDevice,
        sourceFactory: TrackSourceFactory? = lastSourceFactory,
    ): CastPlaybackState? = withContext(Dispatchers.IO) {
        val activeNow = mutex.withLock {
            sessions[device.normalizedId]?.state in setOf("playing", "paused", "buffering")
        }
        if (!activeNow) return@withContext null

        val info = runCatching { soap.getTransportInfo(device.avTransportControlUrl) }.getOrNull()
            ?: return@withContext null
        val pos = runCatching { soap.getPositionInfo(device.avTransportControlUrl) }.getOrNull()
        val vol = device.renderingControlUrl?.let { runCatching { soap.getVolume(it) }.getOrNull() }
        val muted = device.renderingControlUrl?.let { runCatching { soap.getMute(it) }.getOrNull() }

        var advanceQueue: Pair<List<Track>, Int>? = null
        var stopLoopedEnd = false
        var directUpdate: CastPlaybackState? = null

        mutex.withLock {
            val sess = sessions[device.normalizedId] ?: return@withContext null
            val wasPlaying = sess.lastTransport == TransportState.PLAYING
            sess.lastTransport = info.state
            val reportedRel = pos?.relTimeMs
            val reportedDur = pos?.durationMs?.takeIf { it > 0L }
            if (reportedDur != null) sess.durationMs = reportedDur
            if (vol != null) sess.volume = vol
            if (muted != null) sess.muted = muted

            when (info.state) {
                TransportState.PLAYING -> {
                    sess.pausedByController = false
                    sess.state = "playing"
                    val preloaded = sess.preloadedNext
                    if (preloaded != null && pos?.trackUri == preloaded.streamUrl) {
                        sess.currentIndex = preloaded.index
                        sess.preloadedNext = null
                        sess.durationMs = reportedDur ?: sess.queue[preloaded.index].durationMs.takeIf { it > 0L }
                        sess.maxPositionMs = 0L
                    }

                    if (sess.preloadedNext == null && reportedRel != null) {
                        val effectiveDuration = reportedDur ?: sess.durationMs ?: sess.queue.getOrNull(sess.currentIndex)?.durationMs?.takeIf { it > 0L }
                        val prevMax = sess.maxPositionMs
                        // Quirks fix: speakers that loop single tracks back to 0:00..0:03 at EOF.
                        val wrappedEof = prevMax >= 3_000L &&
                            effectiveDuration != null &&
                            effectiveDuration >= 3_000L &&
                            prevMax + 4_000L >= effectiveDuration &&
                            reportedRel + 2_500L < prevMax &&
                            reportedRel <= 3_000L
                        if (wrappedEof) {
                            val nextIdx = sess.currentIndex + 1
                            if (nextIdx < sess.queue.size) {
                                advanceQueue = sess.queue to nextIdx
                            } else {
                                stopLoopedEnd = true
                            }
                        } else {
                            sess.positionMs = reportedRel
                            sess.maxPositionMs = maxOf(sess.maxPositionMs, reportedRel)
                            directUpdate = sess.toPlaybackState(device)
                        }
                    } else {
                        if (reportedRel != null) {
                            sess.positionMs = reportedRel
                            sess.maxPositionMs = maxOf(sess.maxPositionMs, reportedRel)
                        }
                        directUpdate = sess.toPlaybackState(device)
                    }
                }
                TransportState.PAUSED_PLAYBACK -> {
                    sess.pausedByController = false
                    if (reportedRel != null) sess.positionMs = reportedRel
                    sess.state = "paused"
                    directUpdate = sess.toPlaybackState(device)
                }
                TransportState.TRANSITIONING -> {
                    if (reportedRel != null) sess.positionMs = reportedRel
                    sess.state = "buffering"
                    directUpdate = sess.toPlaybackState(device)
                }
                TransportState.STOPPED, TransportState.NO_MEDIA_PRESENT -> {
                    // Quirks fix: XiaoAi reports STOPPED immediately after Pause.
                    if (info.state == TransportState.STOPPED && sess.pausedByController) {
                        if (reportedRel != null && reportedRel > 0L) sess.positionMs = reportedRel
                        sess.state = "paused"
                        directUpdate = sess.toPlaybackState(device)
                    } else {
                        sess.pausedByController = false
                        if (reportedRel != null) sess.positionMs = reportedRel
                        val nextIdx = sess.currentIndex + 1
                        if (wasPlaying && nextIdx < sess.queue.size) {
                            advanceQueue = sess.queue to nextIdx
                        } else {
                            sess.state = "stopped"
                            sess.preloadedNext = null
                            sess.maxPositionMs = 0L
                            directUpdate = sess.toPlaybackState(device)
                        }
                    }
                }
                TransportState.UNKNOWN -> Unit
            }
        }

        if (stopLoopedEnd) {
            return@withContext stop(device)
        }
        advanceQueue?.let { (queue, nextIdx) ->
            val factory = sourceFactory ?: return@withContext null
            return@withContext runCatching {
                loadAndPlay(device, queue, nextIdx, 0L, factory)
            }.getOrElse { err ->
                mutex.withLock {
                    sessions[device.normalizedId]?.let { sess ->
                        sess.state = "error"
                        sess.toPlaybackState(device, err.message ?: "DLNA advance failed")
                    }
                }
            }
        }
        directUpdate
    }

    fun isNextUriUnsupported(deviceId: String): Boolean = synchronized(nextUriUnsupported) {
        deviceId in nextUriUnsupported
    }

    private suspend fun loadAndPlay(
        device: DlnaDevice,
        queue: List<Track>,
        index: Int,
        positionMs: Long,
        sourceFactory: TrackSourceFactory,
    ): CastPlaybackState {
        val track = queue.getOrNull(index) ?: throw IndexOutOfBoundsException("Track index $index out of range")
        proxy.start()
        val lanIp = lanIpProvider() ?: throw IOException("No active LAN IPv4 address for DLNA")

        val (primaryToken, primaryMeta) = stageTrack(track, device, lanIp, sourceFactory)
        val stagedTokens = mutableListOf(primaryToken)
        var preloadedNext: PreloadedTrack? = null

        try {
            soap.setAvTransportUri(device.avTransportControlUrl, primaryMeta)
            soap.play(device.avTransportControlUrl)
            if (positionMs > 0L) {
                runCatching { soap.seekRelTime(device.avTransportControlUrl, positionMs) }
            }

            val skipNext = isNextUriUnsupported(device.normalizedId)
            val nextTrack = if (!skipNext) queue.getOrNull(index + 1) else null
            if (nextTrack != null) {
                val (nextToken, nextMeta) = stageTrack(nextTrack, device, lanIp, sourceFactory)
                val nextResult = runCatching { soap.setNextAvTransportUri(device.avTransportControlUrl, nextMeta) }
                if (nextResult.isSuccess) {
                    preloadedNext = PreloadedTrack(index + 1, nextMeta.streamUrl)
                    stagedTokens.add(nextToken)
                } else {
                    // Quirks fix: remember devices rejecting SetNextAVTransportURI so we avoid spurious faults.
                    proxy.revoke(nextToken)
                    synchronized(nextUriUnsupported) {
                        nextUriUnsupported.add(device.normalizedId)
                    }
                }
            }
        } catch (err: Exception) {
            stagedTokens.forEach(proxy::revoke)
            throw err
        }

        val initialPos = positionMs.coerceAtLeast(0L)
        return mutex.withLock {
            val sess = sessions.getOrPut(device.normalizedId) { DeviceSession() }
            revokeSessionTokens(sess)
            sess.activeTokens.addAll(stagedTokens)
            sess.queue = queue
            sess.currentIndex = index
            sess.preloadedNext = preloadedNext
            sess.pausedByController = false
            sess.state = "playing"
            sess.lastTransport = TransportState.PLAYING
            sess.positionMs = initialPos
            sess.maxPositionMs = initialPos
            sess.durationMs = track.durationMs.takeIf { it > 0L }
            sess.toPlaybackState(device)
        }
    }

    private fun stageTrack(
        track: Track,
        device: DlnaDevice,
        lanIp: String,
        sourceFactory: TrackSourceFactory,
    ): Pair<String, DidlMetadata> {
        val source = sourceFactory(track, device)
        val mime = when (source) {
            is ProxySource.LocalFile -> source.mimeType
            is ProxySource.UpstreamTrack -> source.mimeType
        }
        val hasCover = when (source) {
            is ProxySource.LocalFile -> source.coverBytes != null
            is ProxySource.UpstreamTrack -> !source.coverUrl.isNullOrBlank()
        }
        val token = proxy.register(source)
        val meta = DidlMetadata(
            id = track.id,
            title = track.title,
            artist = track.artist,
            album = track.album.orEmpty(),
            durationMs = track.durationMs.takeIf { it > 0L },
            mimeType = mime,
            streamUrl = proxy.streamUrl(lanIp, token),
            coverUrl = if (hasCover) proxy.coverUrl(lanIp, token) else null,
        )
        return token to meta
    }

    private fun revokeSessionTokens(sess: DeviceSession) {
        sess.activeTokens.forEach(proxy::revoke)
        sess.activeTokens.clear()
    }

    companion object {
        const val LOCAL_NODE_ID = "local-dlna"
    }
}
