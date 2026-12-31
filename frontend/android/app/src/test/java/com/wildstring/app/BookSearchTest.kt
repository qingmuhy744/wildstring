package com.wildstring.app

import com.wildstring.app.data.*
import com.wildstring.app.ui.BookPlaybackState
import com.wildstring.app.ui.BookTranscriptSearch
import com.wildstring.app.ui.UnifiedSearchScope
import com.wildstring.app.ui.bookSearchStatusLabel
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class BookSearchTest {
    private val owner = RequestOwner("reader")

    @Test fun allFourSearchesReadTheServerModeIndependentlyOfMatchCountAndKind() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create(networkGson())).build().create(Api::class.java)
            fun respond(json: String) = server.enqueue(MockResponse().setBody(json))
            respond("""{"items":[],"total":0,"has_more":false,"semantic_available":true}""")
            respond("""{"items":[{"spine_index":7,"block_index":2,"char_offset":4,"excerpt":"Bridge","match_kind":"exact"}],"semantic_available":true}""")
            respond("""{"items":[{"page":17,"rects":[],"excerpt":"Crossing","match_kind":"semantic"}],"semantic_available":true}""")
            respond("""{"items":[{"chapter_index":3,"start":12.125,"end":14,"text":"Bridge","match_kind":"exact"}],"semantic_available":false}""")
            assertTrue(api.searchBookNotes("bridge", libraryId = "shelf", owner = owner).semanticAvailable)
            val notesUrl = server.takeRequest().requestUrl!!
            assertEquals("/api/v1/books/notes/search", notesUrl.encodedPath)
            assertEquals("shelf", notesUrl.queryParameter("library_id"))
            val ebook = api.searchBookEbook("text", "bridge", owner)
            assertTrue(ebook.semanticAvailable)
            assertEquals(EbookSearchHit(7, 2, 4, "Bridge"), ebook.items.single())
            val pdf = api.pdfSearch("document", "edition", "bridge", owner)
            assertTrue(pdf.semanticAvailable)
            assertEquals(PdfSearchHit(17, "Crossing", emptyList(), "semantic"), pdf.items.single())
            val transcript = api.searchBookTranscripts("audio", "bridge", owner)
            assertFalse(transcript.semanticAvailable)
            assertEquals(12_125L, transcript.items.single().positionMs)
            for (path in listOf("text/ebook/search", "document/ebook/pdf/edition/search", "audio/audiobook/transcripts/search")) {
                assertEquals("/api/v1/books/$path?q=bridge", server.takeRequest().path)
            }
        }
    }

    @Test fun onlyTheBodyUsesSemanticMatchingInsideTheReader() {
        assertEquals(R.string.book_search_hybrid, bookSearchStatusLabel(true))
        assertEquals(R.string.book_search_keyword, bookSearchStatusLabel(false))
        for (scope in UnifiedSearchScope.entries) {
            val expected = when (scope) {
                UnifiedSearchScope.All -> R.string.book_search_body_hybrid
                UnifiedSearchScope.Body -> R.string.book_search_hybrid
                else -> R.string.book_search_keyword
            }
            assertEquals(expected, bookSearchStatusLabel(true, scope))
            assertEquals(R.string.book_search_keyword, bookSearchStatusLabel(false, scope))
        }
    }

    @Test fun staleTranscriptHitsAndNonSeekableOutputsCannotChangePlayback() {
        val chapter = BookAudioChapter(0, 0, 0, 90_000, title = "A")
        val playback = BookPlaybackState(
            book = BookSummary("audio", "Book", null, libraryId = "books", hasEbook = false, hasAudiobook = true),
            chapters = listOf(chapter, chapter.copy(index = 1, hidden = true)),
        )
        val hit = BookTranscriptHit(0, 5.25, "River")
        assertTrue(playback.canSeekToTranscript("audio", hit))
        assertFalse(playback.canSeekToTranscript("other", hit))
        assertFalse(playback.canSeekToTranscript("audio", hit.copy(chapter = 1)))
        assertFalse(playback.copy(casting = true, canSeek = false).canSeekToTranscript("audio", hit))
        assertFalse(playback.copy(loading = true).canSeekToTranscript("audio", hit))
    }

    @Test fun editingAndFailedRetriesClearTranscriptResultsAndDeniedAccessStopsSearch() = runBlocking {
        val search = BookTranscriptSearch(owner, "book")
        search.open()
        assertFalse(search.canSubmit)
        search.edit(" bridge ")
        search.submit()
        assertFalse(search.canSubmit)
        search.load { term ->
            assertEquals("bridge", term)
            BookSearchResult(listOf(BookTranscriptHit(1, 8.25, "Crossing")), semanticAvailable = true)
        }
        assertTrue(search.result!!.semanticAvailable)
        search.edit("river")
        assertNull(search.result)
        search.submit()
        search.load { throw IOException("offline") }
        assertEquals(R.string.books_search_failed, search.error)
        assertTrue(search.canSubmit)
        search.submit()
        search.load { BookSearchResult(emptyList(), semanticAvailable = false) }
        assertFalse(search.result!!.semanticAvailable)
        assertNull(search.error)
        search.submit()
        assertNull(search.result)
        search.load { throw HttpException(Response.error<Unit>(403, "{}".toResponseBody())) }
        search.edit("another")
        assertEquals(R.string.books_read_denied, search.error)
        assertFalse(search.canSubmit)
        search.submit()
        search.load { error("A denied search must stay disabled") }
        assertEquals(R.string.books_read_denied, search.error)
    }
}
