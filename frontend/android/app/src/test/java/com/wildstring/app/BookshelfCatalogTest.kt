package com.wildstring.app

import com.wildstring.app.data.BookAudioManifest
import com.wildstring.app.data.audioSections
import com.wildstring.app.data.filterAudioChapters
import com.wildstring.app.data.nextAudioChapter
import com.wildstring.app.data.remainingAudioMs
import com.wildstring.app.data.BookManifest
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.canManageBooks
import com.wildstring.app.data.ebookContents
import com.wildstring.app.data.networkGson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookshelfCatalogTest {
    private val gson = networkGson()

    @Test fun onlyLibraryManagersCanManageBooks() {
        assertEquals(listOf(true, true, false, false, false),
            listOf("owner", "librarian", "editor", "listener", null).map(::canManageBooks))
    }

    @Test fun catalogReadsCreditsAndSeriesFromServerAndOldCache() {
        val common = """"id":"book","title":"Story","library_id":"library","has_ebook":true,"authors":["Author"]"""
        val old = gson.fromJson("{$common}", BookSummary::class.java)
        assertNull(old.narrators)
        assertNull(old.ebookSummary)
        val updated = gson.fromJson(
            """{$common,"narrators":["Narrator"],"series_name":"Story","series_index":2,"ebook_summary":{"format":"txt","chapter_count":3,"total_chars":500}}""",
            BookSummary::class.java,
        )
        assertEquals(listOf("Author"), updated.authors)
        assertEquals(listOf("Narrator"), updated.narrators)
        assertEquals("Story", updated.seriesName)
        assertEquals(2.0, updated.seriesIndex!!, 0.0)
        assertEquals(3, updated.ebookSummary?.chapterCount)
    }

    @Test fun contentsPreservesRealSpineIndicesAndFallsBackForUntitledBooks() {
        val manifest = gson.fromJson(
            """{"sha256":"original","content_revision":"r2","chapters":[
                {"spine_index":0,"title":"Segment 1","level":0},
                {"spine_index":1,"title":"Part 1","level":1},
                {"spine_index":2,"title":"Volume 1","level":2},
                {"spine_index":3,"title":"Chapter 1","level":3},
                {"spine_index":4,"title":"Segment 5","level":0}
            ]}""".trimIndent(),
            BookManifest::class.java,
        )
        assertEquals(listOf(1, 2, 3), manifest.chapters.ebookContents().map { it.index })
        assertEquals(listOf(0, 4), manifest.chapters.filter { it.level == 0 }.ebookContents().map { it.index })
        assertEquals("original:r2", manifest.cacheKey)
    }

    @Test fun audioGroupsAndSearchKeepOriginalChapterIndices() {
        val manifest = gson.fromJson(
            """{"chapters":[
                {"chapter_index":0,"title":"Opening","start_file_ms":0,"end_file_ms":4000},
                {"chapter_index":1,"title":"Trailer","section_title":"Season 1","hidden":true,"start_file_ms":4000,"end_file_ms":5000},
                {"chapter_index":2,"title":"Return","section_title":"Season 1","start_file_ms":5000,"end_file_ms":8000},
                {"chapter_index":3,"title":"Credits","hidden":true,"start_file_ms":8000,"end_file_ms":9000}
            ]}""".trimIndent(),
            BookAudioManifest::class.java,
        )
        val chapters = manifest.chapters
        assertNull(chapters[0].sectionTitle)
        assertEquals(false, chapters[0].hidden)
        assertEquals(listOf(null, "Season 1"), chapters.audioSections())
        assertEquals(listOf(0, 2), chapters.filterAudioChapters("", null, false).map { it.index })
        assertEquals(listOf(0, 3), chapters.filterAudioChapters("", "", true).map { it.index })
        assertEquals(listOf(1), chapters.filterAudioChapters(" trailer ", "Season 1", true).map { it.index })
        assertEquals(2, chapters.nextAudioChapter(0)?.index)
        assertNull(chapters.nextAudioChapter(2))
        assertEquals(7000L, chapters.remainingAudioMs(-1, 0))
        assertEquals(6000L, chapters.remainingAudioMs(0, 1000))
        assertEquals(3750L, chapters.remainingAudioMs(1, 250))
        assertEquals(0L, chapters.remainingAudioMs(2, 4000))
    }
}
