package com.wildstring.app.ui

import android.content.Context
import android.content.Intent
import android.util.LruCache
import androidx.compose.runtime.*
import androidx.media3.common.Player
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.wildstring.app.data.*
import com.wildstring.app.playback.NarrationPlaybackService
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import retrofit2.HttpException

/** Only a book that started narration is retained across reader/Activity instances. */
internal class NarrationHost(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var session by mutableStateOf<ReadingSession?>(null)
        private set
    val active get() = session?.narration?.active == true
    var music: Player? = null
    var audiobook: Player? = null
    private var ownerWatch: Job? = null

    fun open(repository: Repository, book: BookSummary, models: ReaderModelManager): ReadingSession {
        val profile = repository.session.cacheScope()
        return session?.takeIf { it.profile == profile && it.id == book.id }
            ?: ReadingSession(context, this, repository, book, models, profile)
    }

    fun play(next: ReadingSession) {
        if (music?.playWhenReady == true) music?.pause()
        if (audiobook?.playWhenReady == true) audiobook?.pause()
        if (session === next) return
        session?.narration?.close()
        session = next
        ownerWatch = scope.launch {
            next.repository.session.profiles.first { it != next.profile }
            next.narration.close()
        }
        // MediaSessionService promotes itself on the initial BUFFERING state, before inference.
        context.startService(Intent(context, NarrationPlaybackService::class.java))
    }

    fun stop(book: ReadingSession) {
        if (session !== book) return
        ownerWatch?.cancel()
        session = null
        context.stopService(Intent(context, NarrationPlaybackService::class.java))
    }

    fun pause() {
        if (active) session?.narration?.pause()
    }
}

internal class ReadingSession(
    private val context: Context,
    private val host: NarrationHost,
    val repository: Repository,
    book: BookSummary,
    models: ReaderModelManager,
    val profile: String?,
    private val owner: String? = repository.session.storageScope(),
    device: OnDeviceReader = OnDeviceReader(context, models, owner),
) {
    val id = book.id
    val title = book.title
    private val gson = Gson()
    private val sync = BookSync(repository, id, "reading",
        initialIntent = if (book.readingProgress?.completed == true) "restart" else "resume")
    val preferences = AccountPreferences.forAccount(
        context, "reader", repository.session.activeServerId, repository.session.account?.id, emptySet(),
    )
    val compute = ReaderCompute(repository::api, id, RequestOwner(profile), device::speech, device::translate)
    val settings = BookVoiceSettings(compute, preferences, id, models.defaultEngine.value, host.scope)
    var manifest by mutableStateOf<BookManifest?>(null)
        private set
    var preferPages by mutableStateOf(false)
    var conflict by mutableStateOf(false)
    var saveFailed by mutableStateOf(false)
    val chapters = LruCache<Int, BookChapterContent>(3)
    val narration = ReaderNarration(
        context, host.scope, compute, settings, emptyList(),
        onStart = { host.play(this) },
        onClose = { host.stop(this) },
        onSpoken = { save(it.spine, it.block.index, 0, false) },
        chapter = { loadChapter(it).blocks },
    )

    suspend fun load(data: BookManifest): BookCheckpoint {
        val progress = sync.load()
        if (progress.version > 0) preferPages = progress.mode == "paginated"
        chapters.evictAll()
        narration.order = data.readingOrder()
        manifest = data
        return progress
    }

    fun save(spine: Int, index: Int, offset: Int, completed: Boolean) {
        val payload = JsonObject().apply {
            addProperty("spine_index", spine)
            addProperty("block_index", index)
            addProperty("char_offset", offset)
            addProperty("reading_mode", if (preferPages) "paginated" else "scroll")
            addProperty("completed", completed)
        }
        host.scope.launch {
            try {
                sync.save(payload)
            } catch (cause: HttpException) {
                if (cause.code() == 409) conflict = true else saveFailed = true
            } catch (_: IOException) {
                // BookSync queued the offline position for the next connection.
            }
        }
    }

    suspend fun loadChapter(index: Int): BookChapterContent {
        chapters[index]?.let { return it }
        val data = checkNotNull(manifest)
        val cacheKey = MessageDigest.getInstance("SHA-256")
            .digest("${owner.orEmpty()}/$id/${data.cacheKey}/$index".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = File(File(context.filesDir, "book_cache"), cacheKey)
        val content = try {
            repository.api().bookChapter(id, index)
        } catch (_: IOException) {
            return withContext(Dispatchers.IO) {
                gson.fromJson(file.readText(), BookChapterContent::class.java)
            }.also { chapters.put(index, it) }
        }
        chapters.put(index, content)
        host.scope.launch(Dispatchers.IO) {
            try {
                file.parentFile?.mkdirs()
                file.writeText(gson.toJson(content))
                file.parentFile?.listFiles()?.filter(File::isFile)?.sortedByDescending(File::lastModified)
                    ?.drop(96)?.forEach { it.delete() }
            } catch (_: IOException) {
                // The downloaded chapter remains readable even if storage is full.
            }
        }
        return content
    }
}
