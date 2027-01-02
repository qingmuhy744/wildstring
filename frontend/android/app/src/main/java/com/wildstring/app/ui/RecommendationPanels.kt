@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonObject
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.SkeletonBlock
import com.wildstring.app.ui.designsystem.SkeletonLine
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing

internal val recommendationSourceLabels = linkedMapOf("personal" to R.string.recommendation_source_personal, "community" to R.string.recommendation_source_community,
    "discovery" to R.string.recommendation_source_discovery, "revisit" to R.string.recommendation_source_revisit,
    "apple_music_charts" to R.string.recommendation_source_apple_music,
    "listenbrainz_artists" to R.string.recommendation_source_listenbrainz,
    "lastfm_similar" to R.string.recommendation_source_lastfm_similar, "lastfm_charts" to R.string.recommendation_source_lastfm_charts, "lastfm_tags" to R.string.recommendation_source_lastfm_tags)
internal fun localizeDiscoveryTitle(title: String): String = when (title) {
    "曲库里的发现" -> AppLanguage.string(R.string.rec_panel_discover_title_library)
    "为你选的歌" -> AppLanguage.string(R.string.rec_panel_discover_title_for_you)
    "曲库中没有可推荐的歌曲" -> AppLanguage.string(R.string.rec_panel_discover_title_empty)
    else -> title
}
internal fun localizeRecommendationReason(reason: String): String = when (reason) {
    "来自你的收藏" -> AppLanguage.string(R.string.rec_panel_reason_favorite)
    "根据你之前的收听反馈" -> AppLanguage.string(R.string.rec_panel_reason_feedback)
    "来自你听过或收藏的艺人" -> AppLanguage.string(R.string.rec_panel_reason_artist)
    "重听曲库里的熟悉旋律" -> AppLanguage.string(R.string.rec_panel_reason_familiar)
    "探索曲库中尚未听过的歌曲", "探索本曲库中你尚未听过的歌曲" -> AppLanguage.string(R.string.rec_panel_reason_unplayed)
    "来自曲库用户近30天的实际收听热度" -> AppLanguage.string(R.string.rec_panel_reason_community_30d)
    "你已超过30天没有重听这首歌" -> AppLanguage.string(R.string.rec_panel_reason_revisit_30d)
    "这首歌登上了 Apple Music 地区榜单", "On the Apple Music regional charts" -> AppLanguage.string(R.string.rec_panel_reason_apple_music)
    "ListenBrainz 找到了与你常听或收藏的艺人相似的艺人", "ListenBrainz found an artist similar to one you play or like" -> AppLanguage.string(R.string.rec_panel_reason_listenbrainz)
    "Last.fm 公共来源中找到与本库标题、艺人一致的歌曲" -> AppLanguage.string(R.string.rec_panel_reason_lastfm_public)
    "根据你听过或收藏歌曲的 Last.fm 相似关系，在本地曲库找到" -> AppLanguage.string(R.string.rec_panel_reason_lastfm_similar)
    "从本地曲库中选取", "本地探索", "本地检索" -> ""
    else -> reason
}
@Composable internal fun recommendationSource(id: String, labels: Map<String, Int> = recommendationSourceLabels): String =
    labels[id]?.let { stringResource(it) } ?: if (id == "ai") "AI" else id
internal fun recommendationIssue(code: String): String = when {
    code == "provider_disabled" -> AppLanguage.string(R.string.rec_provider_disabled)
    code == "musicbrainz_disabled" -> AppLanguage.string(R.string.rec_musicbrainz_disabled)
    code == "musicbrainz_no_match" -> AppLanguage.string(R.string.rec_artist_unknown)
    code == "listenbrainz_empty_seed" -> AppLanguage.string(R.string.rec_no_artist)
    code == "source_call_budget_exhausted" -> AppLanguage.string(R.string.rec_source_budget)
    code == "ai_daily_limit_exhausted" -> AppLanguage.string(R.string.ai_limit_reached)
    code.contains("budget") -> AppLanguage.string(R.string.rec_panel_issue_budget)
    code.contains("connection") || code.contains("not_found") -> AppLanguage.string(R.string.rec_panel_issue_connection)
    code.contains("unavailable") || code.contains("failed") || code.contains("timeout") -> AppLanguage.string(R.string.rec_panel_issue_unavailable)
    code.contains("disabled") || code.contains("not_configured") -> AppLanguage.string(R.string.rec_panel_issue_disabled)
    code.contains("empty") || code.contains("no_match") -> AppLanguage.string(R.string.rec_panel_issue_empty)
    else -> AppLanguage.string(R.string.rec_panel_issue_default)
}

