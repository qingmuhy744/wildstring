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
        var generation: Long = 0L,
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
        checkNotNull(loadAndPlay(device, tracks, clamped, positionMs, sourceFactory))
    }

    suspend fun pause(device: DlnaDevice): CastPlaybackState = withContext(Dispatchers.IO) {
        checkNotNull(transportCommand(device, send = { soap.pause(device.avTransportControlUrl) }) {
            // XiaoAi speakers can report STOPPED after Pause.
            pausedByController = true
            state = "paused"
            lastTransport = TransportState.PAUSED_PLAYBACK
        })
    }

    suspend fun resume(device: DlnaDevice): CastPlaybackState = withContext(Dispatchers.IO) {
        checkNotNull(transportCommand(device, send = { soap.play(device.avTransportControlUrl) }) {
            pausedByController = false
            state = "playing"
            lastTransport = TransportState.PLAYING
        })
    }

    suspend fun seek(device: DlnaDevice, positionMs: Long): CastPlaybackState = withContext(Dispatchers.IO) {
        val target = positionMs.coerceAtLeast(0L)
        checkNotNull(transportCommand(device, send = { soap.seekRelTime(device.avTransportControlUrl, target) }) {
            this.positionMs = target
            maxPositionMs = target
        })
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
            checkNotNull(loadAndPlay(device, queue, nextIndex, 0L, factory))
        }

    suspend fun previous(device: DlnaDevice, sourceFactory: TrackSourceFactory? = lastSourceFactory): CastPlaybackState =
        withContext(Dispatchers.IO) {
            val factory = sourceFactory ?: throw IOException("No track source configured")
            val (queue, prevIndex) = mutex.withLock {
                val sess = sessions[device.normalizedId] ?: throw IOException("No active DLNA queue")
                if (sess.currentIndex <= 0) throw IOException("Already at start of queue")
                sess.queue to (sess.currentIndex - 1)
            }
            checkNotNull(loadAndPlay(device, queue, prevIndex, 0L, factory))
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
        checkNotNull(stopSession(device, offline, timeoutMs))
    }

    private suspend fun stopSession(
        device: DlnaDevice,
        offline: Boolean = false,
        timeoutMs: Long? = null,
        expectedGeneration: Long? = null,
    ) = transportCommand(device, expectedGeneration, send = {
        if (!offline) soap.stop(device.avTransportControlUrl, timeoutMs)
    }) {
        revokeSessionTokens(this)
        preloadedNext = null
        pausedByController = false
        state = "stopped"
        lastTransport = TransportState.STOPPED
        positionMs = 0L
        maxPositionMs = 0L
    }

    private suspend fun beginCommand(device: DlnaDevice, expectedGeneration: Long? = null) = mutex.withLock {
        val session = sessions.getOrPut(device.normalizedId) { DeviceSession() }
        if (expectedGeneration != null && session.generation != expectedGeneration) return@withLock null
        session.commandPending = true
        session to ++session.generation
    }

    private suspend fun endCommand(session: DeviceSession, generation: Long) = withContext(NonCancellable) {
        mutex.withLock { if (session.generation == generation) session.commandPending = false }
    }

    private suspend fun transportCommand(
        device: DlnaDevice,
        expectedGeneration: Long? = null,
        send: suspend () -> Unit,
        commit: DeviceSession.() -> Unit,
    ): CastPlaybackState? {
        val (session, generation) = beginCommand(device, expectedGeneration) ?: return null
        try {
            send()
            return mutex.withLock {
                if (session.generation != generation) return@withLock null
                session.commit()
                session.toPlaybackState(device)
            }
        } finally {
            endCommand(session, generation)
        }
    }

    suspend fun pollOnce(
        device: DlnaDevice,
        sourceFactory: TrackSourceFactory? = lastSourceFactory,
    ): CastPlaybackState? = withContext(Dispatchers.IO) {
        val pollGeneration = mutex.withLock {
            val session = sessions[device.normalizedId] ?: return@withContext null
            if (!session.canPoll) return@withContext null
            session.generation
        }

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
            if (sess.generation != pollGeneration || !sess.canPoll) return@withContext null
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
            return@withContext stopSession(device, expectedGeneration = pollGeneration)
        }
        advanceQueue?.let { (queue, nextIdx) ->
            val factory = sourceFactory ?: return@withContext null
            return@withContext loadAndPlay(device, queue, nextIdx, 0L, factory, expectedGeneration = pollGeneration)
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
        expectedGeneration: Long? = null,
    ): CastPlaybackState? {
        val track = queue[index]
        val (session, generation) = beginCommand(device, expectedGeneration) ?: return null
        val stagedTokens = mutableListOf<String>()
        try {
            proxy.start()
            val lanIp = lanIpProvider() ?: throw IOException("No active LAN IPv4 address for DLNA")
            val (primaryToken, primaryMeta) = stageTrack(track, device, lanIp, sourceFactory)
            stagedTokens.add(primaryToken)
            if (mutex.withLock { session.generation != generation }) return null

            soap.setAvTransportUri(device.avTransportControlUrl, primaryMeta)
            if (mutex.withLock { session.generation != generation }) return null
            soap.play(device.avTransportControlUrl)
            if (positionMs > 0L) {
                runCatching { soap.seekRelTime(device.avTransportControlUrl, positionMs) }
            }

            var preloadedNext: PreloadedTrack? = null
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

            val initialPos = positionMs.coerceAtLeast(0L)
            return mutex.withLock {
                if (session.generation != generation) return@withLock null
                revokeSessionTokens(session)
                session.activeTokens.addAll(stagedTokens)
                stagedTokens.clear()
                session.queue = queue
                session.currentIndex = index
                session.preloadedNext = preloadedNext
                session.pausedByController = false
                session.state = "playing"
                session.lastTransport = TransportState.PLAYING
                session.positionMs = initialPos
                session.maxPositionMs = initialPos
                session.durationMs = track.durationMs.takeIf { it > 0L }
                session.toPlaybackState(device)
            }
        } catch (err: Exception) {
            if (err is CancellationException || expectedGeneration == null) throw err
            return mutex.withLock {
                if (session.generation != generation) return@withLock null
                session.state = "error"
                session.toPlaybackState(device, err.message ?: "DLNA advance failed")
            }
        } finally {
            stagedTokens.forEach(proxy::revoke)
            endCommand(session, generation)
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
