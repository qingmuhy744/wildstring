package com.wildstring.app.data

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import retrofit2.HttpException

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

enum class ReaderEngine(val id: String) { Auto("auto"), Local("local"), Worker("worker") }

// Processing mode is strictly device-local (D7A). The server syncs only voice, speed, and target language.
internal data class ReadingPreferences(
    val voice: ReaderVoice = ReaderVoice.Warm,
    val speed: Float = 1f,
    val target: String? = null,
    val mode: ReaderEngine = ReaderEngine.Auto,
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
    class Local(val file: File) : ParagraphAudio
}

internal const val DEFAULT_PARAGRAPH_WAIT_MS = 90_000L

private class ParagraphTimeout : IOException("Paragraph request timed out")

// An explicit local choice never sends a paragraph request. Auto falls back only for
// connectivity and provider availability, never for permission, quota or input errors.
internal suspend fun <T> ReaderEngine.compute(remote: suspend () -> T, local: suspend () -> T): T {
    if (this == ReaderEngine.Local) return local()
    if (this == ReaderEngine.Worker) return remote()
    try {
        return remote()
    } catch (e: HttpException) {
        if (e.code() != 503 || parseAgentErrorCode(extractHttpErrorDetail(e)) !in
            setOf("translation_provider_unavailable", "tts_worker_unavailable")
        ) throw e
    } catch (e: IOException) {
        if (e is ParagraphTimeout) throw e
    }
    currentCoroutineContext().ensureActive()
    return local()
}

internal class ReaderCompute(
    private val api: () -> Api,
    private val book: String,
    private val owner: RequestOwner,
    private val speech: suspend (String, ReaderVoice) -> File,
    private val translate: suspend (String, String) -> String,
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
                    if (remainingMs <= 0L) throw ParagraphTimeout()
                    delay(minOf(pollDelayMs, remainingMs))
                    pollDelayMs = 1_000L
                }
                else -> error("Unexpected paragraph response")
            }
        }
    }

    suspend fun audio(spine: Int, block: BookBlock, prefs: ReadingPreferences): ParagraphAudio =
        prefs.mode.compute(remote = {
            val input = SpeechRequest(spine, block.index, prefs.voice.id)
            val result = ready { api().paragraphSpeech(book, owner, input) }
            val audio = api().paragraphAudio(book, result["cache_key"].asString, owner)
            ParagraphAudio.Original(audio.use { it.bytes() })
        }, local = { ParagraphAudio.Local(speech(block.text, prefs.voice)) })

    suspend fun prefetchLocal(block: BookBlock, voice: ReaderVoice): File = speech(block.text, voice)

    suspend fun translation(spine: Int, block: BookBlock, prefs: ReadingPreferences): String {
        val target = prefs.target ?: "zh-CN"
        return prefs.mode.compute(remote = {
            val input = TranslationRequest(spine, block.index, target)
            ready { api().paragraphTranslation(book, owner, input) }["translation"].asString
        }, local = { translate(block.text, target) })
    }
}
