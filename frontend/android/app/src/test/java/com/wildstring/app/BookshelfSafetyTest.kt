package com.wildstring.app

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.data.BookLibrary
import com.wildstring.app.data.BookMetadataSave
import com.wildstring.app.data.BookMetadataSnapshot
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.SharingSpace
import com.wildstring.app.data.LibraryRole
import com.wildstring.app.data.canAttachEbook
import com.wildstring.app.data.extractHttpErrorDetail
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.isBookMetadataConflict
import com.wildstring.app.data.networkGson
import com.wildstring.app.data.rebaseDraft
import com.wildstring.app.data.saveBookMetadata
import com.wildstring.app.data.withBookMetadataVersion
import com.wildstring.app.data.ebookUploadMimeType
import com.wildstring.app.ui.readerMessage
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class BookshelfSafetyTest {
    private val base = snapshot(1)
    private val series = listOf("series_name", "series_index")

    @Test fun searchDenialsIncludingHiddenBooksRequireAccessInsteadOfRetry() {
        for (code in listOf(401, 403, 404)) {
            assertEquals(R.string.books_read_denied, httpError(code, "book_not_found").readerMessage(R.string.books_search_failed))
        }
        for (cause in listOf(IOException(), httpError(503, "unavailable"))) {
            assertEquals(R.string.books_search_failed, cause.readerMessage(R.string.books_search_failed))
        }
    }

    @Test fun ebookUploadMimeTypeAcceptsDrmFreeMobiAndAzw3AndRejectsOthers() {
        assertEquals("application/epub+zip", ebookUploadMimeType("Book.EPUB"))
        assertEquals("text/plain", ebookUploadMimeType("Book.txt"))
        assertEquals("application/pdf", ebookUploadMimeType("Book.Pdf"))
        assertEquals("application/x-mobipocket-ebook", ebookUploadMimeType("novel.MOBI"))
        assertEquals("application/vnd.amazon.ebook", ebookUploadMimeType("novel.azw3"))
        for (name in listOf("archive.zip", "song.mp3", "no-extension")) {
            val error = assertThrows(IllegalArgumentException::class.java) { ebookUploadMimeType(name) }
            assertEquals("不支持此电子书格式，请选择 EPUB、TXT、PDF 或无 DRM 的 MOBI / AZW3 文件。", friendlyError(error))
        }
    }

    @Test fun versionAndUploadCapabilityDecodeFromServerAndOldCache() {
        val gson = networkGson()
        val book = """ "id":"book","title":"Story","library_id":"lib","has_ebook":true """
        val library = """ "id":"lib","name":"Library","storage_mode":"copy","storage_backend":"gdrive" """
        assertNull(gson.fromJson("{$book}", BookSummary::class.java).metadataVersion)
        assertEquals(6, gson.fromJson("{$book,\"metadata_version\":6}", BookSummary::class.java).metadataVersion)
        assertNull(gson.fromJson("{$library}", BookLibrary::class.java).ebookUploadEnabled)
        assertEquals(true, gson.fromJson("{$library,\"ebook_upload_enabled\":true}", BookLibrary::class.java).ebookUploadEnabled)
        assertEquals(false, gson.fromJson("{$library,\"ebook_upload_enabled\":false}", BookLibrary::class.java).ebookUploadEnabled)
    }

    @Test fun manualPayloadUsesVersionAndEncodesChangedFields() {
        val changes = base.manualChanges(
            mapOf("title" to " Story ", "authors" to "Author A、Author B", "series_index" to "2.5",
                "published_year" to "2026", "description" to " "),
        ).withBookMetadataVersion(base.version)
        assertEquals(json("""{"authors":["Author A","Author B"],"series_index":2.5,"series_name":"Saga",
            "published_year":2026,"description":null,"metadata_version":1}"""), changes)
        assertEquals(0, base.manualChanges(mapOf("series_index" to "1.00")).size())
        assertTrue(base.manualChanges(mapOf("series_index" to ""))["series_index"].isJsonNull)
    }

    @Test fun candidatePayloadCopiesFieldsAndUsesCurrentVersionOrFallback() {
        val candidate = json("""{"series_name":"New Saga","metadata_version":999}""")
        val snapshot = BookMetadataSnapshot(json("""{"series_index":1,"metadata_version":4}"""), 3)
        assertEquals(json("""{"series_name":"New Saga","series_index":1,"metadata_version":4}"""),
            snapshot.candidateChanges(candidate))
        assertEquals(999, candidate["metadata_version"].asInt)
        assertEquals(3, BookMetadataSnapshot(JsonObject(), 3).candidateChanges(candidate)["metadata_version"].asInt)
        assertFalse(BookMetadataSnapshot(JsonObject()).candidateChanges(candidate).has("metadata_version"))
    }

    @Test fun candidateConflictKeepsDraftAndUsesLatestVersionForTheNextCandidate() {
        val latest = snapshot(2, title = "Remote")
        val draft = mapOf("title" to "Mine", "description" to "My notes")
        val rebased = base.rebaseDraft(draft, latest, emptySet())
        assertEquals(draft, rebased.draft)
        assertEquals(listOf(listOf("title")), rebased.review?.groups)
        assertEquals(2, latest.candidateChanges(json("""{"language":"en"}"""))["metadata_version"].asInt)
    }

    @Test fun candidateSuccessKeepsUnsubmittedFieldsAndReviewsRemoteOverlap() {
        val draft = mapOf("title" to "Draft title", "description" to "My notes", "language" to "en")
        val latest = snapshot(2, title = "Candidate title", description = "Remote notes")
        val rebased = base.rebaseDraft(draft, latest, setOf("title"))
        assertEquals(draft - "title", rebased.draft)
        val review = checkNotNull(rebased.review)
        assertEquals(listOf(listOf("description")), review.groups)
        assertEquals(json("""{"language":"en"}"""), review.resolve(review.groups.toSet()))
        assertEquals("Candidate title", review.latest.fields["title"])
    }

    @Test fun invalidDraftNumbersCannotBeSubmittedOrRebasedByApplyingACandidate() {
        for (value in listOf("NaN", "Infinity", "-1", "10000", "volume")) {
            assertFalse(base.isValidDraft(mapOf("series_index" to value)))
        }
        assertFalse(base.isValidDraft(mapOf("published_year" to "2.5")))
        assertFalse(base.isValidDraft(mapOf("title" to " ")))
        assertTrue(base.isValidDraft(mapOf("series_index" to "", "published_year" to "2026")))
    }

    @Test fun snapshotReadsDisplayTextAndFallsBackFromMissingVersion() {
        val snapshot = BookMetadataSnapshot(json("""{"authors":["A","B"],"published_year":2026,"language":null}"""), 5)
        assertEquals("A, B", snapshot.fields["authors"])
        assertEquals("2026", snapshot.fields["published_year"])
        assertEquals("", snapshot.fields["language"])
        assertEquals(5, snapshot.version)
    }

    @Test fun disjointConflictRebasesOnceWithOnlyDraftFields() = runBlocking {
        val latest = snapshot(2, title = "Remote")
        val saved = snapshot(3, title = "Remote", description = "My draft")
        val payloads = mutableListOf<JsonObject>()
        val result = saveBookMetadata(base, base.manualChanges(mapOf("description" to "My draft")), { latest }) {
            payloads += it
            if (payloads.size == 1) throw conflict()
            saved
        } as BookMetadataSave.Saved
        assertEquals(listOf(1, 2), payloads.map { it["metadata_version"].asInt })
        assertTrue(payloads.all { it.keySet() == setOf("description", "metadata_version") })
        assertEquals(saved, result.snapshot)
    }

    @Test fun overlappingSeriesAndTitleRequireIndependentChoicesAndKeepOtherEdits() = runBlocking {
        val latest = snapshot(2, title = "Remote", seriesIndex = 3)
        val changes = base.manualChanges(mapOf("title" to "Mine", "series_name" to "My Saga", "language" to "en"))
        var writes = 0
        val result = saveBookMetadata(base, changes, { latest }) {
            writes++
            throw conflict()
        } as BookMetadataSave.Review
        assertEquals(1, writes)
        val review = result.review
        assertEquals(listOf(listOf("title"), series), review.groups)
        val keepSeries = review.resolve(setOf(listOf("title"))).withBookMetadataVersion(review.latest.version)
        assertEquals(json("""{"series_name":"My Saga","series_index":1,"language":"en","metadata_version":2}"""), keepSeries)
        assertEquals(json("""{"title":"Mine","language":"en"}"""), review.resolve(setOf(series)))
        assertEquals(json("""{"language":"en"}"""), review.resolve(review.groups.toSet()))
        assertEquals(changes, review.resolve(emptySet()))
        assertEquals("Remote", review.latest.fields["title"])
        assertEquals("3", review.latest.fields["series_index"])
        assertEquals(0, review.latest.manualChanges(emptyMap()).size())
    }

    @Test fun seriesConflictIsDetectedWhenOnlyTheOtherMemberChangedRemotely() {
        val draft = base.manualChanges(mapOf("series_index" to "2"))
        val latest = BookMetadataSnapshot(json("""{"series_name":"Remote Saga","series_index":1,"metadata_version":2}"""))
        assertEquals(listOf(series), base.conflicts(draft, latest))
    }

    @Test fun lockChangesOnDraftFieldsRequireReview() {
        val locked = BookMetadataSnapshot(json("""{"title":"Story","metadata_version":2,"locked_fields":["title"]}"""))
        assertEquals(listOf(listOf("title")), base.conflicts(base.manualChanges(mapOf("title" to "Mine")), locked))
    }

    @Test fun secondConflictRequiresExplicitSaveEvenWithoutOverlap() = runBlocking {
        val payloads = mutableListOf<Int>()
        val snapshots = listOf(snapshot(2, title = "Remote"), snapshot(3, title = "New remote")).iterator()
        val changes = base.manualChanges(mapOf("description" to "Mine"))
        val result = saveBookMetadata(base, changes, { snapshots.next() }) {
            payloads += it["metadata_version"].asInt
            throw conflict()
        } as BookMetadataSave.Review
        assertEquals(listOf(1, 2), payloads)
        assertEquals(3, result.review.latest.version)
        assertTrue(result.review.groups.isEmpty())
        assertEquals(changes, result.review.changes)
    }

    @Test fun refreshFailureRetriesTheReadWithoutResettingTheWriteBudget() = runBlocking {
        var reads = 0
        val payloads = mutableListOf<Int>()
        val changes = base.manualChanges(mapOf("description" to "Mine"))
        val result = saveBookMetadata(base, changes, {
            when (++reads) {
                1 -> snapshot(2)
                2 -> throw IOException("offline")
                else -> snapshot(3)
            }
        }) {
            payloads += it["metadata_version"].asInt
            throw conflict()
        } as BookMetadataSave.RefreshFailed
        val afterRetry = result.retry() as BookMetadataSave.Review
        assertEquals(listOf(1, 2), payloads)
        assertEquals(3, afterRetry.review.latest.version)
        assertEquals(changes, afterRetry.review.changes)
    }

    @Test fun unrelated409DoesNotStartRecovery() = runBlocking {
        val unrelated = httpError(409, "scan_busy")
        val failure = runCatching {
            saveBookMetadata(base, JsonObject(), { error("must not refresh") }) { throw unrelated }
        }.exceptionOrNull()
        assertEquals(unrelated, failure)
    }

    @Test fun uploadAndConfirmationDependOnMembershipAndTargetStorage() {
        for (role in LibraryRole.entries) {
            val target = SharingSpace("book", "books", "Books", role, true, true, storageMode = "copy")
            assertEquals(role != LibraryRole.Viewer, target.acceptsUpload(false))
            assertEquals(role != LibraryRole.Viewer, target.acceptsUpload(true))
            assertEquals(role != LibraryRole.Manager, target.needsConfirmation)
            assertFalse(target.copy(requireConfirmation = false).needsConfirmation)
            assertFalse(target.copy(storageMode = "hardlink").acceptsUpload(true))
            val drive = target.copy(storageBackend = "gdrive")
            assertFalse(drive.acceptsUpload(false))
            assertEquals(role == LibraryRole.Manager, drive.acceptsUpload(true))
        }
    }

    @Test fun attachmentRequiresAnEditorAndExplicitDriveCapability() {
        val local = BookLibrary("lib", "Title", "copy", role = LibraryRole.Editor)
        assertTrue(local.canAttachEbook(false))
        assertTrue(local.copy(storageMode = "hardlink").canAttachEbook(false))
        assertFalse(local.copy(role = LibraryRole.Contributor).canAttachEbook(true))
        for (capability in listOf(null, false, true)) {
            val drive = local.copy(storageBackend = "gdrive", role = LibraryRole.Manager, ebookUploadEnabled = capability)
            assertFalse(drive.canAttachEbook(false))
            assertEquals(capability == true, drive.canAttachEbook(true))
        }
    }

    @Test fun friendlyErrorsAndConflictDetectionCanReadTheSameHttpBody() {
        val conflict = conflict()
        val detail = """{"detail":"book_metadata_version_conflict"}"""
        assertEquals(detail, extractHttpErrorDetail(conflict))
        assertTrue(conflict.isBookMetadataConflict())
        val message = AppLanguage.string(R.string.books_metadata_version_conflict)
        assertTrue(message.isNotBlank())
        assertEquals(message, friendlyError(conflict))
        assertEquals(detail, conflict.response()?.errorBody()?.string())

        val upload = httpError(403, "book_upload_library_required")
        val uploadMessage = AppLanguage.string(R.string.books_upload_library_required)
        assertTrue(uploadMessage.isNotBlank())
        assertEquals(uploadMessage, friendlyError(upload))
        assertEquals(uploadMessage, friendlyError(upload))
        assertFalse(upload.isBookMetadataConflict())

        val setup = httpError(503, "owner_setup_required")
        assertEquals(AppLanguage.string(R.string.repo_server_unavailable_init_admin), friendlyError(setup))
        assertEquals(AppLanguage.string(R.string.repo_server_unavailable_init_admin), friendlyError(setup))
        assertEquals(
            AppLanguage.string(R.string.repo_server_unavailable),
            friendlyError(httpError(503, "temporarily_unavailable")),
        )
    }

    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject

    private fun snapshot(
        version: Int,
        title: String = "Story",
        seriesIndex: Int = 1,
        description: String = "Original",
    ) = BookMetadataSnapshot(json("""{"metadata_version":$version,"title":"$title","series_name":"Saga",
        "series_index":$seriesIndex,"description":"$description"}"""))

    private fun httpError(status: Int, code: String) =
        HttpException(Response.error<Unit>(status, """{"detail":"$code"}""".toResponseBody()))

    private fun conflict() = httpError(409, "book_metadata_version_conflict")
}
