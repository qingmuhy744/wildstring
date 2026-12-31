package com.wildstring.app.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import com.wildstring.app.R
import com.wildstring.app.data.BookBlock
import com.wildstring.app.data.FontDownloadState
import com.wildstring.app.data.ReaderFont
import com.wildstring.app.data.ReaderFontsUiState
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSpacing

internal data class ReaderTypography(
    val size: Int = 18,
    val serif: Boolean = true,
    val leading: Int = 17,
    val gap: Int = 5,
    val indent: Int = 2,
    val margin: Int = 24,
    val fontId: String? = null,
) {
    fun style(block: BookBlock, offset: Int = 0, customFont: FontFamily? = null): TextStyle {
        val title = block.tag.startsWith("h")
        val paragraph = block.tag == "p" && offset == 0 && block.text.firstOrNull()?.isWhitespace() == false
        val family = if (fontId != null && customFont != null) customFont else if (serif) FontFamily.Serif else FontFamily.SansSerif
        return TextStyle(
            fontFamily = family,
            fontSize = if (title) (size * 1.3f).sp else size.sp,
            fontWeight = if (title) FontWeight.SemiBold else FontWeight.Normal,
            lineHeight = if (title) (size * 1.9f).sp else (size * leading / 10f).sp,
            textIndent = if (paragraph) TextIndent(firstLine = indent.em) else TextIndent.None,
        )
    }

    fun save(prefs: SharedPreferences) {
        prefs.edit {
            putInt("size", size)
            putBoolean("serif", serif)
            putInt("leading", leading)
            putInt("gap", gap)
            putInt("indent", indent)
            putInt("margin", margin)
            if (fontId != null) putString("font_id", fontId) else remove("font_id")
        }
    }

    companion object {
        fun load(prefs: SharedPreferences) = ReaderTypography().run {
            copy(
                size = prefs.getInt("size", size), serif = prefs.getBoolean("serif", serif),
                leading = prefs.getInt("leading", leading), gap = prefs.getInt("gap", gap),
                indent = prefs.getInt("indent", indent), margin = prefs.getInt("margin", margin),
                fontId = prefs.getString("font_id", null)?.takeIf { it.isNotBlank() },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderSettings(
    type: ReaderTypography,
    paperPicker: @Composable () -> Unit,
    fontsState: ReaderFontsUiState = ReaderFontsUiState(),
    onSelectCustomFont: (ReaderFont) -> Unit = {},
    onUploadFont: (() -> Unit)? = null,
    onRetryFont: (ReaderFont) -> Unit = {},
    change: (ReaderTypography) -> Unit,
) {
    Column(
        Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group),
    ) {
        ReaderSettingsCard(R.string.reader_paper_heading) { paperPicker() }
        ReaderSettingsCard(R.string.books_font) {
            val activeCustomFont = type.fontId != null && fontsState.items.any { it.id == type.fontId }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                listOf(true, false).forEach { serif ->
                    val active = !activeCustomFont && type.serif == serif
                    TextButton(
                        onClick = { change(type.copy(serif = serif, fontId = null)) },
                        modifier = Modifier.semantics { selected = active },
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            contentColor = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    ) {
                        Text(stringResource(if (serif) R.string.books_font_serif else R.string.books_font_sans),
                            fontFamily = if (serif) FontFamily.Serif else FontFamily.SansSerif)
                    }
                }
            }
            if (fontsState.items.isNotEmpty() || (fontsState.canManage && onUploadFont != null)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    fontsState.items.forEach { font ->
                        val active = type.fontId == font.id
                        val dl = fontsState.downloads[font.id] ?: FontDownloadState.NotDownloaded
                        FilterChip(
                            selected = active,
                            onClick = {
                                if (dl is FontDownloadState.Failed) onRetryFont(font)
                                onSelectCustomFont(font)
                            },
                            label = {
                                val suffix = when (dl) {
                                    FontDownloadState.Downloading -> " · ${stringResource(R.string.reader_fonts_downloading)}"
                                    is FontDownloadState.Failed -> " · ${stringResource(R.string.reader_fonts_failed)}"
                                    else -> ""
                                }
                                Text(
                                    font.name + suffix,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontFamily = fontsState.loadedFamilies[font.id] ?: FontFamily.Default,
                                )
                            },
                        )
                    }
                    if (fontsState.canManage && onUploadFont != null) {
                        OutlinedButton(onClick = onUploadFont, enabled = !fontsState.uploading) {
                            Text(stringResource(if (fontsState.uploading) R.string.reader_fonts_uploading else R.string.reader_fonts_upload))
                        }
                    }
                }
            }
            fontsState.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            ReaderStep(R.string.books_size, type.size.toString(), type.size, 14..24) { change(type.copy(size = it)) }
        }
        ReaderSettingsCard(R.string.reader_layout_heading) {
            ReaderStep(R.string.books_leading, "${type.leading / 10f}×", type.leading, 12..22) { change(type.copy(leading = it)) }
            ReaderStep(R.string.books_gap, stringResource(R.string.books_gap_value, type.gap / 10f), type.gap, 0..15) {
                change(type.copy(gap = it))
            }
            ReaderStep(R.string.books_indent, stringResource(R.string.books_indent_value, type.indent), type.indent, 0..2) {
                change(type.copy(indent = it))
            }
            val margins = listOf(16 to R.string.books_margin_small, 24 to R.string.books_margin_normal, 36 to R.string.books_margin_large)
            val index = margins.indexOfFirst { it.first == type.margin }
            ReaderStep(R.string.books_margin, stringResource(margins[index].second), index, margins.indices) {
                change(type.copy(margin = margins[it].first))
            }
        }
        OutlinedButton(onClick = { change(ReaderTypography()) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.books_type_reset))
        }
    }
}

