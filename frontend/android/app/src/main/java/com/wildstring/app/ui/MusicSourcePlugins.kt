package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import com.wildstring.app.R
import com.wildstring.app.AppLanguage
import androidx.compose.ui.res.stringResource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonObject
import com.wildstring.app.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.WildSlider
import com.wildstring.app.ui.designsystem.WildStringShapes

private data class CandidateQualitySummary(
    val label: String,
    val wordTimed: Boolean,
    val bilingual: Boolean,
    val romanized: Boolean,
    val synced: Boolean,
    val wordCoveragePct: Int,
    val translationCoveragePct: Int,
)

private fun candidateQualitySummary(candidate: JsonObject): CandidateQualitySummary {
    val lyrics = candidate.getAsJsonObject("normalized")
    val lines = lyrics?.objects("lines").orEmpty().filter { it.text("text").isNotBlank() }
    val count = lines.size.coerceAtLeast(1)
    val romanized = lines.any { it.text("romanization").isNotBlank() }
    val quality = candidate.get("quality")?.takeIf { it.isJsonObject }?.asJsonObject
    if (quality != null) {
        val wordCov = ((quality.get("word_coverage")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0) * 100).toInt()
        val transCov = ((quality.get("translation_coverage")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0) * 100).toInt()
        val level = quality.number("level").toInt()
        return CandidateQualitySummary(
            label = quality.text("label").ifBlank { AppLanguage.string(R.string.src_plugin_quality_unknown) },
            wordTimed = quality.flag("word_timed"),
            bilingual = quality.flag("bilingual"),
            romanized = romanized,
            synced = level >= 2,
            wordCoveragePct = wordCov,
            translationCoveragePct = transCov,
        )
    }
    val timedRatio = lines.count { it.get("time_ms")?.isJsonNull == false } / count.toDouble()
    val wordRatio = lines.count { it.objects("words").isNotEmpty() } / count.toDouble()
    val transRatio = lines.count { it.text("translation").isNotBlank() } / count.toDouble()
    val synced = lyrics?.text("kind") == "synced" && timedRatio >= 0.8
    val wordTimed = synced && wordRatio >= 0.8
    val bilingual = synced && transRatio >= 0.8
    val label = when {
        wordTimed && bilingual -> AppLanguage.string(R.string.src_plugin_quality_bilingual_word)
        wordTimed -> AppLanguage.string(R.string.src_plugin_quality_word)
        synced && bilingual -> AppLanguage.string(R.string.src_plugin_quality_bilingual_synced)
        synced -> AppLanguage.string(R.string.src_plugin_quality_synced)
        lines.isNotEmpty() -> AppLanguage.string(R.string.src_plugin_quality_static)
        else -> AppLanguage.string(R.string.src_plugin_quality_none)
    }
    return CandidateQualitySummary(
        label = label,
        wordTimed = wordTimed,
        bilingual = bilingual,
        romanized = romanized,
        synced = synced,
        wordCoveragePct = (wordRatio * 100).toInt(),
        translationCoveragePct = (transRatio * 100).toInt(),
    )
}

