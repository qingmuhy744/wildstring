package com.wildstring.app.data

import com.wildstring.app.AppLanguage
import com.wildstring.app.R

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToLong
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

data class BookItems<T>(val items: List<T> = emptyList())
data class BookSummary(
    val id: String,
    val title: String,
    val subtitle: String?,
    val authors: List<String> = emptyList(),
    @SerializedName("library_id") val libraryId: String,
    @SerializedName("has_ebook") val hasEbook: Boolean,
    @SerializedName("has_audiobook") val hasAudiobook: Boolean,
    @SerializedName("has_cover") val hasCover: Boolean = false,
    @SerializedName("progress_status") val progressStatus: String? = null,
    @SerializedName("resume_kind") val resumeKind: String? = null,
    @SerializedName("reading_progress") val readingProgress: BookCarrierProgress? = null,
    @SerializedName("listening_progress") val listeningProgress: BookCarrierProgress? = null,
    val narrators: List<String>? = null,
    @SerializedName("series_name") val seriesName: String? = null,
    @SerializedName("series_index") val seriesIndex: Double? = null,
    val description: String? = null,
    val publisher: String? = null,
    @SerializedName("published_year") val publishedYear: Int? = null,
    val language: String? = null,
    val isbn10: String? = null,
    val isbn13: String? = null,
    val tags: List<String>? = null,
    @SerializedName("ebook_summary") val ebookSummary: BookEbookSummary? = null,
    @SerializedName("audiobook_summary") val audiobookSummary: BookAudioSummary? = null,
    @SerializedName("metadata_version") val metadataVersion: Int? = null,
    val role: LibraryRole? = null,
    @SerializedName("can_withdraw") val canWithdraw: Boolean = false,
)
data class BookCarrierProgress(
    @SerializedName("chapter_title") val chapterTitle: String?,
    @SerializedName("overall_ratio") val overallRatio: Double = 0.0,
    val completed: Boolean = false,
    @SerializedName("chapter_index") val chapterIndex: Int? = null,
    @SerializedName("chapter_position_ms") val chapterPositionMs: Long = 0,
    @SerializedName("updated_at") val updatedAt: Double = 0.0,
    @SerializedName("spine_index") val spineIndex: Int? = null,
)
data class BookLibrary(
    val id: String,
    val name: String,
    @SerializedName("storage_mode") val storageMode: String = "copy",
    @SerializedName("storage_backend") val storageBackend: String? = null,
    @SerializedName("ebook_upload_enabled") val ebookUploadEnabled: Boolean? = null,
    val role: LibraryRole? = null, val displayed: Boolean = false,
    @SerializedName("require_confirmation") val requireConfirmation: Boolean = false,
)

internal fun BookLibrary.canAttachEbook(isOwner: Boolean) =
    role.mayEdit && (storageBackend != "gdrive" || (isOwner && role == LibraryRole.Manager && ebookUploadEnabled == true))

data class BookMetadataSource(
    val id: String,
    val name: String,
    val kind: String = "builtin",
    val enabled: Boolean = true,
)
data class BookEbookSummary(
    val format: String,
    @SerializedName("chapter_count") val chapterCount: Int,
    @SerializedName("total_chars") val totalChars: Int,
)

private val ebookMimeTypes = mapOf(
    "epub" to "application/epub+zip",
    "txt" to "text/plain",
    "pdf" to "application/pdf",
    "mobi" to "application/x-mobipocket-ebook",
    "azw3" to "application/vnd.amazon.ebook",
)

// Some document providers do not know Kindle extensions. Check the filename before upload.
internal val ebookPickerTypes = (ebookMimeTypes.values + "application/octet-stream").toTypedArray()

internal fun isSupportedEbookExtension(ext: String): Boolean = ext.lowercase() in ebookMimeTypes

internal fun ebookExtensionFromMime(mimeType: String?): String? {
    val clean = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return null
    return ebookMimeTypes.entries.firstOrNull { it.value == clean }?.key
}

internal fun ebookUploadMimeType(fileName: String): String =
    ebookMimeTypes[fileName.substringAfterLast('.', "").lowercase()]
        ?: throw IllegalArgumentException(AppLanguage.string(R.string.books_upload_unsupported_format))
