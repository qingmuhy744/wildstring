package com.wildstring.app.data

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import com.wildstring.app.data.OnDeviceUnavailable.Reason
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class OnDeviceUnavailable(val reason: Reason) : IOException() {
    enum class Reason { MissingModel, UnsupportedAbi, MissingEngine, MissingVoice, Alignment }
}

internal fun interface OnDeviceSpeechEngine {
    /**
     * ZONOS3-Mini writes a normal-speed PCM WAV and closes it before returning.
     * Return true only if native LACI accepted alignment through the end of the paragraph.
     * A stalled or incomplete alignment returns false, even if a partial WAV was written.
     */
    fun synthesize(backbone: String, codec: String, voice: ByteArray, text: String, threads: Int, outputWav: String): Boolean
}

internal fun interface OnDeviceTranslationEngine {
    /** Hy-MT3 translates one paragraph to zh-CN or en. Return only the translated text. */
    fun translate(model: String, text: String, target: String, threads: Int): String
}

private object OnDeviceReaderJni : OnDeviceSpeechEngine, OnDeviceTranslationEngine {
    external override fun synthesize(
        backbone: String, codec: String, voice: ByteArray, text: String, threads: Int, outputWav: String,
    ): Boolean
    external override fun translate(model: String, text: String, target: String, threads: Int): String
}

// Android exposes the process-compatible ABIs. A 32-bit process cannot load our ARM64 libraries.
internal fun readerNativeSupported(
    abis: Array<String> = Build.SUPPORTED_ABIS,
    is64Bit: Boolean = Process.is64Bit(),
    cpuInfo: () -> String = { File("/proc/cpuinfo").readText() },
): Boolean {
    if (!is64Bit || "arm64-v8a" !in abis) return false
    val info = try {
        cpuInfo()
    } catch (_: IOException) {
        return false
    } catch (_: SecurityException) {
        return false
    }
    return info.lineSequence().any { line ->
        line.substringBefore(':').trim() == "Features" && "i8mm" in line.substringAfter(':').split(' ', '\t')
    }
}

private val nativeSpeech by lazy {
    System.loadLibrary("wildstring_tts")
    OnDeviceReaderJni
}
private val nativeTranslation by lazy {
    System.loadLibrary("wildstring_mt")
    OnDeviceReaderJni
}

private val inference = Dispatchers.IO.limitedParallelism(1)
internal val Context.readerCacheRoot get() = File(cacheDir, "private-reader-v1")

internal class OnDeviceReader(
    private val cache: File?,
    private val readyDirectory: suspend (ReaderModelPack) -> File?,
    private val supported: () -> Boolean,
    private val locked: () -> Boolean,
    private val voiceBytes: (String) -> ByteArray?,
    private val speechEngine: () -> OnDeviceSpeechEngine = { nativeSpeech },
    private val translationEngine: () -> OnDeviceTranslationEngine = { nativeTranslation },
    private val speechLimit: Long = 64L * 1024 * 1024,
) {
    constructor(context: Context, manager: ReaderModelManager, storageScope: String?) : this(
        cache = storageScope?.let { File(context.readerCacheRoot, it) },
        readyDirectory = manager::readyDirectory,
        supported = { readerNativeSupported() },
        voiceBytes = { id -> context.assets.open("voices/$id.npy").use { it.readBytes() } },
        locked = {
            context.getSystemService(PowerManager::class.java)?.isInteractive == false ||
                context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        },
    )

    private val translations = cache?.let { BoundedFileStore(File(it, "translations")) }

    private suspend fun <T> infer(pack: ReaderModelPack, run: suspend (File, Int) -> T): T = withContext(inference) {
        if (!supported()) throw OnDeviceUnavailable(Reason.UnsupportedAbi)
        val models = readyDirectory(pack) ?: throw OnDeviceUnavailable(Reason.MissingModel)
        val cores = Runtime.getRuntime().availableProcessors()
        try {
            run(models, if (locked()) maxOf(1, cores / 2) else cores)
        } catch (_: UnsatisfiedLinkError) {
            // Covers both a missing library and a build missing the requested JNI entry point.
            throw OnDeviceUnavailable(Reason.MissingEngine)
        }
    }

    suspend fun translate(text: String, target: String): String = infer(ReaderModelPack.Translation) { models, threads ->
        val store = translations ?: throw IOException()
        val key = "${models.name}:$target:$text"
        store.read(key)?.let { return@infer it.bytes.decodeToString() }
        val model = File(models, ReaderModelPack.Translation.filenames.single())
        val result = translationEngine().translate(model.absolutePath, text, target, threads).trim()
        if (result.isEmpty()) throw IOException()
        currentCoroutineContext().ensureActive()
        store.put(key, result.encodeToByteArray(), 4L * 1024 * 1024)
        result
    }

    suspend fun speech(text: String, voice: ReaderVoice): File = infer(ReaderModelPack.Speech) { models, threads ->
        // Media3 needs a playable file, so the WAV cache omits BoundedFileStore's metadata prefix.
        val audio = File(cache ?: throw IOException(), "speech")
        val key = "${models.name}:${voice.id}:$text"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).toHexString()
        val output = File(audio, "$digest.wav")
        if (output.isFile) {
            output.setLastModified(System.currentTimeMillis())
            return@infer output
        }
        val embedding = voiceBytes(voice.id)?.takeIf { it.size == 896 } ?: throw OnDeviceUnavailable(Reason.MissingVoice)
        val (backbone, codec) = ReaderModelPack.Speech.filenames
        if (!audio.isDirectory && !audio.mkdirs()) throw IOException()
        val temporary = File.createTempFile("paragraph-", ".tmp", audio)
        try {
            val aligned = speechEngine().synthesize(
                File(models, backbone).absolutePath, File(models, codec).absolutePath, embedding, text, threads, temporary.absolutePath,
            )
            currentCoroutineContext().ensureActive()
            if (!aligned) throw OnDeviceUnavailable(Reason.Alignment)
            val header = ByteArray(12)
            if (temporary.length() !in 45L..speechLimit || temporary.inputStream().use { it.read(header) } != header.size ||
                header.decodeToString(0, 4) != "RIFF" || header.decodeToString(8, 12) != "WAVE"
            ) throw IOException()
            if (!temporary.renameTo(output)) throw IOException()
        } finally {
            temporary.delete()
        }
        val previous = audio.listFiles { file -> file != output && file.extension == "wav" }.orEmpty()
        var size = output.length() + previous.sumOf { it.length() }
        for (old in previous.sortedBy { it.lastModified() }) {
            if (size <= speechLimit) break
            val bytes = old.length()
            if (old.delete()) size -= bytes
        }
        output
    }
}
