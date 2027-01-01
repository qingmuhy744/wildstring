package com.wildstring.app

import com.wildstring.app.data.resolveExternalEbookName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalEbookImportTest {
    @Test
    fun resolvesSupportedExtensionsEvenWithOctetStreamMime() {
        assertEquals("book.epub" to "EPUB", resolveExternalEbookName("book.epub", null, "application/octet-stream"))
        assertEquals("三体.mobi" to "MOBI", resolveExternalEbookName("三体.mobi", null, "application/octet-stream"))
        assertEquals("dune.AZW3" to "AZW3", resolveExternalEbookName(null, "dune.AZW3", "application/octet-stream"))
        assertEquals("notes.txt" to "TXT", resolveExternalEbookName("notes.txt", null, "text/plain"))
        assertEquals("paper.pdf" to "PDF", resolveExternalEbookName("paper.pdf", null, "application/pdf"))
    }

    @Test
    fun fallsBackToExactMimeWhenExtensionIsMissing() {
        assertEquals("shared_book.epub" to "EPUB", resolveExternalEbookName("shared_book", null, "application/epub+zip"))
        assertEquals("import.azw3" to "AZW3", resolveExternalEbookName(null, null, "application/vnd.amazon.ebook"))
        assertEquals("import.mobi" to "MOBI", resolveExternalEbookName("", "", "application/x-mobipocket-ebook"))
    }

    @Test
    fun rejectsUnsupportedExtensionsAndUnknownOctetStream() {
        assertNull(resolveExternalEbookName("archive.zip", null, "application/octet-stream"))
        assertNull(resolveExternalEbookName("song.mp3", null, "audio/mpeg"))
        assertNull(resolveExternalEbookName("opaque", null, "application/octet-stream"))
        assertNull(resolveExternalEbookName("song.mp3", null, "application/epub+zip"))
        assertNull(resolveExternalEbookName(null, null, null))
    }
}