data class BookAudioSummary(
    @SerializedName("total_duration_ms") val totalDurationMs: Long,
    @SerializedName("chapter_count") val chapterCount: Int,
    @SerializedName("codec_summary") val codecSummary: String?,
)
data class BookChapter(
    @SerializedName("spine_index") val index: Int,
    val title: String,
    val level: Int? = null,
    @SerializedName("is_group") val isGroup: Boolean = false,
    @SerializedName("target_spine_index") val targetSpineIndex: Int? = null,
    @SerializedName("block_count") val blockCount: Int? = null,
    @SerializedName("start_global_char") val startGlobalChar: Int = 0,
) {
    val contentsTarget: Int get() = if (isGroup) targetSpineIndex ?: index else index
}

data class InkPageSummary(
    @SerializedName("page") val page: Int,
    @SerializedName("version") val version: Int,
    @SerializedName("count") val count: Int,
)

data class PdfStroke(
    @SerializedName("tool") val tool: String,
    @SerializedName("family") val family: String,
    @SerializedName("color") val color: Int,
    @SerializedName("size") val size: Float,
    @SerializedName("epsilon") val epsilon: Float = 0.05f,
    @SerializedName("opacity") val opacity: Float = 1f,
    @SerializedName("inputs") val inputs: String,
)
data class PdfInk(
    @SerializedName("version") val version: Int,
    @SerializedName("strokes") val strokes: List<PdfStroke>,
    @SerializedName("format") val format: String = "google_ink_v1",
)
data class PdfPin(
    @SerializedName("id") val id: String,
    @SerializedName("page") val page: Int,
    @SerializedName("x") val x: Float,
    @SerializedName("y") val y: Float,
    @SerializedName("text") val text: String = "",
    @SerializedName("version") val version: Int = 0,
)
data class PdfSticky(
    @SerializedName("x") val x: Float,
    @SerializedName("y") val y: Float,
    @SerializedName("text") val text: String,
    @SerializedName("strokes") val strokes: List<PdfStroke>,
    @SerializedName("version") val version: Int,
)
data class BookSearchResult<T>(
    @SerializedName("items") val items: List<T> = emptyList(),
    @SerializedName("semantic_available") val semanticAvailable: Boolean = false,
)
data class EbookSearchHit(
    @SerializedName("spine_index") val spine: Int,
    @SerializedName("block_index") val block: Int,
    @SerializedName("char_offset") val offset: Int,
    @SerializedName("excerpt") val excerpt: String,
    @SerializedName("match_kind") val matchKind: String = "exact",
)
data class EbookRecall(
    @SerializedName("query") val query: String,
    @SerializedName("total_before") val totalBefore: Int,
    @SerializedName("first_mention") val firstMention: EbookMention?,
    @SerializedName("recent_mentions") val recentMentions: List<EbookMention>,
)
data class EbookMention(
    @SerializedName("spine_index") val spine: Int,
    @SerializedName("chapter_title") val chapterTitle: String,
    @SerializedName("block_index") val block: Int,
    @SerializedName("char_offset") val offset: Int,
    @SerializedName("match_length") val matchLength: Int,
    @SerializedName("excerpt") val excerpt: String,
)
data class BookTranscriptHit(
    @SerializedName("chapter_index") val chapter: Int,
    @SerializedName("start") val start: Double,
    @SerializedName("text") val text: String,
    @SerializedName("match_kind") val matchKind: String = "exact",
) {
    val positionMs: Long get() = (start * 1000).roundToLong()
}
data class PdfSearchHit(
    @SerializedName("page") val page: Int,
    @SerializedName("excerpt") val excerpt: String,
    @SerializedName("rects") val rects: List<List<Float>> = emptyList(),
    @SerializedName("match_kind") val matchKind: String = "exact",
)
data class PdfInkNote(
    @SerializedName("page") val page: Int,
    @SerializedName("language") val language: String,
    @SerializedName("ink_version") val inkVersion: Int,
    @SerializedName("recognized_text") val recognizedText: String,
    @SerializedName("manual_text") val manualText: String? = null,
    @SerializedName("effective_text") val effectiveText: String,
    @SerializedName("edited") val edited: Boolean = false,
    @SerializedName("bboxes") val bboxes: List<List<Float>>? = null,
    @SerializedName("updated_at") val updatedAt: Double = 0.0,
)
data class ReaderFont(
    @SerializedName("id") val id: String,
    @SerializedName("name") val name: String,
    @SerializedName("family") val family: String = "",
    @SerializedName("format") val format: String = "ttf",
    @SerializedName("filename") val filename: String = "",
    @SerializedName("sha256") val sha256: String = "",
    @SerializedName("file_size") val fileSize: Long = 0L,
    @SerializedName("created_at") val createdAt: Double = 0.0,
)
data class ReaderFontsResponse(
    @SerializedName("items") val items: List<ReaderFont> = emptyList(),
    @SerializedName("can_manage") val canManage: Boolean = false,
)
data class BookNoteSettings(
    @SerializedName("sync_recognized_notes") val syncRecognizedNotes: Boolean = false,
    @SerializedName("allow_worker_note_processing") val allowWorkerNoteProcessing: Boolean = false,
)
data class BookNoteSearchHit(
    @SerializedName("id") val id: String,
    @SerializedName("kind") val kind: String,
    @SerializedName("match_kind") val matchKind: String = "exact",
    @SerializedName("book_id") val bookId: String,
    @SerializedName("book_title") val bookTitle: String,
    @SerializedName("library_id") val libraryId: String? = null,
    @SerializedName("book_format") val bookFormat: String? = null,
    @SerializedName("spine_index") val spineIndex: Int? = null,
    @SerializedName("block_index") val blockIndex: Int? = null,
    @SerializedName("char_offset") val charOffset: Int? = null,
    @SerializedName("chapter_title") val chapterTitle: String? = null,
    @SerializedName("page") val page: Int? = null,
    @SerializedName("sha256") val sha256: String? = null,
    @SerializedName("ink_version") val inkVersion: Int? = null,
    @SerializedName("edited") val edited: Boolean = false,
    @SerializedName("bboxes") val bboxes: List<List<Float>>? = null,
    @SerializedName("color") val color: String? = null,
    @SerializedName("excerpt") val excerpt: String,
    @SerializedName("updated_at") val updatedAt: Double = 0.0,
)
data class BookNoteSearchResponse(
    @SerializedName("items") val items: List<BookNoteSearchHit>,
    @SerializedName("total") val total: Int,
    @SerializedName("has_more") val hasMore: Boolean,
    @SerializedName("semantic_available") val semanticAvailable: Boolean = false,
)
data class TranscriptParagraphAnchor(
    @SerializedName("block_index") val blockIndex: Int,
    @SerializedName("segment_index") val segmentIndex: Int,
    @SerializedName("start_ms") val startMs: Long,
    @SerializedName("end_ms") val endMs: Long,
)
data class TranscriptReferenceMatch(
    @SerializedName("reference_book_id") val referenceBookId: String? = null,
    @SerializedName("reference_book_title") val referenceBookTitle: String? = null,
    @SerializedName("reference_revision") val referenceRevision: String? = null,
    @SerializedName("status") val status: String,
    @SerializedName("sampled") val sampled: Int = 0,
    @SerializedName("hits") val hits: Int = 0,
    @SerializedName("range") val range: List<Int>? = null,
    @SerializedName("chapters") val chapters: List<BookChapter> = emptyList(),
    @SerializedName("aligned_spine") val alignedSpine: Int? = null,
    @SerializedName("paragraph_anchors") val paragraphAnchors: List<TranscriptParagraphAnchor> = emptyList(),
)

