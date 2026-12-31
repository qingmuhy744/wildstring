package com.wildstring.app.data

import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.annotations.SerializedName
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToLong
import okio.buffer
import okio.source

internal data class TranscriptSegment(val startMs: Long, val endMs: Long, val speaker: String, val text: String, val personId: String? = null)
internal data class LocalTranscript(val owner: String, val episodeId: String, val segments: List<TranscriptSegment>)
internal class TranscriptTooLarge : IOException()

data class StartTranscriptionRequest(
    val force: Boolean = false,
)

data class ServerTranscriptSegment(
    val start: Double = 0.0,
    val end: Double = 0.0,
    val speaker: String = "",
    val text: String = "",
    @SerializedName("person_id") val personId: String? = null,
)

data class PodcastSpeech(
    @SerializedName("person_id") val personId: String,
    val name: String,
    @SerializedName("podcast_id") val podcastId: String,
    @SerializedName("podcast_title") val podcastTitle: String,
    @SerializedName("episode_id") val episodeId: String,
    @SerializedName("episode_title") val episodeTitle: String,
    val start: Double,
    val text: String,
) {
    val startMs get() = (start * 1000).roundToLong()
}

data class PodcastSpeechPage(
    val items: List<PodcastSpeech>,
    @SerializedName("has_more") val hasMore: Boolean,
)

data class TranscriptionJobState(
    val id: String = "",
    val status: String = "none",
    val stage: String = "none",
    @SerializedName("progress_chunk") val progressChunk: Int = 0,
    @SerializedName("total_chunks") val totalChunks: Int = 0,
    val version: Int = 1,
    @SerializedName("error_code") val errorCode: String? = null,
    @SerializedName("error_detail") val errorDetail: String? = null,
)

data class ServerTranscriptBody(
    @SerializedName("segment_count") val segmentCount: Int = 0,
    @SerializedName("speaker_count") val speakerCount: Int = 0,
    val segments: List<ServerTranscriptSegment> = emptyList(),
)

data class EpisodeTranscriptResponse(
    @SerializedName("episode_id") val episodeId: String = "",
    val status: String = "none",
    @SerializedName("can_transcribe") val canTranscribe: Boolean = false,
    @SerializedName("transcription_available") val transcriptionAvailable: Boolean = false,
    @SerializedName("transcription_online") val transcriptionOnline: Boolean = false,
    val job: TranscriptionJobState? = null,
    val transcript: ServerTranscriptBody? = null,
) {
    internal fun toSegments(): List<TranscriptSegment>? = transcript?.segments?.toTranscriptLines()
}

data class BookTranscript(
    @SerializedName("can_transcribe") val canTranscribe: Boolean,
    val configured: Boolean,
    val remote: Boolean,
    val job: TranscriptionJobState?,
    val segments: List<ServerTranscriptSegment>?,
)

internal fun List<ServerTranscriptSegment>.toTranscriptLines(
    speakerLabel: (String) -> String = { it },
): List<TranscriptSegment>? =
    mapNotNull { row ->
        val trimmed = row.text.trim()
        if (row.start.isFinite() && row.end.isFinite() && row.start >= 0.0 && row.end > row.start && trimmed.isNotEmpty()) {
            TranscriptSegment(
                startMs = (row.start * 1000.0).roundToLong(),
                endMs = (row.end * 1000.0).roundToLong(),
                speaker = speakerLabel(row.speaker.trim()),
                text = trimmed,
                personId = row.personId,
            )
        } else {
            null
        }
    }
    .sortedBy { it.startMs }
    .takeIf { it.isNotEmpty() }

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
