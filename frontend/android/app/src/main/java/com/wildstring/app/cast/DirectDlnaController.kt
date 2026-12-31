package com.wildstring.app.cast

import com.wildstring.app.data.CastPlaybackState
import com.wildstring.app.data.Track
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

typealias TrackSourceFactory = (Track, DlnaDevice) -> ProxySource

private val Track.requiresExplicitPlay: Boolean get() = isPodcast || bookClip != null || id.startsWith("book_ch_")

class DirectDlnaController(
    private val soap: UpnpSoapClient,
    private val proxy: LocalMediaProxy,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val waitMs: suspend (Long) -> Unit = { delay(it) },
    private val trace: (String) -> Unit = {},
    private val lanIpProvider: () -> String?,
) {
    private data class LeasedTrack(val index: Int, val token: String, val metadata: DidlMetadata)

    // These are blocking OkHttp calls. Bound the calls themselves, including fallback Play.
    private inner class Budget(durationMs: Long = 9_000L) {
        val deadline = nowMs() + durationMs
        fun remainingMs(): Long {
            val remaining = deadline - nowMs()
            if (remaining <= 0) throw java.net.SocketTimeoutException("DLNA command timed out")
            return remaining
        }
    }

    private data class DeviceSession(
        val commandMutex: Mutex = Mutex(),
        var supersededGeneration: Long = 0L,
        var pollGeneration: Long = 0L,
        var queueSource: TrackSourceFactory? = null,
        var commandPending: Boolean = false,
        var queue: List<Track> = emptyList(),
        var currentIndex: Int = 0,
        var current: LeasedTrack? = null,
        var preloadedNext: LeasedTrack? = null,
        var lastTransport: TransportState? = null,
        var pausedByController: Boolean = false,
        var state: String = "stopped",
        var positionMs: Long = 0L,
        var maxPositionMs: Long = 0L,
        var durationMs: Long? = null,
        var volume: Int? = null,
        var muted: Boolean? = null,
    ) {
        val clip get() = queue.getOrNull(currentIndex)?.bookClip
        val canPoll: Boolean get() = !commandPending &&
            (state == "playing" || state == "paused" || state == "buffering")

        fun recordReportedPosition(relMs: Long) {
            val rel = relMs.coerceAtLeast(0L)
            positionMs = rel
            maxPositionMs = if (rel + BACKWARD_SEEK_TOLERANCE_MS < maxPositionMs) {
                // Reset high watermark on backward seek so later stops do not report false EOF.
                rel
            } else {
                maxOf(maxPositionMs, rel)
            }
        }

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
        pauseAfterStart: Boolean = false,
        sourceFactory: TrackSourceFactory,
    ): CastPlaybackState {
        require(tracks.isNotEmpty()) { "Queue must contain at least one track" }
        val index = startIndex.coerceIn(0, tracks.lastIndex)
        val target = positionMs.coerceIn(0L, tracks[index].bookClip?.let { it.clipEndMs - it.clipStartMs } ?: Long.MAX_VALUE)
        val budget = Budget()
        return userCommand(device, replacesPlayback = true) { generation ->
            loadAndPlay(device, tracks, index, target, sourceFactory, generation, budget = budget, pauseAfterStart = pauseAfterStart)
        }
    }

    suspend fun pause(device: DlnaDevice): CastPlaybackState {
        val budget = Budget()
        return userCommand(device) { generation ->
            val url = device.avTransportControlUrl
            // Some renderers discard both the URI and position as soon as Pause is accepted.
            val sample = runCatching { soap.getPositionInfo(url, minOf(750L, budget.remainingMs())).relTimeMs }.getOrNull()
            if (mutex.withLock { supersededGeneration != generation }) return@userCommand null
            soap.pause(url, budget.remainingMs())
            mutex.withLock {
                if (supersededGeneration != generation) return@withLock null
                val relative = sample?.let { clip?.relative(it) ?: it }
                if (relative != null && relative > 0L) recordReportedPosition(relative)
                trace("pause positionMs=$positionMs")
                pausedByController = true
                state = "paused"
                lastTransport = TransportState.PAUSED_PLAYBACK
                toPlaybackState(device)
            }
        }
    }

    // The speaker may keep its paused stream even when it reports STOPPED. Only replace
    // the URI for a new selection, a lost stream or a failed Play.
    private suspend fun DeviceSession.startAt(
        url: String,
        metadata: DidlMetadata,
        track: Track,
        target: Long,
        budget: Budget,
        generation: Long,
        resumeInPlace: Boolean = false,
    ): String? {
        suspend fun superseded() = mutex.withLock { supersededGeneration != generation }
        val resumed = resumeInPlace && runCatching {
            soap.play(url, minOf(3_000L, budget.remainingMs()))
        }.isSuccess
        var preSeeked = false
        if (!resumed) {
            if (superseded()) return null
            soap.setAvTransportUri(url, metadata, budget.remainingMs())
            if (superseded()) return null
            // AVTransport permits Seek while stopped. Some devices only accept it after Play.
            if (track.requiresExplicitPlay && target >= 3_000L) {
                preSeeked = runCatching {
                    soap.seekRelTime(url, target, minOf(750L, budget.remainingMs()))
                }.isSuccess
                if (superseded()) return null
            }
            soap.play(url, budget.remainingMs())
        }
        trace("play resumed=$resumed preSeeked=$preSeeked targetMs=$target")
        if (superseded()) return null
        // Reserve time to stop a book that is audibly playing the wrong chapter.
        val seekBudget = if (track.bookClip != null) Budget(budget.deadline - nowMs() - 750L) else budget
        val warning = seekAfterPlay(url, target, seekBudget, generation, track, resumed, preSeeked)
        if (warning == null || track.bookClip == null || superseded()) return warning
        val stopped = runCatching { soap.stop(url, minOf(750L, budget.remainingMs())) }.isSuccess
        trace("book recovery=$warning stopped=$stopped")
        return BOOK_SEEK_FAILED
    }

    private suspend fun DeviceSession.seekAfterPlay(
        url: String,
        target: Long,
        budget: Budget,
        generation: Long,
        track: Track,
        bareResume: Boolean,
        preSeeked: Boolean,
    ): String? {
        if (target <= 0L || (bareResume && target < 3_000L)) return null
        suspend fun superseded() = mutex.withLock { supersededGeneration != generation }
        fun observedPosition() = runCatching {
            soap.getPositionInfo(url, minOf(750L, budget.remainingMs())).relTimeMs
        }.getOrNull()

        val spoken = track.requiresExplicitPlay
        // A renderer may acknowledge a podcast pre-seek but start playing the intro.
        // Check promptly, retaining the full verification window after an actual post-Play Seek.
        val earlyCheck = track.isPodcast && preSeeked
        fun atTarget(position: Long) = position > 2_000L &&
            (!spoken || abs(position - target) <= SPOKEN_SEEK_TOLERANCE_MS)
        val probes = if (spoken) 4 else 1
        var seekRequired = !bareResume
        repeat(2) { attempt ->
            try {
                if (superseded()) return null
                if (attempt > 0 && !earlyCheck) waitMs(minOf(150L, budget.remainingMs()))
                // Readiness is advisory: some renderers can seek but never report PLAYING.
                val readyUntil = minOf(budget.deadline, nowMs() + if (attempt == 0) 2_500L else 1_000L)
                while (true) {
                    if (superseded()) return null
                    val timeout = minOf(1_000L, readyUntil - nowMs())
                    if (timeout <= 0L) break
                    val state = runCatching { soap.getTransportInfo(url, timeout).state }.getOrNull()
                    if (state == null || state == TransportState.UNKNOWN || state == TransportState.PLAYING) break
                    if (superseded()) return null
                    val pause = minOf(150L, readyUntil - nowMs())
                    if (pause <= 0L) break
                    waitMs(pause)
                }
                if (superseded()) return null
                if (!seekRequired) {
                    val position = observedPosition()
                    trace("resume observedMs=$position")
                    if (position == null || atTarget(position)) return null
                    if (superseded()) return null
                    seekRequired = true
                }
                if (!preSeeked || attempt > 0) soap.seekRelTime(url, target, budget.remainingMs())
                if (target < 3_000L || superseded()) return null
                // A speaker can advance from zero while a successful Seek is still pending.
                for (probe in 1..probes) {
                    val interval = if (earlyCheck && attempt == 0) 75L else 150L * probe
                    waitMs(minOf(interval, budget.remainingMs()))
                    if (superseded()) return null
                    val position = observedPosition()
                    trace("seek attempt=$attempt probe=$probe observedMs=$position")
                    if (spoken && nowMs() >= budget.deadline) return "dlna_initial_seek_timeout"
                    if (position == null) {
                        if (probe == 1) return null // No position feedback. Trust the Seek response.
                        continue
                    }
                    if (atTarget(position)) return null
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                trace("seek attempt=$attempt failed=${error.javaClass.simpleName}")
                // A missing probe after bare Play is not evidence of a lost position.
                if (!seekRequired) return null
                if (nowMs() >= budget.deadline) return "dlna_initial_seek_timeout"
                if (attempt == 1) {
                    return if (error is InterruptedIOException || error.cause is InterruptedIOException) "dlna_initial_seek_timeout"
                        else "dlna_initial_seek_failed"
                }
            }
        }
        return "dlna_initial_seek_failed"
    }

    // A stationary timestamp can pass the seek check even though Play did not restart audio.
    // A single equal sample is normal on speakers reporting only whole seconds.
    private suspend fun DeviceSession.clockStalled(url: String, endMs: Long, budget: Budget, generation: Long): Boolean {
        fun position() = runCatching {
            soap.getPositionInfo(url, minOf(500L, budget.remainingMs())).relTimeMs
        }.getOrNull()
        val first = position() ?: return false
        if (endMs > 0L && first >= endMs - 500L) return false
        repeat(2) {
            if (budget.deadline - nowMs() < 2_000L) return false
            waitMs(750L)
            if (mutex.withLock { supersededGeneration != generation }) return false
            val current = position() ?: return false
            trace("start firstMs=$first observedMs=$current")
            if (current > first) return false
        }
        return true
    }

    private sealed interface StartResult {
        data class Started(val seekWarning: String?) : StartResult
        data class Stopped(val error: String) : StartResult
    }

    private suspend fun DeviceSession.startVerified(
        url: String,
        metadata: DidlMetadata,
        track: Track,
        target: Long,
        budget: Budget,
        generation: Long,
        resumeInPlace: Boolean = false,
        pauseAfterStart: Boolean = false,
    ): StartResult? {
        suspend fun superseded() = mutex.withLock { supersededGeneration != generation }
        val endMs = track.bookClip?.clipEndMs ?: track.durationMs
        var inPlace = resumeInPlace
        repeat(2) { attempt ->
            val warning = startAt(url, metadata, track, target, budget, generation, resumeInPlace = inPlace)
            if (warning == BOOK_SEEK_FAILED) return StartResult.Stopped(warning)
            // A paused book is only priming the renderer. Do not wait for it to play aloud.
            if (superseded()) return null
            if (pauseAfterStart || warning != null || !clockStalled(url, endMs, budget, generation)) {
                return StartResult.Started(warning)
            }
            if (superseded()) return null
            if (attempt == 0) {
                // Keep the pre-pause bookmark even when the speaker resets RelTime on Pause.
                inPlace = runCatching { soap.pause(url, minOf(750L, budget.remainingMs())) }.isSuccess
                trace("start stalled pause=$inPlace targetMs=$target")
                if (superseded()) return null
            }
        }
        val stopped = runCatching { soap.stop(url, minOf(750L, budget.remainingMs())) }.isSuccess
        trace("start still stalled stopped=$stopped")
        return StartResult.Stopped(when {
            track.isPodcast -> PODCAST_RESUME_STALLED
            track.bookClip != null -> BOOK_RESUME_STALLED
            else -> MUSIC_START_STALLED
        })
    }

    suspend fun resume(device: DlnaDevice): CastPlaybackState {
        val budget = Budget()
        return userCommand(device) { generation ->
            val lease = current ?: throw IOException("No active DLNA stream")
            val url = device.avTransportControlUrl
            // A quick resume can arrive before the first paused poll.
            val transport = if (pausedByController && lastTransport == TransportState.PAUSED_PLAYBACK) {
                runCatching { soap.getTransportInfo(url, minOf(1_000L, budget.remainingMs())).state }.getOrNull()
            } else lastTransport
            if (mutex.withLock { supersededGeneration != generation }) return@userCommand null
            val track = queue[currentIndex]
            val target = (clip?.clipStartMs ?: 0L) + positionMs
            val canResume = transport != TransportState.NO_MEDIA_PRESENT &&
                (transport != TransportState.STOPPED || (pausedByController && track.requiresExplicitPlay && target >= 3_000L))
            trace("resume transport=$transport tryPlay=$canResume")
            val result = startVerified(url, lease.metadata, track, target, budget, generation, canResume)
                ?: return@userCommand null
            mutex.withLock {
                if (supersededGeneration != generation) return@withLock null
                finishStart(device, positionMs, result)
            }
        }
    }

    suspend fun seek(device: DlnaDevice, positionMs: Long): CastPlaybackState {
        return userCommand(device) {
            val target = positionMs.coerceIn(0L, if (clip == null) Long.MAX_VALUE else durationMs ?: Long.MAX_VALUE)
            soap.seekRelTime(device.avTransportControlUrl, (clip?.clipStartMs ?: 0L) + target)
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
            if (queue[currentIndex].requiresExplicitPlay || queue[nextIndex].requiresExplicitPlay) {
                throw IOException("Audiobooks and podcasts require explicit play_queue")
            }
            val generation = mutex.withLock { ++supersededGeneration }
            loadAndPlay(device, queue, nextIndex, 0L, factory, generation)
        }

    suspend fun previous(device: DlnaDevice, sourceFactory: TrackSourceFactory? = null): CastPlaybackState =
        userCommand(device, replacesPlayback = false) {
            val factory = sourceFactory ?: queueSource ?: throw IOException("No active DLNA queue")
            val prevIndex = currentIndex - 1
            if (prevIndex < 0) throw IOException("Already at start of queue")
            if (queue[currentIndex].requiresExplicitPlay || queue[prevIndex].requiresExplicitPlay) {
                throw IOException("Audiobooks and podcasts require explicit play_queue")
            }
            val generation = mutex.withLock { ++supersededGeneration }
            loadAndPlay(device, queue, prevIndex, 0L, factory, generation)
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
            val clip = sess.clip
            val reportedRel = pos?.relTimeMs?.let { clip?.relative(it) ?: it }
            val reportedDur = pos?.durationMs?.takeIf { clip == null && it > 0L }
            if (reportedDur != null) sess.durationMs = reportedDur
            if (vol != null) sess.volume = vol
            if (muted != null) sess.muted = muted

            val manualBoundary = sess.queue.getOrNull(sess.currentIndex)?.requiresExplicitPlay == true ||
                sess.queue.getOrNull(sess.currentIndex + 1)?.requiresExplicitPlay == true
            when (info.state) {
                TransportState.PLAYING -> {
                    sess.pausedByController = false
                    sess.state = "playing"
                    if (clip != null && pos?.relTimeMs != null && pos.relTimeMs >= clip.clipEndMs - 500L) {
                        advanceIndex = sess.currentIndex + 1
                        return@withLock
                    }
                    val preloaded = sess.preloadedNext
                    if (preloaded != null && pos?.trackUri == preloaded.metadata.streamUrl) {
                        sess.current?.let { proxy.revoke(it.token) }
                        sess.current = preloaded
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
                            prevMax + END_TOLERANCE_MS >= effectiveDuration &&
                            reportedRel + 2_500L < prevMax &&
                            reportedRel <= 3_000L
                        if (wrappedEof) {
                            advanceIndex = sess.currentIndex + 1
                        } else {
                            sess.recordReportedPosition(reportedRel)
                            directUpdate = sess.toPlaybackState(device)
                        }
                    } else {
                        if (reportedRel != null) {
                            sess.recordReportedPosition(reportedRel)
                        }
                        directUpdate = sess.toPlaybackState(device)
                    }
                }
                TransportState.PAUSED_PLAYBACK -> {
                    if (reportedRel != null && (!sess.pausedByController || reportedRel > 0L)) {
                        sess.recordReportedPosition(reportedRel)
                    }
                    sess.state = "paused"
                    directUpdate = sess.toPlaybackState(device)
                }
                TransportState.TRANSITIONING -> {
                    if (reportedRel != null && reportedRel > 0L) sess.recordReportedPosition(reportedRel)
                    sess.state = if (sess.pausedByController) "paused" else "buffering"
                    directUpdate = sess.toPlaybackState(device)
                }
                TransportState.STOPPED, TransportState.NO_MEDIA_PRESENT -> {
                    // Quirks fix: XiaoAi reports STOPPED immediately after Pause.
                    if (sess.pausedByController) {
                        if (reportedRel != null && reportedRel > 0L) sess.recordReportedPosition(reportedRel)
                        sess.state = "paused"
                        directUpdate = sess.toPlaybackState(device)
                    } else {
                        sess.pausedByController = false
                        if (reportedRel != null && reportedRel > 0L) {
                            sess.recordReportedPosition(reportedRel)
                        }
                        val nextIdx = sess.currentIndex + 1
                        val duration = sess.durationMs ?: sess.queue.getOrNull(sess.currentIndex)?.durationMs?.takeIf { it > 0L }
                        val reached = sess.positionMs
                        val ended = wasPlaying &&
                            reached > 0L &&
                            duration != null &&
                            duration > 0L &&
                            reached + END_TOLERANCE_MS >= duration
                        if (manualBoundary && ended) {
                            directUpdate = endSpokenTrack(sess, device)
                        } else if (!manualBoundary && wasPlaying && nextIdx < sess.queue.size) {
                            advanceIndex = nextIdx
                        } else {
                            sess.state = "stopped"
                            revokeSessionTokens(sess)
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
            if (queue[currentIndex].requiresExplicitPlay || queue.getOrNull(index)?.requiresExplicitPlay == true) {
                soap.stop(device.avTransportControlUrl)
                return@command mutex.withLock {
                    if (supersededGeneration != poll.supersededGeneration) null else endSpokenTrack(this, device)
                }
            }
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
        budget: Budget = Budget(),
        pauseAfterStart: Boolean = false,
    ): CastPlaybackState? {
        suspend fun superseded() = mutex.withLock { supersededGeneration != generation }

        val track = queue[index]
        val stagedTokens = mutableListOf<String>()
        try {
            proxy.start()
            val lanIp = lanIpProvider() ?: throw java.net.NoRouteToHostException("No active LAN IPv4 address for DLNA")
            if (superseded()) return null
            val (primaryToken, primaryMeta) = stageTrack(track, device, lanIp, sourceFactory)
            stagedTokens.add(primaryToken)
            if (superseded()) return null

            val filePosition = (track.bookClip?.clipStartMs ?: 0L) + positionMs
            val result = startVerified(
                device.avTransportControlUrl, primaryMeta, track, filePosition, budget, generation,
                pauseAfterStart = pauseAfterStart,
            ) ?: return null
            if (superseded()) return null

            val rendering = device.renderingControlUrl?.let { url ->
                val read = Budget(750L)
                coroutineScope {
                    val level = async { runCatching { soap.getVolume(url, minOf(read.remainingMs(), budget.remainingMs())) }.getOrNull() }
                    val mute = async { runCatching { soap.getMute(url, minOf(read.remainingMs(), budget.remainingMs())) }.getOrNull() }
                    level.await() to mute.await()
                }
            }
            var preloadedNext: LeasedTrack? = null
            val skipNext = isNextUriUnsupported(device.normalizedId)
            val nextTrack = if (result is StartResult.Started && !track.requiresExplicitPlay && !skipNext) queue.getOrNull(index + 1)?.takeUnless { it.requiresExplicitPlay } else null
            if (nextTrack != null) {
                if (superseded()) return null
                val (nextToken, nextMeta) = stageTrack(nextTrack, device, lanIp, sourceFactory)
                stagedTokens.add(nextToken)
                if (superseded()) return null
                val nextResult = runCatching { soap.setNextAvTransportUri(device.avTransportControlUrl, nextMeta, budget.remainingMs()) }
                if (nextResult.isSuccess) {
                    preloadedNext = LeasedTrack(index + 1, nextToken, nextMeta)
                } else {
                    if (superseded()) return null
                    // Quirks fix: remember devices rejecting SetNextAVTransportURI so we avoid spurious faults.
                    stagedTokens.remove(nextToken)
                    proxy.revoke(nextToken)
                    if (nextResult.exceptionOrNull() is DlnaSoapFaultException) {
                        synchronized(nextUriUnsupported) { nextUriUnsupported.add(device.normalizedId) }
                    }
                }
            }

            return mutex.withLock {
                if (supersededGeneration != generation) return@withLock null
                revokeSessionTokens(this)
                current = LeasedTrack(index, primaryToken, primaryMeta)
                volume = rendering?.first
                muted = rendering?.second
                stagedTokens.clear()
                queueSource = sourceFactory
                this.queue = queue
                currentIndex = index
                this.preloadedNext = preloadedNext
                durationMs = track.durationMs.takeIf { it > 0L }
                finishStart(device, positionMs, result)
            }
        } catch (err: Exception) {
            if (err is CancellationException || !automatic) throw err
            return mutex.withLock {
                if (supersededGeneration != generation) return@withLock null
                state = "error"
                toPlaybackState(device, "dlna_advance_failed")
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

    private fun DeviceSession.finishStart(device: DlnaDevice, bookmarkMs: Long, result: StartResult): CastPlaybackState {
        pausedByController = false
        val error = when (result) {
            is StartResult.Stopped -> {
                revokeSessionTokens(this)
                state = "stopped"
                lastTransport = TransportState.STOPPED
                positionMs = bookmarkMs
                result.error
            }
            is StartResult.Started -> {
                state = "playing"
                lastTransport = TransportState.PLAYING
                positionMs = if (result.seekWarning == null) bookmarkMs else 0L
                result.seekWarning
            }
        }
        maxPositionMs = positionMs
        return toPlaybackState(device, error)
    }

    private fun endSpokenTrack(session: DeviceSession, device: DlnaDevice): CastPlaybackState {
        revokeSessionTokens(session)
        session.state = "stopped"
        session.positionMs = session.durationMs?.takeIf { it > 0L } ?: maxOf(session.positionMs, session.maxPositionMs)
        session.maxPositionMs = 0L
        return session.toPlaybackState(device).copy(stopReason = "ended")
    }

    private fun revokeSessionTokens(sess: DeviceSession) {
        sess.current?.let { proxy.revoke(it.token) }
        sess.preloadedNext?.let { proxy.revoke(it.token) }
        sess.current = null
        sess.preloadedNext = null
    }

    companion object {
        const val LOCAL_NODE_ID = "local-dlna"
        private const val END_TOLERANCE_MS = 4_000L
        private const val BACKWARD_SEEK_TOLERANCE_MS = 2_000L
        const val MUSIC_START_STALLED = "dlna_music_start_stalled"
        const val PODCAST_RESUME_STALLED = "dlna_podcast_resume_stalled"
        const val BOOK_RESUME_STALLED = "dlna_book_resume_stalled"
        const val BOOK_SEEK_FAILED = "dlna_book_seek_failed"
        private const val SPOKEN_SEEK_TOLERANCE_MS = 2_000L
    }
}