data class BookManifest(
    val chapters: List<BookChapter>,
    val sha256: String,
    @SerializedName("content_revision") val contentRevision: String? = null,
    @SerializedName("last_readable_spine_index") val lastReadableSpineIndex: Int? = null,
    @SerializedName("total_chars") val totalChars: Int = 0,
) {
    val cacheKey: String get() = if (contentRevision == null) sha256 else "$sha256:$contentRevision"

    val completionSpine: Int? get() = lastReadableSpineIndex ?: chapters.lastOrNull()?.index

    // Search, progress and annotations address the original spine, including headings.
    internal fun readingOrder(): List<Int> {
        val last = completionSpine ?: return emptyList()
        return chapters.filter { it.index <= last && !it.isGroup && it.blockCount != 0 }
            .map { it.index }.ifEmpty { listOf(last) }
    }
}

internal fun List<BookChapter>.ebookContents(): List<BookChapter> =
    filter { it.level != 0 }.ifEmpty { this }

data class BookRun(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
)
data class BookBlock(
    @SerializedName("block_index") val index: Int,
    val tag: String,
    val text: String,
    val runs: List<BookRun>? = null,
    @SerializedName("image_key") val imageKey: String?,
)
data class BookChapterContent(val title: String, val blocks: List<BookBlock>)
data class BookAnnotation(
    val id: String,
    @SerializedName("spine_index") val spine: Int,
    @SerializedName("start_block_index") val startBlock: Int,
    @SerializedName("start_char_offset") val startOffset: Int,
    @SerializedName("end_block_index") val endBlock: Int,
    @SerializedName("end_char_offset") val endOffset: Int,
    @SerializedName("selected_text") val selectedText: String = "",
    val color: String,
    val note: String? = null,
)

