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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal class OnDeviceUnavailable(val reason: Reason) : IOException() {
    enum class Reason { MissingModel, UnsupportedAbi, MissingEngine, MissingVoice, Alignment }
}

internal interface OnDeviceSpeechEngine {
    /**
     * ZONOS3-Mini writes a normal-speed PCM WAV and closes it before returning.
     * Return true only if native LACI accepted alignment through the end of the paragraph.
     * A stalled or incomplete alignment returns false, even if a partial WAV was written.
     */
    fun synthesize(
        backbone: String, codec: String, voice: ByteArray, text: String, threads: Int, outputWav: String, token: Long = 0L,
    ): Boolean
    fun cancelSpeech(token: Long) {}
    fun releaseSpeech() {}
}

internal interface OnDeviceTranslationEngine {
    /** Hy-MT3 translates one paragraph to zh-CN or en. Return only the translated text. */
    fun translate(model: String, text: String, target: String, threads: Int, token: Long = 0L): String
    fun cancelTranslation(token: Long) {}
    fun releaseTranslation() {}
}

private object OnDeviceReaderJni : OnDeviceSpeechEngine, OnDeviceTranslationEngine {
    external override fun synthesize(
        backbone: String, codec: String, voice: ByteArray, text: String, threads: Int, outputWav: String, token: Long,
    ): Boolean
    external override fun cancelSpeech(token: Long)
    external override fun releaseSpeech()
    external override fun translate(model: String, text: String, target: String, threads: Int, token: Long): String
    external override fun cancelTranslation(token: Long)
    external override fun releaseTranslation()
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

private val cachedCpuFreqsKhz: List<Long> by lazy {
    val cpuDir = File("/sys/devices/system/cpu")
    cpuDir.listFiles { file -> file.name.matches(Regex("cpu\\d+")) }.orEmpty().mapNotNull { core ->
        runCatching {
            File(core, "cpufreq/cpuinfo_max_freq").readText().trim().toLong()
        }.getOrNull()?.takeIf { it > 0L }
    }
}

// Keep ggml CPU barriers off slow LITTLE cores on ARM64 big.LITTLE SoCs.
internal fun readerInferenceThreads(
    locked: Boolean,
    maxFreqsKhz: () -> List<Long> = { cachedCpuFreqsKhz },
    availableProcessors: () -> Int = { Runtime.getRuntime().availableProcessors() },
): Int {
    val freqs = maxFreqsKhz().filter { it > 0L }
    val base = if (freqs.isNotEmpty()) {
        val top = freqs.max()
        val threshold = top * 3L / 4L
        freqs.count { it >= threshold }
    } else {
        maxOf(2, availableProcessors() / 2)
    }.coerceIn(2, 6)
    return if (locked) maxOf(1, base / 2) else base
}

internal const val DEFAULT_IDLE_RELEASE_MS = 5L * 60_000L

private val speechNativeLoaded = AtomicBoolean(false)
private val translationNativeLoaded = AtomicBoolean(false)
private val nativeSpeech by lazy {
    System.loadLibrary("wildstring_tts")
    speechNativeLoaded.set(true)
    OnDeviceReaderJni
}
private val nativeTranslation by lazy {
    System.loadLibrary("wildstring_mt")
    translationNativeLoaded.set(true)
    OnDeviceReaderJni
}

private val inference = Dispatchers.IO.limitedParallelism(1)
private val releaseScope = CoroutineScope(SupervisorJob() + inference)
private val nativeReleaseLock = Any()
private val activeNativeSpeech = AtomicInteger(0)
private val activeNativeTranslation = AtomicInteger(0)
private var nativeSpeechIdleJob: Job? = null
private var nativeTranslationIdleJob: Job? = null
private val callTokens = AtomicLong(1L)

internal suspend fun releaseOnDeviceModel(pack: ReaderModelPack) {
    val isSpeech = pack == ReaderModelPack.Speech
    synchronized(nativeReleaseLock) {
        if (isSpeech) {
            nativeSpeechIdleJob?.cancel()
            nativeSpeechIdleJob = null
        } else {
            nativeTranslationIdleJob?.cancel()
            nativeTranslationIdleJob = null
        }
    }
    if (isSpeech && !speechNativeLoaded.get()) return
    if (!isSpeech && !translationNativeLoaded.get()) return
    withContext(inference) {
        if (isSpeech) OnDeviceReaderJni.releaseSpeech()
        else OnDeviceReaderJni.releaseTranslation()
    }
}

internal fun releaseIdleOnDeviceModels(force: Boolean = false) {
    if (speechNativeLoaded.get() && (force || activeNativeSpeech.get() == 0)) {
        synchronized(nativeReleaseLock) {
            nativeSpeechIdleJob?.cancel()
            nativeSpeechIdleJob = null
        }
        releaseScope.launch {
            if (force || activeNativeSpeech.get() == 0) OnDeviceReaderJni.releaseSpeech()
        }
    }
    if (translationNativeLoaded.get() && (force || activeNativeTranslation.get() == 0)) {
        synchronized(nativeReleaseLock) {
            nativeTranslationIdleJob?.cancel()
            nativeTranslationIdleJob = null
        }
        releaseScope.launch {
            if (force || activeNativeTranslation.get() == 0) OnDeviceReaderJni.releaseTranslation()
        }
    }
}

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
    private val threadsForLocked: (Boolean) -> Int = { readerInferenceThreads(it) },
    private val idleReleaseMs: Long = DEFAULT_IDLE_RELEASE_MS,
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
    private val instanceReleaseLock = Any()
    private val activeLocalSpeech = AtomicInteger(0)
    private val activeLocalTranslation = AtomicInteger(0)
    private var localSpeechIdleJob: Job? = null
    private var localTranslationIdleJob: Job? = null

