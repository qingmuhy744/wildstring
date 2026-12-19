package com.wildstring.app.data

import android.content.Context
import com.google.gson.Gson
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

enum class PodcastStart { SELECT, HANDOFF, RESUME, AUTOMATIC }

internal class PreparedPodcastSession(
    val episodeId: String,
    val positionMs: Long,
    val durationMs: Long,
    val owner: String,
    val remote: EpisodeProgress,
    val online: Boolean,
    val intent: String,
    val reuse: Boolean,
    val expectedPreviousActive: Triple<String, String, String>?,
    val requireSameActive: Boolean,
)

internal sealed interface DeferredPodcastPreparation {
    data class Ready(val session: PreparedPodcastSession) : DeferredPodcastPreparation
    data class Completed(val remote: EpisodeProgress) : DeferredPodcastPreparation
}

/** An accepted rewind is newer too. Only our own not-yet-uploaded checkpoint can beat its server echo. */
fun podcastResumePosition(
    remote: EpisodeProgress?,
    local: EpisodeCheckpoint?,
    fallbackMs: Long?,
    metadataFallbackMs: Long? = null,
): Long {
    val same = remote != null && local != null && remote.sessionId == local.update.sessionId &&
        remote.deviceId == local.update.deviceId && local.update.sequence >= remote.sequence
    return if (remote == null || remote.version == 0L || same)
        fallbackMs
            ?: local?.update?.positionSeconds?.times(1000)
            ?: remote?.takeIf { it.version > 0L }?.positionSeconds?.times(1000)
            ?: metadataFallbackMs
            ?: 0L
    else remote.positionSeconds * 1000L
}

/** Ask mode requires a visible dialog; without a host the prompt would block playback indefinitely. */
fun podcastShouldAskPosition(mode: String, requestedMs: Long?, automatic: Boolean, restart: Boolean, positionMs: Long, hosted: Boolean): Boolean =
    requestedMs == null && !automatic && !restart && mode == "ask" && positionMs > 0 && hosted

/** Only automatic continuation skips a completed episode; a user who picks it explicitly replays it from the start. */
fun podcastSkipsCompleted(completed: Boolean, automatic: Boolean, explicitRestart: Boolean = false): Boolean =
    completed && automatic && !explicitRestart

/** Restart clears the completed flag, so it also applies when the user starts a completed episode. */
fun podcastShouldRestart(completed: Boolean, automatic: Boolean, explicitRestart: Boolean, requestedMs: Long?, mode: String): Boolean =
    explicitRestart || (requestedMs == null && !automatic && mode == "restart") || (completed && !automatic)

/** The automatic-next marker belongs to one target episode and is single use, so it cannot colour a later user play. */
fun podcastAutomaticNextMatches(pendingId: String?, id: String): Boolean = pendingId != null && pendingId == id

data class EpisodeCheckpoint(
    val remote: EpisodeProgress, val update: PodcastProgressUpdate,
    val dirty: Boolean = true, val conflict: Boolean = false,
    // Only an acknowledged request from this exact predecessor can advance a new, unsent claim.
    val supersededSessionId: String? = null,
) {
    fun conflictsWith(value: EpisodeProgress) = dirty && (conflict ||
        (update.sessionId != value.sessionId && update.baseVersion != value.version &&
            (value.deviceId.isBlank() || value.deviceId != update.deviceId)))
    fun checkpoint(position: Long, duration: Long, event: String): EpisodeCheckpoint {
        val seconds = (position / 1000).coerceAtLeast(0)
        val kind = if (update.event == "ended" && seconds == update.positionSeconds && event in listOf("stop", "pause", "progress")) "ended" else event
        if (seconds == update.positionSeconds && kind == update.event) return this
        return copy(update = update.copy(sequence = update.sequence + 1, positionSeconds = seconds,
            durationSeconds = if (duration > 0) duration / 1000 else update.durationSeconds, event = kind), dirty = true)
    }
    fun acknowledged(sent: PodcastProgressUpdate, value: EpisodeProgress): EpisodeCheckpoint = when {
        sent.sessionId == update.sessionId -> copy(remote = value, dirty = update.sequence > sent.sequence, supersededSessionId = null)
        !conflict && supersededSessionId == sent.sessionId && value.sessionId == sent.sessionId &&
            value.deviceId == sent.deviceId && update.baseVersion == remote.version && value.version > remote.version ->
            copy(remote = value, update = update.copy(baseVersion = value.version), supersededSessionId = null)
        else -> this
    }
}
data class EpisodeProgressPrompt(val title: String, val remoteMs: Long, val localMs: Long, val conflict: Boolean)

