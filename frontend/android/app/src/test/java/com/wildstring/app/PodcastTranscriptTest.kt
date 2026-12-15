package com.wildstring.app

import com.wildstring.app.data.TranscriptSegment
import com.wildstring.app.data.TranscriptTooLarge
import com.wildstring.app.data.readPodcastTranscript
import org.junit.Assert.*
import org.junit.Test

class PodcastTranscriptTest {
    private val segment = """{"id":"1","start":0.125,"end":4.5,"speaker":"S01","text":" 早上好。 "}"""

    @Test fun mossSecondsAreSortedWithoutDroppingOverlappingSpeakers() {
        val rows = readPodcastTranscript("""[{"start":2,"end":5,"speaker":"嘉宾","text":"好！"},$segment]""".byteInputStream())
        assertEquals(listOf(TranscriptSegment(125, 4500, "S01", "早上好。"), TranscriptSegment(2000, 5000, "嘉宾", "好！")), rows)
    }

    @Test fun invalidFilesAndInvalidRowsCannotReplacePartOfATranscript() {
        for (json in listOf("[]", "{}", "[$segment] extra", "[$segment,{}]", "[$segment,]", "[null]",
            "[$segment]".replace("0.125", "-1"), "[$segment]".replace("4.5", "0.125"),
            "[$segment]".replace("4.5", "1e400"), "[$segment]".replace("0.125", "\"0\""),
            "[$segment]".replace("早上好。", ""), "[$segment]".replace("\"S01\"", "null"))) {
            assertTrue(json, runCatching { readPodcastTranscript(json.byteInputStream()) }.isFailure)
        }
    }

    @Test fun fiveMebibyteLimitCountsBytesEvenWithoutFileMetadata() {
        val input = "[$segment]".toByteArray().copyOf(5 * 1024 * 1024)
        input.fill(32, "[$segment]".toByteArray().size)
        assertEquals(1, readPodcastTranscript(input.inputStream()).size)
        assertThrows(TranscriptTooLarge::class.java) { readPodcastTranscript((input + 32.toByte()).inputStream()) }
    }
}
