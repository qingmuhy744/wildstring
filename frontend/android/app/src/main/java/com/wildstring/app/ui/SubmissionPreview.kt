package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Xml
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.WildSlider
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.net.URI
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser

@Composable
internal fun SubmissionPreview(repository: Repository, item: Submission, owner: RequestOwner) {
    // Build a same-server path from the submission, including any reverse proxy base path.
    val path = "api/v1/sharing/submissions/${item.id}/preview"
    if (item.previewUrl != "/$path") {
        ErrorMessage(stringResource(R.string.sharing_preview_failed), null)
        return
    }
    var failed by remember { mutableStateOf(false) }
    fun fail() {
        failed = true
    }
    val type = item.previewType?.substringBefore(';')
    val binary = if (item.kind == "book") type !in listOf("text/plain", "application/pdf", "application/epub+zip")
        else item.kind == "music" && type?.startsWith("audio/") != true && type != "video/mp4"
    when {
        failed -> ErrorMessage(stringResource(R.string.sharing_preview_failed)) { failed = false }
        binary -> {
            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            var saving by remember { mutableStateOf(false) }
            val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
                if (uri != null) scope.launch {
                    saving = true
                    try {
                        withContext(Dispatchers.IO) {
                            repository.api().submissionPreview(path, owner).use { body ->
                                checkNotNull(context.contentResolver.openOutputStream(uri)).use { body.byteStream().copyTo(it) }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        fail()
                    } finally {
                        saving = false
                    }
                }
            }
            TextButton({ create.launch(item.filename ?: item.title) }, enabled = !saving) {
                Text(stringResource(R.string.download_original))
            }
        }
        item.kind == "book" -> {
            var open by rememberSaveable(item.id) { mutableStateOf(false) }
            if (open) BookOriginal(repository, owner, item, path, ::fail)
            else TextButton({ open = true }, Modifier.testTag("submission-preview")) { Text(stringResource(R.string.view_original)) }
        }
        else -> SampleAudio(repository, owner, path, ::fail)
    }
}

// A review sample must never become a playable queue item or write listening progress.
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun SampleAudio(
    repository: Repository, owner: RequestOwner, path: String, fail: () -> Unit,
) {
    val context = LocalContext.current
    var playing by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    var duration by remember { mutableLongStateOf(0) }
    var position by remember { mutableLongStateOf(0) }
    val player = remember(owner, path) {
        val client = repository.client.newBuilder().apply {
            interceptors().add(0) { chain ->
                chain.proceed(chain.request().newBuilder().tag(RequestOwner::class.java, owner).build())
            }
        }.build()
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(client)))
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .build()
    }
    DisposableEffect(player) {
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = fail()
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) duration = player.duration
            }
        })
        player.setMediaItem(MediaItem.fromUri(repository.url(*path.split('/').toTypedArray())))
        onDispose { player.release() }
    }
    LifecycleResumeEffect(player) { onPauseOrDispose { player.pause() } }
    LaunchedEffect(playing) {
        while (playing) {
            position = player.currentPosition
            delay(500)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({
            if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) player.pause()
            else {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }
        }, Modifier.testTag("submission-listen")) {
            Icon(if (playing || buffering) Icons.Default.Pause else Icons.Default.PlayArrow, null)
            Text(stringResource(if (playing || buffering) R.string.pause else R.string.sharing_listen))
        }
        if (buffering) WildProgressBar(Modifier.weight(1f))
        else if (duration > 0) WildSlider(
            value = position.toFloat(), valueRange = 0f..duration.toFloat(),
            onValueChange = { position = it.toLong(); player.seekTo(position) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun BookOriginal(
    repository: Repository, owner: RequestOwner, item: Submission, path: String,
    fail: () -> Unit,
) {
    val cache = LocalContext.current.cacheDir
    var page by rememberSaveable { mutableIntStateOf(0) }
    var count by remember { mutableIntStateOf(0) }
    var text by remember { mutableStateOf<String?>(null) }
    var pdf by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(path, owner) {
        var original: File? = null
        try {
            val pages = withContext(Dispatchers.IO) {
                val file = File.createTempFile("review-", null, cache)
                original = file
                repository.api().submissionPreview(path, owner).use { body ->
                    file.outputStream().use { body.byteStream().copyTo(it) }
                }
                file.bookPages(item.previewType)
            }
            count = pages.size
            snapshotFlow { page }.collect { index ->
                text = null
                pdf = null
                if (pages.pdf) pdf = withContext(Dispatchers.IO) { renderPdf(checkNotNull(original), index) }
                else text = withContext(Dispatchers.IO) { pages.read(index) }
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            fail()
        } finally {
            original?.delete()
        }
    }
    if (count > 1) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ page-- }, enabled = page > 0) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.sharing_previous))
        }
        Text("${page + 1} / $count", style = WildStringType.numeric(MaterialTheme.typography.bodySmall))
        WildSlider(page.toFloat(), { page = it.toInt() }, Modifier.weight(1f), valueRange = 0f..(count - 1).toFloat())
        IconButton({ page++ }, enabled = page + 1 < count) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.sharing_next))
        }
    }
    if (text == null && pdf == null) WildProgressBar()
    text?.let { Text(it, Modifier.testTag("submission-text"), style = MaterialTheme.typography.bodyLarge) }
    pdf?.let { Image(it.asImageBitmap(), stringResource(R.string.sharing_page, page + 1),
        Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth) }
}