    private fun cancelIdleTimer(isSpeech: Boolean, isNative: Boolean) {
        if (isNative) {
            synchronized(nativeReleaseLock) {
                if (isSpeech) {
                    nativeSpeechIdleJob?.cancel()
                    nativeSpeechIdleJob = null
                } else {
                    nativeTranslationIdleJob?.cancel()
                    nativeTranslationIdleJob = null
                }
            }
        } else {
            synchronized(instanceReleaseLock) {
                if (isSpeech) {
                    localSpeechIdleJob?.cancel()
                    localSpeechIdleJob = null
                } else {
                    localTranslationIdleJob?.cancel()
                    localTranslationIdleJob = null
                }
            }
        }
    }

    private fun scheduleIdleRelease(isSpeech: Boolean, isNative: Boolean, release: () -> Unit) {
        if (idleReleaseMs <= 0L) return
        val counter = if (isNative) {
            if (isSpeech) activeNativeSpeech else activeNativeTranslation
        } else {
            if (isSpeech) activeLocalSpeech else activeLocalTranslation
        }
        val job = releaseScope.launch {
            delay(idleReleaseMs)
            if (counter.get() == 0) release()
        }
        if (isNative) {
            synchronized(nativeReleaseLock) {
                if (isSpeech) {
                    nativeSpeechIdleJob?.cancel()
                    nativeSpeechIdleJob = job
                } else {
                    nativeTranslationIdleJob?.cancel()
                    nativeTranslationIdleJob = job
                }
            }
        } else {
            synchronized(instanceReleaseLock) {
                if (isSpeech) {
                    localSpeechIdleJob?.cancel()
                    localSpeechIdleJob = job
                } else {
                    localTranslationIdleJob?.cancel()
                    localTranslationIdleJob = job
                }
            }
        }
    }