data class BookAudioManifest(
    @SerializedName("total_duration_ms") val totalDurationMs: Long = 0,
    val chapters: List<BookAudioChapter> = emptyList(),
)
data class BookAudioChapter(
    @SerializedName("chapter_index") val index: Int,
    @SerializedName("file_index") val fileIndex: Int,
    @SerializedName("start_file_ms") val start: Long,
    @SerializedName("end_file_ms") val end: Long,
    @SerializedName("start_book_ms") val startBookMs: Long = 0,
    @SerializedName("duration_ms") val durationMs: Long = 0,
    val title: String,
    @SerializedName("section_title") val sectionTitle: String? = null,
    @SerializedName("hidden") val hidden: Boolean = false,
) {
    val resolvedDurationMs: Long get() = if (durationMs > 0L) durationMs else (end - start).coerceAtLeast(0L)
}
data class BookCastClip(
    val bookId: String,
    val fileIndex: Int,
    val clipStartMs: Long,
    val clipEndMs: Long,
) {
    val fileId: String get() = "book_file_${bookId}_$fileIndex"

    fun streamUrl(base: okhttp3.HttpUrl): okhttp3.HttpUrl =
        base.newBuilder().addPathSegments("api/v1/books").addPathSegment(bookId)
            .addPathSegments("audiobook/files/$fileIndex/stream").build()

    fun relative(position: Long) = (position - clipStartMs).coerceIn(0L, clipEndMs - clipStartMs)
}

internal fun BookSummary.castChapter(chapter: BookAudioChapter) = Track(
    id = "book_ch_${id}_${chapter.index}",
    title = chapter.title.ifBlank { title },
    artists = authors.ifEmpty { listOf(title) },
    album = title,
    durationMs = chapter.resolvedDurationMs,
    hasCover = hasCover,
    format = audiobookSummary?.codecSummary.orEmpty().substringBefore(',').trim(),
    bookClip = BookCastClip(id, chapter.fileIndex, chapter.start, chapter.end),
)

internal fun List<BookAudioChapter>.audioSections(): List<String?> =
    map { it.sectionTitle?.takeIf(String::isNotBlank) }.distinct()
        .takeIf { sections -> sections.any { it != null } }.orEmpty()

internal fun List<BookAudioChapter>.filterAudioChapters(
    query: String,
    section: String?,
    showHidden: Boolean,
): List<BookAudioChapter> {
    val search = query.trim()
    return filter { chapter ->
        (showHidden || !chapter.hidden) &&
            (section == null || chapter.sectionTitle.orEmpty() == section) &&
            chapter.title.contains(search, ignoreCase = true)
    }
}

internal fun List<BookAudioChapter>.nextAudioChapter(index: Int): BookAudioChapter? =
    firstOrNull { it.index > index && !it.hidden }

