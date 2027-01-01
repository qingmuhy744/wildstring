package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildProgressBar
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.FilterPill
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.HttpException

internal class PdfAsk {
    var image by mutableStateOf(false)
    var area by mutableStateOf<Rect?>(null)
}

internal class PdfExcerpt(val selection: JsonObject, val text: String, val bitmap: Bitmap?)

@Composable
internal fun RowScope.PdfAskTools(ask: PdfAsk, cancel: () -> Unit) {
    IconButton(cancel) { Icon(Icons.Default.Close, stringResource(R.string.cancel)) }
    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (image in listOf(false, true)) {
            FilterPill(
                stringResource(if (image) R.string.pdf_box_image else R.string.pdf_box_text),
                ask.image == image, { ask.image = image },
                Modifier.testTag(if (image) "pdf-box-image" else "pdf-box-text"),
            )
        }
    }
    TextButton({ ask.area = Rect(0f, 0f, 1f, 1f) }, Modifier.testTag("pdf-ask-page")) {
        Text(stringResource(R.string.pdf_ask_page))
    }
}

@Composable
internal fun rememberPdfAskPanel(
    vm: MusicViewModel, book: String, edition: BookManifest, page: Int,
    path: String, owner: RequestOwner, ask: PdfAsk, area: Rect,
): @Composable () -> Unit {
    var preview by remember(area) { mutableStateOf<PdfExcerpt?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var denied by remember { mutableStateOf(false) }
    LaunchedEffect(area, retry) {
        error = null
        val selection = jsonBody("left" to area.left, "top" to area.top, "right" to area.right,
            "bottom" to area.bottom, "image" to ask.image)
        val api = vm.repository.api()
        try {
            val text = if (ask.image) "" else api.pdfExcerpt("$path/excerpt", selection, owner).use { it.string() }
            val bitmap = if (text.isNotBlank()) null else {
                selection.addProperty("image", true)
                withContext(Dispatchers.IO) {
                    api.pdfExcerpt("$path/excerpt", selection, owner).use {
                        BitmapFactory.decodeStream(it.byteStream()) ?: throw IOException()
                    }
                }
            }
            preview = PdfExcerpt(selection, text, bitmap)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            denied = e is HttpException && e.code() in listOf(403, 404)
            error = friendlyError(e)
        }
    }
    val excerpt = preview
    if (error != null) return {
        Column {
            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            if (!denied) TextButton({ retry++ }) { Text(stringResource(R.string.books_retry)) }
        }
    }
    if (excerpt == null) return { WildProgressBar() }
    return rememberReadingCompanion(
        vm, ReadingQuestion(book, edition, page, 0, 0, null, excerpt), true,
        restart = { ask.area = null }, jump = { _, _, _ -> },
    )
}

@Composable
internal fun PdfExcerptPreview(excerpt: PdfExcerpt, enabled: Boolean, selectAgain: () -> Unit) {
    val bitmap = excerpt.bitmap
    var expanded by remember(excerpt) { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth()) {
            if (bitmap != null) {
                Image(bitmap.asImageBitmap(), stringResource(R.string.pdf_box_image),
                    Modifier.fillMaxWidth().heightIn(max = if (expanded) 440.dp else 116.dp)
                        .testTag("pdf-image-preview").clickable { expanded = !expanded })
            } else {
                Text(excerpt.text, Modifier.fillMaxWidth().testTag("pdf-text-preview")
                    .clickable { expanded = !expanded }.padding(10.dp),
                    maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.fillMaxWidth().padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(if (bitmap == null) R.string.pdf_share_text else R.string.pdf_share_image),
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(selectAgain, enabled = enabled, modifier = Modifier.testTag("pdf-reselect")) {
                    Text(stringResource(R.string.pdf_reselect))
                }
            }
        }
    }
}