    // Runs blocking native work serialized on `inference`. Cancelling the caller invokes
    // `onCancel` immediately via `suspendCancellableCoroutine` (unlike Job.invokeOnCompletion,
    // which waits until completion), and `runner.join()` ensures temp files and active counters
    // are cleaned up before control returns to the caller.
    private suspend fun <T> runOnInference(
        onCancel: () -> Unit,
        block: (AtomicBoolean) -> T,
    ): T {
        val cancelled = AtomicBoolean(false)
        val outcome = AtomicReference<Result<T>?>()
        val runner = releaseScope.launch {
            outcome.set(runCatching { block(cancelled) })
        }
        return try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    cancelled.set(true)
                    onCancel()
                    runner.cancel()
                }
                runner.invokeOnCompletion { cause ->
                    if (!cont.isCompleted) {
                        val result = outcome.get()
                        if (result != null) cont.resumeWith(result)
                        else cont.resumeWithException(cause ?: CancellationException())
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                runner.join()
            }
        }
    }

    private suspend fun prepare(pack: ReaderModelPack): Pair<File, Int> = withContext(Dispatchers.IO) {
        if (!supported()) throw OnDeviceUnavailable(Reason.UnsupportedAbi)
        val models = readyDirectory(pack) ?: throw OnDeviceUnavailable(Reason.MissingModel)
        models to threadsForLocked(locked())
    }

    suspend fun translate(text: String, target: String): String {
        val (models, threads) = prepare(ReaderModelPack.Translation)
        val store = translations ?: throw IOException()
        val key = "${models.name}:$target:$text"
        val model = File(models, ReaderModelPack.Translation.filenames.single())
        val engineRef = AtomicReference<OnDeviceTranslationEngine?>()
        val token = callTokens.getAndIncrement()
        return try {
            runOnInference(onCancel = { engineRef.get()?.cancelTranslation(token) }) { cancelled ->
                store.read(key)?.let { return@runOnInference it.bytes.decodeToString() }
                if (cancelled.get()) throw CancellationException()
                val engine = translationEngine()
                engineRef.set(engine)
                if (cancelled.get()) throw CancellationException()
                val isNative = engine === OnDeviceReaderJni
                val counter = if (isNative) activeNativeTranslation else activeLocalTranslation
                cancelIdleTimer(isSpeech = false, isNative = isNative)
                counter.incrementAndGet()
                val result = try {
                    engine.translate(model.absolutePath, text, target, threads, token).trim()
                } finally {
                    counter.decrementAndGet()
                    scheduleIdleRelease(isSpeech = false, isNative = isNative) { engine.releaseTranslation() }
                }
                if (cancelled.get()) throw CancellationException()
                if (result.isEmpty()) throw IOException()
                store.put(key, result.encodeToByteArray(), 4L * 1024 * 1024)
                result
            }
        } catch (_: UnsatisfiedLinkError) {
            throw OnDeviceUnavailable(Reason.MissingEngine)
        }
    }

    suspend fun speech(text: String, voice: ReaderVoice): File {
        // Fast path: serve completed WAV cache hits on IO without waiting behind background synthesis.
        val (models, threads) = prepare(ReaderModelPack.Speech)
        val audio = File(cache ?: throw IOException(), "speech")
        val key = "${models.name}:${voice.id}:$text"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).toHexString()
        val output = File(audio, "$digest.wav")
        val cachedOutput = withContext(Dispatchers.IO) {
            if (output.isFile) {
                output.setLastModified(System.currentTimeMillis())
                output
            } else null
        }
        if (cachedOutput != null) return cachedOutput

        val engineRef = AtomicReference<OnDeviceSpeechEngine?>()
        val token = callTokens.getAndIncrement()
        return try {
            runOnInference(onCancel = { engineRef.get()?.cancelSpeech(token) }) { cancelled ->
                // Media3 needs a playable file, so the WAV cache omits BoundedFileStore's metadata prefix.
                if (output.isFile) {
                    output.setLastModified(System.currentTimeMillis())
                    return@runOnInference output
                }
                if (cancelled.get()) throw CancellationException()
                val embedding = voiceBytes(voice.id)?.takeIf { it.size == 896 } ?: throw OnDeviceUnavailable(Reason.MissingVoice)
                val (backbone, codec) = ReaderModelPack.Speech.filenames
                if (!audio.isDirectory && !audio.mkdirs()) throw IOException()
                val engine = speechEngine()
                engineRef.set(engine)
                if (cancelled.get()) throw CancellationException()
                val isNative = engine === OnDeviceReaderJni
                val counter = if (isNative) activeNativeSpeech else activeLocalSpeech
                val temporary = File.createTempFile("paragraph-", ".tmp", audio)
                cancelIdleTimer(isSpeech = true, isNative = isNative)
                counter.incrementAndGet()
                try {
                    val aligned = engine.synthesize(
                        File(models, backbone).absolutePath, File(models, codec).absolutePath, embedding, text, threads,
                        temporary.absolutePath, token,
                    )
                    if (cancelled.get()) throw CancellationException()
                    if (!aligned) throw OnDeviceUnavailable(Reason.Alignment)
                    val header = ByteArray(12)
                    if (temporary.length() !in 45L..speechLimit || temporary.inputStream().use { it.read(header) } != header.size ||
                        header.decodeToString(0, 4) != "RIFF" || header.decodeToString(8, 12) != "WAVE"
                    ) throw IOException()
                    if (!temporary.renameTo(output)) throw IOException()
                } finally {
                    counter.decrementAndGet()
                    temporary.delete()
                    scheduleIdleRelease(isSpeech = true, isNative = isNative) { engine.releaseSpeech() }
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
        } catch (_: UnsatisfiedLinkError) {
            throw OnDeviceUnavailable(Reason.MissingEngine)
        }
    }
}