@Composable internal fun RecommendationWarning.description(labels: Map<String, Int>): String {
    val name = when (if (source == "apple_music_charts") region else null) {
        "cn" -> stringResource(R.string.rec_apple_cn)
        "hk" -> stringResource(R.string.rec_apple_hk)
        "tw" -> stringResource(R.string.rec_apple_tw)
        else -> recommendationSource(source, labels)
    }
    val issue = recommendationIssue(code)
    return if (source == "ai" && code.contains("budget")) issue else "$name：$issue"
}

@Composable private fun RecommendationEvidence(statuses: List<RecommendationSourceStatus>, warnings: List<RecommendationWarning>, degraded: Boolean, engine: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (engine.startsWith("ai")) stringResource(R.string.rec_panel_evidence_engine_ai) else stringResource(R.string.rec_panel_evidence_engine_local), style = MaterialTheme.typography.labelMedium)
        statuses.filter { it.status != "disabled" }.forEach { source ->
            val status = when (source.status) { "ok" -> stringResource(R.string.rec_panel_evidence_status_matched, source.matched); "empty" -> stringResource(R.string.rec_panel_evidence_status_empty); else -> stringResource(R.string.rec_panel_evidence_status_unavailable) }
            Text("${recommendationSource(source.id)} · $status${if (source.cached) stringResource(R.string.rec_panel_evidence_cached_suffix) else ""}", style = WildStringType.numeric(MaterialTheme.typography.bodySmall))
        }
        if (degraded && warnings.isEmpty()) Text(stringResource(R.string.rec_panel_evidence_degraded_hint), style = MaterialTheme.typography.bodySmall)
        warnings.distinct().forEach { Text(it.description(recommendationSourceLabels), style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable internal fun DailyPanel(vm: MusicViewModel, subpage: String?, show: (String?) -> Unit, openPlayer: () -> Unit, openQueue: () -> Unit) {
    val current by vm.state.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    val scope = rememberCoroutineScope(); val action = remember { FeatureAction() }
    val dailyState by vm.daily.collectAsStateWithLifecycle()
    val owner = vm.repository.session.cacheScope()
    val batch = dailyState.takeIf { it.owner == owner }
    val daily = batch?.batch
    val noAccess = current.librariesSupported && current.libraries.none { it.displayed }
    val loading = batch?.busy != false && !noAccess
    val showSkeleton = delayedSkeleton(loading && daily == null)
    var preferences by remember { mutableStateOf<RecommendationPreferences?>(null) }
    val connections = LocalAssistantModels.current
    var connectionsError by remember { mutableStateOf<String?>(null) }
    var settings by remember { mutableStateOf(false) }
    var rejected by remember { mutableStateOf(setOf<String>()) }
    var evidence by remember { mutableStateOf(false) }
    var panelMenu by remember { mutableStateOf(false) }
    var trackMenu by remember { mutableStateOf<String?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var playlistTracks by remember { mutableStateOf<List<Track>?>(null) }
    var lyricTrack by remember { mutableStateOf<Track?>(null) }
    LaunchedEffect(owner) { vm.loadDaily() }
    // The discovery settings can change the same preference record.
    LaunchedEffect(owner, subpage == "external") {
        if (subpage == "external") return@LaunchedEffect
        try {
            preferences = vm.repository.api().recommendationPreferences()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            connectionsError = friendlyError(error)
        }
    }
    val list = rememberLazyListState()
    if (subpage != null) {
        BackHandler { show(null) }
        if (subpage == "rankings") RankingsPanel(vm) else ExternalMusicPanel(vm)
        return
    }
    val entries = daily?.items.orEmpty().filter { it.track.id !in rejected }
    val selectedTracks = entries.map { it.track }.filter { it.id in selectedIds }
    fun endSelection() { selecting = false; selectedIds = emptySet() }
    // Long press starts a selection; clearing the last pick leaves it.
    fun selectTrack(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
        selecting = selectedIds.isNotEmpty()
    }
    fun enqueue(tracks: List<Track>, next: Boolean = false) {
        val submitted = selectedIds
        vm.addToQueue(tracks, next) { added ->
            action.message = if (added) {
                if (selectedIds == submitted) endSelection()
                resources.getString(if (next) R.string.daily_queued_next else R.string.daily_queued, tracks.size)
            } else resources.getString(R.string.daily_queue_failed)
        }
    }
    BackHandler(enabled = selecting) { endSelection() }
    LaunchedEffect(batch?.generation, current.libraries) {
        rejected = emptySet()
        endSelection()
        trackMenu = null
        playlistTracks = null
        lyricTrack = null
    }
    val recommendations: LazyListScope.(Boolean) -> Unit = { columns ->
        item {
            val actions: @Composable () -> Unit = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Button({ vm.playDaily(entries) }, Modifier.testTag("daily-play"), enabled = entries.isNotEmpty()) {
                        Icon(Icons.Default.PlayArrow, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.play_all))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalIconButton({ action.message = null; vm.loadDaily(refresh = true) },
                            Modifier.testTag("daily-refresh"), enabled = !noAccess && !loading && !action.busy) { Icon(Icons.Default.Refresh, stringResource(R.string.daily_refresh)) }
                        FilledTonalIconButton({ scope.launch { action.run {
                            saveRecommendations(vm, resources.getString(R.string.daily_playlist_name, daily?.date.orEmpty()), entries); action.message = resources.getString(R.string.daily_saved)
                        } } }, Modifier.testTag("daily-save"), enabled = !action.busy && entries.isNotEmpty()) { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.daily_save)) }
                    }
                }
            }
            Surface(Modifier.fillMaxWidth().padding(bottom = 12.dp), shape = WildStringShapes.panel, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        DailyCoverMosaic(vm, entries.take(4).map { it.track })
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(dailyDate(daily?.date), style = WildStringType.numeric(MaterialTheme.typography.titleLarge), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sources = daily?.sourceStatus.orEmpty().filter { it.status == "ok" && it.matched > 0 }.take(2).map { recommendationSource(it.id) }
                            Text((listOf(stringResource(R.string.daily_summary, entries.size)) + sources).joinToString(" · "),
                                Modifier.testTag("daily-summary"), style = WildStringType.numeric(MaterialTheme.typography.bodyMedium), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (columns) actions()
                        Box {
                            IconButton({ panelMenu = true }, Modifier.testTag("daily-more-actions")) { Icon(Icons.Default.MoreVert, stringResource(R.string.daily_more)) }
                            DropdownMenu(panelMenu, { panelMenu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.recommendation_settings)) }, leadingIcon = { Icon(Icons.Default.Tune, null) }, enabled = preferences != null,
                                    onClick = { panelMenu = false; action.message = null; settings = true }, modifier = Modifier.testTag("recommendation-settings"))
                                DropdownMenuItem(text = { Text(stringResource(if (evidence) R.string.recommendation_evidence_hide else R.string.recommendation_evidence)) }, leadingIcon = { Icon(Icons.Outlined.Info, null) },
                                    onClick = { panelMenu = false; evidence = !evidence }, modifier = Modifier.testTag("recommendation-evidence"))
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text(stringResource(R.string.listening_rankings)) }, leadingIcon = { Icon(Icons.Default.Leaderboard, null) }, onClick = { panelMenu = false; show("rankings") }, modifier = Modifier.testTag("daily-rankings"))
                                DropdownMenuItem(text = { Text(stringResource(R.string.discover_new_music)) }, leadingIcon = { Icon(Icons.Default.Public, null) }, onClick = { panelMenu = false; show("external") }, modifier = Modifier.testTag("daily-external"))
                            }
                        }
                    }
                    if (!columns) actions()
                    ActionStatus(action)
                    batch?.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                    if (evidence) daily?.let { RecommendationEvidence(it.sourceStatus, it.warnings, it.degraded, it.engine) }
                }
            }
        }
        if (showSkeleton) recommendationPlaceholders(columns)
        itemsIndexed(entries, key = { _, entry -> entry.track.id }, contentType = { _, _ -> "track" }) { index, item ->
            val track = item.track
            val loved = track.loved
            val active = current.current?.id == track.id
            val chosen = track.id in selectedIds
            Row(Modifier.fillMaxWidth().heightIn(min = WildStringSizes.trackRow).testTag("daily-track-${track.id}")
                .clip(WildStringShapes.row)
                .background(when { chosen -> MaterialTheme.colorScheme.secondaryContainer; active -> MaterialTheme.colorScheme.primary.copy(alpha = .08f); else -> Color.Transparent })
                .semantics { selected = if (selecting) chosen else active }
                .combinedClickable(onClick = { if (selecting) selectTrack(track.id) else vm.play(entries.map { it.track }, index) },
                    onLongClick = { if (selecting) selectTrack(track.id) else { selecting = true; selectedIds = setOf(track.id) } })
                .padding(start = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.width(if (selecting) 48.dp else 28.dp), contentAlignment = Alignment.Center) {
                    if (selecting) Checkbox(chosen, { selectTrack(track.id) }, Modifier.testTag("daily-select-${track.id}"))
                    else if (active) PlaybackIndicator(current.playing, current.buffering)
                    else Text((index + 1).toString().padStart(2, '0'), style = WildStringType.numeric(MaterialTheme.typography.labelMedium), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Cover(vm, track, track.title, Modifier.size(48.dp))
                val reason = localizeRecommendationReason(item.reason)
                Column(Modifier.weight(if (columns) 2.4f else 1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                    if (!columns) Text(listOfNotNull(track.artist, track.album?.takeIf(String::isNotBlank)).joinToString(" · "),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!columns && reason.isNotBlank()) {
                        Text(reason, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                }
                if (columns) {
                    Text(track.artist, Modifier.weight(1.4f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(reason.ifBlank { track.album.orEmpty() }, Modifier.weight(1.7f),
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    Text(formatTime(track.durationMs), Modifier.widthIn(min = 52.dp), textAlign = TextAlign.End,
                        style = WildStringType.numeric(MaterialTheme.typography.bodySmall), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!selecting) FavoriteControl(loved, track.id in current.pendingFavorites,
                        modifier = Modifier.size(WildStringSizes.touchTarget).testTag("daily-favorite-${track.id}"),
                        unlovedTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .55f),
                    ) { vm.favorite(track) }
                }
                if (!selecting) Box {
                    IconButton({ trackMenu = track.id }, Modifier.testTag("daily-more-${track.id}")) { Icon(Icons.Default.MoreVert, stringResource(R.string.track_actions_named, track.title)) }
                    DropdownMenu(trackMenu == track.id, { trackMenu = null }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.play_next)) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistPlay, null) }, onClick = { trackMenu = null; enqueue(listOf(track), true) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.queue_add)) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) }, onClick = { trackMenu = null; enqueue(listOf(track)) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.playlist_add)) }, leadingIcon = { Icon(Icons.Default.LibraryMusic, null) }, onClick = { trackMenu = null; playlistTracks = listOf(track) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.lyrics_view)) }, leadingIcon = { Icon(Icons.Default.Lyrics, null) }, onClick = { trackMenu = null; lyricTrack = track })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(stringResource(if (loved) R.string.favorite_remove else R.string.favorite_add)) },
                            leadingIcon = { Icon(if (loved) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null) }, enabled = track.id !in current.pendingFavorites,
                            onClick = tactile(favoriteFeedback(loved)) { trackMenu = null; vm.favorite(track) })
                        listOf("dismiss_track" to R.string.recommendation_not_interested, "less_artist" to R.string.recommendation_less_artist).forEach { (key, name) ->
                            DropdownMenuItem(text = { Text(stringResource(name)) }, leadingIcon = { Icon(if (key == "dismiss_track") Icons.Default.DoNotDisturb else Icons.Default.PersonOff, null) },
                                onClick = { trackMenu = null; scope.launch { action.run { vm.repository.feedback(RecommendationFeedback(trackId = track.id, action = key)).close(); rejected = rejected + track.id } } }, enabled = !action.busy)
                        }
                    }
                }
            }
        }
        if (entries.isEmpty() && !loading && batch?.error == null && !action.busy) item { Text(stringResource(if (noAccess) R.string.home_no_music_access else R.string.daily_empty), Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    Column(Modifier.fillMaxSize()) {
        val pull = rememberPullToRefreshState()
        val refreshing = loading && daily != null
        PullToRefreshBox(refreshing, { vm.loadDaily() }, Modifier.weight(1f).fillMaxWidth(), state = pull,
            indicator = { WildRefreshIndicator(refreshing, pull, Modifier.align(Alignment.TopCenter)) }) {
            RecommendationList(Modifier.testTag("daily-recommendations"), list, recommendations)
        }
        if (selecting) DailySelectionBar(selectedTracks.size, allSelected = selectedTracks.size == entries.size,
            close = ::endSelection, toggleAll = { if (selectedTracks.size == entries.size) endSelection() else selectedIds = entries.map { it.track.id }.toSet() },
            playNext = { enqueue(selectedTracks, true) }, enqueue = { enqueue(selectedTracks) }, addToPlaylist = { playlistTracks = selectedTracks })
        // The dialog covers the app shell, so it carries the same mini player instead of a lookalike.
        else Box(Modifier.testTag("daily-mini-player")) { MiniPlayer(vm, current, onQueue = openQueue, expand = openPlayer) }
    }
    playlistTracks?.let { tracks -> RecommendationPlaylistDialog(vm, tracks, { playlistTracks = null }) {
        playlistTracks = null; endSelection(); action.message = it
    } }
    lyricTrack?.let { track -> RecommendationLyricsDialog(vm, track) { lyricTrack = null } }
    if (settings) preferences?.let { original -> RecommendationSettings(original, connections, connectionsError, action.busy, action.message, { settings = false }) { updated ->
        scope.launch { action.run { preferences = vm.repository.api().saveRecommendationPreferences(updated.writeBody()); settings = false; action.message = AppLanguage.string(R.string.rec_panel_prefs_saved) } }
    } }
}

@Composable
private fun RecommendationList(
    modifier: Modifier,
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.(columns: Boolean) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad && maxWidth >= 760.dp
        LazyColumn(
            modifier.fillMaxSize(), state = state,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) { content(columns) }
    }
}