private class OriginalPages(val size: Int, val pdf: Boolean = false, val read: (Int) -> String = { "" })

private fun File.bookPages(type: String?): OriginalPages = when (type?.substringBefore(';')) {
    "application/pdf" -> ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { OriginalPages(it.pageCount, pdf = true) }
    }
    "text/plain" -> {
        // Count using a fixed buffer. Uploaded books can be larger than the app heap.
        val buffer = CharArray(3000)
        val bom = inputStream().use { (it.read() shl 8) or it.read() }
        val encodings = if (bom == 0xfffe || bom == 0xfeff) listOf(Charsets.UTF_16)
            else listOf(Charsets.UTF_8, charset("GB18030"), charset("Big5"))
        encodings.firstNotNullOf { encoding ->
            try {
                val chars = InputStreamReader(inputStream(), encoding.newDecoder()).buffered().use { reader ->
                    var count = 0
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        count += n
                    }
                    count
                }
                OriginalPages((chars + buffer.size - 1) / buffer.size) { index ->
                    bufferedReader(encoding).use { reader ->
                        reader.skip(index.toLong() * buffer.size)
                        String(buffer, 0, reader.read(buffer))
                    }
                }
            } catch (_: CharacterCodingException) {
                null
            }
        }
    }
    "application/epub+zip" -> {
        val spine = ZipFile(this).use { zip ->
            var root = ""
            zip.xmlElements("META-INF/container.xml") { if (name == "rootfile" && root.isEmpty()) root = getAttributeValue(null, "full-path") }
            val manifest = mutableMapOf<String, String>()
            val order = mutableListOf<String>()
            zip.xmlElements(root) {
                if (name == "item") manifest[getAttributeValue(null, "id")] = getAttributeValue(null, "href")
                if (name == "itemref") order += getAttributeValue(null, "idref")
            }
            val base = URI(null, null, "/$root", null)
            order.map { base.resolve(manifest.getValue(it).replace(" ", "%20")).path.removePrefix("/") }
        }
        OriginalPages(spine.size) { index ->
            ZipFile(this).use { zip ->
                val html = zip.getInputStream(zip.getEntry(spine[index])).bufferedReader().use { it.readText() }
                HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim().also { require(it.isNotBlank()) }
            }
        }
    }
    else -> error("Unsupported preview")
}

private fun ZipFile.xmlElements(path: String, visit: XmlPullParser.() -> Unit) {
    getInputStream(getEntry(path)).use { input ->
        val xml = Xml.newPullParser()
        xml.setInput(input, null)
        while (xml.next() != XmlPullParser.END_DOCUMENT) if (xml.eventType == XmlPullParser.START_TAG) xml.visit()
    }
}
