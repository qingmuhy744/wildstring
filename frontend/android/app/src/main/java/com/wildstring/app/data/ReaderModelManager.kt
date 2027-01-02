package com.wildstring.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request

internal enum class ReaderModelStatus { Checking, Missing, Downloading, Paused, Ready, Failed, Removing }

internal data class ReaderModelState(
    val status: ReaderModelStatus,
    val bytes: Long,
    val total: Long,
    val source: ReaderModelSource? = null,
    val error: ReaderModelError? = null,
)

internal class ReaderModelManager(
    scope: CoroutineScope,
    root: File,
    download: ReaderModelDownload,
    private val preferences: SharedPreferences? = null,
    manifests: Map<ReaderModelPack, List<ModelWeight>> = emptyMap(),
    onBeforeRemove: suspend (ReaderModelPack) -> Unit = { releaseOnDeviceModel(it) },
) {
    constructor(scope: CoroutineScope, context: Context, repository: Repository) : this(
        scope, File(context.noBackupFilesDir, "reader-models"),
        ReaderModelDownload(repository.client, catalogRequest = {
            val owner = repository.session.profiles.value
            repository.session.endpoint?.takeIf { owner != null }?.let { endpoint ->
                val url = endpoint.newBuilder().addPathSegments("api/v1/models/on-device").build()
                Request.Builder().url(url).tag(RequestOwner::class.java, RequestOwner(owner)).build()
            }
        }, profiles = repository.session.profiles),
        context.getSharedPreferences("reader-models", Context.MODE_PRIVATE),
    )

    private val engine = MutableStateFlow(
        ReaderEngine.entries.find { it.id == preferences?.getString("engine", null) } ?: ReaderEngine.Auto,
    )
    val defaultEngine = engine.asStateFlow()
    fun setDefaultEngine(mode: ReaderEngine) {
        preferences?.edit { putString("engine", mode.id) }
        engine.value = mode
    }

    private val source = MutableStateFlow(
        ReaderModelDownloadSource.entries.find { it.id == preferences?.getString("download_source", null) }
            ?: ReaderModelDownloadSource.Auto,
    )
    val downloadSource = source.asStateFlow()
    fun setDownloadSource(next: ReaderModelDownloadSource) {
        preferences?.edit { putString("download_source", next.id) }
        source.value = next
    }

    val installs = ReaderModelPack.entries.associateWith {
        ReaderModelInstall(
            scope, it, File(root, it.id), download, manifests[it] ?: it.weights,
            downloadSource = { source.value },
            onBeforeRemove = onBeforeRemove,
        )
    }

    suspend fun readyDirectory(pack: ReaderModelPack): File? = installs.getValue(pack).readyDirectory()

    // Public weights and resumable partial files are device-wide. The requests
    // themselves belong to the session that initiated each download.
    fun cancelDownloads() = installs.values.forEach { it.pause() }
}