@Composable
private fun ReaderSettingsCard(title: Int, content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = WildStringShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            Modifier.padding(WildStringSpacing.group),
            verticalArrangement = Arrangement.spacedBy(WildStringSpacing.inline),
        ) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}

@Composable
private fun ReaderStep(label: Int, value: String, index: Int, range: IntRange, change: (Int) -> Unit) {
    val name = stringResource(label)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        IconButton(onClick = { change(index - 1) }, enabled = index > range.first) {
            Icon(Icons.Default.Remove, stringResource(R.string.books_decrease, name))
        }
        Box(Modifier.widthIn(min = 72.dp), contentAlignment = Alignment.Center) {
            Text(value, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
        }
        IconButton(onClick = { change(index + 1) }, enabled = index < range.last) {
            Icon(Icons.Default.Add, stringResource(R.string.books_increase, name))
        }
    }
}

// Runs are contiguous in the book contract. Clip them to the current page
// using UTF-16 boundaries for Compose, keeping code points for saved anchors.
internal fun BookBlock.readerText(startUtf: Int = 0): AnnotatedString = buildAnnotatedString {
    append(text)
    var cursor = -startUtf
    for (run in runs.orEmpty()) {
        if (cursor >= length) break
        val start = cursor.coerceAtLeast(0)
        cursor += run.text.length
        if (cursor <= start || !(run.bold || run.italic || run.code)) continue
        addStyle(
            SpanStyle(
                fontWeight = if (run.bold) FontWeight.Bold else null,
                fontStyle = if (run.italic) FontStyle.Italic else null,
                fontFamily = if (run.code) FontFamily.Monospace else null,
            ),
            start, cursor.coerceAtMost(length),
        )
    }
}

internal data class BookSelection(val block: Int, val start: Int, val endBlock: Int, val end: Int, val text: String)

// SelectionState returns sliced AnnotatedStrings, without the source offsets.
// Keep source positions on composed text so repeated phrases are unambiguous.
internal fun AnnotatedString.Builder.markBookPositions(piece: PagePiece): Int {
    val text = piece.block.text
    addStringAnnotation("block", piece.block.index.toString(), 0, text.length)
    var offset = 0
    var count = 0
    while (offset < text.length) {
        val next = offset + Character.charCount(text.codePointAt(offset))
        addStringAnnotation("position", (piece.offset + count).toString(), offset, next)
        offset = next
        count++
    }
    return count
}

internal fun bookSelection(texts: List<AnnotatedString>): BookSelection? {
    val parts = texts.filter { it.isNotEmpty() }
    val first = parts.firstOrNull() ?: return null
    val last = parts.last()
    val text = parts.joinToString("\n") { it.text }
    if (text.isBlank() || text.codePointCount(0, text.length) > 8192) return null
    fun AnnotatedString.position(tag: String, index: Int = 0) =
        getStringAnnotations(tag, index, index + 1).first().item.toInt()
    return BookSelection(first.position("block"), first.position("position"),
        last.position("block"), last.position("position", last.lastIndex) + 1, text)
}
