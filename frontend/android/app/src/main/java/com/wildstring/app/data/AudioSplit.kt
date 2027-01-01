package com.wildstring.app.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName

data class SplitAnalysis(
    @SerializedName("track_id") val trackId: String,
    val title: String,
    @SerializedName("duration_ms") val durationMs: Long,
    @SerializedName("numbering_default") val numberingDefault: String,
    val waveform: List<Float>,
    val mode: String,
    val segments: List<SplitSegment>,
    @SerializedName("trimmed_silences") val trimmedSilences: List<TrimmedSilence>,
)

data class TrimmedSilence(
    @SerializedName("start_ms") val startMs: Long,
    @SerializedName("end_ms") val endMs: Long,
    @SerializedName("duration_ms") val durationMs: Long,
)

data class SplitSegment(
    val title: String,
    val version: String? = null,
    @SerializedName("start_ms") val startMs: Long,
    @SerializedName("end_ms") val endMs: Long,
    @SerializedName("track_number") val trackNumber: Int? = null,
    @SerializedName("part_number") val partNumber: Int? = null,
    val index: Int = 0,
    @SerializedName("fade_in_ms") val fadeInMs: Long = 0,
    @SerializedName("fade_out_ms") val fadeOutMs: Long = 0,
)

data class SplitResult(@SerializedName("mother_track_id") val motherTrackId: String, val items: List<Track>)
data class UnsplitResult(@SerializedName("mother_track_id") val motherTrackId: String, val removed: Int)

// Numbers and source indices belong to the analysis. The server assigns the final numbers.
internal fun splitBody(numbering: String, segments: List<SplitSegment>): JsonObject =
    jsonBody("numbering" to numbering, "segments" to JsonArray().apply {
        for (part in segments) {
            val item = jsonBody("title" to part.title.trim(), "start_ms" to part.startMs, "end_ms" to part.endMs,
                "fade_in_ms" to part.fadeInMs, "fade_out_ms" to part.fadeOutMs)
            part.version?.trim()?.takeIf { it.isNotEmpty() }?.let { item.addProperty("version", it) }
            add(item)
        }
    })
