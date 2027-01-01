package com.wildstring.app.data

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import java.io.IOException
import kotlinx.coroutines.delay

enum class ReaderVoice(val id: String) {
    Warm("warm_narrator"),
    Calm("calm_narrator"),
    Bright("bright_narrator"),
    Deep("deep_narrator"),
    Gentle("gentle_storyteller"),
    Lively("lively_storyteller"),
    Clear("clear_reader"),
    Soft("soft_reader"),
}

// Processing mode is strictly device-local (D7A). The server syncs only voice, speed, and target language.
internal data class ReadingPreferences(
    val voice: ReaderVoice = ReaderVoice.Warm,
    val speed: Float = 1f,
    val target: String? = null,
) {
    fun json() = JsonObject().apply {
        addProperty("voice_id", voice.id)
        addProperty("speed", speed)
        addProperty("target_lang", target)
    }

    companion object {
        fun parse(body: JsonObject) = ReadingPreferences(
            ReaderVoice.entries.first { it.id == body["voice_id"]?.asString },
            body["speed"].asFloat.also { require(it in 0.5f..2f) },
            body["target_lang"]?.takeUnless { it.isJsonNull }?.asString?.also { require(it == "zh-CN" || it == "en") },
        )
    }
}

// Only coordinates and inference parameters are serializable by the paragraph API.
data class SpeechRequest(
    @SerializedName("spine_index") val spine: Int,
    @SerializedName("block_index") val block: Int,
    @SerializedName("voice_id") val voice: String,
    val prefetch: Int = 2,
)

data class TranslationRequest(
    @SerializedName("spine_index") val spine: Int,
    @SerializedName("block_index") val block: Int,
    @SerializedName("target_lang") val target: String,
)

internal sealed interface ParagraphAudio {
    class Original(val bytes: ByteArray) : ParagraphAudio
}

internal const val DEFAULT_PARAGRAPH_WAIT_MS = 90_000L

internal class ReaderCompute(
    private val api: () -> Api,
    private val book: String,
    private val owner: RequestOwner,
    private val maxWaitMs: Long = DEFAULT_PARAGRAPH_WAIT_MS,
) {
    suspend fun preferences() = ReadingPreferences.parse(api().readingPreferences(book, owner))

    suspend fun save(value: ReadingPreferences) {
        api().saveReadingPreferences(book, owner, value.json())
    }

    // A queued request reuses its job on the server. Bound polling so stale queues never spin forever.
    private suspend fun ready(request: suspend () -> JsonObject): JsonObject {
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var pollDelayMs = 500L
        while (true) {
            val response = request()
            when (response["status"]?.asString) {
                "ready" -> return response
                "queued" -> {
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) throw IOException("Paragraph request timed out")
                    delay(minOf(pollDelayMs, remainingMs))
                    pollDelayMs = 1_000L
                }
                else -> error("Unexpected paragraph response")
            }
        }
    }

    suspend fun audio(spine: Int, block: BookBlock, prefs: ReadingPreferences): ParagraphAudio {
        val input = SpeechRequest(spine, block.index, prefs.voice.id)
        val result = ready { api().paragraphSpeech(book, owner, input) }
        val audio = api().paragraphAudio(book, result["cache_key"].asString, owner)
        return ParagraphAudio.Original(audio.use { it.bytes() })
    }

    suspend fun translation(spine: Int, block: BookBlock, prefs: ReadingPreferences): String {
        val target = prefs.target ?: "zh-CN"
        val input = TranslationRequest(spine, block.index, target)
        return ready { api().paragraphTranslation(book, owner, input) }["translation"].asString
    }
}
