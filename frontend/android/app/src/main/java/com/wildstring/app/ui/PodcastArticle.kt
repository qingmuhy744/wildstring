package com.wildstring.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.view.View
import android.widget.TextView
import com.wildstring.app.ui.designsystem.WildStringMotion
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.text.HtmlCompat
import androidx.core.view.doOnLayout
import com.wildstring.app.R
import com.wildstring.app.data.PodcastTimestamp
import com.wildstring.app.data.podcastArtworkUrl
import com.wildstring.app.data.podcastTimestamps
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** RSS is untrusted content. Render text formatting only; never execute a page or load its images. */
internal fun buildPodcastArticleText(raw: String, durationMs: Long, onSeek: ((Long) -> Unit)?): Spanned {
    val source = raw.replace(Regex("<(script|style)\\b[^>]*>[\\s\\S]*?</\\1\\s*>", RegexOption.IGNORE_CASE), "")
    val rich = Regex("</?[a-z][^>]*>", RegexOption.IGNORE_CASE).containsMatchIn(source)
    val text = SpannableStringBuilder(if (rich) HtmlCompat.fromHtml(source, HtmlCompat.FROM_HTML_MODE_COMPACT) else source)
    val links = text.getSpans(0, text.length, URLSpan::class.java).map { span ->
        Triple(text.getSpanStart(span), text.getSpanEnd(span), span.url).also { text.removeSpan(span) }
    }
    links.forEach { (start, end, url) ->
        if (podcastArtworkUrl(url) != null) text.setSpan(object : ClickableSpan() {
            override fun onClick(widget: View) {
                try {
                    widget.context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: ActivityNotFoundException) { /* The device has no browser. */ }
            }
        }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    if (onSeek != null) podcastTimestamps(text, durationMs).forEach { timestamp ->
        // A timestamp-only hyperlink is a chapter. Keep other links (including URLs with ports) intact.
        val overlap = links.filter { it.first < timestamp.end && it.second > timestamp.start }
        if (overlap.any { text.subSequence(it.first, it.second).toString().trim().trim('[', ']') != text.subSequence(timestamp.start, timestamp.end).toString() }) return@forEach
        text.getSpans(timestamp.start, timestamp.end, ClickableSpan::class.java).forEach(text::removeSpan)
        text.setSpan(timestamp, timestamp.start, timestamp.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(object : ClickableSpan() {
            override fun onClick(widget: View) = onSeek(timestamp.positionMs)
        }, timestamp.start, timestamp.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return text
}

/** Reuse the accepted chapter links, excluding dates or time-like text inside reference links. */
internal fun Spanned.podcastSections(): List<PodcastTimestamp> {
    val markers = getSpans(0, length, PodcastTimestamp::class.java).sortedBy { it.start }
    return markers.mapIndexed { index, marker ->
        val next = markers.getOrNull(index + 1)?.start ?: length
        val end = indexOf('\n', marker.end).takeIf { it >= 0 } ?: length
        marker.copy(end = minOf(next, end))
    }.sortedBy { it.positionMs }
}

@Composable
internal fun PodcastArticleViewport(
    scroll: ScrollState,
    motionAllowed: Boolean,
    content: @Composable (Modifier, (Layout?, IntRange?) -> Unit) -> Unit,
) {
    var viewportY by remember { mutableIntStateOf(0) }
    var textY by remember { mutableIntStateOf(0) }
    var textLayout by remember { mutableStateOf<Layout?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    var section by remember { mutableStateOf<IntRange?>(null) }
    val scope = rememberCoroutineScope()
    val outside by remember(scroll) {
        derivedStateOf {
            val lines = section ?: return@derivedStateOf false
            val top = scroll.value - textY
            scroll.viewportSize > 0 && (lines.last < top || lines.first >= top + scroll.viewportSize)
        }
    }
    Box(Modifier.fillMaxSize().padding(16.dp).onGloballyPositioned { viewportY = it.positionInRoot().y.roundToInt() }) {
        Column(
            Modifier.fillMaxSize().drawWithContent {
                // Stop at the last complete line, including after a resize or a section jump.
                val layout = textLayout
                val top = scroll.value - textY
                val edge = size.height.roundToInt() - if (outside) 64.dp.roundToPx() else 0
                val bottom = top + edge
                val cut = if (layout != null && bottom in 1 until layout.height) {
                    bottom - layout.getLineTop(layout.getLineForVertical(bottom))
                } else 0
                clipRect(bottom = (edge - cut).coerceAtLeast(0).toFloat()) { this@drawWithContent.drawContent() }
            }.verticalScroll(scroll, overscrollEffect = null).testTag("podcast-article"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val body = Modifier.fillMaxWidth().onGloballyPositioned {
                // Use content coordinates, so a scroll alone never changes the target.
                textY = it.positionInRoot().y.roundToInt() - viewportY + scroll.value
            }.drawWithContent {
                section?.let {
                    val x = 1.5.dp.toPx()
                    drawLine(accent, Offset(x, it.first.toFloat()), Offset(x, it.last + 1f), 3.dp.toPx())
                }
                drawContent()
            }.padding(start = 10.dp)
            content(body) { layout, lines ->
                textLayout = layout
                section = lines
            }
        }
        if (outside) FilledTonalButton(
            onClick = tactile {
                val first = section?.first ?: 0
                // Keep the title visible when returning to the opening paragraph.
                val target = if (first == 0 && textY < scroll.viewportSize) 0
                    else textY + first - scroll.viewportSize / 4
                scope.launch {
                    if (motionAllowed) scroll.animateScrollTo(target.coerceIn(0, scroll.maxValue), WildStringMotion.stage)
                    else scroll.scrollTo(target)
                }
            },
            modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp)
                .heightIn(min = 48.dp).testTag("podcast-jump-section"),
        ) { Text(stringResource(R.string.pod_player_jump_section)) }
    }
}

@Composable
internal fun PodcastArticleText(
    raw: String, modifier: Modifier = Modifier, durationMs: Long = 0,
    positionMs: () -> Long = { -1L }, onSectionBounds: ((Layout?, IntRange?) -> Unit)? = null,
    onSeek: ((Long) -> Unit)? = null,
) {
    val latestSeek = rememberUpdatedState(onSeek)
    val text = remember(raw, durationMs, onSeek != null) {
        buildPodcastArticleText(raw, durationMs, if (onSeek == null) null else { time -> latestSeek.value?.invoke(time) })
    }
    val sections = remember(text) { text.podcastSections() }
    val position by rememberUpdatedState(positionMs)
    val active by remember(sections) {
        derivedStateOf {
            if (sections.isEmpty()) return@derivedStateOf null
            val time = position()
            sections.lastOrNull { it.positionMs <= time }
        }
    }
    val foreground = MaterialTheme.colorScheme.onSurface.toArgb()
    val link = MaterialTheme.colorScheme.tertiary.toArgb()
    if (onSectionBounds != null) DisposableEffect(Unit) {
        onDispose { onSectionBounds(null, null) }
    }
    // Leave space to read the final line under the floating return action.
    val body = if (sections.isEmpty()) modifier else modifier.padding(bottom = 64.dp)
    AndroidView(modifier = body, factory = { context ->
        TextView(context).apply {
            textSize = 17f
            fontFeatureSettings = "tnum"
            typeface = Typeface.create("serif", Typeface.NORMAL)
            setLineSpacing(0f, 1.4f)
            setPadding(0, 0, 0, 0)
            setTextIsSelectable(true)
            movementMethod = LinkMovementMethod.getInstance()
            linksClickable = true
        }
    }, update = { view ->
        if (view.tag !== text) {
            view.setText(text, TextView.BufferType.SPANNABLE)
            view.tag = text
        }
        view.setTextColor(foreground)
        view.setLinkTextColor(link)
        val range = active
        if (onSectionBounds != null) view.doOnLayout {
            val layout = view.layout ?: return@doOnLayout
            onSectionBounds(layout, range?.let {
                layout.getLineTop(layout.getLineForOffset(it.start)) until
                    layout.getLineBottom(layout.getLineForOffset(it.end - 1))
            })
        }
    })
}