/** Whole-book positions omit hidden chapters. A boundary belongs to the next chapter. */
internal class BookTimeline(chapters: List<BookAudioChapter>) {
    private val visible = chapters.filterNot { it.hidden }
    private val starts = visible.runningFold(0L) { sum, chapter -> sum + chapter.resolvedDurationMs }
    private val offsets = visible.mapIndexed { i, chapter -> chapter.index to starts[i] }.toMap()
    val available = visible.size > 1 && visible.all { it.resolvedDurationMs > 0 }
    val total = starts.last()

    fun elapsed(index: Int, position: Long) = offsets.getValue(index) + position

    fun locate(ms: Long): Pair<Int, Long> {
        val value = ms.coerceIn(0, total)
        val i = starts.binarySearch(value).let { if (it < 0) -it - 2 else it }.coerceAtMost(visible.lastIndex)
        return visible[i].index to value - starts[i]
    }
}

internal data class AudioTimeRemaining(val currentMs: Long, val followingMs: Long?) {
    fun at(positionMs: Long): Long = (currentMs - positionMs).coerceAtLeast(0L) + (followingMs ?: 0L)
}

internal fun List<BookAudioChapter>.audioTimeRemaining(index: Int): AudioTimeRemaining {
    var current = 0L
    var following: Long? = null
    for (chapter in this) {
        if (chapter.index == index) current = chapter.resolvedDurationMs
        else if (chapter.index > index && !chapter.hidden) following = (following ?: 0L) + chapter.resolvedDurationMs
    }
    return AudioTimeRemaining(current, following)
}

data class BookMetadataCandidate(
    val provider: String = "",
    @SerializedName("provider_name") val providerName: String? = null,
    @SerializedName("external_id") val externalId: String = "",
    val fields: JsonObject = JsonObject(),
)
data class ChapterVisit(
    @SerializedName("position_ms") val positionMs: Long = 0,
    val fraction: Float = 0f,
    val completed: Boolean = false,
)

data class BookChapterHistory(
    val reading: Map<Int, ChapterVisit>?,
    val listening: Map<Int, ChapterVisit>?,
    val incomplete: Set<String>?,
)

data class BookCheckpoint(
    val version: Int = 0,
    @SerializedName("spine_index") val spine: Int = 0,
    @SerializedName("block_index") val block: Int = 0,
    @SerializedName("char_offset") val offset: Int = 0,
    @SerializedName("reading_mode") val mode: String? = null,
    @SerializedName("chapter_index") val chapter: Int = 0,
    @SerializedName("chapter_position_ms") val position: Long = 0,
    @SerializedName("playback_rate") val speed: Float = 1f,
    @SerializedName("chapter_title") val chapterTitle: String? = null,
    @SerializedName("overall_ratio") val overallRatio: Double = 0.0,
    @SerializedName("book_position_ms") val bookPosition: Long = 0L,
    @SerializedName("updated_at") val updatedAt: Double = 0.0,
    val completed: Boolean = false,
)

internal data class SavedBookProgress(val profile: String?, val bookId: String, val kind: String, val checkpoint: BookCheckpoint)

internal fun BookSummary.withSavedProgress(progress: SavedBookProgress, chapterTitle: String?): BookSummary {
    val saved = progress.checkpoint
    val reading = progress.kind == "reading"
    val total = audiobookSummary?.totalDurationMs ?: 0L
    val previousChapter = listeningProgress?.takeIf { it.chapterIndex == saved.chapter }?.chapterTitle
    val carrier = BookCarrierProgress(
        chapterTitle = if (reading) saved.chapterTitle else chapterTitle ?: previousChapter,
        overallRatio = if (reading) saved.overallRatio else if (total > 0) (saved.bookPosition.toDouble() / total).coerceIn(0.0, 1.0) else 0.0,
        completed = saved.completed,
        chapterIndex = saved.chapter.takeUnless { reading },
        spineIndex = saved.spine.takeIf { reading },
        chapterPositionMs = saved.position,
        updatedAt = saved.updatedAt,
    )
    val newReading = if (reading) carrier else readingProgress
    val newListening = if (reading) listeningProgress else carrier
    val activeReading = newReading?.takeUnless { it.completed }
    val activeListening = newListening?.takeUnless { it.completed }
    val resume = when {
        activeReading != null && (activeListening == null || activeReading.updatedAt >= activeListening.updatedAt) -> "reading"
        activeListening != null -> "listening"
        else -> null
    }
    return copy(
        readingProgress = newReading, listeningProgress = newListening, resumeKind = resume,
        progressStatus = when {
            resume != null -> "in_progress"
            newReading?.completed == true || newListening?.completed == true -> "finished"
            else -> "unread"
        },
    )
}

