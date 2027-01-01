package com.wildstring.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.wildstring.app.data.*
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class BookshelfTitleIndexTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun switchSortDragPastPageOneAndReadKindleBooks() {
        val titles = List(29) { "岸边来信 ${it + 1}" } + List(40) { "冬日渡口 ${it + 1}" } +
            List(34) { "海岸手记 ${it + 1}" } + listOf(
                "《山间来信》", "山林笔记", "山南小镇", "山水之间",
                "深夜渡船", "石桥往事", "时间的河流", "树木的一生", "水边人家", "四季花园", "松林小路", "岁月如歌",
            ) + List(9) { "晚风集 ${it + 1}" } + "123 号信箱"
        val books = titles.mapIndexed { i, title ->
            BookSummary(
                "b$i", title, null, listOf(listOf("江月", "白榆", "林川", "陆屿")[i % 4]), "fiction",
                hasEbook = true, hasAudiobook = false, progressStatus = "unread",
                ebookSummary = BookEbookSummary(if (i % 2 == 0) "azw3" else "mobi", 1, 56),
            )
        }
        val starts = mapOf("A" to 0, "D" to 29, "H" to 69, "S" to 103, "W" to 115, "#" to books.lastIndex)
        val index = BrowseIndex("books", books.size, (('A'..'Z').map { it.toString() } + "#").map { key ->
            val offset = starts[key]
            val count = offset?.let { start -> (starts.values.firstOrNull { it > start } ?: books.size) - start }
            BrowseGroup(key, offset, count ?: 0)
        })
        val requests = CopyOnWriteArrayList<HttpUrl>()
        val line = "傍晚的风从山口吹来，带着一点松木的清香。"
        AlbumFixture().use { fixture ->
            fixture.handler = { request ->
                val url = checkNotNull(request.requestUrl)
                val path = url.encodedPath
                when {
                    path.endsWith("/book-libraries") -> fixture.json(BookItems(listOf(
                        BookLibrary("fiction", "文集", role = LibraryRole.Contributor, displayed = true),
                    )))
                    path.endsWith("/sharing") -> fixture.json(Sharing(listOf(
                        SharingSpace("book", "fiction", "文集", LibraryRole.Contributor, true, false, "copy"),
                    )))
                    path.endsWith("/books/index") -> {
                        requests += url
                        fixture.json(index)
                    }
                    path.endsWith("/books") -> {
                        val sorted = url.queryParameter("sort") == "title"
                        if (sorted) requests += url
                        val offset = url.queryParameter("offset")!!.toInt()
                        val limit = url.queryParameter("limit")!!.toInt()
                        val items = (if (sorted) books else books.asReversed()).drop(offset).take(limit)
                        val page = if (url.queryParameter("group_by_series") == "true")
                            items.map { mapOf("entry_kind" to "book", "book" to it) } else items
                        fixture.json(mapOf("items" to page, "total" to books.size, "has_more" to (offset + limit < books.size)))
                    }
                    path.endsWith("/ebook/manifest") -> fixture.json(BookManifest(listOf(BookChapter(0, "山中一日")), "shelf"))
                    path.endsWith("/ebook/chapters/0") -> fixture.json(BookChapterContent(
                        "山中一日",
                        listOf(BookBlock(0, "p", line, imageKey = null)),
                    ))
                    path.endsWith("/reading-progress") -> fixture.json(mapOf("version" to 0))
                    path.endsWith("/chapter-progress") -> fixture.json(BookChapterHistory(emptyMap(), emptyMap(), emptySet()))
                    path.startsWith("/api/v1/books/b") -> books.firstOrNull { path.endsWith("/${it.id}") }?.let(fixture::json)
                    else -> null
                }
            }
            val vm = fixture.open(compose)
            try {
                compose.onNodeWithTag("nav-books").performClick()
                val lastCard = compose.onNodeWithTag("book-card-b${books.lastIndex}")
                compose.waitUntil(15_000) { lastCard.isDisplayed() }
                compose.onNodeWithTag("alphabet-rail").assertDoesNotExist()
                val phone = compose.onNodeWithTag("books-open-filters").isDisplayed()
                fun choose(tag: String, label: Int) {
                    compose.onNodeWithTag(tag).performScrollTo().performClick()
                    compose.onNode(hasText(uiString(label)) and hasAnyAncestor(isPopup())).performClick()
                }
                if (phone) compose.onNodeWithTag("books-open-filters").performClick()
                choose("books-format-filter", R.string.books_ebook)
                choose("books-sort", R.string.books_sort_title)
                if (phone) compose.onNodeWithTag("books-apply-filters").performClick()
                val rail = compose.onNodeWithTag("books-title-rail")
                compose.waitUntil(10_000) { rail.isDisplayed() && compose.onNodeWithTag("book-card-b0").isDisplayed() }
                rail.assertWidthIsAtLeast(48.dp)
                // Geometry assertion: on phone, the title rail must clear the bottom navigation dock.
                if (phone) {
                    val navBounds = compose.onNodeWithTag("nav-books").getBoundsInRoot()
                    assertTrue(
                        "Title rail ${rail.getBoundsInRoot()} overlaps bottom nav $navBounds",
                        rail.getBoundsInRoot().bottom <= navBounds.top,
                    )
                }
                compose.onNodeWithTag("alphabet-B").assertIsNotEnabled()
                compose.onNodeWithTag("alphabet-#").assertIsEnabled()
                rail.performTouchInput {
                    swipe(Offset(centerX, height * .1f), Offset(centerX, height * 18.5f / 27), durationMillis = 450)
                }
                val target = compose.onNodeWithTag("book-card-b103")
                compose.waitUntil(10_000) { target.isDisplayed() }
                assertTrue(requests.any { it.queryParameter("offset") == "103" })
                assertTrue(requests.any { it.encodedPath.endsWith("/books/index") })
                for (url in requests) {
                    assertEquals("ebook", url.queryParameter("format"))
                    assertEquals("true", url.queryParameter("group_by_series"))
                }
                val edge = rail.getBoundsInRoot().left
                assertTrue(compose.onNodeWithTag("books-grid").getBoundsInRoot().right <= edge)
                auditShot("shelf", settle = true)
                for ((id, format) in listOf(103 to "MOBI", books.lastIndex to "AZW3")) {
                    if (id == books.lastIndex) {
                        compose.onNodeWithTag("alphabet-#").performClick()
                        compose.waitUntil(10_000) { lastCard.isDisplayed() }
                        assertTrue(requests.any { it.queryParameter("offset") == books.lastIndex.toString() })
                    }
                    compose.onNodeWithTag("book-card-b$id").performClick()
                    compose.onNodeWithTag("book-progress-actions").performClick()
                    compose.onNodeWithText(uiString(R.string.books_info)).performClick()
                    compose.onNodeWithText(format, substring = true).assertIsDisplayed()
                    compose.onNodeWithText(uiString(R.string.books_close)).performClick()
                    compose.onNodeWithText(uiString(R.string.books_read)).performClick()
                    compose.waitUntil(10_000) { compose.onNodeWithText(line).isDisplayed() }
                    compose.onNodeWithTag("book-reader-stage").assertIsDisplayed()
                    androidx.test.espresso.Espresso.pressBack()
                    compose.waitUntil(10_000) { compose.onNodeWithTag("book-progress-actions").isDisplayed() }
                    androidx.test.espresso.Espresso.pressBack()
                    compose.waitUntil(10_000) { rail.isDisplayed() }
                }
                if (phone) compose.onNodeWithTag("books-open-filters").performClick()
                choose("books-sort", R.string.books_sort_default)
                if (phone) compose.onNodeWithTag("books-apply-filters").performClick()
                rail.assertDoesNotExist()
                lastCard.assertIsDisplayed()
            } finally {
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }
}
