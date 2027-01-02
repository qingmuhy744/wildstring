package com.wildstring.app

import com.wildstring.app.data.ModelFailure
import com.wildstring.app.data.ReaderModelDownload
import com.wildstring.app.data.ReaderModelDownloadSource
import com.wildstring.app.data.ReaderModelError
import com.wildstring.app.data.ReaderModelInstall
import com.wildstring.app.data.ReaderModelManager
import com.wildstring.app.data.ReaderModelPack
import com.wildstring.app.data.ReaderModelStatus
import com.wildstring.app.data.RequestOwner
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReaderModelDownloadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val pack = ReaderModelPack.Translation
    private val name = pack.filenames.single()
    private val bytes = "tiny synthetic weight".encodeToByteArray()
    private val manifests = modelManifests(mapOf(name to bytes))
    private val weight = manifests.getValue(pack).single()
    private val listing = modelListing(mapOf(name to bytes))
    private val request = Request.Builder().url("https://test.invalid/base/api/v1/models/on-device")
        .header("Authorization", "Bearer test").header("Cookie", "fixture=local").header("X-Wildstring-Client", "android").build()

    @Test fun cachedServerThenAnonymousPublicSourcesContinueTheSamePartialFile() = runBlocking {
        val hosts = mutableListOf<String>()
        val server = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            hosts.add(r.url.host)
            assertEquals("/base/api/v1/models/on-device/${pack.id}/files/$name", r.url.encodedPath)
            assertEquals("fixture=local", r.header("Cookie"))
            r.modelResponse(bytes.copyOf(3))
        }.build()
        val upstream = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            hosts.add(r.url.host)
            assertNull(r.header("Authorization"))
            assertNull(r.header("Cookie"))
            assertNull(r.header("X-Wildstring-Client"))
            assertEquals("bytes=3-", r.header("Range"))
            if (r.url.host == "modelscope.cn") r.modelResponse(byteArrayOf(), 503)
            else r.modelResponse(bytes.copyOfRange(3, bytes.size), 206, "bytes 3-${bytes.lastIndex}/${bytes.size}")
        }.build()
        val target = File(temporary.root, name)
        ReaderModelDownload(server, { request }, upstream)
            .fetch(request, pack, weight, true, target) { _, _ -> }
        assertEquals(listOf("test.invalid", "modelscope.cn", "huggingface.co"), hosts)
        assertArrayEquals(bytes, target.readBytes())
        assertFalse(File(temporary.root, "$name.part").exists())
    }

    @Test fun uncachedLanIsSkippedAndInvalidRangeCannotBeAppendedBeforeAFullRestart() = runBlocking {
        val part = File(temporary.root, "$name.part").apply { writeBytes(bytes.copyOf(4)) }
        val target = File(temporary.root, name)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            assertEquals("bytes=4-", r.header("Range"))
            assertEquals(4L, part.length())
            when (r.url.host) {
                "modelscope.cn" -> r.modelResponse(bytes, 206, "bytes 0-${bytes.lastIndex}/${bytes.size}")
                "huggingface.co" -> r.modelResponse(bytes)
                else -> error("Uncached LAN file requested")
            }
        }.build()
        ReaderModelDownload(client, { request }, client)
            .fetch(request, pack, weight, false, target) { _, _ -> }
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun wrongSizeOrDigestNeverPublishesAndCorruptDataIsDiscarded() = runBlocking {
        val target = File(temporary.root, name)
        for (bad in listOf(ByteArray(bytes.size), bytes + 0.toByte())) {
            val client = OkHttpClient.Builder().addInterceptor { it.request().modelResponse(bad) }.build()
            val error = runCatching {
                ReaderModelDownload(client, { request }, client)
                    .fetch(request, pack, weight, true, target) { _, _ -> }
            }.exceptionOrNull()
            assertEquals(ReaderModelError.Integrity, (error as ModelFailure).reason)
            assertFalse(target.exists())
            assertFalse(File(temporary.root, "$name.part").exists())
        }
    }

    @Test fun resumingDuringVerificationPublishesTheCompletePartWithoutRedownloading() = runBlocking {
        val part = File(temporary.root, "$name.part").apply { writeBytes(bytes) }
        val target = File(temporary.root, name)
        val client = OkHttpClient.Builder().addInterceptor { error("Must verify the existing file first") }.build()
        ReaderModelDownload(client, { request }, client)
            .fetch(request, pack, weight, true, target) { _, _ -> }
        assertFalse(part.exists())
        assertArrayEquals(bytes, target.readBytes())
    }

    private suspend fun ReaderModelInstall.awaitStatus(status: ReaderModelStatus) =
        withTimeout(5_000) { state.first { it.status == status } }

    @Test fun cancelledDownloadsEraseAllPartsWhilePausedOnesResumeAfterRestart() = runBlocking {
        val entered = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            when {
                r.url.pathSegments.last() == "on-device" -> r.modelResponse(listing.encodeToByteArray())
                r.header("Range") == null -> r.modelResponse(bytes.copyOf(4))
                r.url.host == "modelscope.cn" -> {
                    entered.countDown()
                    while (!chain.call().isCanceled()) Thread.sleep(5)
                    throw IOException()
                }
                else -> {
                    assertEquals("bytes=4-", r.header("Range"))
                    r.modelResponse(bytes)
                }
            }
        }.build()
        val download = ReaderModelDownload(client, { request }, client)
        val install = ReaderModelManager(this, temporary.root, download, manifests = manifests).installs.getValue(pack)
        install.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        install.pause()
        assertEquals(4L, install.awaitStatus(ReaderModelStatus.Paused).bytes)
        val restored = ReaderModelManager(this, temporary.root, download, manifests = manifests).installs.getValue(pack)
        assertNull(restored.readyDirectory())
        assertEquals(4L, restored.awaitStatus(ReaderModelStatus.Paused).bytes)
        restored.start()
        restored.awaitStatus(ReaderModelStatus.Ready)
        restored.remove()
        restored.awaitStatus(ReaderModelStatus.Missing)
        assertFalse(File(temporary.root, pack.id).exists())
        restored.start()
        withTimeout(5_000) { restored.state.first { it.bytes == 4L } }
        restored.remove()
        restored.awaitStatus(ReaderModelStatus.Missing)
        assertFalse(File(temporary.root, pack.id).exists())
    }

    @Test fun speechRequiresBothVerifiedFilesAndLocalReadinessDoesNotUseTheNetwork() = runBlocking {
        val speech = ReaderModelPack.Speech
        val (backbone, codec) = speech.filenames
        val speechWeights = modelManifests(speech.filenames.associateWith { bytes })
        val directory = temporary.root.resolve(speech.id).resolve(speech.version).apply { mkdirs() }
        directory.resolve(backbone).writeBytes(bytes)
        val manager = ReaderModelManager(this, temporary.root,
            ReaderModelDownload(OkHttpClient(), { error("offline") }), manifests = speechWeights)
        assertNull(manager.readyDirectory(speech))
        directory.resolve(codec).writeBytes(bytes)
        assertEquals(directory, manager.readyDirectory(speech))
        directory.resolve(codec).apply {
            val modified = lastModified()
            writeBytes(ByteArray(bytes.size))
            setLastModified(modified + 3_000)
        }
        assertNull(manager.readyDirectory(speech))
        assertEquals(ReaderModelStatus.Paused, manager.installs.getValue(speech).state.value.status)
    }

    @Test fun serverWithoutAMirrorFallsBackToBothPinnedSourcesForEachFile() = runBlocking {
        val files = ReaderModelPack.entries.flatMap { it.filenames }.associateWith { it.encodeToByteArray() }
        val urls = mutableListOf<String>()
        val server = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("GET", chain.request().method)
            assertEquals(request.url, chain.request().url)
            urls.add(chain.request().url.toString())
            chain.request().modelResponse(byteArrayOf(), 404)
        }.build()
        val upstream = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            assertNull(r.header("Cookie"))
            assertNull(r.header("Authorization"))
            assertNull(r.tag(RequestOwner::class.java))
            urls.add(r.url.toString())
            if (r.url.host == "modelscope.cn") r.modelResponse(byteArrayOf(), 503)
            else r.modelResponse(files.getValue(r.url.pathSegments.last()))
        }.build()
        val download = ReaderModelDownload(server, { request }, upstream)
        val manager = ReaderModelManager(this, temporary.root, download, manifests = modelManifests(files))
        val speechMS = "https://modelscope.cn/models/Zyphra/ZONOS3-Mini/resolve/f2777cbb7080fccecd0dc9a926e690a4003f814e/gguf/"
        val speechHF = "https://huggingface.co/Zyphra/ZONOS3-Mini/resolve/8843977b1f3340c2bd8d7082692809ad5189e33c/gguf/"
        for (install in manager.installs.values) {
            install.start()
            install.awaitStatus(ReaderModelStatus.Ready)
        }
        assertEquals(listOf(
            request.url.toString(),
            speechMS + "backbone-ptq.gguf", speechHF + "backbone-ptq.gguf",
            speechMS + "zac-keep2.gguf", speechHF + "zac-keep2.gguf",
            request.url.toString(),
            "https://modelscope.cn/models/Tencent-Hunyuan/Hy-MT3-1.8B-GGUF/resolve/ba88b1a5e7d2a60343dae8fd5842819ed039278a/$name",
            "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/02969629feae5b30a9c084179517a5de188f8862/$name",
        ), urls)
        manager.installs.getValue(ReaderModelPack.Speech).apply {
            remove()
            awaitStatus(ReaderModelStatus.Missing)
        }
        assertArrayEquals(files.getValue(name), manager.readyDirectory(pack)!!.resolve(name).readBytes())
    }

    @Test fun untrustedListingCannotReplaceDigestsRevisionsOrPublicUrls() = runBlocking {
        for (json in listOf(
            modelListing(mapOf(name to bytes), cached = false),
            listing.replace(pack.version, "../outside"),
            listing.replace(weight.sha256, "0".repeat(64)),
            listing.replace("/api/v1/", "/other/"),
        )) {
            val server = OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals(request.url, chain.request().url)
                chain.request().modelResponse(json.replace(pack.modelScope, "https://test.invalid/").encodeToByteArray())
            }.build()
            val upstream = OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals(pack.modelScope + name, chain.request().url.toString())
                chain.request().modelResponse(bytes)
            }.build()
            val download = ReaderModelDownload(server, { request }, upstream)
            val manager = ReaderModelManager(this, temporary.newFolder(), download, manifests = manifests)
            manager.installs.getValue(pack).apply {
                start()
                awaitStatus(ReaderModelStatus.Ready)
            }
        }
    }

    @Test fun missingLanFileAndCorruptModelScopeResponseFallBackToAFreshHuggingFaceCopy() = runBlocking {
        val hosts = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            hosts.add(r.url.host)
            when {
                r.url == request.url -> r.modelResponse(listing.encodeToByteArray())
                r.url.host == request.url.host -> r.modelResponse(byteArrayOf(), 404)
                r.url.host == "modelscope.cn" -> r.modelResponse(ByteArray(bytes.size))
                else -> {
                    assertNull(r.header("Range"))
                    r.modelResponse(bytes)
                }
            }
        }.build()
        val manager = ReaderModelManager(this, temporary.root,
            ReaderModelDownload(client, { request }, client), manifests = manifests)
        val install = manager.installs.getValue(pack)
        install.start()
        install.awaitStatus(ReaderModelStatus.Ready)
        assertEquals(listOf("test.invalid", "test.invalid", "modelscope.cn", "huggingface.co"), hosts)
        assertArrayEquals(bytes, manager.readyDirectory(pack)!!.resolve(name).readBytes())
    }

    @Test fun rejectedOrMalformedCatalogDoesNotTriggerPublicTraffic() = runBlocking {
        for ((code, body) in listOf(401 to "", 403 to "", 500 to "", 200 to "{}", 200 to "invalid")) {
            val server = OkHttpClient.Builder().addInterceptor { chain ->
                chain.request().modelResponse(body.encodeToByteArray(), code)
            }.build()
            val upstream = OkHttpClient.Builder().addInterceptor { error("Unexpected public traffic") }.build()
            val manager = ReaderModelManager(this, temporary.root, ReaderModelDownload(server, { request }, upstream))
            val install = manager.installs.getValue(pack)
            install.start()
            assertEquals(ReaderModelError.Catalog, install.awaitStatus(ReaderModelStatus.Failed).error)
        }
    }

    @Test fun accountChangeCancelsBothBlockedCallsAndAllowsAnImmediateRestart() = runBlocking {
        val owner = MutableStateFlow<String?>("first")
        val blocked = CountDownLatch(2)
        val cancelled = CountDownLatch(2)
        val server = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            val profile = r.tag(RequestOwner::class.java)!!.profile
            when {
                r.url == request.url -> r.modelResponse(listing.encodeToByteArray())
                profile == "second" -> r.modelResponse(bytes)
                else -> {
                    blocked.countDown()
                    while (!chain.call().isCanceled()) Thread.sleep(5)
                    cancelled.countDown()
                    throw IOException("Cancelled LAN request")
                }
            }
        }.build()
        val upstream = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("modelscope.cn", chain.request().url.host)
            blocked.countDown()
            while (!chain.call().isCanceled()) Thread.sleep(5)
            cancelled.countDown()
            throw IOException("Cancelled public request")
        }.build()
        val download = ReaderModelDownload(server, {
            request.newBuilder().tag(RequestOwner::class.java, RequestOwner(owner.value)).build()
        }, upstream, profiles = owner)
        val manager = ReaderModelManager(this, temporary.root, download, manifests = manifests)
        manager.installs.values.forEach { it.start() }
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
        } finally {
            owner.value = "second"
            manager.cancelDownloads()
        }
        val translation = manager.installs.getValue(pack)
        translation.start()
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
        translation.awaitStatus(ReaderModelStatus.Ready)
        assertEquals(ReaderModelStatus.Paused, manager.installs.getValue(ReaderModelPack.Speech).state.value.status)
        assertArrayEquals(bytes, manager.readyDirectory(pack)!!.resolve(name).readBytes())
    }

    @Test fun passiveSessionExpiryInterruptsTheCatalogRequest() = runBlocking {
        val owner = MutableStateFlow<String?>("first")
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val server = OkHttpClient.Builder().addInterceptor { chain ->
            entered.countDown()
            while (!chain.call().isCanceled()) Thread.sleep(5)
            cancelled.countDown()
            throw IOException("Expired")
        }.build()
        val download = ReaderModelDownload(server, {
            request.newBuilder().tag(RequestOwner::class.java, RequestOwner(owner.value)).build()
        }, profiles = owner)
        val manager = ReaderModelManager(this, temporary.root, download)
        val install = manager.installs.getValue(pack)
        install.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            owner.value = null
            install.awaitStatus(ReaderModelStatus.Paused)
            assertEquals(0L, cancelled.count)
        } finally {
            manager.cancelDownloads()
        }
    }

    @Test fun staleCatalogCannotStartDownloadsEvenBeforeTheSwitchObserverRuns() = runBlocking {
        val owner = MutableStateFlow<String?>("first")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("first", chain.request().tag(RequestOwner::class.java)!!.profile)
            owner.value = "second"
            chain.request().modelResponse(byteArrayOf(), 404)
        }.build()
        val download = ReaderModelDownload(client, {
            request.newBuilder().tag(RequestOwner::class.java, RequestOwner(owner.value)).build()
        }, client, profiles = owner)
        val manager = ReaderModelManager(this, temporary.root, download)
        val install = manager.installs.getValue(pack)
        install.start()
        install.awaitStatus(ReaderModelStatus.Paused)
        assertFalse(File(temporary.root, pack.id).exists())
    }

    @Test fun directModelScopeSkipsCatalogEvenWhenOfflineOrDisconnected() = runBlocking {
        val hosts = mutableListOf<String>()
        val server = OkHttpClient.Builder().addInterceptor { error("Server must not be queried") }.build()
        val upstream = OkHttpClient.Builder().addInterceptor { chain ->
            hosts += chain.request().url.host
            chain.request().modelResponse(bytes)
        }.build()
        val manager = ReaderModelManager(this, temporary.root, ReaderModelDownload(server, { null }, upstream), manifests = manifests)
        manager.setDownloadSource(ReaderModelDownloadSource.ModelScope)
        val install = manager.installs.getValue(pack)
        install.start()
        install.awaitStatus(ReaderModelStatus.Ready)
        assertEquals(listOf("modelscope.cn"), hosts)
        assertArrayEquals(bytes, manager.readyDirectory(pack)!!.resolve(name).readBytes())
    }

    @Test fun directHuggingFaceSkipsCatalogAndUsesOnlyHuggingFace() = runBlocking {
        val hosts = mutableListOf<String>()
        val server = OkHttpClient.Builder().addInterceptor { error("Server must not be queried") }.build()
        val upstream = OkHttpClient.Builder().addInterceptor { chain ->
            hosts += chain.request().url.host
            chain.request().modelResponse(bytes)
        }.build()
        val manager = ReaderModelManager(this, temporary.root, ReaderModelDownload(server, { null }, upstream), manifests = manifests)
        manager.setDownloadSource(ReaderModelDownloadSource.HuggingFace)
        val install = manager.installs.getValue(pack)
        install.start()
        install.awaitStatus(ReaderModelStatus.Ready)
        assertEquals(listOf("huggingface.co"), hosts)
        assertArrayEquals(bytes, manager.readyDirectory(pack)!!.resolve(name).readBytes())
    }

    @Test fun serverOnlyNeverHitsPublicMirrorsAndReportsNotCachedOrCatalogError() = runBlocking {
        val upstream = OkHttpClient.Builder().addInterceptor { error("Unexpected public traffic") }.build()
        val uncachedServer = OkHttpClient.Builder().addInterceptor { chain ->
            chain.request().modelResponse(modelListing(mapOf(name to bytes), cached = false).encodeToByteArray())
        }.build()
        val uncachedManager = ReaderModelManager(
            this, temporary.newFolder(), ReaderModelDownload(uncachedServer, { request }, upstream), manifests = manifests,
        )
        uncachedManager.setDownloadSource(ReaderModelDownloadSource.ServerOnly)
        val uncachedInstall = uncachedManager.installs.getValue(pack)
        uncachedInstall.start()
        assertEquals(ReaderModelError.NotCached, uncachedInstall.awaitStatus(ReaderModelStatus.Failed).error)

        val unreachableServer = OkHttpClient.Builder().addInterceptor { throw IOException("off-LAN") }.build()
        val offlineManager = ReaderModelManager(
            this, temporary.newFolder(), ReaderModelDownload(unreachableServer, { request }, upstream), manifests = manifests,
        )
        offlineManager.setDownloadSource(ReaderModelDownloadSource.ServerOnly)
        val offlineInstall = offlineManager.installs.getValue(pack)
        offlineInstall.start()
        assertEquals(ReaderModelError.Catalog, offlineInstall.awaitStatus(ReaderModelStatus.Failed).error)
    }

    @Test fun autoFallsBackToPublicMirrorsWhenCatalogIsUnreachable() = runBlocking {
        val hosts = mutableListOf<String>()
        val server = OkHttpClient.Builder().addInterceptor { throw IOException("off-LAN") }.build()
        val upstream = OkHttpClient.Builder().addInterceptor { chain ->
            hosts += chain.request().url.host
            if (chain.request().url.host == "modelscope.cn") chain.request().modelResponse(byteArrayOf(), 503)
            else chain.request().modelResponse(bytes)
        }.build()
        val manager = ReaderModelManager(this, temporary.root, ReaderModelDownload(server, { request }, upstream), manifests = manifests)
        val install = manager.installs.getValue(pack)
        install.start()
        install.awaitStatus(ReaderModelStatus.Ready)
        assertEquals(listOf("modelscope.cn", "huggingface.co"), hosts)
    }

    @Test fun pauseSwitchSourceAndResumeContinuesPartialFile() = runBlocking {
        val entered = CountDownLatch(1)
        val hosts = mutableListOf<String>()
        val server = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            hosts += r.url.host
            if (r.url == request.url) r.modelResponse(listing.encodeToByteArray())
            else {
                entered.countDown()
                r.modelResponse(bytes.copyOf(5))
            }
        }.build()
        val upstream = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            hosts += r.url.host
            assertEquals("bytes=5-", r.header("Range"))
            r.modelResponse(bytes.copyOfRange(5, bytes.size), 206, "bytes 5-${bytes.lastIndex}/${bytes.size}")
        }.build()
        val manager = ReaderModelManager(this, temporary.root, ReaderModelDownload(server, { request }, upstream), manifests = manifests)
        val install = manager.installs.getValue(pack)
        val part = temporary.root.resolve(pack.id).resolve(pack.version).resolve("$name.part")
        part.parentFile!!.mkdirs()
        part.writeBytes(bytes.copyOf(5))
        manager.setDownloadSource(ReaderModelDownloadSource.HuggingFace)
        install.start()
        install.awaitStatus(ReaderModelStatus.Ready)
        assertEquals(listOf("huggingface.co"), hosts)
        assertArrayEquals(bytes, manager.readyDirectory(pack)!!.resolve(name).readBytes())
    }

    @Test fun removeInvokesReleaseCallbackBeforeDeletingModelFiles() = runBlocking {
        val dir = temporary.root.resolve(pack.id).resolve(pack.version).apply { mkdirs() }
        val file = dir.resolve(name).apply { writeBytes(bytes) }
        val callbackCalls = AtomicInteger(0)
        var existedDuringRelease = false
        val manager = ReaderModelManager(
            this, temporary.root, ReaderModelDownload(OkHttpClient(), { null }), manifests = manifests,
            onBeforeRemove = { released ->
                assertEquals(pack, released)
                existedDuringRelease = file.isFile
                callbackCalls.incrementAndGet()
            },
        )
        val install = manager.installs.getValue(pack)
        assertEquals(dir, install.readyDirectory())
        install.remove()
        install.awaitStatus(ReaderModelStatus.Missing)
        assertEquals(1, callbackCalls.get())
        assertTrue(existedDuringRelease)
        assertFalse(file.exists())
    }
}
