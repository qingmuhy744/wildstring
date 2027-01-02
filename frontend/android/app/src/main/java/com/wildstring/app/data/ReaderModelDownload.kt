package com.wildstring.app.data

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class ModelWeight(val path: String, val size: Long, val sha256: String) {
    val name = path.substringAfterLast('/')
}

// Each host has its own revision. The LAN catalog only advertises availability,
// never the paths, digests or public URLs passed to the downloader.
internal enum class ReaderModelPack(
    val id: String,
    val version: String,
    huggingFaceRepo: String,
    modelScopeRepo: String,
    modelScopeVersion: String,
    val weights: List<ModelWeight>,
) {
    Speech(
        "zonos3-mini", "8843977b1f3340c2bd8d7082692809ad5189e33c",
        "Zyphra/ZONOS3-Mini", "Zyphra/ZONOS3-Mini", "f2777cbb7080fccecd0dc9a926e690a4003f814e",
        listOf(
            ModelWeight("gguf/backbone-ptq.gguf", 663_150_624, "66fceb6d73a8c30bde80249e4112bb308380ab7f3384fa11c8e4048115e4ceec"),
            ModelWeight("gguf/zac-keep2.gguf", 452_325_440, "834e5b70b88294afc3c702a478487e0664dcc6b574c16fc6167d72444aabeafd"),
        ),
    ),
    Translation(
        "hy-mt3-1.8b-q4_k_m", "02969629feae5b30a9c084179517a5de188f8862",
        "tencent/Hy-MT3-1.8B-GGUF", "Tencent-Hunyuan/Hy-MT3-1.8B-GGUF", "ba88b1a5e7d2a60343dae8fd5842819ed039278a",
        listOf(
            ModelWeight("Hy-MT3-1.8B-Q4_K_M.gguf", 1_348_432_160, "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942"),
        ),
    );

    val filenames = weights.map { it.name }
    val size = weights.sumOf { it.size }
    val modelScope = "https://modelscope.cn/models/$modelScopeRepo/resolve/$modelScopeVersion/"
    val huggingFace = "https://huggingface.co/$huggingFaceRepo/resolve/$version/"
}

internal enum class ReaderModelSource { Server, ModelScope, HuggingFace }
internal enum class ReaderModelDownloadSource(val id: String) {
    Auto("auto"),
    ModelScope("modelscope"),
    HuggingFace("huggingface"),
    ServerOnly("server"),
}
internal enum class ReaderModelError { Catalog, Network, Integrity, Storage, NotCached }

internal class ModelFailure(val reason: ReaderModelError) : IOException()

private const val BUFFER_BYTES = 128 * 1024

internal suspend fun File.matchesModel(weight: ModelWeight): Boolean {
    if (!isFile || length() != weight.size) return false
    val sha = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val bytes = ByteArray(BUFFER_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(bytes)
            if (count == -1) break
            sha.update(bytes, 0, count)
        }
    }
    return sha.digest().toHexString() == weight.sha256
}

