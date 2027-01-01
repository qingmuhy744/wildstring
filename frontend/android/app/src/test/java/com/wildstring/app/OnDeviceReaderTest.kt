package com.wildstring.app

import com.wildstring.app.data.OnDeviceReader
import com.wildstring.app.data.OnDeviceSpeechEngine
import com.wildstring.app.data.OnDeviceTranslationEngine
import com.wildstring.app.data.OnDeviceUnavailable
import com.wildstring.app.data.OnDeviceUnavailable.Reason
import com.wildstring.app.data.ReaderModelPack
import com.wildstring.app.data.ReaderVoice
import com.wildstring.app.data.readerNativeSupported
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.io.File
import java.io.IOException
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
            backbone: String, codec: String, voice: ByteArray, text: String, threads: Int, outputWav: String,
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

    @Test fun packagedVoicesMatchWorkerEmbeddingsAndNumpyFormat() {
        // Digests of the eight official files at ZONOS3-Mini 77a3baf, in Worker v0.1.5 order.
        val hashes = mapOf(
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
            assertEquals("{'descr': '<f4', 'fortran_order': False, 'shape': (192,), }", bytes.decodeToString(10, start).trim())
            data.position(start)
            repeat(192) { assertTrue(data.float.isFinite()) }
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
            listOf("warm_narrator", "calm_narrator", "bright_narrator", "deep_narrator",
                "gentle_storyteller", "lively_storyteller", "clear_reader", "soft_reader"),
            engine.ids,
        )
        assertEquals(8, files.distinct().size)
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
        val cores = Runtime.getRuntime().availableProcessors()
        assertEquals(listOf(cores, cores, maxOf(1, cores / 2)), engine.threadsUsed)
    }

    @Test fun translationReusesOnlyMatchingTargetAndModelRevisionAndRejectsEmptyResults() = runBlocking {
        var revision = "revision-one"
        var calls = 0
        val engine = OnDeviceTranslationEngine { model, text, target, _ ->
            assertEquals("Hy-MT3-1.8B-Q4_K_M.gguf", File(model).name)
            assertEquals(revision, File(model).parentFile!!.name)
            calls++
            if (text == "empty") "  " else "$target $calls"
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
