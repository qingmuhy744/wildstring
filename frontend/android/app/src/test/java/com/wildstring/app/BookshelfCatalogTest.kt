package com.wildstring.app

import com.wildstring.app.data.BookAudioManifest
import com.wildstring.app.data.BookTitleEntry
import com.wildstring.app.data.BrowseGroup
import com.wildstring.app.data.BrowseIndex
import com.wildstring.app.data.ShelfGridEntry
import com.wildstring.app.data.audioSections
import com.wildstring.app.data.filterAudioChapters
import com.wildstring.app.data.nextAudioChapter
import com.wildstring.app.data.audioTimeRemaining
import com.wildstring.app.data.BookManifest
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.cacheRows
import com.wildstring.app.data.cachedManifest
import com.wildstring.app.data.LibraryRole
import com.wildstring.app.data.ebookContents
import com.wildstring.app.data.ebookPickerTypes
import com.wildstring.app.data.ebookUploadMimeType
import com.wildstring.app.data.networkGson
import com.wildstring.app.data.titleOrder
import com.wildstring.app.ui.ShelfFilters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BookshelfCatalogTest {
    private val gson = networkGson()

    @Test fun exactTagSkipsHiddenTitlesWithoutShiftingTheServerJumpOrReorderingVolumes() {
        val filters = ShelfFilters(series = "山间", tag = "旅途", byTitle = true)
        assertEquals(mapOf("series_name" to "山间"), filters.titleQuery(""))
        val index = BrowseIndex("books", 3, listOf(BrowseGroup("A", 0, 1), BrowseGroup("S", 1, 2)))
        val positions = listOf("hidden", "vol-two", "vol-one").mapIndexed { i, id ->
            i to BookTitleEntry(id, null, "山间")
        }.toMap()
        val first = BookSummary("vol-one", "四季", null, libraryId = "home", hasEbook = true, hasAudiobook = false,
            seriesName = "山间", seriesIndex = 1.0)
        val second = first.copy(id = "vol-two", title = "山海", seriesIndex = 2.0)
        val order = index.titleOrder(positions, listOf(first, second))
        assertEquals(0, order.groups.first().count)
        assertNull(order.groups.first().offset)
        assertEquals(1, order.groups.last().offset)
        assertEquals(0, order.positionAt(1))
        assertEquals(listOf(second, first).map(ShelfGridEntry::Book), order.entries)
    }

    @Test fun kindleFilesUseTheirOwnUploadMimeAndSharedChapterAnchors() {
        for ((format, mime) in mapOf("mobi" to "application/x-mobipocket-ebook", "azw3" to "application/vnd.amazon.ebook")) {
            assertTrue(mime in ebookPickerTypes)
            assertEquals(mime, ebookUploadMimeType("书名.${format.uppercase()}"))
            val book = gson.fromJson("""{"id":"b","title":"Story","has_ebook":true,
                "ebook_summary":{"format":"$format","chapter_count":1,"total_chars":50}}""", BookSummary::class.java)
            assertEquals(format, book.ebookSummary?.format)
            val manifest = gson.fromJson("""{"format":"$format","sha256":"b","chapters":[
                {"spine_index":0,"title":"Part I","is_group":true,"target_spine_index":1},
                {"spine_index":1,"title":"Chapter 1","block_count":1}]}""", BookManifest::class.java)
            assertEquals(1, manifest.chapters.first().contentsTarget)
            assertEquals(listOf(1), manifest.readingOrder())
        }
        assertThrows(IllegalArgumentException::class.java) { ebookUploadMimeType("book.azw3.bin") }
    }

    @Test fun booksReturnIndependentRoleAndWithdrawalPermission() {
        val book = gson.fromJson("""{"id":"b","title":"Story","library_id":"family","role":"viewer","can_withdraw":true}""", BookSummary::class.java)
        assertEquals(LibraryRole.Viewer, book.role)
        assertEquals(true, book.canWithdraw)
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

    @Test fun groupsShareOneTargetAndTrailingHeadingsNeverDelayCompletion() {
        val manifest = gson.fromJson(
            """{"sha256":"original","content_revision":"r2","last_readable_spine_index":4,"chapters":[
                {"spine_index":0,"title":"前置段","level":0,"block_count":1},
                {"spine_index":1,"title":"第一季","level":1,"is_group":true,"target_spine_index":3},
                {"spine_index":2,"title":"第一卷","level":2,"is_group":true,"target_spine_index":3},
                {"spine_index":3,"title":"第一章","level":3,"is_group":false,"target_spine_index":null},
                {"spine_index":4,"title":"第二卷","level":2,"block_count":2},
                {"spine_index":5,"title":"第三季","level":1,"is_group":false},
                {"spine_index":6,"title":"第三卷","level":2,"is_group":false}
            ]}""".trimIndent(),
            BookManifest::class.java,
        )
        assertEquals((0..6).toList(), manifest.chapters.map { it.index })
        val contents = manifest.chapters.ebookContents()
        assertEquals((1..6).toList(), contents.map { it.index })
        assertEquals(listOf(3, 3, 3, 4, 5, 6), contents.map { it.contentsTarget })
        assertEquals(listOf(0, 3, 4), manifest.readingOrder())
        assertEquals(4, manifest.completionSpine)
        assertEquals("original:r2", manifest.cacheKey)
        assertEquals(manifest, manifest.cacheRows("owner", "book", gson).cachedManifest(gson))
        val older = manifest.copy(lastReadableSpineIndex = null)
        assertEquals(older, older.cacheRows("owner", "book", gson).cachedManifest(gson))
    }

    @Test fun legacyContentsPreserveOriginalSpinesAndUntitledSegments() {
        val manifest = gson.fromJson(
            """{"sha256":"original","chapters":[
                {"spine_index":0,"title":"Cover","level":0,"block_count":1,"char_count":0},
                {"spine_index":1,"title":"Part 1","level":1},
                {"spine_index":2,"title":"Continuation","level":0},
                {"spine_index":3,"title":"Empty","level":0,"block_count":0},
                {"spine_index":4,"title":"Segment 5","level":0}
            ]}""".trimIndent(),
            BookManifest::class.java,
        )
        assertEquals(listOf(1), manifest.chapters.ebookContents().map { it.contentsTarget })
        assertEquals(listOf(0, 2, 3, 4), manifest.chapters.filter { it.level == 0 }.ebookContents().map { it.index })
        assertEquals(listOf(0, 1, 2, 4), manifest.readingOrder())
        assertEquals(4, manifest.completionSpine)
        assertEquals("original", manifest.cacheKey)
        val legacy = manifest.cacheRows("owner", "book", gson).cachedManifest(gson)
        assertEquals(manifest.chapters.map { it.title }, legacy.chapters.map { it.title })
        assertEquals(4, legacy.completionSpine)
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
        assertEquals(7000L, chapters.audioTimeRemaining(-1).at(0))
        val remaining = chapters.audioTimeRemaining(0)
        assertEquals(6000L, remaining.at(1000))
        assertEquals(3000L, remaining.at(10000))
        assertEquals(3750L, chapters.audioTimeRemaining(1).at(250))
        assertEquals(0L, chapters.audioTimeRemaining(2).at(4000))
    }
}