@Entity(tableName = "bookshelf_books", primaryKeys = ["owner", "bookId"])
data class BookEntity(val owner: String, val bookId: String, val payload: String)
@Entity(tableName = "bookshelf_ebook_chapters", primaryKeys = ["owner", "bookId", "spineIndex"])
data class BookEbookChapterMetaEntity(
    val owner: String, val bookId: String, val spineIndex: Int, val title: String, val cacheKey: String,
)

// Revisioned rows already store chapter JSON in the title column. Keep the
// manifest's completion marker on the first row without changing Room keys.
internal fun BookManifest.cacheRows(owner: String, bookId: String, gson: Gson) = chapters.mapIndexed { i, chapter ->
    val title = when {
        contentRevision == null -> chapter.title
        i == 0 && lastReadableSpineIndex != null -> gson.toJsonTree(chapter).asJsonObject.apply {
            addProperty("last_readable_spine_index", lastReadableSpineIndex)
        }.toString()
        else -> gson.toJson(chapter)
    }
    BookEbookChapterMetaEntity(owner, bookId, chapter.index, title, cacheKey)
}

internal fun List<BookEbookChapterMetaEntity>.cachedManifest(gson: Gson): BookManifest {
    val key = first().cacheKey
    if (':' !in key) return BookManifest(map { BookChapter(it.spineIndex, it.title) }, key)
    val last = gson.fromJson(first().title, JsonObject::class.java)["last_readable_spine_index"]?.asInt
    return BookManifest(
        map { gson.fromJson(it.title, BookChapter::class.java) },
        key.substringBefore(':'), key.substringAfter(':'), last,
    )
}

@Entity(tableName = "bookshelf_audio_chapters", primaryKeys = ["owner", "bookId", "chapterIndex"])
data class BookAudiobookChapterEntity(val owner: String, val bookId: String, val chapterIndex: Int, val payload: String)
@Entity(tableName = "bookshelf_progress", primaryKeys = ["owner", "bookId", "kind"])
data class BookProgressSyncEntity(val owner: String, val bookId: String, val kind: String, val payload: String)
@Entity(tableName = "bookshelf_annotations", primaryKeys = ["owner", "bookId", "annotationId"])
data class BookAnnotationSyncEntity(val owner: String, val bookId: String, val annotationId: String, val payload: String)

@Dao
interface BookshelfDao {
    @Query("SELECT * FROM bookshelf_books WHERE owner = :owner ORDER BY rowid")
    suspend fun books(owner: String): List<BookEntity>
    @Query("DELETE FROM bookshelf_books WHERE owner = :owner")
    suspend fun clearBooks(owner: String)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveBooks(books: List<BookEntity>)
    @Query("UPDATE bookshelf_books SET payload = :payload WHERE owner = :owner AND bookId = :bookId")
    suspend fun updateBook(owner: String, bookId: String, payload: String)
    @Transaction
    suspend fun replaceBooks(owner: String, books: List<BookEntity>) {
        clearBooks(owner)
        saveBooks(books)
    }
    @Query("SELECT * FROM bookshelf_ebook_chapters WHERE owner = :owner AND bookId = :bookId ORDER BY spineIndex")
    suspend fun chapters(owner: String, bookId: String): List<BookEbookChapterMetaEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveChapters(chapters: List<BookEbookChapterMetaEntity>)
    @Query("DELETE FROM bookshelf_ebook_chapters WHERE owner = :owner AND bookId = :bookId")
    suspend fun clearBookChapters(owner: String, bookId: String)
    @Transaction
    suspend fun replaceChapters(owner: String, bookId: String, chapters: List<BookEbookChapterMetaEntity>) {
        clearBookChapters(owner, bookId)
        saveChapters(chapters)
    }
    @Query("SELECT * FROM bookshelf_audio_chapters WHERE owner = :owner AND bookId = :bookId ORDER BY chapterIndex")
    suspend fun audioChapters(owner: String, bookId: String): List<BookAudiobookChapterEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveAudioChapters(chapters: List<BookAudiobookChapterEntity>)

