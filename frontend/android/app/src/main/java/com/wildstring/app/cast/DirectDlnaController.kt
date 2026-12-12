package com.wildstring.app.cast

import com.wildstring.app.data.CastPlaybackState
import com.wildstring.app.data.Track
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
        val commandMutex: Mutex = Mutex(),
        var supersededGeneration: Long = 0L,
        var pollGeneration: Long = 0L,
        var queueSource: TrackSourceFactory? = null,
        var commandPending: Boolean = false,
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
        val canPoll: Boolean get() = !commandPending &&
            (state == "playing" || state == "paused" || state == "buffering")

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

    private class Poll(val session: DeviceSession) {
        val supersededGeneration = session.supersededGeneration
        private val pollGeneration = session.pollGeneration

        fun isCurrent() = session.pollGeneration == pollGeneration &&
            session.supersededGeneration == supersededGeneration && session.canPoll
    }

    private val mutex = Mutex()
    private val sessions = LinkedHashMap<String, DeviceSession>()
    private val nextUriUnsupported = HashSet<String>()

    suspend fun playQueue(
        device: DlnaDevice,
        tracks: List<Track>,
        startIndex: Int,
        positionMs: Long = 0L,
        sourceFactory: TrackSourceFactory,
    ): CastPlaybackState {
        require(tracks.isNotEmpty()) { "Queue must contain at least one track" }
        val index = startIndex.coerceIn(0, tracks.lastIndex)
        val target = positionMs.coerceAtLeast(0L)
        return userCommand(device, replacesPlayback = true) { generation ->
            loadAndPlay(device, tracks, index, target, sourceFactory, generation)
        }
    }

    suspend fun pause(device: DlnaDevice): CastPlaybackState = userCommand(device) {
        soap.pause(device.avTransportControlUrl)
        mutex.withLock {
            // XiaoAi speakers can report STOPPED after Pause.
            pausedByController = true
            state = "paused"
            lastTransport = TransportState.PAUSED_PLAYBACK
            toPlaybackState(device)
        }
    }

    suspend fun resume(device: DlnaDevice): CastPlaybackState = userCommand(device) {
        soap.play(device.avTransportControlUrl)
        mutex.withLock {
            pausedByController = false
            state = "playing"
            lastTransport = TransportState.PLAYING
            toPlaybackState(device)
        }
    }

    suspend fun seek(device: DlnaDevice, positionMs: Long): CastPlaybackState {
        val target = positionMs.coerceAtLeast(0L)
        return userCommand(device) {
            soap.seekRelTime(device.avTransportControlUrl, target)
            mutex.withLock {
                if (state != "stopped") {
                    this.positionMs = target
                    maxPositionMs = target
                }
                toPlaybackState(device)
            }
        }
    }

    suspend fun next(device: DlnaDevice, sourceFactory: TrackSourceFactory? = null): CastPlaybackState =
        userCommand(device, replacesPlayback = false) {
            val factory = sourceFactory ?: queueSource ?: throw IOException("No active DLNA queue")
            val nextIndex = currentIndex + 1
            if (nextIndex >= queue.size) throw IOException("Already at end of queue")
            val generation = mutex.withLock { ++supersededGeneration }
            loadAndPlay(device, queue, nextIndex, 0L, factory, generation)
        }

    suspend fun previous(device: DlnaDevice, sourceFactory: TrackSourceFactory? = null): CastPlaybackState =
        userCommand(device, replacesPlayback = false) {
            val factory = sourceFactory ?: queueSource ?: throw IOException("No active DLNA queue")
            if (currentIndex <= 0) throw IOException("Already at start of queue")
            val generation = mutex.withLock { ++supersededGeneration }
            loadAndPlay(device, queue, currentIndex - 1, 0L, factory, generation)
        }

    suspend fun setVolume(device: DlnaDevice, volume: Int): CastPlaybackState {
        val rcUrl = device.renderingControlUrl ?: throw IOException("Device does not expose RenderingControl")
        val clamped = volume.coerceIn(0, 100)
        return userCommand(device) {
            soap.setVolume(rcUrl, clamped)
            mutex.withLock {
                this.volume = clamped
                toPlaybackState(device)
            }
        }
    }

    suspend fun setMute(device: DlnaDevice, muted: Boolean): CastPlaybackState {
        val rcUrl = device.renderingControlUrl ?: throw IOException("Device does not expose RenderingControl")
        val target = muted
        return userCommand(device) {
            soap.setMute(rcUrl, target)
            mutex.withLock {
                this.muted = target
                toPlaybackState(device)
            }
        }
    }

    suspend fun stop(
        device: DlnaDevice,
        offline: Boolean = false,
        timeoutMs: Long? = null,
    ): CastPlaybackState = userCommand(device, replacesPlayback = true) {
        stopSession(device, offline, timeoutMs)
    }

    private suspend fun DeviceSession.stopSession(
        device: DlnaDevice,
        offline: Boolean = false,
        timeoutMs: Long? = null,
        poll: Poll? = null,
    ): CastPlaybackState? {
        if (!offline) soap.stop(device.avTransportControlUrl, timeoutMs)
        return mutex.withLock {
            if (poll != null && supersededGeneration != poll.supersededGeneration) return@withLock null
            revokeSessionTokens(this)
            queue = emptyList()
            currentIndex = 0
            queueSource = null
            preloadedNext = null
            pausedByController = false
            state = "stopped"
            lastTransport = TransportState.STOPPED
            positionMs = 0L
            maxPositionMs = 0L
            durationMs = null
            toPlaybackState(device)
        }
    }

    private suspend fun userCommand(
        device: DlnaDevice,
        replacesPlayback: Boolean = false,
        action: suspend DeviceSession.(Long) -> CastPlaybackState?,
    ): CastPlaybackState = withContext(Dispatchers.IO) {
        val (session, generation) = mutex.withLock {
            val session = sessions.getOrPut(device.normalizedId) { DeviceSession() }
            // A replacement must invalidate an in-flight automatic transition before it waits for SOAP.
            if (replacesPlayback) session.supersededGeneration++
            session to session.supersededGeneration
        }
        session.command { action(generation) } ?: throw IOException("DLNA playback superseded")
    }

    private suspend fun DeviceSession.command(
        poll: Poll? = null,
        action: suspend DeviceSession.() -> CastPlaybackState?,
    ): CastPlaybackState? = commandMutex.withLock locked@{
        mutex.withLock {
            if (poll != null && !poll.isCurrent()) return@locked null
            commandPending = true
            pollGeneration++
        }
        try {
            action()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    pollGeneration++
                    commandPending = false
                }
            }
        }
    }

    suspend fun pollOnce(
        device: DlnaDevice,
        sourceFactory: TrackSourceFactory? = null,
    ): CastPlaybackState? = withContext(Dispatchers.IO) {
        val poll = mutex.withLock {
            val session = sessions[device.normalizedId] ?: return@withContext null
            if (!session.canPoll) return@withContext null
            Poll(session)
        }

        val info = runCatching { soap.getTransportInfo(device.avTransportControlUrl) }.getOrNull()
            ?: return@withContext null
        val pos = runCatching { soap.getPositionInfo(device.avTransportControlUrl) }.getOrNull()
        val vol = device.renderingControlUrl?.let { runCatching { soap.getVolume(it) }.getOrNull() }
        val muted = device.renderingControlUrl?.let { runCatching { soap.getMute(it) }.getOrNull() }

        var advanceIndex: Int? = null
        var directUpdate: CastPlaybackState? = null

        mutex.withLock {
            val sess = poll.session
            if (!poll.isCurrent()) return@withContext null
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
                            advanceIndex = sess.currentIndex + 1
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
                            advanceIndex = nextIdx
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

        val index = advanceIndex ?: return@withContext directUpdate
        poll.session.command(poll) {
            if (index >= queue.size) return@command stopSession(device, poll = poll)
            val factory = sourceFactory ?: queueSource ?: return@command null
            loadAndPlay(device, queue, index, 0L, factory, poll.supersededGeneration, automatic = true)
        }
    }

    fun isNextUriUnsupported(deviceId: String): Boolean = synchronized(nextUriUnsupported) {
        deviceId in nextUriUnsupported
    }

    private suspend fun DeviceSession.loadAndPlay(
        device: DlnaDevice,
        queue: List<Track>,
        index: Int,
        positionMs: Long,
        sourceFactory: TrackSourceFactory,
        generation: Long,
        automatic: Boolean = false,
    ): CastPlaybackState? {
        suspend fun superseded() = mutex.withLock { supersededGeneration != generation }

        val track = queue[index]
        val stagedTokens = mutableListOf<String>()
        try {
            proxy.start()
            val lanIp = lanIpProvider() ?: throw IOException("No active LAN IPv4 address for DLNA")
            if (superseded()) return null
            val (primaryToken, primaryMeta) = stageTrack(track, device, lanIp, sourceFactory)
            stagedTokens.add(primaryToken)
            if (superseded()) return null

            soap.setAvTransportUri(device.avTransportControlUrl, primaryMeta)
            if (superseded()) return null
            soap.play(device.avTransportControlUrl)
            if (positionMs > 0L) {
                if (superseded()) return null
                runCatching { soap.seekRelTime(device.avTransportControlUrl, positionMs) }
            }

            var preloadedNext: PreloadedTrack? = null
            val skipNext = isNextUriUnsupported(device.normalizedId)
            val nextTrack = if (!skipNext) queue.getOrNull(index + 1) else null
            if (nextTrack != null) {
                if (superseded()) return null
                val (nextToken, nextMeta) = stageTrack(nextTrack, device, lanIp, sourceFactory)
                stagedTokens.add(nextToken)
                if (superseded()) return null
                val nextResult = runCatching { soap.setNextAvTransportUri(device.avTransportControlUrl, nextMeta) }
                if (nextResult.isSuccess) {
                    preloadedNext = PreloadedTrack(index + 1, nextMeta.streamUrl)
                } else {
                    if (superseded()) return null
                    // Quirks fix: remember devices rejecting SetNextAVTransportURI so we avoid spurious faults.
                    stagedTokens.remove(nextToken)
                    proxy.revoke(nextToken)
                    synchronized(nextUriUnsupported) {
                        nextUriUnsupported.add(device.normalizedId)
                    }
                }
            }

            return mutex.withLock {
                if (supersededGeneration != generation) return@withLock null
                revokeSessionTokens(this)
                activeTokens.addAll(stagedTokens)
                stagedTokens.clear()
                queueSource = sourceFactory
                this.queue = queue
                currentIndex = index
                this.preloadedNext = preloadedNext
                pausedByController = false
                state = "playing"
                lastTransport = TransportState.PLAYING
                this.positionMs = positionMs
                maxPositionMs = positionMs
                durationMs = track.durationMs.takeIf { it > 0L }
                toPlaybackState(device)
            }
        } catch (err: Exception) {
            if (err is CancellationException || !automatic) throw err
            return mutex.withLock {
                if (supersededGeneration != generation) return@withLock null
                state = "error"
                toPlaybackState(device, err.message ?: "DLNA advance failed")
            }
        } finally {
            stagedTokens.forEach(proxy::revoke)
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
