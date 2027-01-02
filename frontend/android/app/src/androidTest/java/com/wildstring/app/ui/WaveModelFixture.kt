package com.wildstring.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.wildstring.app.data.ReaderModelDownload
import com.wildstring.app.data.ReaderModelManager
import com.wildstring.app.data.ReaderModelPack
import com.wildstring.app.modelListing
import com.wildstring.app.modelManifests
import com.wildstring.app.modelResponse
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createTempDirectory
import okhttp3.OkHttpClient
import okhttp3.Request

/** Hold the second speech file until pause or cancel. All responses stay in memory. */
@Composable
internal fun WaveModelFixture(back: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val root = remember { createTempDirectory(context.cacheDir.toPath(), "wave-models").toFile() }
    val manager = remember {
        val (first, second) = ReaderModelPack.Speech.filenames
        val files = mapOf(first to ByteArray(1_000_000), second to ByteArray(1_500_000),
            ReaderModelPack.Translation.filenames.single() to ByteArray(1_000_000))
        val listing = modelListing(files).encodeToByteArray()
        val hold = AtomicBoolean(true)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val name = request.url.pathSegments.last()
            if (name == second && hold.getAndSet(false)) {
                while (!chain.call().isCanceled()) Thread.sleep(20)
                throw IOException("Fixture paused")
            }
            request.modelResponse(files[name] ?: listing)
        }.build()
        val download = ReaderModelDownload(client, {
            Request.Builder().url("https://fixture.invalid/api/v1/models/on-device").build()
        }, client)
        ReaderModelManager(scope, root, download, manifests = modelManifests(files))
    }
    DisposableEffect(manager) {
        val speech = manager.installs.getValue(ReaderModelPack.Speech)
        speech.start()
        onDispose {
            speech.pause()
            root.deleteRecursively()
        }
    }
    ReaderModelsPage(manager, nativeSupported = true, back = back)
}