/**
 * A problem the podcast page itself must report, e.g. a failed sync. Informational messages
 * ("已听完") and busy states stay in the player. [id] identifies one occurrence so a repeated
 * identical problem still restarts the page notice instead of being deduplicated on equal text.
 */
data class PodcastPageNotice(val id: Long, val message: String)
sealed interface PodcastPreparation {
    data class Play(val positionMs: Long) : PodcastPreparation
    object Completed : PodcastPreparation
}

/** Episode bookmarks live outside the queue. The service owns checkpoints; UI only answers conflicts. */
@Singleton
class PodcastProgress @Inject constructor(
    @ApplicationContext context: Context, private val repository: Repository,
) {
    private val prefs = context.getSharedPreferences("podcast-progress", Context.MODE_PRIVATE)
    private val device = prefs.getString("device", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("device", it).apply() }
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateLock = Mutex()
    private val networkLocks = mutableMapOf<String, Mutex>()
    private val lastSent = mutableMapOf<String, Long>()
    @Volatile private var active: Triple<String, String, String>? = null
    @Volatile private var activeConflicted = false
    private val takeoverLock = Any()
    @Volatile private var takeoverJob: Job? = null
    @Volatile private var takeoverSession: Triple<String, String, String>? = null
    private fun cancelTakeover() {
        val previous = synchronized(takeoverLock) {
            val job = takeoverJob
            takeoverJob = null
            takeoverSession = null
            job
        }
        previous?.cancel()
    }
    private val mutableConflict = MutableStateFlow(false)
    val conflict = mutableConflict.asStateFlow()
    private var modeRevision = 0
    private var automaticNextId: String? = null
    fun prepareNextAutomatically(episodeId: String?) { automaticNextId = episodeId }
    /** Single use: any preparation clears the marker, and only the episode it was set for honors it. */
    fun consumeAutomaticNext(episodeId: String): Boolean =
        podcastAutomaticNextMatches(automaticNextId, episodeId).also { automaticNextId = null }
    private val mutableQueueChanges = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val queueChanges = mutableQueueChanges.asSharedFlow()
    fun queueChanged() { mutableQueueChanges.tryEmit(Unit) }
    private val mutableSessionRebindings = kotlinx.coroutines.flow.MutableSharedFlow<Triple<String, String, String>>(extraBufferCapacity = 8)
    internal val sessionRebindings = mutableSessionRebindings.asSharedFlow()
    private val mutablePrompt = MutableStateFlow<EpisodeProgressPrompt?>(null)
    val prompt = mutablePrompt.asStateFlow()
    private var promptHosted = false
    private var answer: CompletableDeferred<Boolean?>? = null
    private val mutableMessage = MutableStateFlow<String?>(null)
    val message = mutableMessage.asStateFlow()
    private val mutablePageNotice = MutableStateFlow<PodcastPageNotice?>(null)
    val pageNotice = mutablePageNotice.asStateFlow()
    private var pageNoticeRevision = 0L
    private val messageLock = Any()
    private var messageIsSyncProblem = false
    private fun setMessage(text: String?, syncProblem: Boolean = false) {
        synchronized(messageLock) {
            messageIsSyncProblem = text != null && syncProblem
            mutableMessage.value = text
        }
    }
    private fun clearSyncNotice() {
        synchronized(messageLock) {
            if (messageIsSyncProblem) {
                messageIsSyncProblem = false
                mutableMessage.value = null
            }
            mutablePageNotice.value = null
        }
    }
    private val mutableMode = MutableStateFlow(modeForOwner())
    val mode = mutableMode.asStateFlow()
    private val mutablePositions = MutableStateFlow<Map<String, EpisodeProgress>>(emptyMap())
    val positions = mutablePositions.asStateFlow()
    init {
        scope.launch { repository.session.profiles.collect { owner ->
            yield()
            if (owner != repository.session.cacheScope()) return@collect
            leave(); automaticNextId = null; answer?.complete(null); mutablePrompt.value = null; setMessage(null); clearPageNotice()
            mutablePositions.value = emptyMap()
            mutableMode.value = modeForOwner()
            refreshMode()
            flushAll()
        } }
    }
    private fun modeForOwner() = prefs.getString("account-mode:${repository.session.storageScope()}", "auto").takeIf { it in listOf("auto", "restart", "ask") } ?: "auto"
    fun refreshMode() {
        val owner = repository.session.cacheScope() ?: return
        val revision = modeRevision
        scope.launch {
            try {
                val value = request { repository.api().podcastResumeMode(RequestOwner(owner)) }.resumeMode
                if (owner == repository.session.cacheScope() && revision == modeRevision && value in listOf("auto", "restart", "ask")) {
                    prefs.edit().putString("account-mode:${repository.session.storageScope()}", value).apply()
                    mutableMode.value = value
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { }
        }
    }
    fun mode(value: String) {
        require(value in listOf("auto", "restart", "ask"))
        val owner = repository.session.cacheScope() ?: return
        val revision = ++modeRevision
        scope.launch {
            try {
                val saved = request { repository.api().updatePodcastResumeMode(PodcastResumeMode(value), RequestOwner(owner)) }.resumeMode
                if (owner == repository.session.cacheScope() && revision == modeRevision) {
                    prefs.edit().putString("account-mode:${repository.session.storageScope()}", saved).apply()
                    mutableMode.value = saved
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { pageProblem(R.string.pod_prog_sync_failed_check_network) }
        }
    }
    fun answer(useRemote: Boolean?) { answer?.complete(useRemote) }

    /** Ask mode needs a visible dialog; without one the prompt would block playback until the app returns. */
    fun setPromptHosted(hosted: Boolean) {
        promptHosted = hosted
        if (!hosted) {
            mutablePrompt.value = null
            answer?.complete(null)
        }
    }
    fun leave() { cancelTakeover(); active = null; activeConflicted = false; mutableConflict.value = false }
    internal fun sessionId(id: String) = active?.takeIf { it.first == repository.session.cacheScope() && it.second == id }?.third
    fun owns(id: String) = sessionId(id) != null
    fun deviceId() = device
    suspend fun recordManualProgress(id: String, progress: EpisodeProgress, completed: Boolean) {
        mutablePositions.value = mutablePositions.value + (id to progress)
        val session = active?.takeIf { it.first == repository.session.cacheScope() && it.second == id } ?: return
        stateLock.withLock {
            val latest = read(session.first, id)?.takeIf { it.update.sessionId == session.third } ?: return@withLock
            val update = latest.update.copy(sessionId = progress.sessionId, deviceId = progress.deviceId,
                baseVersion = progress.version, sequence = progress.sequence, positionSeconds = progress.positionSeconds,
                durationSeconds = progress.durationSeconds, event = if (completed) "ended" else "stop",
                intent = if (completed) "resume" else "restart")
            save(session.first, id, latest.copy(remote = progress, update = update, dirty = false, conflict = false))
            cancelTakeover()
            active = Triple(session.first, id, progress.sessionId)
            activeConflicted = false
            mutableConflict.value = false
            if (progress.sessionId != session.third) {
                mutableSessionRebindings.tryEmit(Triple(id, session.third, progress.sessionId))
            }
        }
    }
    private fun ownerValid(owner: String) { if (owner != repository.session.cacheScope()) throw CancellationException(AppLanguage.string(R.string.pod_prog_session_changed)) }
    // Requests use the ephemeral login generation; durable rows use the stable server/account key.
    private fun storageOwner(owner: String): String = repository.session.withStorageScope(owner) { it }
        ?: throw CancellationException(AppLanguage.string(R.string.pod_prog_session_changed))
    private suspend fun read(owner: String, id: String): EpisodeCheckpoint? =
        repository.database.podcasts().get(storageOwner(owner), id)?.let { runCatching { gson.fromJson(it.payload, EpisodeCheckpoint::class.java) }.getOrNull() }
    private suspend fun save(owner: String, id: String, value: EpisodeCheckpoint) =
        repository.database.podcasts().save(PodcastCheckpointRow(storageOwner(owner), id, gson.toJson(value)))
    private suspend fun <T> request(block: suspend () -> T): T = try { withTimeout(6000) { block() } }
        catch (_: TimeoutCancellationException) { throw IOException(AppLanguage.string(R.string.pod_prog_not_synced)) }

    /** Only called for a play/seek intent, never on passive restoration or background retry. */
    suspend fun prepare(id: String, title: String, durationMs: Long, requestedMs: Long? = null, automatic: Boolean = false, fallbackMs: Long? = null, explicitRestart: Boolean = false, start: PodcastStart = if (automatic) PodcastStart.AUTOMATIC else PodcastStart.SELECT, metadataFallbackMs: Long? = null, handoff: String? = null): PodcastPreparation? {
        val owner = repository.session.cacheScope() ?: return null
        if (start != PodcastStart.RESUME && start != PodcastStart.HANDOFF) leave()
        val prepared = prepareDeferred(id, title, durationMs, requestedMs, automatic, fallbackMs, explicitRestart, start, metadataFallbackMs)
            ?: return null
        return when (prepared) {
            is DeferredPodcastPreparation.Completed -> {
                if (start == PodcastStart.RESUME) {
                    stateLock.withLock {
                        read(owner, id)?.let { local -> save(owner, id, local.copy(remote = prepared.remote, conflict = true)) }
                    }
                    leave()
                }
                PodcastPreparation.Completed
            }
            is DeferredPodcastPreparation.Ready -> {
                commitPrepared(prepared.session, handoff = handoff) ?: return null
                PodcastPreparation.Play(prepared.session.positionMs)
            }
        }
    }

    /**
     * Resolves bookmark, start intent, and optional "ask" prompt without leaving the current
     * session or persisting a new claim until [commitPrepared] runs after playback ACK.
     */
    internal suspend fun prepareDeferred(
        id: String,
        title: String,
        durationMs: Long,
        requestedMs: Long? = null,
        automatic: Boolean = false,
        fallbackMs: Long? = null,
        explicitRestart: Boolean = false,
        start: PodcastStart = if (automatic) PodcastStart.AUTOMATIC else PodcastStart.SELECT,
        metadataFallbackMs: Long? = null,
    ): DeferredPodcastPreparation? {
        val owner = repository.session.cacheScope() ?: return null
        val previous = active
        // Uploads, including an earlier blocked write, are never part of the read budget.
        val fetched = try { withTimeoutOrNull(1500) { repository.api().podcastProgress(id, RequestOwner(owner)) } }
            catch (_: IOException) { null }
            catch (error: HttpException) { if (error.code() >= 500) null else throw error }
        val online = fetched != null
        if (start == PodcastStart.RESUME && active != previous) return null
        val local = stateLock.withLock { read(owner, id) }
        val remote = fetched ?: local?.remote ?: EpisodeProgress(id)
        ownerValid(owner)
        mutablePositions.value = mutablePositions.value + (id to remote)
        val isAutomatic = start == PodcastStart.AUTOMATIC || automatic
        if (podcastSkipsCompleted(remote.completed, isAutomatic, explicitRestart) ||
            (start == PodcastStart.RESUME && requestedMs == null && (remote.completed ||
                (local?.update?.event == "ended" && (fetched == null || remote.version == 0L || remote.sessionId == local.update.sessionId))))) {
            return DeferredPodcastPreparation.Completed(remote)
        }
        val selecting = start == PodcastStart.SELECT
        val restart = explicitRestart || (selecting && podcastShouldRestart(remote.completed, false, explicitRestart, requestedMs, mode.value))
        val same = local != null && remote.sessionId == local.update.sessionId && remote.deviceId == local.update.deviceId
        var position = requestedMs ?: if (start == PodcastStart.RESUME || start == PodcastStart.HANDOFF)
            podcastResumePosition(fetched, local, fallbackMs, metadataFallbackMs)
        else if (!online || remote.version == 0L || (same && local.update.sequence >= remote.sequence))
            local?.update?.positionSeconds?.times(1000) ?: fallbackMs ?: metadataFallbackMs ?: remote.positionSeconds * 1000L
        else remote.positionSeconds * 1000L
        var intent = if (restart) "restart" else "resume"
        if (restart && requestedMs == null) position = 0
        if (selecting && podcastShouldAskPosition(mode.value, requestedMs, false, restart, position, promptHosted)) {
            val response = CompletableDeferred<Boolean?>()
            answer?.complete(null); answer = response
            mutablePrompt.value = EpisodeProgressPrompt(title, position, position, false)
            val resume = try { response.await() } finally { if (answer === response) { answer = null; mutablePrompt.value = null } }
            if (resume == null) return null
            if (!resume) { position = 0; intent = "restart" }
        }
        val reuse = (start == PodcastStart.RESUME || start == PodcastStart.HANDOFF) &&
            (same || !online) && local?.conflict == false && local.update.intent != "restart"
        return DeferredPodcastPreparation.Ready(
            PreparedPodcastSession(
                episodeId = id,
                positionMs = position,
                durationMs = durationMs,
                owner = owner,
                remote = remote,
                online = online,
                intent = intent,
                reuse = reuse,
                expectedPreviousActive = previous,
                requireSameActive = start == PodcastStart.RESUME,
            ),
        )
    }

    internal suspend fun commitPrepared(
        prepared: PreparedPodcastSession,
        stillValid: () -> Boolean = { true },
        handoff: String? = null,
    ): String? {
        val owner = prepared.owner
        val id = prepared.episodeId
        ownerValid(owner)
        if (!stillValid()) return null
        if (prepared.requireSameActive && active != prepared.expectedPreviousActive) return null
        setMessage(null)
        val sessionId = stateLock.withLock {
            ownerValid(owner)
            if (!stillValid()) return@withLock null
            if (prepared.requireSameActive && active != prepared.expectedPreviousActive) return@withLock null
            val latest = read(owner, id)
            // GET may have taken its snapshot before our previous PUT was acknowledged. This is
            // local request succession, never an inference from another writer's device ID.
            val predecessor = latest?.takeIf { prepared.online && !it.conflict &&
                (prepared.remote == it.remote || (prepared.remote.sessionId == it.update.sessionId && prepared.remote.deviceId == it.update.deviceId)) }
            val base = predecessor?.remote?.takeIf { it.sessionId == predecessor.update.sessionId && it.version > prepared.remote.version } ?: prepared.remote
            val canReuse = prepared.reuse && latest != null && !latest.conflict && latest.update.intent != "restart"
            val value = if (canReuse) latest.checkpoint(prepared.positionMs, prepared.durationMs, "play").copy(remote = base)
                else EpisodeCheckpoint(base, PodcastProgressUpdate(UUID.randomUUID().toString(), device, base.version, 1,
                    (prepared.positionMs / 1000).coerceAtLeast(0), (prepared.durationMs / 1000).coerceAtLeast(0), "play", prepared.intent),
                    supersededSessionId = predecessor?.update?.sessionId)
            if (!stillValid()) return@withLock null
            save(owner, id, value)
            cancelTakeover()
            active = Triple(owner, id, value.update.sessionId)
            activeConflicted = false
            mutableConflict.value = false
            value.update.sessionId
        } ?: return null
        if (!stillValid()) return null
        if (prepared.online) scope.launch {
            try { flush(owner, id, handoff) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { pageProblem(R.string.pod_prog_sync_failed_check_network) }
        }
        ownerValid(owner)
        return sessionId
    }

    suspend fun finish(id: String, positionMs: Long, durationMs: Long, handoff: String? = null): Boolean {
        val session = active?.takeIf { it.first == repository.session.cacheScope() && it.second == id } ?: return false
        stateLock.withLock {
            val value = read(session.first, id)?.takeIf { it.update.sessionId == session.third } ?: return false
            save(session.first, id, value.checkpoint(positionMs, durationMs, "ended"))
        }
        if (activeConflicted) return false
        withTimeoutOrNull(1500) { flush(session.first, id, handoff) }
        return stateLock.withLock {
            val value = read(session.first, id) ?: return@withLock false
            active == session && !value.conflict && value.remote.sessionId == session.third &&
                value.remote.sequence >= value.update.sequence && value.remote.completed
        }
    }
    fun checkpoint(id: String, positionMs: Long, durationMs: Long, event: String, force: Boolean = false, handoff: String? = null) {
        val session = active?.takeIf { it.first == repository.session.cacheScope() && it.second == id } ?: return
        scope.launch {
            try {
                stateLock.withLock {
                    ownerValid(session.first)
                    val value = read(session.first, id)?.takeIf { it.update.sessionId == session.third } ?: return@withLock
                    save(session.first, id, value.checkpoint(positionMs, durationMs, event))
                }
                if (!activeConflicted && (force || android.os.SystemClock.elapsedRealtime() - (lastSent["${session.first}:$id"] ?: 0) >= 10_000)) flush(session.first, id, handoff)
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { pageProblem(R.string.pod_prog_sync_failed_check_network) }
        }
    }
    fun clearMessage() = setMessage(null)
    fun completed() = setMessage(AppLanguage.string(R.string.podcast_already_completed))
    fun syncProblem() = pageProblem(R.string.pod_prog_sync_failed_check_network)
    fun playbackProblem() = setMessage(AppLanguage.string(R.string.pod_prog_load_failed_retry))

    /** A failure the page must surface itself; informational messages stay in [message] only. */
    private fun pageProblem(resource: Int) {
        val text = AppLanguage.string(resource)
        synchronized(messageLock) {
            messageIsSyncProblem = true
            mutableMessage.value = text
            mutablePageNotice.value = PodcastPageNotice(++pageNoticeRevision, text)
        }
    }
    fun clearPageNotice() {
        synchronized(messageLock) { mutablePageNotice.value = null }
    }
    fun retry() { scope.launch { flushAll(throttle = true) } }
    private suspend fun flushAll(throttle: Boolean = false) {
        val owner = repository.session.cacheScope() ?: return
        for (row in repository.database.podcasts().all(storageOwner(owner))) {
            if (owner != repository.session.cacheScope()) return
            if (!throttle || android.os.SystemClock.elapsedRealtime() - (lastSent["$owner:${row.episodeId}"] ?: 0) >= 10_000) flush(owner, row.episodeId)
        }
    }
    private fun conflictCurrent(error: HttpException): EpisodeProgress? = runCatching {
        val body = com.google.gson.JsonParser.parseString(error.response()?.errorBody()?.string()).asJsonObject
        gson.fromJson(body.getAsJsonObject("detail").getAsJsonObject("current"), EpisodeProgress::class.java)
    }.getOrNull()

    private suspend fun flush(owner: String, id: String, handoff: String? = null) {
        val key = "$owner:$id"
        networkLocks.getOrPut(key) { Mutex() }.withLock {
            ownerValid(owner)
            val pending = stateLock.withLock { read(owner, id) }?.takeIf { it.dirty && !it.conflict } ?: return@withLock
            lastSent[key] = android.os.SystemClock.elapsedRealtime()
            try {
                val remote = request { repository.api().updatePodcastProgress(id, pending.update, RequestOwner(owner), handoff) }
                stateLock.withLock {
                    ownerValid(owner)
                    val latest = read(owner, id) ?: return@withLock
                    save(owner, id, latest.acknowledged(pending.update, remote))
                    if (latest.update.sessionId == pending.update.sessionId) mutablePositions.value = mutablePositions.value + (id to remote)
                }
                // A successful write answers any earlier "sync failed" notice, on the page as well,
                // without clearing an unrelated playback-load or already-completed notice.
                clearSyncNotice()
            } catch (error: CancellationException) { throw error }
            catch (error: HttpException) {
                if (owner != repository.session.cacheScope()) return@withLock
                if (error.code() == 409) {
                    val current = conflictCurrent(error) ?: try { request { repository.api().podcastProgress(id, RequestOwner(owner)) } }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                    val isActiveSession = active == Triple(owner, id, pending.update.sessionId)
                    // Without the server state there is nothing to adopt or rebase onto. Keep a historical
                    // record retryable instead of freezing it as a conflict the user never saw.
                    if (current == null) {
                        if (isActiveSession) markConflict(owner, id, pending.update.sessionId)
                        return@withLock
                    }
                    if (!isActiveSession) {
                        stateLock.withLock {
                            ownerValid(owner)
                            val latest = read(owner, id)?.takeIf { it.update.sessionId == pending.update.sessionId } ?: return@withLock
                            save(owner, id, latest.copy(remote = current, dirty = false, conflict = false))
                            mutablePositions.value = mutablePositions.value + (id to current)
                        }
                    } else markConflict(owner, id, pending.update.sessionId, current)
                } else if (error.code() == 422) pageProblem(R.string.pod_prog_server_update_required)
            } catch (_: IOException) { /* Persisted outbox is retried; never turn a retry into a new claim. */ }
        }
    }
    private suspend fun markConflict(owner: String, id: String, session: String, current: EpisodeProgress? = null) {
        stateLock.withLock {
            val latest = read(owner, id)?.takeIf { it.update.sessionId == session } ?: return@withLock
            save(owner, id, latest.copy(remote = current ?: latest.remote, conflict = true))
            if (active == Triple(owner, id, session)) { activeConflicted = true; mutableConflict.value = true }
        }
    }

    fun useLocalProgress() {
        val session = active ?: return
        if (!activeConflicted) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]
            try {
                val current = try { request { repository.api().podcastProgress(session.second, RequestOwner(session.first)) } }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) {
                        if (active == session && session.first == repository.session.cacheScope()) {
                            setMessage(AppLanguage.string(R.string.pod_prog_sync_failed_check_network), syncProblem = true)
                        }
                        return@launch
                    }
                val claimedSession = stateLock.withLock {
                    if (active != session || session.first != repository.session.cacheScope()) return@withLock null
                    val latest = read(session.first, session.second)
                        ?.takeIf { it.update.sessionId == session.third && it.conflict }
                        ?: return@withLock null
                    val nextSession = UUID.randomUUID().toString()
                    val update = latest.update.copy(sessionId = nextSession, baseVersion = current.version, sequence = 1, intent = "resume")
                    save(session.first, session.second, latest.copy(remote = current, update = update, dirty = true, conflict = false))
                    val nextActive = Triple(session.first, session.second, nextSession)
                    active = nextActive
                    activeConflicted = false
                    mutableSessionRebindings.tryEmit(Triple(session.second, session.third, nextSession))
                    nextActive
                } ?: return@launch
                flush(claimedSession.first, claimedSession.second)
                stateLock.withLock {
                    if (active != claimedSession || claimedSession.first != repository.session.cacheScope()) return@withLock
                    val latest = read(claimedSession.first, claimedSession.second)
                        ?.takeIf { it.update.sessionId == claimedSession.third }
                        ?: return@withLock
                    val claimed = !latest.conflict && latest.remote.sessionId == claimedSession.third
                    if (claimed && !activeConflicted) {
                        mutableConflict.value = false
                    } else {
                        save(claimedSession.first, claimedSession.second, latest.copy(conflict = true))
                        activeConflicted = true
                        mutableConflict.value = true
                    }
                }
            } finally {
                synchronized(takeoverLock) {
                    if (takeoverJob === self) {
                        takeoverJob = null
                        takeoverSession = null
                    }
                }
            }
        }
        synchronized(takeoverLock) {
            if (active != session || !activeConflicted || (takeoverJob?.isActive == true && takeoverSession == session)) {
                job.cancel()
                return
            }
            takeoverJob?.cancel()
            takeoverJob = job
            takeoverSession = session
        }
        job.start()
    }

}