    @Transaction
    suspend fun replaceAudioChapters(owner: String, bookId: String, chapters: List<BookAudiobookChapterEntity>) {
        clearBookAudioChapters(owner, bookId)
        saveAudioChapters(chapters)
    }

    @Query("SELECT * FROM bookshelf_progress WHERE owner = :owner AND bookId = :bookId AND kind = :kind")
    suspend fun progress(owner: String, bookId: String, kind: String): BookProgressSyncEntity?
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveProgress(progress: BookProgressSyncEntity)
    @Query("SELECT * FROM bookshelf_annotations WHERE owner = :owner AND bookId = :bookId")
    suspend fun annotations(owner: String, bookId: String): List<BookAnnotationSyncEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveAnnotation(annotation: BookAnnotationSyncEntity)
    @Query("DELETE FROM bookshelf_annotations WHERE owner = :owner AND bookId = :bookId")
    suspend fun clearAnnotations(owner: String, bookId: String)
    @Query("DELETE FROM bookshelf_annotations WHERE owner = :owner AND bookId = :bookId AND annotationId = :annotationId")
    suspend fun deleteAnnotation(owner: String, bookId: String, annotationId: String)
    @Transaction
    suspend fun replaceAnnotations(owner: String, bookId: String, items: List<BookAnnotationSyncEntity>) {
        clearAnnotations(owner, bookId)
        items.forEach { saveAnnotation(it) }
    }
    @Query("DELETE FROM bookshelf_books WHERE owner = :owner AND bookId = :bookId")
    suspend fun deleteSummary(owner: String, bookId: String)
    @Query("DELETE FROM bookshelf_audio_chapters WHERE owner = :owner AND bookId = :bookId")
    suspend fun clearBookAudioChapters(owner: String, bookId: String)
    @Query("DELETE FROM bookshelf_progress WHERE owner = :owner AND bookId = :bookId")
    suspend fun clearBookProgress(owner: String, bookId: String)
    @Transaction
    suspend fun deleteBook(owner: String, bookId: String) {
        deleteSummary(owner, bookId)
        clearBookChapters(owner, bookId)
        clearBookAudioChapters(owner, bookId)
        clearBookProgress(owner, bookId)
        clearAnnotations(owner, bookId)
    }
    @Query("DELETE FROM bookshelf_books")
    suspend fun dropBooks()
    @Query("DELETE FROM bookshelf_ebook_chapters")
    suspend fun dropEbookChapters()
    @Query("DELETE FROM bookshelf_audio_chapters")
    suspend fun dropAudioChapters()
    @Query("DELETE FROM bookshelf_progress")
    suspend fun dropProgress()
    @Query("DELETE FROM bookshelf_annotations")
    suspend fun dropAnnotations()
    @Transaction
    suspend fun clearEverything() {
        dropBooks()
        dropEbookChapters()
        dropAudioChapters()
        dropProgress()
        dropAnnotations()
    }
}

