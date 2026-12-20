package com.wildstring.app.data

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.text.font.FontFamily
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody

sealed interface FontDownloadState {
    // A data object generates equals() that checkcasts and discards the value.
    // CodeQL reports that temporary as an unread local (alert 416).
    object NotDownloaded : FontDownloadState
    object Downloading : FontDownloadState
    object Downloaded : FontDownloadState
    data class Failed(val message: String) : FontDownloadState
}

data class ReaderFontsUiState(
    val items: List<ReaderFont> = emptyList(),
    val canManage: Boolean = false,
    val loading: Boolean = false,
    val uploading: Boolean = false,
    val error: String? = null,
    val downloads: Map<String, FontDownloadState> = emptyMap(),
    val loadedFamilies: Map<String, FontFamily> = emptyMap(),
)

/**
 * Manages server-hosted custom ebook fonts (.ttf / .otf).
 * Downloaded font binaries persist under filesDir/reader-fonts/<storageScope> so clearing cache
 * never removes fonts the user actively reads with.
 */
class ReaderFontManager(
    private val scope: CoroutineScope,
    private val context: Context,
    private val repository: Repository,
) {
    private val maxFontBytes = 30L * 1024L * 1024L
    private val rootDir = File(context.filesDir, "reader-fonts")
    private val _state = MutableStateFlow(ReaderFontsUiState())
    val state: StateFlow<ReaderFontsUiState> = _state.asStateFlow()
    private var activeOwner: String? = null

    private class FontLocalException(val resId: Int) : IOException()

    private fun fontError(error: Exception): String =
        if (error is FontLocalException) AppLanguage.string(error.resId) else friendlyError(error)

    private fun scopeDir(storageScope: String): File = File(rootDir, storageScope)

    private fun fontFile(storageScope: String, font: ReaderFont): File {
        val ext = if (font.format == "otf") "otf" else "ttf"
        return File(scopeDir(storageScope), "${font.id}-${font.sha256}.$ext")
    }

    private fun loadFontFamily(file: File): FontFamily? =
        runCatching { FontFamily(Typeface.createFromFile(file)) }.getOrNull()

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun refresh() {
        val owner = repository.session.cacheScope() ?: return
        val storageScope = repository.session.storageScope() ?: return
        if (activeOwner != owner) {
            activeOwner = owner
            _state.value = ReaderFontsUiState(loading = true)
        } else {
            _state.update { it.copy(loading = true, error = null) }
        }
        scope.launch {
            try {
                val response = repository.api().readerFonts(RequestOwner(owner))
                if (owner != repository.session.cacheScope()) return@launch
                val dir = scopeDir(storageScope)
                val (downloads, families) = withContext(Dispatchers.IO) {
                    rootDir.pruneCacheScopes(repository.session.retainedStorageScopes())
                    dir.mkdirs()
                    val expectedNames = response.items.map { fontFile(storageScope, it).name }.toSet()
                    dir.listFiles()?.forEach { file ->
                        if (file.isFile && !file.name.startsWith(".tmp-") && file.name !in expectedNames) {
                            file.delete()
                        }
                    }
                    val dlMap = mutableMapOf<String, FontDownloadState>()
                    val famMap = mutableMapOf<String, FontFamily>()
                    val currentDownloads = _state.value.downloads
                    val currentFamilies = _state.value.loadedFamilies
                    for (font in response.items) {
                        val file = fontFile(storageScope, font)
                        if (file.isFile && file.length() > 0) {
                            val family = currentFamilies[font.id] ?: loadFontFamily(file)
                            if (family != null) {
                                famMap[font.id] = family
                                dlMap[font.id] = FontDownloadState.Downloaded
                            } else {
                                file.delete()
                                dlMap[font.id] = FontDownloadState.NotDownloaded
                            }
                        } else if (currentDownloads[font.id] == FontDownloadState.Downloading) {
                            dlMap[font.id] = FontDownloadState.Downloading
                        } else {
                            dlMap[font.id] = FontDownloadState.NotDownloaded
                        }
                    }
                    dlMap to famMap
                }
                if (owner != repository.session.cacheScope()) return@launch
                _state.update {
                    it.copy(
                        items = response.items,
                        canManage = response.canManage,
                        loading = false,
                        error = null,
                        downloads = downloads,
                        loadedFamilies = families,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (owner == repository.session.cacheScope()) {
                    _state.update { it.copy(loading = false, error = fontError(e)) }
                }
            }
        }
    }

    fun ensureDownloaded(font: ReaderFont) {
        val owner = repository.session.cacheScope() ?: return
        val storageScope = repository.session.storageScope() ?: return
        val current = _state.value.downloads[font.id]
        if (current == FontDownloadState.Downloading) return
        if (current == FontDownloadState.Downloaded && _state.value.loadedFamilies[font.id] != null) return
        _state.update { it.copy(downloads = it.downloads + (font.id to FontDownloadState.Downloading)) }
        scope.launch {
            try {
                val target = fontFile(storageScope, font)
                val family = withContext(Dispatchers.IO) {
                    if (target.isFile && target.length() > 0) {
                        loadFontFamily(target)?.let { return@withContext it }
                        target.delete()
                    }
                    target.parentFile?.mkdirs()
                    val url = repository.url("api", "v1", "reader-fonts", font.id, "file")
                    val body = repository.api().downloadReaderFont(url, RequestOwner(owner))
                    val tmp = File(target.parentFile, ".tmp-${font.id}-${System.nanoTime()}")
                    try {
                        body.use { resp ->
                            resp.byteStream().use { input ->
                                tmp.outputStream().use { output ->
                                    input.copyTo(output, bufferSize = 64 * 1024)
                                }
                            }
                        }
                        if (tmp.length() > maxFontBytes) throw FontLocalException(R.string.agent_plat_err_font_too_large)
                        if (!sha256(tmp).equals(font.sha256, ignoreCase = true)) {
                            throw FontLocalException(R.string.reader_fonts_failed)
                        }
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                        loadFontFamily(target) ?: run {
                            target.delete()
                            throw FontLocalException(R.string.agent_plat_err_invalid_font_file)
                        }
                    } finally {
                        tmp.delete()
                    }
                }
                if (owner != repository.session.cacheScope()) return@launch
                _state.update {
                    it.copy(
                        downloads = it.downloads + (font.id to FontDownloadState.Downloaded),
                        loadedFamilies = it.loadedFamilies + (font.id to family),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (owner == repository.session.cacheScope()) {
                    _state.update {
                        it.copy(downloads = it.downloads + (font.id to FontDownloadState.Failed(fontError(e))))
                    }
                }
            }
        }
    }

    fun removeLocal(font: ReaderFont) {
        val owner = repository.session.cacheScope() ?: return
        val storageScope = repository.session.storageScope() ?: return
        scope.launch {
            withContext(Dispatchers.IO) { fontFile(storageScope, font).delete() }
            if (owner != repository.session.cacheScope()) return@launch
            _state.update {
                it.copy(
                    downloads = it.downloads + (font.id to FontDownloadState.NotDownloaded),
                    loadedFamilies = it.loadedFamilies - font.id,
                )
            }
        }
    }

    fun upload(uri: Uri, onComplete: (ReaderFont?) -> Unit = {}) {
        val owner = repository.session.cacheScope() ?: return
        val storageScope = repository.session.storageScope()
        if (_state.value.uploading) return
        _state.update { it.copy(uploading = true, error = null) }
        scope.launch {
            try {
                val (fileName, bytes) = withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } ?: "font.ttf"
                    if (name.contains('.') && !name.lowercase().endsWith(".ttf") && !name.lowercase().endsWith(".otf")) {
                        throw FontLocalException(R.string.agent_plat_err_invalid_font_file)
                    }
                    val data = resolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > maxFontBytes) throw FontLocalException(R.string.agent_plat_err_font_too_large)
                            out.write(buf, 0, read)
                        }
                        out.toByteArray()
                    } ?: throw FontLocalException(R.string.agent_plat_err_invalid_font_file)
                    name to data
                }
                val part = MultipartBody.Part.createFormData(
                    "file",
                    fileName,
                    bytes.toRequestBody("application/octet-stream".toMediaTypeOrNull()),
                )
                val uploaded = repository.api().uploadReaderFont(part, null, RequestOwner(owner))
                if (owner != repository.session.cacheScope()) return@launch
                val cachedFamily = if (storageScope != null) {
                    withContext(Dispatchers.IO) {
                        val target = fontFile(storageScope, uploaded)
                        target.parentFile?.mkdirs()
                        val tmp = File(target.parentFile, ".tmp-${uploaded.id}-${System.nanoTime()}")
                        try {
                            tmp.writeBytes(bytes)
                            if (!tmp.renameTo(target)) {
                                tmp.copyTo(target, overwrite = true)
                                tmp.delete()
                            }
                            loadFontFamily(target)
                        } catch (_: Exception) {
                            null
                        } finally {
                            tmp.delete()
                        }
                    }
                } else null
                if (owner != repository.session.cacheScope()) return@launch
                if (cachedFamily != null) {
                    _state.update { current ->
                        val items = if (current.items.any { it.id == uploaded.id }) current.items
                        else listOf(uploaded) + current.items
                        current.copy(
                            items = items,
                            uploading = false,
                            error = null,
                            downloads = current.downloads + (uploaded.id to FontDownloadState.Downloaded),
                            loadedFamilies = current.loadedFamilies + (uploaded.id to cachedFamily),
                        )
                    }
                    refresh()
                } else {
                    _state.update { it.copy(uploading = false, error = null) }
                    refresh()
                    ensureDownloaded(uploaded)
                }
                onComplete(uploaded)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (owner == repository.session.cacheScope()) {
                    _state.update { it.copy(uploading = false, error = fontError(e)) }
                }
                onComplete(null)
            }
        }
    }

    fun deleteServer(font: ReaderFont, onDeleted: () -> Unit = {}) {
        val owner = repository.session.cacheScope() ?: return
        val storageScope = repository.session.storageScope() ?: return
        scope.launch {
            try {
                val response = repository.api().deleteReaderFont(font.id, RequestOwner(owner))
                if (!response.isSuccessful) throw retrofit2.HttpException(response)
                withContext(Dispatchers.IO) { fontFile(storageScope, font).delete() }
                if (owner != repository.session.cacheScope()) return@launch
                _state.update {
                    it.copy(
                        items = it.items.filterNot { item -> item.id == font.id },
                        downloads = it.downloads - font.id,
                        loadedFamilies = it.loadedFamilies - font.id,
                        error = null,
                    )
                }
                onDeleted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (owner == repository.session.cacheScope()) {
                    _state.update { it.copy(error = fontError(e)) }
                }
            }
        }
    }
}