@Composable private fun LyricBadgePill(text: String, highlighted: Boolean = false) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (highlighted) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable internal fun OnlineLyricsPanel(vm: MusicViewModel, track: Track, applied: () -> Unit) {
    val action = remember { FeatureAction() }; val scope = rememberCoroutineScope(); val uriHandler = LocalUriHandler.current
    var result by remember { mutableStateOf<JsonObject?>(null) }; var selected by remember { mutableStateOf<JsonObject?>(null) }; var offset by remember { mutableStateOf("0") }
    var filterMode by remember { mutableStateOf("all") }
    var showWordSplits by remember { mutableStateOf(true) }
    val library = mapOf("library_id" to requireNotNull(track.libraryId))
    suspend fun load() { result = vm.repository.feature("manage/tracks/${track.id}/online-lyrics", query = library) }
    LaunchedEffect(track.id) { action.run { load() }; if (action.message == "\u5df2\u5b8c\u6210") action.message = null }
    val running = result?.objects("jobs")?.any { it.text("status") in listOf("queued", "running") } == true
    LaunchedEffect(running, track.id) { while (result?.objects("jobs")?.any { it.text("status") in listOf("queued", "running") } == true) { delay(2000); load() } }
    val allCandidates = result?.objects().orEmpty()
    val filteredCandidates = remember(allCandidates, filterMode) {
        allCandidates.filter { candidate ->
            val q = candidateQualitySummary(candidate)
            when (filterMode) {
                "word" -> q.wordTimed
                "bilingual" -> q.bilingual
                else -> true
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HorizontalDivider(); Text(stringResource(R.string.src_plugin_lyrics_candidates_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.src_plugin_lyrics_candidates_hint), style = MaterialTheme.typography.bodySmall)
        ActionStatus(action)
        FilledTonalButton({ scope.launch { action.run { vm.repository.feature("manage/tracks/${track.id}/online-lyrics", "POST", query = library); load() } } }, enabled = !action.busy && !running, shape = WildStringShapes.control, colors = tonalActionColors()) { Text(if (running) stringResource(R.string.src_plugin_searching_lyrics) else stringResource(R.string.src_plugin_find_online_lyrics)) }
        if (running) {
            WildProgressBar()
        }
        if (allCandidates.size > 1) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterPill(
                    stringResource(R.string.src_plugin_filter_all, allCandidates.size),
                    filterMode == "all", { filterMode = "all" },
                )
                FilterPill(
                    stringResource(R.string.src_plugin_filter_word, allCandidates.count { candidateQualitySummary(it).wordTimed }),
                    filterMode == "word", { filterMode = "word" },
                )
                FilterPill(
                    stringResource(R.string.src_plugin_filter_bilingual, allCandidates.count { candidateQualitySummary(it).bilingual }),
                    filterMode == "bilingual", { filterMode = "bilingual" },
                )
            }
        }
        filteredCandidates.forEach { candidate ->
            val match = candidate.getAsJsonObject("match"); val lyrics = candidate.getAsJsonObject("normalized")
            val q = candidateQualitySummary(candidate)
            val artists = match.getAsJsonArray("artists")?.mapNotNull { it?.asString }?.joinToString(" / ").orEmpty()
            val scorePct = ((match.get("score")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0) * 100).toInt()
            val diffMs = match.get("duration_difference_ms")?.takeIf { !it.isJsonNull }?.asLong
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LyricBadgePill(
                            text = if (q.wordTimed) stringResource(R.string.src_plugin_badge_word_pct, q.wordCoveragePct) else if (q.synced) stringResource(R.string.src_plugin_quality_synced) else stringResource(R.string.src_plugin_quality_static),
                            highlighted = q.wordTimed,
                        )
                        if (q.bilingual) LyricBadgePill(stringResource(R.string.src_plugin_badge_bilingual_pct, q.translationCoveragePct))
                        if (q.romanized) LyricBadgePill(stringResource(R.string.src_plugin_badge_romanized))
                        LyricBadgePill(lyrics.text("format").uppercase())
                    }
                    Text("${candidate.text("plugin_id")} · ${match.text("title")}", style = MaterialTheme.typography.titleSmall)
                    Text(
                        buildList {
                            if (artists.isNotBlank()) add(artists)
                            add(q.label)
                            add(stringResource(R.string.src_plugin_line_count, candidate.number("line_count").toInt()))
                            add(stringResource(R.string.src_plugin_match_score, scorePct))
                            if (diffMs != null) add(stringResource(R.string.src_plugin_duration_diff, String.format(java.util.Locale.US, "%.1f", diffMs / 1000.0)))
                        }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (match.flag("version_mismatch")) Text(stringResource(R.string.src_plugin_version_mismatch_warning), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({ uriHandler.openUri(candidate.text("source_url")) }, shape = WildStringShapes.control) { Text(stringResource(R.string.src_plugin_view_lyric_source)) }
                        FilledTonalButton({ selected = candidate; offset = "0" }, enabled = !action.busy, shape = WildStringShapes.control, colors = tonalActionColors()) { Text(stringResource(R.string.src_plugin_preview_and_select_lyrics)) }
                    }
                }
            }
        }
        result?.objects("jobs")?.firstOrNull()?.getAsJsonArray("warnings")?.forEach { Text(it.asString, style = MaterialTheme.typography.bodySmall) }
    }
    selected?.let { candidate ->
        val q = candidateQualitySummary(candidate)
        val lines = candidate.getAsJsonObject("normalized").objects("lines").take(100)
        val hasWords = lines.any { it.objects("words").isNotEmpty() }
        val state by vm.state.collectAsStateWithLifecycle()
        val position by vm.position.collectAsStateWithLifecycle()
        val isCurrentTrack = state.current?.id == track.id
        AlertDialog(onDismissRequest = { if (!action.busy) selected = null }, title = { Text(stringResource(R.string.src_plugin_confirm_use_lyric_title)) }, text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LyricBadgePill(q.label, highlighted = q.wordTimed)
                    if (q.wordTimed) LyricBadgePill(stringResource(R.string.src_plugin_word_coverage, q.wordCoveragePct))
                    if (q.bilingual) LyricBadgePill(stringResource(R.string.src_plugin_trans_coverage, q.translationCoveragePct))
                }
                Surface(shape = WildStringShapes.row, color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!isCurrentTrack) {
                                TextButton({ vm.play(listOf(track)) }) { Icon(Icons.Default.PlayArrow, null); Text(stringResource(R.string.src_plugin_play_to_audition)) }
                            } else {
                                TextButton(vm::toggle) { Icon(if (state.playing) Icons.Default.Pause else Icons.Default.PlayArrow, null); Text(if (state.playing) stringResource(R.string.src_plugin_audition_pause) else stringResource(R.string.src_plugin_audition_play)) }
                                Text(formatTime(position) + " / " + formatTime(track.durationMs), style = WildStringType.numeric(MaterialTheme.typography.bodySmall))
                            }
                        }
                        if (isCurrentTrack && track.durationMs > 0) {
                            WildSlider(
                                value = position.toFloat().coerceIn(0f, track.durationMs.toFloat()),
                                onValueChange = { vm.seek(it.toLong()) },
                                valueRange = 0f..track.durationMs.toFloat(),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
                if (hasWords) {
                    FilterPill(
                        stringResource(R.string.src_plugin_show_word_splits), showWordSplits,
                        { showWordSplits = !showWordSplits },
                    )
                }
                Text(lines.joinToString("\n\n") { line ->
                    val timePrefix = line.get("time_ms")?.takeIf { !it.isJsonNull }?.asLong?.let { ms ->
                        String.format(java.util.Locale.US, "[%02d:%05.2f] ", ms / 60000, (ms % 60000) / 1000.0)
                    }.orEmpty()
                    val words = line.objects("words")
                    val mainText = if (hasWords && showWordSplits && words.isNotEmpty()) {
                        words.joinToString(" ") { w ->
                            val start = w.get("start_ms")?.takeIf { !it.isJsonNull }?.asLong
                            if (start != null) "${w.text("text")}⟨${String.format(java.util.Locale.US, "%.2fs", start / 1000.0)}⟩" else w.text("text")
                        }
                    } else {
                        line.text("text")
                    }
                    listOf(timePrefix + mainText, line.text("translation"), line.text("romanization")).filter { it.isNotBlank() }.joinToString("\n")
                })
                OutlinedTextField(offset, { offset = it }, label = { Text(stringResource(R.string.src_plugin_offset_label)) })
                ActionStatus(action)
            }
        }, confirmButton = { TextButton({ scope.launch { action.run {
            vm.repository.feature("manage/lyric-candidates/${candidate.text("id")}/apply", "POST", jsonBody("version" to candidate.number("lyrics_version"), "file_version" to candidate.text("file_version"), "offset_ms" to (offset.toIntOrNull() ?: 0)), query = library)
            selected = null; load(); applied(); vm.refreshLyrics(); action.message = AppLanguage.string(R.string.src_plugin_lyric_saved_notice)
        } } }, enabled = !action.busy && offset.toIntOrNull() in -60000..60000) { Text(stringResource(R.string.src_plugin_confirm_use_lyric)) } }, dismissButton = { TextButton({ selected = null }, enabled = !action.busy) { Text(stringResource(R.string.src_plugin_cancel)) } })
    }
}
