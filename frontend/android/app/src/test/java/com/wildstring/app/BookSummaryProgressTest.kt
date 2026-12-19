package com.wildstring.app

import com.wildstring.app.data.BookAudioSummary
import com.wildstring.app.data.BookCheckpoint
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.SavedBookProgress
import com.wildstring.app.data.withSavedProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class BookSummaryProgressTest {
    @Test fun savedCheckpointsSelectTheLatestUnfinishedCarrier() {
        val book = BookSummary("book", "Book", null, libraryId = "library", hasEbook = true,
            hasAudiobook = true, audiobookSummary = BookAudioSummary(20_000, 2, null))
        val read = SavedBookProgress(null, book.id, "reading",
            BookCheckpoint(spine = 3, chapterTitle = "Opening", overallRatio = .25, updatedAt = 1.0))
        val listen = SavedBookProgress(null, book.id, "listening",
            BookCheckpoint(chapter = 1, bookPosition = 10_000, updatedAt = 2.0))
        val resumed = book.withSavedProgress(read, null).withSavedProgress(listen, "Second chapter")
        assertEquals("listening", resumed.resumeKind)
        assertEquals(3, resumed.readingProgress?.spineIndex)
        assertEquals("Second chapter", resumed.listeningProgress?.chapterTitle)
        assertEquals(.5, resumed.listeningProgress!!.overallRatio, 0.0)
        val completed = resumed.withSavedProgress(listen.copy(checkpoint = listen.checkpoint.copy(completed = true)), null)
        assertEquals("reading", completed.resumeKind)
        assertEquals("in_progress", completed.progressStatus)
    }
}
