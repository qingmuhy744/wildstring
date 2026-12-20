package com.wildstring.app

import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.em
import com.wildstring.app.data.BookBlock
import com.wildstring.app.data.BookManifest
import com.wildstring.app.ui.ReadingQuestion
import com.wildstring.app.data.BookRun
import com.wildstring.app.ui.BookSelection
import com.wildstring.app.ui.PagePiece
import com.wildstring.app.ui.ReaderTypography
import com.wildstring.app.ui.bookSelection
import com.wildstring.app.ui.markBookPositions
import com.wildstring.app.ui.readerText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookReaderTextTest {
    private val block = BookBlock(4, "p", "河灯📚河灯", imageKey = null)

    @Test fun onlyTheFirstLineOfAnOrdinaryParagraphIsIndented() {
        val type = ReaderTypography()
        assertEquals(2.em, type.style(block).textIndent?.firstLine)
        assertEquals(TextIndent.None, type.style(block, offset = 1).textIndent)
        assertEquals(TextIndent.None, type.style(block.copy(text = "　　河灯")).textIndent)
        for (tag in listOf("h2", "blockquote", "li")) {
            assertEquals(TextIndent.None, type.style(block.copy(tag = tag)).textIndent)
        }
    }

    @Test fun repeatedTextAndEmojiKeepThePreciseOriginalCodePointRange() {
        fun text(piece: PagePiece) = buildAnnotatedString {
            append(piece.block.text)
            markBookPositions(piece)
        }
        val first = text(PagePiece(block, 10))
        val second = text(PagePiece(block.copy(index = 5), 0))
        val repeated = first.subSequence(4, 6)
        assertEquals(BookSelection(4, 13, 4, 15, "河灯"), bookSelection(listOf(repeated)))
        assertEquals(BookSelection(4, 13, 5, 3, "河灯\n河灯📚"), bookSelection(listOf(repeated, second.subSequence(0, 4))))
        val selection = checkNotNull(bookSelection(listOf(repeated, second.subSequence(0, 4))))
        val question = ReadingQuestion("book", BookManifest(emptyList(), "sha", "rev"), 2, 4, 8, selection)
        val scope = question.payload(false, false)
        val quote = ReadingQuestion("book", question.edition, 2, 4, 8, selection.copy(text = "你说，"))
        assertEquals("", quote.name)
        val person = ReadingQuestion("book", question.edition, 2, 4, 8, selection.copy(text = "林川"))
        assertEquals("", person.payload(false, false).get("subject").asString)
        assertEquals("林川", person.payload(false, true).get("subject").asString)
        assertEquals(5, scope.getAsJsonObject("end").get("block_index").asInt)
        assertEquals(3, scope.getAsJsonObject("end").get("char_offset").asInt)
        assertEquals(false, question.allows(2, 4, 7))
        assertEquals(false, question.allows(1, 9, 9))
        assertNull(bookSelection(emptyList()))
    }

    @Test fun inlineStyleIsClippedAcrossAPageBreakAfterAnEmoji() {
        val runs = listOf(BookRun("河灯"), BookRun("📚河", bold = true), BookRun("灯"))
        val continuation = block.copy(text = "河灯", runs = runs).readerText(startUtf = 4)
        val bold = continuation.spanStyles.single()
        assertEquals(FontWeight.Bold, bold.item.fontWeight)
        assertEquals(0, bold.start)
        assertEquals(1, bold.end)
    }

    @Test fun customFontAppliesOnlyWhenLoadedAndFallsBackCleanly() {
        val custom = FontFamily.Monospace
        val selected = ReaderTypography(serif = true, fontId = "font-123")
        assertEquals(custom, selected.style(block, customFont = custom).fontFamily)
        assertEquals(FontFamily.Serif, selected.style(block, customFont = null).fontFamily)
        val builtIn = ReaderTypography(serif = false, fontId = null)
        assertEquals(FontFamily.SansSerif, builtIn.style(block, customFont = custom).fontFamily)
    }
}