internal class ReaderModelInstall(
    private val scope: CoroutineScope,
    val pack: ReaderModelPack,
    private val root: File,
    private val download: ReaderModelDownload,
    private val weights: List<ModelWeight>,
    private val downloadSource: () -> ReaderModelDownloadSource = { ReaderModelDownloadSource.Auto },
    private val onBeforeRemove: suspend (ReaderModelPack) -> Unit = { releaseOnDeviceModel(it) },
) {
    private val directory = File(root, pack.version)
    private val total = weights.sumOf { it.size }
    private val mutable = MutableStateFlow(ReaderModelState(ReaderModelStatus.Checking, 0, total))
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private val fileLock = Mutex()
    private val verifiedTimes = mutableMapOf<File, Long>()

    // Avoid rehashing gigabytes on every paragraph. A new process or changed
    // size/modification time invalidates the check; .part files never qualify.
    private suspend fun verified(file: File, weight: ModelWeight): Boolean {
        if (!file.isFile) return false
        if (file.length() == weight.size && verifiedTimes[file] == file.lastModified()) return true
        if (file.matchesModel(weight)) {
            verifiedTimes[file] = file.lastModified()
            return true
        }
        verifiedTimes.remove(file)
        file.delete()
        return false
    }

    private fun bytes() = weights.sumOf {
        val file = File(directory, it.name)
        if (file.isFile) file.length() else File(directory, "${it.name}.part").length()
    }

    suspend fun readyDirectory(): File? = withContext(Dispatchers.IO) {
        val previous = state.value
        if (previous.status == ReaderModelStatus.Downloading || previous.status == ReaderModelStatus.Removing) return@withContext null
        fileLock.lock()
        try {
            val ready = weights.all { verified(File(directory, it.name), it) }
            val existing = bytes()
            val status = when {
                ready -> ReaderModelStatus.Ready
                existing > 0 -> ReaderModelStatus.Paused
                else -> ReaderModelStatus.Missing
            }
            mutable.compareAndSet(previous, ReaderModelState(status, existing, total))
            directory.takeIf { ready }
        } catch (_: IOException) {
            mutable.compareAndSet(previous, ReaderModelState(ReaderModelStatus.Failed, bytes(), total, error = ReaderModelError.Storage))
            null
        } finally {
            fileLock.unlock()
        }
    }

    @Synchronized fun start() {
        if (state.value.status == ReaderModelStatus.Downloading || state.value.status == ReaderModelStatus.Removing) return
        // Snapshot before dispatch. The repository may already point at a new
        // account or source by the time an IO thread can acquire the file lock.
        val sourcePreference = downloadSource()
        val request = download.catalogRequest()
        val ownerProfile = request?.tag(RequestOwner::class.java)?.profile ?: download.profiles?.value
        val needsCatalog = sourcePreference == ReaderModelDownloadSource.Auto ||
            sourcePreference == ReaderModelDownloadSource.ServerOnly
        if (needsCatalog && request == null) {
            mutable.value = state.value.copy(status = ReaderModelStatus.Failed, error = ReaderModelError.Catalog)
            return
        }
        mutable.value = state.value.copy(status = ReaderModelStatus.Downloading, source = null, error = null)
        val active = scope.launch(Dispatchers.IO) {
            fileLock.withLock {
                fun publish(next: ReaderModelState) {
                    download.checkOwner(ownerProfile)
                    mutable.update { if (isActive) next else it }
                }
                try {
                    val cached = when (sourcePreference) {
                        ReaderModelDownloadSource.Auto ->
                            download.cachedFiles(request!!, pack, weights, allowNetworkFallback = true)
                        ReaderModelDownloadSource.ServerOnly ->
                            download.cachedFiles(request!!, pack, weights, allowNetworkFallback = false)
                        ReaderModelDownloadSource.ModelScope,
                        ReaderModelDownloadSource.HuggingFace -> emptySet()
                    }
                    if (!directory.isDirectory && !directory.mkdirs()) throw ModelFailure(ReaderModelError.Storage)
                    root.listFiles()?.filter { it.isDirectory && it != directory }?.forEach { it.deleteRecursively() }
                    var complete = 0L
                    for (weight in weights) {
                        val file = File(directory, weight.name)
                        if (!verified(file, weight)) {
                            download.fetch(
                                request, pack, weight, weight.name in cached, file,
                                ownerProfile = ownerProfile,
                                downloadSource = sourcePreference,
                            ) { source, received ->
                                publish(ReaderModelState(ReaderModelStatus.Downloading, complete + received, total, source))
                            }
                            verifiedTimes[file] = file.lastModified()
                        }
                        complete += weight.size
                    }
                    publish(ReaderModelState(ReaderModelStatus.Ready, complete, total))
                } catch (error: IOException) {
                    val reason = (error as? ModelFailure)?.reason ?: ReaderModelError.Storage
                    publish(ReaderModelState(ReaderModelStatus.Failed, bytes(), total, error = reason))
                }
            }
        }
        job = active
        // A passive expiry can happen during a blocked read on either client.
        // Cancel only this job, even if its successor has already started.
        val observer = download.profiles?.let { profiles ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                profiles.first { it != ownerProfile }
                active.cancel()
            }
        }
        active.invokeOnCompletion { error ->
            observer?.cancel()
            if (error is CancellationException) synchronized(this) {
                if (job === active && state.value.status == ReaderModelStatus.Downloading) {
                    mutable.value = state.value.copy(status = ReaderModelStatus.Paused, source = null)
                }
            }
        }
    }

    @Synchronized fun pause() {
        if (state.value.status != ReaderModelStatus.Downloading) return
        job?.cancel()
        mutable.value = state.value.copy(status = ReaderModelStatus.Paused, source = null)
    }

    @Synchronized fun remove() {
        job?.cancel()
        mutable.value = state.value.copy(status = ReaderModelStatus.Removing, source = null)
        job = scope.launch(Dispatchers.IO) {
            fileLock.withLock {
                onBeforeRemove(pack)
                verifiedTimes.clear()
                mutable.value = if (root.deleteRecursively()) {
                    ReaderModelState(ReaderModelStatus.Missing, 0, total)
                } else {
                    state.value.copy(status = ReaderModelStatus.Failed, error = ReaderModelError.Storage)
                }
            }
        }
    }
}