internal class BookSync(
    private val repository: Repository,
    private val id: String,
    private val kind: String,
    initialVersion: Int? = null,
    initialIntent: String = "resume",
) {
    private val owner = repository.session.storageScope()
    private val profile = repository.session.cacheScope()
    private val session = UUID.randomUUID().toString()
    private val device = repository.bookDeviceId()
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private var version = initialVersion ?: 0
    private var sequence = 0
    private var blocked = false
    private var pendingIntent = initialIntent
    private val gson = Gson()
    var conflict: Boolean = false
        private set

    fun currentVersion(): Int = version

    private data class StoredProgress(
        val checkpoint: BookCheckpoint? = null,
        val pendingPayload: JsonObject? = null,
        val baseVersion: Int = 0,
        val earlierChapters: List<JsonObject>? = null,
    )

    // One position per chapter. Reinsert a revisited chapter last so the final
    // write restores the user's actual resume point even when reading backwards.
    private val pending = linkedMapOf<Int, JsonObject>()

    private fun enqueue(value: JsonObject) {
        val index = value[if (kind == "reading") "spine_index" else "chapter_index"].asInt
        pending.remove(index)
        pending[index] = value
    }

    private suspend fun store(checkpoint: BookCheckpoint) {
        if (owner == null) return
        val snapshot = StoredProgress(
            checkpoint = checkpoint.copy(version = version),
            pendingPayload = pending.values.lastOrNull(),
            baseVersion = version,
            earlierChapters = if (pending.size > 1) pending.values.toList().dropLast(1) else null,
        )
        repository.database.books().saveProgress(BookProgressSyncEntity(owner, id, kind, gson.toJson(snapshot)))
    }

    private suspend fun sendPending(intent: String, handoff: String? = null): BookCheckpoint {
        val iterator = pending.values.iterator()
        var nextIntent = intent
        while (true) {
            val payload = iterator.next().deepCopy().apply {
                addProperty("session_id", session)
                addProperty("device_id", device)
                addProperty("base_version", version)
                addProperty("sequence", ++sequence)
                addProperty("intent", nextIntent)
            }
            // Replaying an older chapter must never generate a new handoff notification.
            val saved = repository.api().saveBookProgress(
                id, kind, payload, RequestOwner(profile), handoff.takeUnless { iterator.hasNext() },
            )
            version = saved.version
            conflict = false
            iterator.remove()
            if (!iterator.hasNext()) return saved
            nextIntent = "resume"
        }
    }

    suspend fun load(): BookCheckpoint {
        val localRow = owner?.let { repository.database.books().progress(it, id, kind) }
        val local = localRow?.let { runCatching { gson.fromJson(it.payload, StoredProgress::class.java) }.getOrNull() }
        local?.earlierChapters?.forEach(::enqueue)
        local?.pendingPayload?.let(::enqueue)
        val fresh = try {
            repository.api().bookProgress(id, kind, RequestOwner(profile))
        } catch (_: IOException) {
            val offline = local?.checkpoint ?: localRow?.let {
                runCatching { gson.fromJson(it.payload, BookCheckpoint::class.java) }.getOrNull()
            } ?: BookCheckpoint()
            version = offline.version
            return offline
        }
        version = fresh.version
        if (local?.baseVersion != version) pending.clear()
        val effective = if (pending.isEmpty()) fresh else try {
            sendPending("resume").also {
                repository.bookProgressSaved.emit(SavedBookProgress(profile, id, kind, it))
            }
        } catch (_: IOException) {
            local?.checkpoint ?: fresh
        } catch (cause: HttpException) {
            handleFailure(cause)
            if (pending.isEmpty()) fresh else local?.checkpoint ?: fresh
        }
        store(effective)
        return effective
    }

    private fun handleFailure(cause: HttpException) {
        when (cause.code()) {
            409 -> {
                blocked = true
                conflict = true
                repository.bookSyncConflict.value = id
            }
            408, 429, in 500..599 -> Unit
            else -> pending.clear()
        }
    }

    suspend fun save(value: JsonObject, handoff: String? = null) {
        mutex.withLock {
            if (blocked || profile != repository.session.cacheScope()) return
            val intent = pendingIntent
            pendingIntent = "resume"
            enqueue(value)
            val saved = try {
                sendPending(intent, handoff)
            } catch (cause: IOException) {
                store(gson.fromJson(value, BookCheckpoint::class.java))
                throw cause
            } catch (cause: HttpException) {
                handleFailure(cause)
                if (pending.isNotEmpty() && !blocked) store(gson.fromJson(value, BookCheckpoint::class.java))
                throw cause
            }
            store(saved)
            repository.bookProgressSaved.emit(SavedBookProgress(profile, id, kind, saved))
        }
    }
}
