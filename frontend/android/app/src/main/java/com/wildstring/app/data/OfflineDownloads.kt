package com.wildstring.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.edit
import com.google.gson.Gson
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** Complete, explicitly retained audio. Never shares the evictable playback chunk cache. */
data class OfflineEntry(val track: Track, val state: String = "queued", val bytes: Long = 0, val total: Long = 0,
    val etag: String? = null, val error: String? = null, val bitrate: Int = 0,
    val audioFormat: String? = null, val sourceEtag: String? = null, val automatic: Boolean = false)
private data class OfflineIndex(val owner: String?, val entries: List<OfflineEntry>)

@Singleton
class OfflineDownloads @Inject constructor(@ApplicationContext private val context: Context,
    private val session: SessionStore, private val client: OkHttpClient) {
    private val root = File(context.filesDir, "offline-v1").apply { mkdirs() }
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var pendingPause: Job? = null
    private val pauseGuard = Any()
    fun schedulePause(requestScope: String): Job = synchronized(pauseGuard) {
        val previous = pendingPause
        scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            try { pauseAll(requestScope) } catch (_: CancellationException) { /* Account changed. */ }
        }.also { pendingPause = it; it.start() }
    }
    suspend fun awaitPendingPause() { pendingPause?.join() }
    private var owner: String? = null
    private var activation: String? = null
    private val mutable = MutableStateFlow<List<OfflineEntry>>(emptyList())
    val entries = mutable.asStateFlow()
    private var lookupSource: List<OfflineEntry> = emptyList()
    private var lookup: Map<String, OfflineEntry> = emptyMap()

    private fun entry(id: String): OfflineEntry? {
        val items = mutable.value
        if (lookupSource !== items) {
            lookupSource = items
            lookup = items.associateBy { it.track.id }
        }
        return lookup[id]
    }
    private var active: Call? = null
    private var activeId: String? = null
    private var generation = 0L
    private val prefs = context.getSharedPreferences("offline-options", Context.MODE_PRIVATE)
    private val personalPrefs get() = AccountPreferences.forAccount(context, "offline-options", session.activeServerId,
        session.account?.id, setOf("capacity_gb", "wifi_only", "download_bitrate"))
    var capacityGb: Int
        get() = personalPrefs.getInt("capacity_gb", 4).coerceIn(1, 64)
        set(value) { require(value in 1..64); personalPrefs.edit { putInt("capacity_gb", value) } }
    var wifiOnly: Boolean
        get() = personalPrefs.getBoolean("wifi_only", true)
        set(value) { personalPrefs.edit { putBoolean("wifi_only", value) } }
    var bitrate: Int
        get() = personalPrefs.getInt("download_bitrate", 0).takeIf { it in PlaybackRequest.bitrates } ?: 0
        set(value) { require(value in PlaybackRequest.bitrates); personalPrefs.edit { putInt("download_bitrate", value) } }
    @Synchronized fun followedPlaylists(): Set<String> = ensureOwner()?.let {
        prefs.getStringSet("playlists:$it", emptySet())?.toSet()
    }.orEmpty()
    @Synchronized fun followPlaylist(id: String, enabled: Boolean, requestScope: String? = null) {
        val profile = ensureOwner() ?: return
        requireActive(requestScope)
        val ids = followedPlaylists().toMutableSet().apply { if (enabled) add(id) else remove(id) }
        prefs.edit { putStringSet("playlists:$profile", ids) }
    }
    init {
        synchronized(this) {
            // Old files already live in the owner's UUID directory; only move the index.
            val old = File(root, "index.json")
            runCatching { gson.fromJson(old.readText(), OfflineIndex::class.java) }.getOrNull()?.let { index ->
                index.owner?.let { profile ->
                    if (profile in session.retainedStorageScopes()) {
                        val target = File(directory(profile), "index.json"); target.parentFile!!.mkdirs(); old.renameTo(target)
                    }
                }
            }
            old.delete(); ensureOwner()
        }
        scope.launch { session.profiles.collect { synchronized(this@OfflineDownloads) { ensureOwner() } } }
        scope.launch { session.retainedScopes.collect { synchronized(this@OfflineDownloads) { ensureOwner(); prune() } } }
    }
    private fun directory(profile: String) = File(root, UUID.nameUUIDFromBytes(profile.toByteArray()).toString())
    private fun prune() {
        val keep = session.retainedStorageScopes().map { directory(it).name }.toSet()
        root.pruneCacheScopes(keep)
    }
    @Synchronized private fun ensureOwner(): String? {
        val snapshot = session.storageState()
        val current = snapshot?.second
        val token = snapshot?.first
        if (current != owner || token != activation) {
            generation++; active?.cancel(); active = null; activeId = null
            mutable.value = mutable.value.map { if (it.state in listOf("queued", "downloading")) it.copy(state = "paused") else it }
            persist()
            owner = current; activation = token
            val saved = current?.let { runCatching { gson.fromJson(File(directory(it), "index.json").readText(), OfflineIndex::class.java) }.getOrNull() }
            mutable.value = saved?.takeIf { it.owner == current }?.entries.orEmpty().map { if (it.state in listOf("queued", "downloading")) it.copy(state = "paused") else it }
            persist(); prune()
        }
        return current
    }
    private fun filename(id: String, part: Boolean = false, profile: String? = owner): File {
        val directory = File(root, UUID.nameUUIDFromBytes(profile.orEmpty().toByteArray()).toString())
        return File(directory, UUID.nameUUIDFromBytes(id.toByteArray()).toString() + if (part) ".part" else ".audio")
    }
    @Synchronized private fun persist() {
        val directory = owner?.let(::directory) ?: return
        directory.mkdirs()
        val temp = File(directory, "index.tmp")
        runCatching {
            temp.writeText(gson.toJson(OfflineIndex(owner, mutable.value)))
            java.io.RandomAccessFile(temp, "rw").use { it.fd.sync() }
            check(temp.renameTo(File(directory, "index.json")))
        }
    }
    @Synchronized private fun update(value: OfflineEntry) {
        mutable.value = mutable.value.map { if (it.track.id == value.track.id) value else it }; persist()
    }
    @Synchronized private fun updateCurrent(value: OfflineEntry, profile: String, epoch: Long, states: Set<String> = setOf("downloading")) {
        if (profile != ensureOwner() || epoch != generation || mutable.value.none { it.track.id == value.track.id && it.state in states }) {
            throw CancellationException(AppLanguage.string(R.string.off_dl_state_or_account_changed))
        }
        update(value)
    }
    @Synchronized fun switchScope() { ensureOwner() }
    sealed interface ManualEnqueue {
        object Unchanged : ManualEnqueue
        object Submitted : ManualEnqueue
        data class Confirm(val count: Int) : ManualEnqueue
    }

    /** Count and submit under the same lock so confirmations cannot race queue updates. */
    @Synchronized fun enqueueManual(tracks: List<Track>, requestScope: String, confirmedCount: Int): ManualEnqueue {
        ensureOwner()
        requireActive(requestScope)
        val incoming = tracks.distinctBy { it.id }
        val existing = mutable.value.associate { it.track.id to it.state }
        val ready = incoming.filter { existing[it.id] !in listOf("complete", "queued", "downloading") }
        requireQueueCapacity(existing.keys, ready.map { it.id })
        if (ready.size > confirmedCount) return ManualEnqueue.Confirm(ready.size)
        if (ready.isEmpty()) return ManualEnqueue.Unchanged
        enqueue(ready, requestScope = requestScope)
        return ManualEnqueue.Submitted
    }

    private fun requireActive(requestScope: String?) {
        if (requestScope != null && activation != requestScope) throw CancellationException(AppLanguage.string(R.string.off_dl_session_changed))
    }

    private fun requireQueueCapacity(existing: Set<String>, incoming: Collection<String>) {
        require((existing + incoming).size <= 5000) { AppLanguage.string(R.string.off_dl_limit_exceeded) }
    }

    @Synchronized fun enqueue(tracks: List<Track>, automatic: Boolean = false, requestScope: String? = null) {
        check(ensureOwner() != null) { AppLanguage.string(R.string.off_dl_login_first) }
        requireActive(requestScope)
        val previous = mutable.value.associateBy { it.track.id }
        val incoming = tracks.associateBy { it.id }
        requireQueueCapacity(previous.keys, incoming.keys)
        val updated = mutable.value.map { entry -> incoming[entry.track.id]?.let { track ->
            if (entry.state in listOf("paused", "failed") && (!automatic || entry.error == AppLanguage.string(R.string.off_dl_waiting_wifi_auto_resume))) entry.copy(track = track, state = "queued", error = null) else entry.copy(track = track)
        } ?: entry }
        val fresh = tracks.distinctBy { it.id }.filter { it.id !in previous }
        val targetBitrate = if (fresh.isEmpty()) 0 else bitrate
        val next = updated + fresh.map {
            OfflineEntry(it, bitrate = if (it.bookClip != null) 0 else targetBitrate, automatic = automatic)
        }
        if (next != mutable.value) {
            mutable.value = next
            persist()
        }
    }
    @Synchronized fun resume(id: String, requestScope: String? = null) {
        ensureOwner()
        requireActive(requestScope)
        mutable.value.firstOrNull { it.track.id == id && it.state != "complete" }?.let { update(it.copy(state = "queued", error = null)) }
    }
    @Synchronized fun pause(id: String, requestScope: String? = null) {
        ensureOwner()
        requireActive(requestScope)
        mutable.value.firstOrNull { it.track.id == id && it.state in listOf("queued", "downloading") }?.let { update(it.copy(state = "paused")) }
        if (activeId == id) active?.cancel()
    }
    @Synchronized fun pauseAll(requestScope: String? = null) {
        ensureOwner()
        requireActive(requestScope)
        if (mutable.value.none { it.state == "queued" || it.state == "downloading" }) return
        generation++
        active?.cancel()
        active = null
        activeId = null
        mutable.value = mutable.value.map { if (it.state == "queued" || it.state == "downloading") it.copy(state = "paused") else it }
        persist()
    }
    @Synchronized fun resumeAll(requestScope: String? = null) {
        ensureOwner()
        requireActive(requestScope)
        mutable.value = mutable.value.map { if (it.state in listOf("paused", "failed")) it.copy(state = "queued", error = null) else it }; persist()
    }
    @Synchronized fun resumeNetworkWaiting() {
        ensureOwner()
        if (!networkAllowed()) return
        val waiting = AppLanguage.string(R.string.off_dl_waiting_wifi_auto_resume)
        val next = mutable.value.map { if (it.state == "paused" && it.error == waiting) it.copy(state = "queued", error = null) else it }
        if (next != mutable.value) {
            mutable.value = next
            persist()
        }
    }
    fun remove(id: String, requestScope: String? = null) = removeMatching(requestScope) { it.id == id }

    @Synchronized fun removeMatching(requestScope: String? = null, matches: (Track) -> Boolean) {
        ensureOwner()
        requireActive(requestScope)
        val (removed, remaining) = mutable.value.partition { matches(it.track) }
        if (removed.isEmpty()) return
        mutable.value = remaining
        if (removed.any { it.track.id == activeId }) {
            generation++
            active?.cancel()
            active = null
            activeId = null
        }
        for (entry in removed) {
            filename(entry.track.id).delete()
            filename(entry.track.id, true).delete()
        }
        persist()
    }
    @Synchronized fun refreshTrack(track: Track) {
        ensureOwner(); mutable.value.firstOrNull { it.track.id == track.id && it.track != track }?.let {
            if (track.status == "available") update(it.copy(track = track)) else remove(track.id)
        }
    }
    @Synchronized fun isComplete(id: String): Boolean {
        if (ensureOwner() == null) return false
        return entry(id)?.state == "complete"
    }
    @Synchronized fun file(id: String): File? {
        if (ensureOwner() == null) return null
        val entry = entry(id)?.takeIf { it.state == "complete" } ?: return null
        val file = filename(id)
        if (file.isFile && file.length() == entry.bytes) return file
        file.delete(); update(entry.copy(state = "failed", bytes = 0, total = 0, etag = null, error = AppLanguage.string(R.string.off_dl_local_file_incomplete))); return null
    }
    @Synchronized fun track(id: String): Track? = if (file(id) != null) entry(id)?.track else null
    fun fileForStream(uri: String): File? {
        val base = session.endpoint ?: return null
        val target = uri.toHttpUrlOrNull() ?: return null
        if (!ServerAddress.contains(base, target) || !target.encodedPath.endsWith("/stream")) return null
        val parts = target.pathSegments
        if (parts.size < 5 || parts[parts.lastIndex - 2] != "tracks") return null
        return file(parts[parts.lastIndex - 1])
    }
    /** Revalidate access and source identity when online. Actual connection failure permits offline use. */
    fun playableFile(uri: String): File? {
        val file = fileForStream(uri) ?: return null
        val profile = session.cacheScope() ?: return null
        val id = uri.toHttpUrlOrNull()?.pathSegments?.dropLast(1)?.lastOrNull() ?: return null
        val expected = synchronized(this) { entry(id)?.let { it.sourceEtag ?: it.etag.takeIf { _ -> it.bitrate == 0 } } }
        try {
            val original = uri.toHttpUrlOrNull()!!.newBuilder().query(null).build()
            client.newCall(Request.Builder().url(original).tag(RequestOwner::class.java, RequestOwner(profile)).head().build()).execute().use { response ->
                if (profile != session.cacheScope()) throw OfflineAccessException(AppLanguage.string(R.string.off_dl_session_changed))
                if (response.code in listOf(401, 403, 404, 409) || (response.isSuccessful && expected != null && expected != response.header("ETag"))) {
                    remove(id); throw OfflineAccessException(AppLanguage.string(R.string.off_dl_offline_content_expired))
                }
                if (!response.isSuccessful) throw OfflineAccessException(AppLanguage.string(R.string.off_dl_server_rejected_temporarily))
            }
        } catch (error: IOException) {
            if (error is javax.net.ssl.SSLException || error is OfflineAccessException || profile != session.cacheScope()) throw error
        }
        if (profile != session.cacheScope()) throw OfflineAccessException(AppLanguage.string(R.string.off_dl_session_expired))
        return file.takeIf { it.isFile }
    }
    fun formatForStream(uri: String): String? {
        val target = uri.toHttpUrlOrNull() ?: return null
        val id = target.pathSegments.dropLast(1).lastOrNull() ?: return null
        return synchronized(this) { if (file(id) != null) entry(id)?.let { it.audioFormat ?: it.track.format } else null }
    }
    fun networkAllowed(): Boolean = networkAllowed(wifiOnly)

    private fun networkAllowed(wifiOnly: Boolean): Boolean {
        if (!wifiOnly) return true
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
    /** Called by the dataSync foreground service. A paused/interrupted file can resume with a validator. */
    suspend fun run(onProgress: (OfflineEntry) -> Unit) = withContext(Dispatchers.IO) {
        awaitPendingPause()
        var optionsScope: String? = null
        var options: android.content.SharedPreferences? = null
        while (isActive) {
            val start = synchronized(this@OfflineDownloads) {
                val current = ensureOwner() ?: return@withContext
                val entry = mutable.value.firstOrNull { it.state == "queued" } ?: return@withContext
                Triple(current, generation, entry) to (activation ?: return@withContext)
            }
            val (profile, epoch, entry) = start.first
            val requestToken = start.second
            val id = entry.track.id
            if (optionsScope != requestToken) {
                options = personalPrefs
                optionsScope = requestToken
            }
            val activeOptions = checkNotNull(options)
            if (!networkAllowed(activeOptions.getBoolean("wifi_only", true))) {
                synchronized(this@OfflineDownloads) {
                    if (profile == ensureOwner() && epoch == generation && mutable.value.any { it.track.id == id && it.state == "queued" }) update(entry.copy(state = "paused", error = AppLanguage.string(R.string.off_dl_waiting_wifi_auto_resume)))
                }
                continue
            }
            fun capacityBytes() = activeOptions.getInt("capacity_gb", 4).coerceIn(1, 64) * 1024L * 1024 * 1024
            var progress = entry.copy(state = "downloading", error = null)
            val part = filename(id, true, profile)
            try {
                val base = session.endpoint ?: throw IOException(AppLanguage.string(R.string.off_dl_connection_expired))
                val original = entry.track.bookClip?.streamUrl(base)
                    ?: base.newBuilder().addPathSegments("api/v1/tracks").addPathSegment(id).addPathSegment("stream").build()
                val target = PlaybackRequest.url(original.toString(), entry.bitrate)
                synchronized(this@OfflineDownloads) {
                    updateCurrent(progress, profile, epoch, setOf("queued"))
                    activeId = id
                }
                if (entry.bitrate > 0) {
                    val checkSource = client.newCall(Request.Builder().url(original).tag(RequestOwner::class.java, RequestOwner(requestToken)).head().build())
                    synchronized(this@OfflineDownloads) {
                        if (profile != ensureOwner() || epoch != generation || mutable.value.none { it.track.id == id && it.state == "downloading" }) throw CancellationException()
                        active = checkSource
                    }
                    checkSource.execute().use { response ->
                        if (!response.isSuccessful) throw IOException(AppLanguage.string(R.string.off_dl_verify_source_audio_failed))
                        progress = progress.copy(sourceEtag = response.header("ETag"))
                    }
                }
                var offset = if (!entry.etag.isNullOrBlank()) part.length() else 0L
                if (offset == 0L) part.delete()
                val request = Request.Builder().url(target).tag(RequestOwner::class.java, RequestOwner(requestToken)).header("Accept-Encoding", "identity").apply {
                    if (offset > 0) { header("Range", "bytes=$offset-"); header("If-Range", entry.etag!!) }
                }.build()
                val call = client.newCall(request)
                synchronized(this@OfflineDownloads) {
                    if (profile != ensureOwner() || epoch != generation) return@withContext
                    if (mutable.value.none { it.track.id == id && it.state == "downloading" }) throw CancellationException()
                    active = call
                }
                call.execute().use { response ->
                    synchronized(this@OfflineDownloads) { if (profile != ensureOwner() || epoch != generation) { throw CancellationException(AppLanguage.string(R.string.off_dl_session_changed)) } }
                    if (response.code in listOf(401, 403, 404)) { remove(id); throw IOException(AppLanguage.string(R.string.off_dl_content_inaccessible_removed)) }
                    if (!response.isSuccessful) {
                        if (response.code == 416) { part.delete(); progress = progress.copy(bytes = 0, etag = null) }
                        throw IOException(AppLanguage.string(R.string.off_dl_download_failed_retry))
                    }
                    if (response.code != 206) offset = 0
                    if (response.code == 206 && response.header("ETag") != entry.etag) {
                        part.delete(); progress = progress.copy(bytes = 0, etag = null)
                        throw IOException(AppLanguage.string(R.string.off_dl_file_version_changed))
                    }
                    if (response.code == 206 && !response.header("Content-Range").orEmpty().startsWith("bytes $offset-")) {
                        part.delete(); progress = progress.copy(bytes = 0, etag = null)
                        throw IOException(AppLanguage.string(R.string.off_dl_resume_mismatch))
                    }
                    val body = response.body
                    val expected = body.contentLength().takeIf { it >= 0 }?.plus(offset) ?: 0
                    val otherBytes = synchronized(this@OfflineDownloads) { mutable.value.filter { it.track.id != id }.sumOf { it.bytes } }
                    require(expected == 0L || expected + otherBytes <= capacityBytes()) { AppLanguage.string(R.string.off_dl_capacity_exceeded) }
                    require(expected <= MAX_FILE_BYTES && (expected == 0L || expected - offset + RESERVE < root.usableSpace)) { AppLanguage.string(R.string.off_dl_storage_insufficient_or_too_large) }
                    progress = progress.copy(bytes = offset, total = expected, etag = response.header("ETag"),
                        audioFormat = if (response.header("X-Wildstring-Playback") == "transcode") "m4a" else entry.track.format)
                    synchronized(this@OfflineDownloads) { updateCurrent(progress, profile, epoch) }
                    val fileOutput = synchronized(this@OfflineDownloads) {
                        if (profile != ensureOwner() || epoch != generation) { throw CancellationException(AppLanguage.string(R.string.off_dl_session_changed)) }
                        check(part.parentFile!!.mkdirs() || part.parentFile!!.isDirectory)
                        java.io.FileOutputStream(part, offset > 0)
                    }
                    fileOutput.use { output ->
                        body.byteStream().use { input ->
                            val bytes = ByteArray(64 * 1024)
                            var written = offset
                            var last = android.os.SystemClock.elapsedRealtime()
                            while (true) {
                                ensureActive()
                                synchronized(this@OfflineDownloads) {
                                    if (profile != ensureOwner() || epoch != generation || mutable.value.none { it.track.id == id && it.state == "downloading" }) throw CancellationException(AppLanguage.string(R.string.off_dl_download_paused))
                                }
                                val count = input.read(bytes)
                                if (count < 0) break
                                written += count
                                if (written > MAX_FILE_BYTES || written + otherBytes > capacityBytes() || root.usableSpace < RESERVE) throw IOException(AppLanguage.string(R.string.off_dl_storage_insufficient))
                                synchronized(this@OfflineDownloads) {
                                    if (profile != ensureOwner() || epoch != generation || mutable.value.none { it.track.id == id && it.state == "downloading" }) throw CancellationException(AppLanguage.string(R.string.off_dl_download_paused))
                                    output.write(bytes, 0, count)
                                }
                                if (android.os.SystemClock.elapsedRealtime() - last > 500) {
                                    if (!networkAllowed(activeOptions.getBoolean("wifi_only", true))) {
                                        synchronized(this@OfflineDownloads) { updateCurrent(progress.copy(state = "paused", bytes = written, error = AppLanguage.string(R.string.off_dl_waiting_wifi_auto_resume)), profile, epoch) }
                                        throw CancellationException(AppLanguage.string(R.string.off_dl_waiting_wifi_cancel))
                                    }
                                    progress = progress.copy(bytes = written); synchronized(this@OfflineDownloads) { updateCurrent(progress, profile, epoch) }; onProgress(progress); last = android.os.SystemClock.elapsedRealtime()
                                }
                            }
                            if (written == 0L || (expected > 0 && written != expected)) throw IOException(AppLanguage.string(R.string.off_dl_file_incomplete_continue))
                            output.fd.sync()
                            progress = progress.copy(bytes = written, total = written)
                        }
                    }
                    synchronized(this@OfflineDownloads) {
                        if (profile != ensureOwner() || epoch != generation || mutable.value.none { it.track.id == id && it.state == "downloading" }) throw CancellationException(AppLanguage.string(R.string.off_dl_download_paused))
                        check(part.renameTo(filename(id, profile = profile))) { AppLanguage.string(R.string.off_dl_cannot_save_offline_file) }
                        update(progress.copy(state = "complete")); onProgress(progress.copy(state = "complete"))
                    }
                }
            } catch (error: Exception) {
                synchronized(this@OfflineDownloads) {
                    val current = mutable.value.firstOrNull { it.track.id == id }
                    if (profile == ensureOwner() && epoch == generation && current?.state == "downloading") {
                        update(progress.copy(state = if (error is CancellationException) "paused" else "failed", bytes = part.length(), error = AppLanguage.string(R.string.off_dl_download_incomplete_retry)))
                    }
                }
                if (error is CancellationException && !isActive) throw error
            } finally { synchronized(this@OfflineDownloads) { if (epoch == generation && activeId == id) { active = null; activeId = null } } }
        }
    }
    companion object { private const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024; private const val RESERVE = 32L * 1024 * 1024 }
}

class OfflineAccessException(message: String) : IOException(message)