private fun LazyListScope.recommendationPlaceholders(columns: Boolean) {
    items(6) {
        Row(Modifier.fillMaxWidth().height(WildStringSizes.trackRow).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SkeletonLine(Modifier.width(28.dp))
            SkeletonBlock(Modifier.size(48.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SkeletonLine(widthFraction = .72f)
                SkeletonLine(widthFraction = .48f)
            }
            if (columns) {
                SkeletonLine(Modifier.weight(.6f))
                SkeletonLine(Modifier.weight(.8f))
            }
        }
    }
}

@Composable private fun dailyDate(date: String?): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(date, locale) {
        runCatching { LocalDate.parse(date).format(DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMMd"), locale)) }.getOrNull()
    } ?: stringResource(R.string.daily_recommendations)
}

/** A 2×2 grid of the first covers gives each day's batch its own face; fewer songs show one cover. */
@Composable private fun DailyCoverMosaic(vm: MusicViewModel, tracks: List<Track>) {
    Surface(Modifier.size(76.dp), shape = WildStringShapes.cover, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        if (tracks.size < 4) tracks.firstOrNull()?.let { Cover(vm, it, it.title, Modifier.fillMaxSize()) }
        else Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            tracks.chunked(2).forEach { row ->
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    row.forEach { Cover(vm, it, it.title, Modifier.weight(1f).fillMaxHeight()) }
                }
            }
        }
    }
}

