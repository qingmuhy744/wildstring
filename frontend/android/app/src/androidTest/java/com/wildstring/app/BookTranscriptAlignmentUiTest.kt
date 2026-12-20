package com.wildstring.app

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wildstring.app.data.BookBlock
import com.wildstring.app.data.TranscriptParagraphAnchor
import com.wildstring.app.ui.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BookTranscriptAlignmentUiTest {
    @get:Rule val compose = createComposeRule()

    private fun saveScreenshot(tag: String, fileName: String) {
        compose.waitForIdle()
        val image = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val run = InstrumentationRegistry.getInstrumentation()
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: run.targetContext.getExternalFilesDir(null)!!
        output.mkdirs()
        File(output, fileName).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun originalTextFollowHighlightsActiveBlockSeeksOnlyMatchedAndSpansChapters() {
        val blocks = listOf(
            BookBlock(0, "p", "第一章 七星鲁王宫", imageKey = null),
            BookBlock(1, "p", "夜色渐深众人围坐在破庙的篝火旁边低声商议明天的行程安排。", imageKey = null),
            BookBlock(2, "p", "（本段为删节内容，没有对应音频时间戳，不应伪造跳转。）", imageKey = null),
            BookBlock(3, "p", "吴邪翻开爷爷留下的战国帛书仔细辨认上面模糊不清的古老篆文。", imageKey = null),
        )
        val anchors = listOf(
            TranscriptParagraphAnchor(blockIndex = 1, segmentIndex = 0, startMs = 12_000L, endMs = 20_000L),
            TranscriptParagraphAnchor(blockIndex = 3, segmentIndex = 1, startMs = 20_000L, endMs = 29_000L),
        )
        val sought = mutableListOf<Long>()
        val nextSpines = mutableListOf<Int>()

        compose.setContent {
            Row(Modifier.testTag("book-original-preview").width(840.dp).background(Color(0xFF181614))) {
                listOf(true, false).forEach { dark ->
                    val scheme = if (dark) classicDarkColors else classicLightColors
                    CompositionLocalProvider(LocalDarkAppearance provides dark) {
                        MaterialTheme(colorScheme = scheme) {
                            Surface(color = scheme.surface, modifier = Modifier.weight(1f).height(460.dp)) {
                                Column {
                                    Text(
                                        if (dark) "Dark" else "Light",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                    OriginalTextFollowView(
                                        blocks = blocks,
                                        anchors = anchors,
                                        positionMs = { 15_000L },
                                        onSeek = { if (dark) sought += it },
                                        spanRange = listOf(0, 2),
                                        currentSpine = 0,
                                        onNextSpine = { if (dark) nextSpines += it },
                                        modifier = Modifier.weight(1f).fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        val list = compose.onAllNodesWithTag("book-original-blocks")[0]
        list.performScrollToNode(hasTestTag("book-original-block-1"))
        compose.onAllNodesWithTag("book-original-block-1")[0].assertIsSelected().performClick()
        list.performScrollToNode(hasTestTag("book-original-block-3"))
        compose.onAllNodesWithTag("book-original-block-3")[0].assertIsNotSelected().performClick()
        list.performScrollToNode(hasTestTag("book-original-block-2"))
        compose.onAllNodesWithTag("book-original-block-2")[0].assertHasNoClickAction()
        compose.onAllNodesWithTag("book-original-span")[0].assertIsDisplayed()
        compose.onAllNodesWithTag("book-original-next-chapter")[0].performClick()
        assertEquals(listOf(12_000L, 20_000L), sought)
        assertEquals(listOf(1), nextSpines)
        saveScreenshot("book-original-preview", "book-original-follow.png")
    }

    @Test fun transcriptReviewDraftBodyRendersDiffsAndTimestamps() {
        val draft = JsonObject().apply {
            addProperty("kind", "book_transcript_review")
            add("payload", JsonObject().apply {
                addProperty("reference_book_id", "ref-tomb-txt")
                add("patches", JsonArray().apply {
                    add(JsonObject().apply { addProperty("index", 1); addProperty("text", "吴邪翻开爷爷留下的战国帛书。") })
                    add(JsonObject().apply { addProperty("index", 2); addProperty("text", "第一章 七星鲁王宫") })
                })
            })
            add("before", JsonObject().apply {
                addProperty("book_title", "盗墓笔记1七星鲁王宫")
                addProperty("chapter_title", "七星鲁王宫01")
                addProperty("reference_book_title", "盗墓笔记")
                add("patches", JsonArray().apply {
                    add(JsonObject().apply { addProperty("start", 4.0); addProperty("end", 9.0); addProperty("speaker", "演播"); addProperty("text", "无邪翻开爷爷留下的战国帛书。") })
                    add(JsonObject().apply { addProperty("start", 9.0); addProperty("end", 13.0); addProperty("speaker", "演播"); addProperty("text", "第一章 七星鲁王公") })
                })
            })
        }
        compose.setContent {
            Row(Modifier.testTag("book-draft-preview").width(840.dp).background(Color(0xFF181614))) {
                listOf(true, false).forEach { dark ->
                    val scheme = if (dark) classicDarkColors else classicLightColors
                    CompositionLocalProvider(LocalDarkAppearance provides dark) {
                        MaterialTheme(colorScheme = scheme) {
                            Surface(color = scheme.surface, modifier = Modifier.weight(1f)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(if (dark) "Dark" else "Light", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                                    TranscriptReviewDraftBody(draft)
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.onAllNodesWithText("无邪翻开爷爷留下的战国帛书。")[0].assertIsDisplayed()
        compose.onAllNodesWithText("吴邪翻开爷爷留下的战国帛书。")[0].assertIsDisplayed()
        compose.onAllNodesWithText("第一章 七星鲁王公")[0].assertIsDisplayed()
        compose.onAllNodesWithText("第一章 七星鲁王宫")[0].assertIsDisplayed()
        compose.onAllNodesWithText("0:04 – 0:09")[0].assertIsDisplayed()
        compose.onAllNodesWithText("0:09 – 0:13")[0].assertIsDisplayed()
        saveScreenshot("book-draft-preview", "book-transcript-draft.png")
    }
}
