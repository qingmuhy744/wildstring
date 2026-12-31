package com.wildstring.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.graphics.createBitmap
import com.wildstring.app.data.InkPageSummary
import com.wildstring.app.data.PdfInk
import com.wildstring.app.data.Api
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MB = 1024 * 1024

internal fun pdfCache(context: Context, profile: String) = File(context.cacheDir, "pdf/$profile")

internal fun pdfFile(root: File, id: String, sha: String) = File(root,
    java.util.UUID.nameUUIDFromBytes(id.toByteArray()).toString() + "-" + java.util.UUID.nameUUIDFromBytes(sha.toByteArray()) + ".pdf")

internal fun trimPdfCache(root: File, maxMb: Int) {
    val files = root.listFiles { file -> file.extension == "pdf" }?.sortedBy { it.lastModified() } ?: return
    var bytes = files.sumOf { it.length() }
    for (file in files) {
        if (bytes <= maxMb.toLong() * MB) break
        val size = file.length()
        if (file.delete()) bytes -= size
    }
}

private suspend fun Api.bitmap(url: String, owner: RequestOwner): Bitmap =
    pdfPage(url, owner).use { BitmapFactory.decodeStream(it.byteStream()) ?: throw IOException() }

/** A reader owns its decoded window. Only the verified original and local handwriting index persist. */
internal class PdfPages(
    private val context: Context,
    private val repository: Repository,
    private val owner: RequestOwner,
    private val id: String,
    private val sha: String,
    val count: Int,
) {
    private val root = pdfCache(context, checkNotNull(repository.session.storageScope()))
    private val prefix = java.util.UUID.nameUUIDFromBytes(id.toByteArray()).toString() + "-"
    private val source = pdfFile(root, id, sha)
    private val renderLock = Mutex()
    private var download: Job? = null
    private val memory = object : LruCache<Int, Bitmap>((Runtime.getRuntime().maxMemory() / 6).coerceAtMost(48L * MB).toInt()) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    @Volatile private var canReadOriginal = false
    var local by mutableStateOf(false)
        private set

    fun cached(index: Int): Bitmap? = memory.get(index)

    val textIndex = NoteIndex.directoryFor(context, repository.session.storageScope(), id, sha)

    suspend fun lines(index: Int) = repository.api().pdfLines("api/v1/books/$id/ebook/pdf/$sha/$index/lines", owner)
    suspend fun annotations(): List<InkPageSummary> = repository.api().inkPages(id, sha, owner)
    suspend fun annotation(index: Int): PdfInk = repository.api().pdfInk("api/v1/books/$id/ebook/pdf/$sha/$index/ink", owner)

    suspend fun aspect(index: Int, fallback: Float): Float = withContext(Dispatchers.IO) {
        cached(index)?.let { return@withContext it.height.toFloat() / it.width }
        // Avoid fetching full page images just to show thumbnails of the ink.
        if (!local) return@withContext fallback
        renderLock.withLock {
            try {
                ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { pdf -> pdf.openPage(index).use { it.height.toFloat() / it.width } }
                }
            } catch (_: IOException) { fallback }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        download?.cancelAndJoin()
        local = false
        memory.evictAll()
        trimPdfCache(root, 0)
    }

    suspend fun prepare(pens: PdfPens) = withContext(Dispatchers.IO) {
        download = currentCoroutineContext().job
        local = false
        val limit = pens.cacheMb
        val mode = pens.cacheMode
        canReadOriginal = mode != "off"
        if (mode == "off") {
            memory.evictAll()
            trimPdfCache(root, 0)
            return@withContext
        }
        root.mkdirs()
        root.listFiles()?.filter { it.name.startsWith(prefix) && it.extension == "pdf" && it != source }
            ?.forEach { it.delete() }
        if (source.isFile) source.setLastModified(System.currentTimeMillis())
        trimPdfCache(root, limit)
        if (source.isFile) {
            local = true
            return@withContext
        }
        if (mode == "wifi") {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true)
                return@withContext
        }
        // An unavailable cache must not stop the first page or the server-rendered fallback.
        try {
            repository.api().pdfOriginal(id, owner).use download@{ body ->
                val budget = limit.toLong() * MB
                if (body.contentLength() > budget) return@download
                val part = File.createTempFile("pdf-", ".part", root)
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    val src = body.byteStream()
                    val buffer = ByteArray(65536)
                    var size = 0L
                    part.outputStream().use { dest ->
                        while (true) {
                            ensureActive()
                            val n = src.read(buffer)
                            if (n < 0) break
                            size += n
                            if (size > budget) return@download
                            digest.update(buffer, 0, n)
                            dest.write(buffer, 0, n)
                        }
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    ensureActive()
                    if (actual == sha && owner.profile == repository.session.cacheScope() && part.renameTo(source)) {
                        trimPdfCache(root, limit)
                        local = true
                    }
                } finally { part.delete() }
            }
        } catch (_: IOException) { local = false }
        catch (_: retrofit2.HttpException) { local = false }
    }

    suspend fun page(index: Int, region: PdfRegion? = null): Bitmap = withContext(Dispatchers.IO) {
        if (region == null) cached(index)?.let { return@withContext it }
        val localImage = if (local || canReadOriginal && source.isFile) renderLock.withLock {
            ensureActive()
            if (region == null) cached(index)?.let { return@withLock it }
            try {
                renderPdf(source, index, region)
            } catch (_: IOException) { local = false; null }
            catch (_: RuntimeException) { local = false; null }
        } else null
        val image = localImage ?: repository.api().bitmap("api/v1/books/$id/ebook/pdf/$sha/$index/" +
            (if (region == null) "page.jpg" else "detail.png?${region.query}"), owner)
        if (region == null) memory.put(index, image)
        image
    }

    suspend fun prefetch(index: Int, direction: Int) {
        for (offset in listOf(direction, -direction, 2 * direction)) {
            val n = index + offset
            if (!local || cached(index) == null) break
            if (n in 0 until count && cached(n) == null) {
                withContext(Dispatchers.IO) {
                    renderLock.withLock {
                        ensureActive()
                        if (cached(n) == null) {
                            val bitmap = try { renderPdf(source, n) }
                            catch (_: IOException) { return@withLock }
                            catch (_: RuntimeException) { return@withLock }
                            memory.put(n, bitmap)
                        }
                    }
                }
            }
        }
    }
}

internal fun renderPdf(source: File, index: Int, region: PdfRegion? = null, edge: Int = 1728): Bitmap =
    ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { renderer ->
            renderer.openPage(index).use { page ->
                val scale = (region?.edge ?: edge).toFloat() / max(page.width, page.height)
                val w = page.width * scale
                val h = page.height * scale
                val left = (region?.left ?: 0f) * w
                val top = (region?.top ?: 0f) * h
                val width = ((region?.right ?: 1f) * w - left).roundToInt().coerceAtLeast(1)
                val height = ((region?.bottom ?: 1f) * h - top).roundToInt().coerceAtLeast(1)
                require(width.toLong() * height <= 12_000_000)
                val image = createBitmap(width, height)
                image.eraseColor(Color.WHITE)
                val matrix = Matrix().apply { setScale(scale, scale); postTranslate(-left, -top) }
                page.render(image, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                image
            }
        }
    }