@Composable private fun DailySelectionBar(count: Int, allSelected: Boolean, close: () -> Unit, toggleAll: () -> Unit, playNext: () -> Unit, enqueue: () -> Unit, addToPlaylist: () -> Unit) {
    Surface(Modifier.fillMaxWidth().testTag("daily-selection"), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            FlowRow(Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(close) { Icon(Icons.Default.Close, stringResource(R.string.done)) }
                    Text(stringResource(R.string.daily_selected, count), style = WildStringType.numeric(MaterialTheme.typography.titleSmall))
                    IconButton(toggleAll) { Icon(if (allSelected) Icons.Default.Deselect else Icons.Default.SelectAll, stringResource(if (allSelected) R.string.select_none else R.string.select_all)) }
                }
                Row {
                    IconButton(playNext, Modifier.testTag("daily-selection-play-next")) { Icon(Icons.AutoMirrored.Filled.PlaylistPlay, stringResource(R.string.play_next)) }
                    IconButton(enqueue, Modifier.testTag("daily-selection-queue")) { Icon(Icons.AutoMirrored.Filled.QueueMusic, stringResource(R.string.queue_add)) }
                    IconButton(addToPlaylist, Modifier.testTag("daily-selection-playlist")) { Icon(Icons.Default.LibraryAdd, stringResource(R.string.playlist_add)) }
                }
            }
        }
    }
}