// Run on the IO dispatcher. Cancel the underlying socket even when read() is
// blocked, and finish closing the file before another job can resume or erase it.
private suspend fun <T> OkHttpClient.read(request: Request, block: (Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val call = newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        continuation.resumeWith(runCatching { call.execute().use(block) })
    }

private fun Response.writePart(
    part: File, offset: Long, size: Long, context: CoroutineContext, progress: (Long) -> Unit,
) {
    val start = when (code) {
        200 -> 0L // Some mirrors ignore Range and send a complete replacement.
        206 -> {
            if (header("Content-Range") != "bytes $offset-${size - 1}/$size") {
                throw ModelFailure(ReaderModelError.Integrity)
            }
            offset
        }
        else -> throw ModelFailure(ReaderModelError.Network)
    }
    var received = start
    var lastReport = start
    val buffer = ByteArray(BUFFER_BYTES)
    val input = body.byteStream()
    FileOutputStream(part, start > 0).use { output ->
        while (true) {
            context.ensureActive()
            val count = input.read(buffer)
            if (count == -1) break
            received += count
            if (received > size) {
                part.delete()
                throw ModelFailure(ReaderModelError.Integrity)
            }
            try {
                output.write(buffer, 0, count)
            } catch (_: IOException) {
                // A different mirror cannot repair a full disk.
                throw ModelFailure(ReaderModelError.Storage)
            }
            if (received - lastReport >= 1024 * 1024) {
                progress(received)
                lastReport = received
            }
        }
    }
}

internal class ReaderModelDownload(
    private val server: OkHttpClient,
    val catalogRequest: () -> Request?,
    // Upstream redirects can go to a CDN. This client has no app interceptors,
    // cookie jar or authentication, and cannot downgrade from HTTPS to HTTP.
    private val upstream: OkHttpClient = OkHttpClient.Builder().followSslRedirects(false).build(),
    val profiles: StateFlow<String?>? = null,
) {
    fun checkOwner(profile: String?) {
        if (profile != null && profile != profiles?.value) throw CancellationException("Reader account changed")
    }

    fun checkOwner(request: Request) {
        val owner = request.tag(RequestOwner::class.java) ?: return
        checkOwner(owner.profile)
    }

    suspend fun cachedFiles(
        request: Request,
        pack: ReaderModelPack,
        weights: List<ModelWeight>,
        allowNetworkFallback: Boolean = false,
    ): Set<String> {
        checkOwner(request)
        val root = try {
            server.read(request) { response ->
                when (response.code) {
                    200 -> JsonParser.parseString(response.body.string())
                    404 -> null // Older servers do not have the mirror API.
                    else -> throw ModelFailure(ReaderModelError.Catalog)
                }
            }
        } catch (error: ModelFailure) {
            throw error
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            checkOwner(request)
            if (allowNetworkFallback) return emptySet()
            throw ModelFailure(ReaderModelError.Catalog)
        } catch (_: JsonParseException) {
            throw ModelFailure(ReaderModelError.Catalog)
        }
        checkOwner(request)
        if (root == null) return emptySet()
        val packs = root.takeIf { it.isJsonObject }?.asJsonObject?.get("packs")
        if (packs?.isJsonArray != true) throw ModelFailure(ReaderModelError.Catalog)
        val entries = root.asJsonObject.objects("packs").singleOrNull {
            it.text("pack_id") == pack.id && it.text("version") == pack.version
        }?.objects("files") ?: return emptySet()
        return weights.mapNotNullTo(mutableSetOf()) { weight ->
            val entry = entries.singleOrNull { it.text("filename") == weight.name }
            weight.name.takeIf {
                entry != null && entry.flag("server_cached") && entry.number("expected_size_bytes") == weight.size &&
                    entry.text("sha256") == weight.sha256 && entry.text("lan_url") == "/api/v1/models/on-device/${pack.id}/files/$it"
            }
        }
    }

    suspend fun fetch(
        catalog: Request?,
        pack: ReaderModelPack,
        weight: ModelWeight,
        cached: Boolean,
        target: File,
        ownerProfile: String? = catalog?.tag(RequestOwner::class.java)?.profile,
        downloadSource: ReaderModelDownloadSource = ReaderModelDownloadSource.Auto,
        progress: (ReaderModelSource?, Long) -> Unit,
    ) {
        val part = File(target.parentFile, "${weight.name}.part")
        val sources = buildList {
            when (downloadSource) {
                ReaderModelDownloadSource.Auto -> {
                    if (cached && catalog != null) {
                        val url = catalog.url.newBuilder().addPathSegments("${pack.id}/files/${weight.name}").build()
                        add(ReaderModelSource.Server to catalog.newBuilder().url(url))
                    }
                    add(ReaderModelSource.ModelScope to Request.Builder().url(pack.modelScope + weight.path))
                    add(ReaderModelSource.HuggingFace to Request.Builder().url(pack.huggingFace + weight.path))
                }
                ReaderModelDownloadSource.ModelScope -> {
                    add(ReaderModelSource.ModelScope to Request.Builder().url(pack.modelScope + weight.path))
                }
                ReaderModelDownloadSource.HuggingFace -> {
                    add(ReaderModelSource.HuggingFace to Request.Builder().url(pack.huggingFace + weight.path))
                }
                ReaderModelDownloadSource.ServerOnly -> {
                    if (cached && catalog != null) {
                        val url = catalog.url.newBuilder().addPathSegments("${pack.id}/files/${weight.name}").build()
                        add(ReaderModelSource.Server to catalog.newBuilder().url(url))
                    }
                }
            }
        }
        var failure = ReaderModelError.Network
        suspend fun publishIfComplete(): Boolean {
            if (part.length() < weight.size) return false
            progress(null, weight.size)
            if (!part.matchesModel(weight)) {
                part.delete()
                failure = ReaderModelError.Integrity
                return false
            }
            currentCoroutineContext().ensureActive()
            checkOwner(ownerProfile)
            if (!part.renameTo(target)) throw ModelFailure(ReaderModelError.Storage)
            return true
        }

        // A pause during verification can leave a fully downloaded part.
        if (publishIfComplete()) return
        if (sources.isEmpty()) throw ModelFailure(ReaderModelError.NotCached)
        val context = currentCoroutineContext()
        for ((source, builder) in sources) {
            context.ensureActive()
            checkOwner(ownerProfile)
            try {
                val offset = part.length()
                if (offset > 0) builder.header("Range", "bytes=$offset-")
                val client = if (source == ReaderModelSource.Server) server else upstream
                progress(source, offset)
                client.read(builder.header("Accept-Encoding", "identity").build()) { response ->
                    response.writePart(part, offset, weight.size, context) { progress(source, it) }
                }
            } catch (error: IOException) {
                context.ensureActive()
                if (error is java.io.FileNotFoundException || (error as? ModelFailure)?.reason == ReaderModelError.Storage) {
                    throw ModelFailure(ReaderModelError.Storage)
                }
                failure = (error as? ModelFailure)?.reason ?: ReaderModelError.Network
            }
            if (publishIfComplete()) return
        }
        throw ModelFailure(failure)
    }
}
