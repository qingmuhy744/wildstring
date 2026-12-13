package com.wildstring.app

import android.text.style.ClickableSpan
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.buildPodcastArticleText
import com.wildstring.app.ui.podcastSections
import org.junit.Assert.*
import org.junit.Test

class PodcastArticleTest {
    @Test fun formattedArticleKeepsParagraphsAndTimestampLinksSeekPrecisely() {
        var position = -1L
        val article = buildPodcastArticleText("<p>本期介绍</p><p><b>主要话题</b></p><p>[01:03:36] 再次创业</p>", 7200_000) { position = it }
        assertTrue(article.toString().contains("本期介绍\n"))
        val span = article.getSpans(0, article.length, ClickableSpan::class.java).single()
        assertEquals("01:03:36", article.subSequence(article.getSpanStart(span), article.getSpanEnd(span)).toString())
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            span.onClick(TextView(InstrumentationRegistry.getInstrumentation().targetContext))
        }
        assertEquals(3816_000L, position)
    }

    @Test fun timestampsInsideReferenceLinksDoNotHijackTheirDestinations() {
        val article = buildPodcastArticleText("<p><a href='https://example.com/article'>[47:19] 延伸阅读</a></p><a href='https://example.com/chapter'>03:52</a>", 7200_000) {}
        val labels = article.getSpans(0, article.length, ClickableSpan::class.java).map { article.subSequence(article.getSpanStart(it), article.getSpanEnd(it)).toString() }
        assertEquals(listOf("[47:19] 延伸阅读", "03:52"), labels)
        assertEquals(listOf(232_000L), article.podcastSections().map { it.positionMs })
    }

    @Test fun chapterRangesStopAtTheNextTimestampOrParagraph() {
        val article = buildPodcastArticleText("序言\n00:00 开场 01:02 访谈\n后记\n1:02:03 结尾", 7200_000) {}
        val sections = article.podcastSections()
        assertEquals(listOf(0L, 62_000L, 3723_000L), sections.map { it.positionMs })
        assertEquals(listOf("00:00 开场", "01:02 访谈", "1:02:03 结尾"),
            sections.map { article.subSequence(it.start, it.end).toString().trim() })
        assertTrue(buildPodcastArticleText("文章 00:60 02:00", 120_000) {}.podcastSections().isEmpty())
        assertTrue(buildPodcastArticleText("00:00 节目简介", 120_000, null).podcastSections().isEmpty())
    }

    @Test fun unsafeLinksAndScriptsAreNotInteractive() {
        val article = buildPodcastArticleText("<script>alert('hidden')</script><a href='javascript:alert(1)'>unsafe</a><a href='https://example.com'>source</a>", 0, null)
        assertFalse(article.toString().contains("hidden"))
        val links = article.getSpans(0, article.length, ClickableSpan::class.java)
        assertEquals(1, links.size)
        assertEquals("source", article.subSequence(article.getSpanStart(links[0]), article.getSpanEnd(links[0])).toString())
    }
}