@Composable internal fun RecommendationSources(
    labels: Map<String, Int>,
    available: List<String>,
    selected: List<String>,
    tagPrefix: String,
    onChange: (List<String>) -> Unit,
) {
    if (labels.keys.none { it in available }) {
        Text(stringResource(R.string.rec_no_sources), style = MaterialTheme.typography.bodySmall)
    }
    for ((id, name) in labels) {
        val checked = id in selected
        val enabled = id in available
        if (!checked && !enabled) continue
        val hint = when {
            !enabled -> R.string.rec_source_unavailable
            id == "apple_music_charts" -> R.string.rec_apple_hint
            id == "listenbrainz_artists" -> R.string.rec_listenbrainz_hint
            else -> null
        }
        Row(
            Modifier.fillMaxWidth().testTag("$tagPrefix-$id")
                .toggleable(checked, role = Role.Checkbox) { onChange(if (it) selected + id else selected - id) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked, onCheckedChange = null, modifier = Modifier.size(48.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(name))
                if (hint != null) Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal fun RecommendationPreferences.withLastfmTags(text: String): RecommendationPreferences =
    if (text == lastfmTags.joinToString(", ")) this
    else copy(lastfmTags = text.split(',', '，').map(String::trim).filter(String::isNotBlank).distinct().take(3))

@Composable private fun RecommendationSettings(original: RecommendationPreferences, connections: List<JsonObject>, error: String?, busy: Boolean, message: String?, dismiss: () -> Unit, save: (RecommendationPreferences) -> Unit) {
    var value by remember { mutableStateOf(original) }; var tags by remember { mutableStateOf(original.lastfmTags.joinToString(", ")) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.rec_panel_settings_title)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.section)) {
            if (busy) WildProgressBar()
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text(stringResource(R.string.rec_panel_settings_hint), style = MaterialTheme.typography.bodySmall)
            SettingsGroup(stringResource(R.string.rec_panel_daily_schedule_title)) {
                Column(Modifier.fillMaxWidth().padding(WildStringSpacing.group),
                    verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.rec_panel_daily_count, value.count), Modifier.weight(1f),
                            style = WildStringType.numeric(MaterialTheme.typography.bodyMedium))
                        IconButton({ value = value.copy(count = (value.count - 5).coerceAtLeast(1)) }, enabled = !busy && value.count > 1) {
                            Icon(Icons.Default.Remove, stringResource(R.string.rec_panel_decrease_count))
                        }
                        IconButton({ value = value.copy(count = (value.count + 5).coerceAtMost(50)) }, enabled = !busy && value.count < 50) {
                            Icon(Icons.Default.Add, stringResource(R.string.rec_panel_increase_count))
                        }
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = WildStringSizes.touchTarget)
                        .toggleable(value.dailyEnabled, enabled = !busy, role = Role.Switch) { value = value.copy(dailyEnabled = it) },
                        horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.rec_panel_daily_schedule_label), Modifier.weight(1f))
                        Switch(value.dailyEnabled, onCheckedChange = null, enabled = !busy)
                    }
                    if (value.dailyEnabled) OutlinedTextField(
                        value.dailyTime, { input -> value = value.copy(dailyTime = input.filter { it.isDigit() || it == ':' }.take(5)) },
                        label = { Text(stringResource(R.string.rec_panel_daily_time_label)) },
                        placeholder = { Text("00:00") }, singleLine = true, enabled = !busy,
                        textStyle = WildStringType.numeric(LocalTextStyle.current), modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            SettingsGroup(stringResource(R.string.rec_panel_sources_title)) {
                val available = value.sourceCapabilities.sources
                Column(Modifier.fillMaxWidth().padding(end = WildStringSpacing.group, top = WildStringSpacing.related, bottom = WildStringSpacing.related)) {
                    RecommendationSources(recommendationSourceLabels, available, value.sources, "recommendation-source") {
                        value = value.copy(sources = it)
                    }
                    if ("lastfm_tags" in value.sources && "lastfm_tags" in available) OutlinedTextField(
                        tags, { tags = it.take(200) }, label = { Text(stringResource(R.string.rec_panel_public_tags_label)) },
                        modifier = Modifier.fillMaxWidth().padding(start = WildStringSpacing.group), enabled = !busy,
                    )
                }
            }
            SettingsGroup(stringResource(R.string.rec_panel_ai_curation_title)) {
                Column(Modifier.fillMaxWidth().padding(WildStringSpacing.group)) {
                    if (connections.isNotEmpty()) {
                        AgentConnectionChoice(connections, value.connectionId.takeUnless { it == "local" }, enabled = !busy, allowLocal = true) { selected ->
                            value = value.copy(connectionId = selected ?: "local")
                        }
                    } else if (error == null) Text(stringResource(R.string.rec_local_rules))
                    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }, confirmButton = {
        val draft = value.withLastfmTags(tags)
        Button({ save(draft) }, enabled = !busy && draft != original, shape = WildStringShapes.control) {
            Text(stringResource(R.string.rec_panel_save_preferences))
        }
    }, dismissButton = { SettingsButton(dismiss) { Text(stringResource(R.string.rec_panel_cancel)) } })
}

