package com.wildstring.app

import com.wildstring.app.data.OnDeviceReader
import com.wildstring.app.data.OnDeviceSpeechEngine
import com.wildstring.app.data.OnDeviceTranslationEngine
import com.wildstring.app.data.OnDeviceUnavailable
import com.wildstring.app.data.OnDeviceUnavailable.Reason
import com.wildstring.app.data.ReaderModelPack
import com.wildstring.app.data.ReaderVoice
import com.wildstring.app.data.readerInferenceThreads
import com.wildstring.app.data.readerNativeSupported
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OnDeviceReaderTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Speech : OnDeviceSpeechEngine {
        var embedding: ByteArray? = ByteArray(896)
        var aligned = true
        val ids = mutableListOf<String>()
        val paragraphs = mutableListOf<String>()
        val threadsUsed = mutableListOf<Int>()

        fun voice(voiceId: String): ByteArray? {
            ids += voiceId
            return embedding
        }

        override fun synthesize(
            backbone: String, codec: String, voice: ByteArray, text: String, threads: Int, outputWav: String, token: Long,
        ): Boolean {
            assertEquals("backbone-ptq.gguf", File(backbone).name)
            assertEquals("zac-keep2.gguf", File(codec).name)
            assertSame(embedding, voice)
            paragraphs += text
            threadsUsed += threads
            // One silent sample of mono 16-bit PCM at 8 kHz.
            File(outputWav).writeBytes(
                ("524946462600000057415645666d74201000000001000100401f0000803e000002001000" +
                    "64617461020000000000").hexToByteArray(),
            )
            return aligned
        }
    }

    private suspend fun expect(reason: Reason, call: suspend () -> Unit) {
        val error = runCatching { call() }.exceptionOrNull()
        assertEquals(reason, (error as? OnDeviceUnavailable)?.reason)
    }

    @Test fun packagedVoicesMatchUpstreamEmbeddingsAndNumpyFormat() {
        // Baybook 08f3acb (CSEMOTIONS) and the original eight ZONOS3-Mini 77a3baf presets.
        val hashes = mapOf(
            ReaderVoice.LiteraryMale to "5f12f91a183611f00af0539cc7862da5f2f4cd06e57c95e593bf88cea1834d14",
            ReaderVoice.LiteraryFemale to "293a8f332710afb6009349d88afb58723dd48ab613e66a9957cacebcf07a4a68",
            ReaderVoice.BroadcastMale to "4ce3c7fbeb5056c34ae838836affb407cbd5acc8dd37ac7e2f3f1c3221fd5f07",
            ReaderVoice.BroadcastFemale to "2b8c5311bcf5e1798676c3063953130159d9cd873d15974e3c13465b2c5b40c1",
            ReaderVoice.Warm to "b056f91bcbf4ffda432459f8c6a80b37cdc98cd82fd296e29cf2584325809c6c",
            ReaderVoice.Calm to "0c68e699376dbafdc1ab0fadc133f48e7df9cb33b3a7b80b05f42c5c0aad8fa7",
            ReaderVoice.Bright to "8430a2852291d874f327666d05bd15ee854a009cc54b9d3cdba9005d6bc7f59b",
            ReaderVoice.Deep to "b39d377b653ebaca6bbd4ecd13c382fe16d81f0cfae27217d9b626e5589a0511",
            ReaderVoice.Gentle to "dd81587e66f96fb62da47ef13d5d867de464ca386a83f01b4403cdd19629ca6c",
            ReaderVoice.Lively to "624b749d220dac7fdcda479b1964cb8f7de58c838c1357f2f0161dac06e34f48",
            ReaderVoice.Clear to "683424b91faeade48c8a92e05e1c3679366abbba443ef62eccba8dc40de48e9e",
            ReaderVoice.Soft to "6ebb84309f21f1dcbe6371e2355dc98f8ee3d0aee5850c305d06a73fe0a7c222",
        )
        assertEquals(ReaderVoice.entries.toSet(), hashes.keys)
        for ((voice, hash) in hashes) {
            val bytes = File("src/main/assets/voices/${voice.id}.npy").readBytes()
            assertEquals(896, bytes.size)
            assertEquals(hash, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
            assertArrayEquals("934e554d50590100".hexToByteArray(), bytes.copyOf(8))
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val start = 10 + data.getShort(8)
            assertEquals(128, start)
            assertEquals("{'descr': '<f4', 'fortran_order': False, 'shape': (192,), }", bytes.decodeToString(10, start).trim())
            data.position(start)
            val vector = FloatArray(192) { data.float }
            assertTrue(vector.all { it.isFinite() })
            assertTrue(vector.any { it != 0f })
            assertFalse(data.hasRemaining())
        }
    }

    @Test fun cpuGuardRequires64BitArmAndExactI8mmFeature() {
        val arm = arrayOf("arm64-v8a", "armeabi-v7a")
        assertFalse(readerNativeSupported(arrayOf("x86_64"), true) { error("unexpected CPU read") })
        assertFalse(readerNativeSupported(arm, false) { error("unexpected CPU read") })
        assertFalse(readerNativeSupported(arm, true) { throw IOException() })
        assertFalse(readerNativeSupported(arm, true) { throw SecurityException() })
        assertFalse(readerNativeSupported(arm, true) { "Hardware: i8mm\nFeatures: fp16 svei8mm" })
        assertTrue(readerNativeSupported(arm.reversedArray(), true) { "Features\t: fp16 i8mm asimd" })
    }

    @Test fun bothEnginesRejectUnsupportedCpuBeforeCheckingModelsOrLoadingLibraries() = runBlocking {
        val root = temporary.root
        var supported = false
        var ready = false
        val reader = OnDeviceReader(root, { check(supported); root.takeIf { ready } }, { supported }, { false }, { ByteArray(896) })
        expect(Reason.UnsupportedAbi) { reader.speech("text", ReaderVoice.Warm) }
        expect(Reason.UnsupportedAbi) { reader.translate("text", "en") }
        supported = true
        expect(Reason.MissingModel) { reader.speech("text", ReaderVoice.Warm) }
        ready = true
        expect(Reason.MissingEngine) { reader.speech("text", ReaderVoice.Warm) }
        expect(Reason.MissingEngine) { reader.translate("text", "zh-CN") }
        assertFalse(root.walk().any { it.isFile })
    }

    @Test fun allStandardVoicesResolveByIdAndUseDifferentAudioFiles() = runBlocking {
        val engine = Speech()
        val reader = OnDeviceReader(temporary.root, { pack ->
            assertEquals(ReaderModelPack.Speech, pack)
            temporary.root
        }, { true }, { false }, engine::voice, { engine })
        val files = ReaderVoice.entries.map { reader.speech("海边……", it) }
        assertEquals(
            listOf(
                "zh_male_1", "zh_female_1", "zh_male_2", "zh_female_2", "warm_narrator", "bright_narrator",
                "calm_narrator", "deep_narrator", "gentle_storyteller", "clear_reader", "lively_storyteller", "soft_reader",
            ),
            engine.ids,
        )
        assertEquals(List(6) { "zh" } + List(6) { "en" }, ReaderVoice.entries.map { it.language })
        assertEquals(12, files.distinct().size)
        assertTrue(files.all { it.isFile && it.extension == "wav" && !it.name.contains("海边") })
    }

    @Test fun invalidEmbeddingsNeverSynthesizeAndFailedLaciNeverPublishesThePartialWave() = runBlocking {
        val engine = Speech()
        val reader = OnDeviceReader(temporary.root, { temporary.root }, { true }, { false }, engine::voice, { engine })
        for (size in listOf(null, 895, 897)) {
            engine.embedding = size?.let { ByteArray(it) }
            expect(Reason.MissingVoice) { reader.speech("a", ReaderVoice.Clear) }
        }
        assertTrue(engine.paragraphs.isEmpty())
        engine.embedding = ByteArray(896)
        engine.aligned = false
        expect(Reason.Alignment) { reader.speech("a", ReaderVoice.Clear) }
        assertFalse(temporary.root.walk().any { it.isFile })
        engine.aligned = true
        assertTrue(reader.speech("a", ReaderVoice.Clear).isFile)
        assertEquals(listOf("a", "a"), engine.paragraphs)
    }

    @Test fun replayUpdatesRecencyAndLockStateIsReadAgainForEachNewParagraph() = runBlocking {
        val engine = Speech()
        var locked = false
        val reader = OnDeviceReader(temporary.root, { temporary.root }, { true }, { locked }, engine::voice, { engine }, speechLimit = 92)
        val a = reader.speech("a", ReaderVoice.Warm)
        val b = reader.speech("b", ReaderVoice.Warm)
        assertTrue(a.setLastModified(1_000))
        assertTrue(b.setLastModified(2_000))
        locked = true
        assertEquals(a, reader.speech("a", ReaderVoice.Warm))
        val c = reader.speech("c", ReaderVoice.Warm)
        assertTrue(a.exists() && c.exists())
        assertFalse(b.exists())
        assertEquals(listOf("a", "b", "c"), engine.paragraphs)
        val expectedUnlocked = readerInferenceThreads(false)
        val expectedLocked = readerInferenceThreads(true)
        assertEquals(listOf(expectedUnlocked, expectedUnlocked, expectedLocked), engine.threadsUsed)
    }

    @Test fun bigLittlePrefersPerformanceCoresAndHalvesWhenLocked() {
        val snapdragon = listOf(3_300_000L, 3_000_000L, 3_000_000L, 3_000_000L, 2_000_000L, 2_000_000L, 2_000_000L, 2_000_000L)
        assertEquals(4, readerInferenceThreads(false, { snapdragon }, { 8 }))
        assertEquals(2, readerInferenceThreads(true, { snapdragon }, { 8 }))
        val allBig = List(10) { 3_200_000L }
        assertEquals(6, readerInferenceThreads(false, { allBig }, { 10 }))
        assertEquals(3, readerInferenceThreads(true, { allBig }, { 10 }))
        val singleBig = listOf(3_400_000L, 1_800_000L, 1_800_000L)
        assertEquals(2, readerInferenceThreads(false, { singleBig }, { 3 }))
        assertEquals(1, readerInferenceThreads(true, { singleBig }, { 3 }))
        assertEquals(4, readerInferenceThreads(false, { emptyList() }, { 8 }))
        assertEquals(2, readerInferenceThreads(true, { emptyList() }, { 8 }))
    }

    @Test fun cancellingSpeechAndTranslationNotifiesNativeAndCleansTempFiles() = runBlocking {
        val speechStarted = CountDownLatch(1)
        val speechCancelled = CountDownLatch(1)
        val speechToken = AtomicLong(-1L)
        val speechEngine = object : OnDeviceSpeechEngine {
            override fun synthesize(
                backbone: String, codec: String, voice: ByteArray, text: String, threads: Int, outputWav: String, token: Long,
            ): Boolean {
                speechToken.set(token)
                File(outputWav).writeText("partial")
                speechStarted.countDown()
                assertTrue(speechCancelled.await(5, TimeUnit.SECONDS))
                return false
            }

            override fun cancelSpeech(token: Long) {
                assertEquals(speechToken.get(), token)
                speechCancelled.countDown()
            }
        }
        val mtStarted = CountDownLatch(1)
        val mtCancelled = CountDownLatch(1)
        val mtToken = AtomicLong(-1L)
        val mtEngine = object : OnDeviceTranslationEngine {
            override fun translate(model: String, text: String, target: String, threads: Int, token: Long): String {
                mtToken.set(token)
                mtStarted.countDown()
                assertTrue(mtCancelled.await(5, TimeUnit.SECONDS))
                return ""
            }

            override fun cancelTranslation(token: Long) {
                assertEquals(mtToken.get(), token)
                mtCancelled.countDown()
            }
        }
        val reader = OnDeviceReader(
            temporary.root, { temporary.root }, { true }, { false }, { ByteArray(896) },
            speechEngine = { speechEngine }, translationEngine = { mtEngine }, idleReleaseMs = 0L,
        )
        var speechError: Throwable? = null
        val speechJob = launch(kotlinx.coroutines.Dispatchers.Default) {
            speechError = runCatching { reader.speech("long", ReaderVoice.Warm) }.exceptionOrNull()
        }
        assertTrue(speechStarted.await(5, TimeUnit.SECONDS))
        speechJob.cancel()
        speechJob.join()
        assertTrue(speechError is CancellationException)
        assertEquals(0L, speechCancelled.count)
        assertFalse(temporary.root.walk().any { it.isFile })

        var mtError: Throwable? = null
        val mtJob = launch(kotlinx.coroutines.Dispatchers.Default) {
            mtError = runCatching { reader.translate("long", "en") }.exceptionOrNull()
        }
        assertTrue(mtStarted.await(5, TimeUnit.SECONDS))
        mtJob.cancel()
        mtJob.join()
        assertTrue(mtError is CancellationException)
        assertEquals(0L, mtCancelled.count)
    }

    @Test fun idleReleaseFiresAfterDelayAndResetsOnSubsequentUse() = runBlocking {
        val releases = AtomicInteger(0)
        val released = CountDownLatch(1)
        val engine = object : OnDeviceSpeechEngine {
            override fun synthesize(
                backbone: String, codec: String, voice: ByteArray, text: String, threads: Int, outputWav: String, token: Long,
            ): Boolean {
                File(outputWav).writeBytes(
                    ("524946462600000057415645666d74201000000001000100401f0000803e000002001000" +
                        "64617461020000000000").hexToByteArray(),
                )
                return true
            }

            override fun releaseSpeech() {
                releases.incrementAndGet()
                released.countDown()
            }
        }
        val reader = OnDeviceReader(
            temporary.root, { temporary.root }, { true }, { false }, { ByteArray(896) },
            speechEngine = { engine }, idleReleaseMs = 150L,
        )
        reader.speech("one", ReaderVoice.Warm)
        Thread.sleep(70)
        assertEquals(0, releases.get())
        reader.speech("two", ReaderVoice.Warm)
        Thread.sleep(70)
        assertEquals(0, releases.get())
        assertTrue(released.await(2, TimeUnit.SECONDS))
        assertEquals(1, releases.get())
    }

    @Test fun translationReusesOnlyMatchingTargetAndModelRevisionAndRejectsEmptyResults() = runBlocking {
        var revision = "revision-one"
        var calls = 0
        val engine = object : OnDeviceTranslationEngine {
            override fun translate(model: String, text: String, target: String, threads: Int, token: Long): String {
                assertEquals("Hy-MT3-1.8B-Q4_K_M.gguf", File(model).name)
                assertEquals(revision, File(model).parentFile!!.name)
                calls++
                return if (text == "empty") "  " else "$target $calls"
            }
        }
        val reader = OnDeviceReader(temporary.root, { pack ->
            assertEquals(ReaderModelPack.Translation, pack)
            File(temporary.root, revision)
        }, { true }, { false }, { null }, translationEngine = { engine })
        assertEquals("en 1", reader.translate("海", "en"))
        assertEquals("en 1", reader.translate("海", "en"))
        assertEquals("zh-CN 2", reader.translate("海", "zh-CN"))
        revision = "revision-two"
        assertEquals("en 3", reader.translate("海", "en"))
        repeat(2) { assertTrue(runCatching { reader.translate("empty", "en") }.exceptionOrNull() is IOException) }
        assertEquals(5, calls)
    }
}
