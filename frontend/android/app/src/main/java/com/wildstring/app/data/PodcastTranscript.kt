package com.wildstring.app.data

import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToLong
import okio.buffer
import okio.source

internal data class TranscriptSegment(val startMs: Long, val endMs: Long, val speaker: String, val text: String)
internal data class LocalTranscript(val owner: String, val episodeId: String, val segments: List<TranscriptSegment>)
internal class TranscriptTooLarge : IOException()

/** Read MOSS segments.json locally. Keep overlapping speakers and ignore export-only metadata. */
internal fun readPodcastTranscript(input: InputStream): List<TranscriptSegment> = input.source().buffer().use { source ->
    if (source.request(5L * 1024 * 1024 + 1)) throw TranscriptTooLarge()
    val reader = JsonReader(source.inputStream().reader()).apply { strictness = Strictness.STRICT }
    require(reader.peek() == JsonToken.BEGIN_ARRAY)
    reader.beginArray()
    val segments = mutableListOf<TranscriptSegment>()
    while (reader.hasNext()) {
        require(reader.peek() == JsonToken.BEGIN_OBJECT)
        val row = JsonParser.parseReader(reader).asJsonObject
        fun number(key: String): Double {
            val field = row[key]
            require(field?.isJsonPrimitive == true && field.asJsonPrimitive.isNumber)
            return field.asDouble
        }
        fun string(key: String): String {
            val field = row[key]
            require(field?.isJsonPrimitive == true && field.asJsonPrimitive.isString)
            return field.asString.trim()
        }
        val start = number("start")
        val end = number("end")
        val text = string("text")
        require(start >= 0 && end > start && end.isFinite() && text.isNotEmpty())
        segments += TranscriptSegment((start * 1000).roundToLong(), (end * 1000).roundToLong(), string("speaker"), text)
    }
    reader.endArray()
    require(segments.isNotEmpty() && reader.peek() == JsonToken.END_DOCUMENT)
    segments.sortBy { it.startMs }
    segments
}