@Composable internal fun AiPanel(vm: MusicViewModel) {
    val keyboard = LocalSoftwareKeyboardController.current
    var excluded by remember { mutableStateOf(setOf<String>()) }
    var draftName by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<DiscoveryResult?>(null) }
    val connections = LocalAssistantModels.current
    var connection by remember(connections) { mutableStateOf<String?>(null) }
    val action = remember { FeatureAction() }
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("ai-discovery"),
            contentPadding = PaddingValues(WildStringSpacing.section),
        ) {
            item {
                Surface(Modifier.fillMaxWidth(), shape = WildStringShapes.panel, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.padding(WildStringSpacing.section), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
                        if (connections.isNotEmpty()) AgentConnectionChoice(connections, connection, !action.busy, allowLocal = true) { connection = it }
                        OutlinedTextField(prompt, { prompt = it.take(2000) }, Modifier.fillMaxWidth().testTag("ai-discovery-prompt"),
                            label = { Text(stringResource(R.string.rec_panel_ai_prompt_label)) },
                            placeholder = { Text(stringResource(R.string.rec_panel_ai_prompt_placeholder)) }, minLines = 2, maxLines = 5)
                        Button(onClick = {
                            keyboard?.hide()
                            scope.launch {
                                action.run {
                                    val request = DiscoveryRequest(prompt, connectionId = connection ?: "local")
                                    val found = vm.repository.agentApi().discover(request)
                                    result = found
                                    draftName = localizeDiscoveryTitle(found.title)
                                    excluded = emptySet()
                                    action.message = AppLanguage.string(when {
                                        found.items.isEmpty() -> R.string.rec_panel_discover_title_empty
                                        found.mode == "local" -> R.string.rec_panel_ai_local_search
                                        else -> R.string.rec_panel_ai_candidates_ready
                                    })
                                }
                            }
                        }, enabled = !action.busy && prompt.isNotBlank(), shape = WildStringShapes.control) {
                            Text(stringResource(if (action.busy) R.string.rec_panel_ai_finding_music else R.string.rec_panel_ai_generate_candidates))
                        }
                        ActionStatus(action)
                    }
                }
            }
            result?.let { draft ->
                val selected = draft.items.filter { it.track.id !in excluded }
                item {
                    Surface(Modifier.fillMaxWidth().padding(vertical = WildStringSpacing.section).testTag("ai-discovery-result"),
                        shape = WildStringShapes.panel, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.padding(WildStringSpacing.section), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.group)) {
                            if (draft.items.isNotEmpty()) {
                                OutlinedTextField(draftName, { draftName = it.take(100) }, Modifier.fillMaxWidth(),
                                    label = { Text(stringResource(R.string.rec_panel_playlist_name_label)) }, singleLine = true)
                                Text(stringResource(R.string.daily_selected, selected.size),
                                    style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                                    verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                                    SettingsButton({ vm.play(selected.map { it.track }) }, enabled = selected.isNotEmpty()) {
                                        Text(stringResource(R.string.rec_panel_preview_candidates))
                                    }
                                    Button({ scope.launch { action.run {
                                        saveRecommendations(vm, draftName, selected)
                                        action.message = AppLanguage.string(R.string.rec_panel_playlist_saved)
                                    } } }, enabled = !action.busy && selected.isNotEmpty() && draftName.isNotBlank(),
                                        shape = WildStringShapes.control) { Text(stringResource(R.string.rec_panel_confirm_save_playlist)) }
                                }
                            }
                            RecommendationEvidence(draft.sourceStatus, draft.warnings, draft.degraded, draft.mode)
                            if (draft.warning != null && draft.warnings.isEmpty()) Text(recommendationIssue(draft.warning), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                items(draft.items, key = { it.track.id }) { item ->
                    val id = item.track.id
                    val checked = id !in excluded
                    ListItem(
                        headlineContent = { Text(item.track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text(listOf(item.track.artist, localizeRecommendationReason(item.reason)).filter(String::isNotBlank).joinToString(" · ")) },
                        leadingContent = { Checkbox(checked, onCheckedChange = null) },
                        modifier = Modifier.toggleable(checked, role = Role.Checkbox) { excluded = if (it) excluded - id else excluded + id },
                    )
                }
            }
        }
    }
}

@Composable internal fun RankingsPanel(vm: MusicViewModel) {
    val current by vm.state.collectAsStateWithLifecycle()
    var scope by remember { mutableStateOf("personal") }
    var period by remember { mutableStateOf("30d") }
    var metric by remember { mutableStateOf("plays") }
    var refresh by remember { mutableIntStateOf(0) }
    val action = remember { FeatureAction() }
    var ranking by remember(current.selectedLibraryId, scope, period, metric) { mutableStateOf<ListeningRankings?>(null) }
    LaunchedEffect(current.selectedLibraryId, scope, period, metric, refresh) {
        action.run { ranking = vm.repository.api().listeningRankings(scope, period, metric) }
        if (action.message == DONE_STATUS) action.message = null
    }
    val entries = ranking?.items.orEmpty()
    val colors = MaterialTheme.colorScheme
    RecommendationList(Modifier.testTag("listening-rankings")) { columns ->
        item {
            Column {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val privacy = stringResource(R.string.rec_panel_rankings_community_hint)
                        for ((id, label) in listOf("personal" to R.string.rec_panel_ranking_personal, "community" to R.string.rec_panel_ranking_community)) {
                            val title = stringResource(label)
                            FilterPill(
                                title, scope == id, { scope = id },
                                modifier = if (id == "community") Modifier.semantics { contentDescription = "$title · $privacy" } else Modifier,
                            )
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        SimpleRecommendationChoice(listOf(
                            "7d" to stringResource(R.string.rec_panel_ranking_7d),
                            "30d" to stringResource(R.string.rec_panel_ranking_30d),
                            "90d" to stringResource(R.string.rec_panel_ranking_90d),
                            "all" to stringResource(R.string.rec_panel_ranking_all),
                        ), period, colors.onSurfaceVariant) { period = it }
                        SimpleRecommendationChoice(listOf(
                            "plays" to stringResource(R.string.rec_panel_metric_plays),
                            "listened_ms" to stringResource(R.string.rec_panel_metric_duration),
                        ), metric, colors.onSurfaceVariant) { metric = it }
                        IconButton({ refresh++ }, enabled = !action.busy) {
                            Icon(Icons.Default.Refresh, stringResource(R.string.rec_panel_refresh_rankings))
                        }
                    }
                    if (entries.isNotEmpty()) FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button({ vm.play(entries.map { it.track }) }) {
                            Icon(Icons.Default.PlayArrow, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.rec_panel_play_rankings))
                        }
                        Text(stringResource(R.string.rec_panel_top_count, entries.size),
                            style = WildStringType.numeric(MaterialTheme.typography.bodySmall), color = colors.onSurfaceVariant)
                    }
                }
                if (ranking != null || !action.busy) ActionStatus(action)
            }
        }
        if (ranking == null && action.busy) recommendationPlaceholders(columns)
        if (ranking != null && entries.isEmpty()) item {
            Text(stringResource(R.string.rec_panel_no_listening_records), Modifier.padding(vertical = 16.dp), color = colors.onSurfaceVariant)
        }
        itemsIndexed(entries, key = { _, item -> item.track.id }) { index, item ->
            val track = item.track
            val active = current.current?.id == track.id
            val count = stringResource(R.string.play_count_value, item.playCount)
            val minutes = item.listenedMs / 60_000
            val duration = when {
                item.listenedMs in 1L..999L -> "<${stringResource(R.string.seconds_value, 1)}"
                minutes == 0L -> stringResource(R.string.seconds_value, item.listenedMs / 1000)
                minutes < 60 -> stringResource(R.string.minutes_value, minutes)
                else -> stringResource(R.string.statistics_hours_minutes, minutes / 60, minutes % 60)
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = WildStringSizes.trackRow).testTag("ranking-track-${track.id}")
                    .clip(WildStringShapes.row)
                    .background(if (active) colors.primary.copy(alpha = .08f) else Color.Transparent)
                    .semantics { selected = active }
                    .clickable(onClickLabel = stringResource(R.string.play_named, track.title), onClick = tactile { vm.play(entries.map { it.track }, index) })
                    .padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(item.rank.toString().padStart(2, '0'), Modifier.width(28.dp), textAlign = TextAlign.Center,
                    style = WildStringType.numeric(MaterialTheme.typography.labelMedium), color = colors.onSurfaceVariant)
                Cover(vm, track, "", Modifier.size(48.dp))
                Column(Modifier.weight(if (columns) 2.4f else 1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                    if (!columns) {
                        Text(track.artist, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            RankingMetric(count, metric == "plays")
                            RankingMetric(duration, metric == "listened_ms")
                        }
                    }
                }
                if (columns) {
                    Text(track.artist, Modifier.weight(1.4f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    RankingMetric(count, metric == "plays", Modifier.weight(1f))
                    RankingMetric(duration, metric == "listened_ms", Modifier.weight(1.4f))
                }
            }
        }
    }
}

@Composable private fun RankingMetric(value: String, emphasized: Boolean, modifier: Modifier = Modifier) {
    Text(value, modifier, textAlign = TextAlign.End, style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
        fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal,
        color = if (emphasized) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable internal fun SimpleRecommendationChoice(
    options: List<Pair<String, String>>, selected: String, color: Color = MaterialTheme.colorScheme.primary, choose: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton({ open = true }, colors = ButtonDefaults.textButtonColors(contentColor = color)) {
            Text(options.firstOrNull { it.first == selected }?.second ?: selected)
            Icon(Icons.Default.ArrowDropDown, null)
        }
        DropdownMenu(open, { open = false }) {
            options.forEach { (id, title) ->
                DropdownMenuItem(text = { Text(title) }, onClick = { choose(id); open = false })
            }
        }
    }
}
