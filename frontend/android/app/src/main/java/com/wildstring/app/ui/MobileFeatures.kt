@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing

@Composable
internal fun MobileShortcuts(
    modifier: Modifier = Modifier,
    discovery: Boolean = false,
    totals: Map<String, String> = emptyMap(),
    horizontalPadding: Dp = 20.dp,
    open: (String) -> Unit,
) {
    val entries = if (discovery) listOf(
        Triple("ai", stringResource(R.string.home_find_music), Icons.Default.MusicNote),
        Triple("rankings", stringResource(R.string.listening_rankings), Icons.Default.BarChart),
        Triple("external", stringResource(R.string.discover_new_music), Icons.Default.Public)
    ) else listOf(
        Triple("recent", stringResource(R.string.recently_played), Icons.Default.History),
        Triple("offline", stringResource(R.string.offline_save), Icons.Default.Download),
        Triple("statistics", stringResource(R.string.listening_statistics), Icons.Default.BarChart)
    )
    Row(
        modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .padding(horizontal = horizontalPadding, vertical = 4.dp)
            .testTag(if (discovery) "discovery-shortcuts" else "personal-shortcuts"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        entries.forEach { (route, title, icon) ->
            OutlinedButton(
                onClick = { open(route) },
                modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = WildStringSizes.shortcut),
                shape = WildStringShapes.control,
                border = null,
                colors = ButtonDefaults.outlinedButtonColors(containerColor = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurface),
                contentPadding = PaddingValues(vertical = 6.dp, horizontal = 6.dp),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)) {
                    val total = totals[route]
                    if (total != null) Text(total, textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"))
                    else Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(title, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private val LocalEditorDirty = staticCompositionLocalOf<MutableState<Boolean>?> { null }

@Composable
internal fun GuardEditor(dirty: Boolean) {
    val guard = LocalEditorDirty.current ?: return
    SideEffect { guard.value = dirty }
    DisposableEffect(guard) { onDispose { guard.value = false } }
}

@Composable
internal fun Modifier.secondaryWindow(maxWidth: Dp = 720.dp): Modifier =
    if (LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad)
        safeDrawingPadding().imePadding().padding(24.dp).widthIn(max = maxWidth)
            .fillMaxSize().clip(MaterialTheme.shapes.extraLarge)
    else fillMaxSize()

private val groupedFeatureRoutes = setOf(
    "channels", "research", "devices", "login-devices", "offline",
    "gain", "playlist", "management", "source-plugins", "lyric-scans", "suggestions",
)

@Composable
internal fun FeatureDialog(vm: MusicViewModel, route: String, track: Track? = null, playlist: Playlist? = null, albumId: String? = null, albumLibraryId: String? = null, initialBatchId: String? = null, onOpenAction: (String, JsonObject?) -> Unit = { _, _ -> }, dismiss: () -> Unit) {
    val account by vm.state.collectAsStateWithLifecycle()
    val phoneOffline = route == "offline" && LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    var subpage by remember(route, phoneOffline) { mutableStateOf<String?>(null) }
    val title = when (subpage ?: route) {
        "offline-settings" -> stringResource(R.string.download_settings_expand)
        "assistant" -> stringResource(R.string.assistant_name); "notifications" -> stringResource(R.string.notifications)
        "login-devices" -> stringResource(R.string.login_devices)
        "drafts" -> stringResource(R.string.playlist_drafts)
        "research" -> stringResource(R.string.settings_research); "channels" -> stringResource(R.string.settings_notifications)
        "external" -> stringResource(R.string.discover_new_music); "rankings" -> stringResource(R.string.listening_rankings); "daily" -> stringResource(R.string.daily_recommendations); "ai" -> stringResource(R.string.ai_music_playlists); "offline" -> stringResource(R.string.offline_save); "statistics" -> stringResource(R.string.listening_statistics); "devices" -> stringResource(R.string.settings_music_handoff)
        "playlist" -> if (playlist == null) stringResource(R.string.playlist_new) else stringResource(R.string.playlist_edit); "order" -> stringResource(R.string.playlist_order)
        "lyric-scans" -> stringResource(R.string.lyrics_scan); "gain" -> stringResource(R.string.playback_gain); "source-plugins" -> stringResource(R.string.source_zip_plugins); "management" -> stringResource(R.string.library_management); "album-edit" -> stringResource(R.string.album_edit)
        "metadata" -> stringResource(R.string.track_edit); "lyrics" -> stringResource(R.string.lyrics_edit); "suggestions" -> stringResource(R.string.metadata_suggestions); else -> stringResource(R.string.library_management)
    }
    val windowSize = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    if (route == "notifications" && LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad &&
        windowSize.width > windowSize.height) {
        androidx.compose.ui.window.Popup(
            alignment = Alignment.TopEnd,
            onDismissRequest = dismiss,
            properties = androidx.compose.ui.window.PopupProperties(focusable = true),
        ) {
            Box(Modifier.safeDrawingPadding().padding(top = 56.dp, end = 16.dp, bottom = 16.dp)) {
                Surface(Modifier.width(420.dp).heightIn(max = 560.dp).testTag("feature-notifications"),
                    shape = MaterialTheme.shapes.extraLarge, shadowElevation = 6.dp,
                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            IconButton(dismiss) { Icon(Icons.Default.Close, stringResource(R.string.close)) }
                        }
                        HorizontalDivider()
                        Box(Modifier.weight(1f, fill = false)) { SimpleNotificationsSheet(vm, onOpenAction) }
                    }
                }
            }
        }
        return
    }
    val dirty = remember(route) { mutableStateOf(false) }
    var confirm by remember(route) { mutableStateOf(false) }
    val leave = {
        when {
            subpage != null -> subpage = null
            dirty.value -> confirm = true
            else -> dismiss()
        }
    }
    val limit = when (route) {
        "playlist", "gain" -> 560.dp
        "metadata", "lyrics", "album-edit", "daily", "rankings", "external", "assistant",
        "statistics", "ai", "offline" -> 1040.dp
        else -> 720.dp
    }
    Dialog(onDismissRequest = leave, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = androidx.compose.ui.platform.LocalView.current
        val darkBars = LocalDarkAppearance.current
        // Dialog reapplies its platform window parameters in a SideEffect. Apply the
        // user's app theme afterwards so a system-light dialog cannot reset dark icons.
        LaunchedEffect(view, darkBars) {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { window ->
                androidx.core.view.WindowCompat.enableEdgeToEdge(window)
                if (android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
                androidx.core.view.WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !darkBars; isAppearanceLightNavigationBars = !darkBars
                }
            }
        }
        val pageColor = if (route in groupedFeatureRoutes) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface
        Surface(Modifier.secondaryWindow(limit).testTag("feature-$route"), color = pageColor) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                TopAppBar(
                    title = { Text(title) },
                    navigationIcon = { IconButton(leave) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = pageColor),
                    actions = {
                        if (phoneOffline && subpage == null) {
                            IconButton({ subpage = "offline-settings" }, Modifier.testTag("offline-settings")) {
                                Icon(Icons.Default.Settings, stringResource(R.string.download_settings_expand))
                            }
                        }
                    },
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val musicScope = if (route in setOf("daily", "rankings", "external", "ai")) {
                        account.libraries
                    } else null
                    CompositionLocalProvider(LocalEditorDirty provides dirty) { key(musicScope) { when (route) {
                        "assistant" -> AgentWorkspace(vm, "chat", onOpenAction)
                        "notifications" -> SimpleNotificationsSheet(vm, onOpenAction)
                        "drafts" -> AgentDrafts(vm, initialBatchId)
                        "management", "source-plugins", "lyric-scans", "suggestions" -> WebManagement(vm)
                        "research" -> AgentResearch(vm)
                        "channels" -> AgentChannels(vm)
                        "daily" -> DailyPanel(vm, subpage, { subpage = it }, openPlayer = { onOpenAction("player", null) }, openQueue = { onOpenAction("queue", null) })
                        "rankings" -> RankingsPanel(vm)
                        "external" -> ExternalMusicPanel(vm)
                        "ai" -> AiPanel(vm)
                        "offline" -> OfflinePanel(vm, phoneOffline, subpage == "offline-settings") { dismiss(); onOpenAction("library", null) }
                        "statistics" -> StatisticsPanel(vm)
                        "devices" -> DevicesPanel(vm)
                        "login-devices" -> LoginDevicesPanel(vm.repository.api(), account.server, account.account?.username.orEmpty())
                        "playlist" -> PlaylistEditor(vm, playlist, account.supportsRichMetadataFilters, dismiss)
                        "order" -> playlist?.let { PlaylistOrder(vm, it, dismiss) }
                        "gain" -> track?.let { PlaybackGainPanel(vm, it) }
                        else -> if (account.canEditMusic(if (route == "album-edit") albumLibraryId else track?.libraryId)) when (route) {
                            "metadata" -> track?.let { MetadataPanel(vm, it) }
                            "lyrics" -> track?.let { LyricsEditorPanel(vm, it, leave) }
                            "album-edit" -> albumId?.let { AlbumMetadataPanel(vm, it, requireNotNull(albumLibraryId), dismiss) }
                            else -> WebManagement(vm)
                        } else Text(stringResource(R.string.metadata_permission_needed), Modifier.padding(24.dp))
                    } } }
                }
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.books_discard_edits)) },
        confirmButton = { TextButton(dismiss) { Text(stringResource(R.string.books_discard)) } },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun SleepDialog(vm: MusicViewModel, dismiss: () -> Unit) {
    val timer by vm.sleep.state.collectAsStateWithLifecycle()
    val player by vm.state.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(timer.deadline) { while (timer.deadline != null) { now = android.os.SystemClock.elapsedRealtime(); kotlinx.coroutines.delay(1000) } }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.sleep_timer)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
            val status = when {
                timer.entryId != null -> stringResource(R.string.sleep_end_pause)
                timer.deadline != null -> stringResource(R.string.sleep_remaining, ((timer.deadline!! - now).coerceAtLeast(0) + 59_999) / 60_000)
                else -> stringResource(R.string.not_enabled)
            }
            Text(status, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
            val target = Modifier.heightIn(min = WildStringSizes.touchTarget)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related)) {
                listOf(15, 30, 60).forEach { minutes ->
                    FilledTonalButton({ vm.sleep.minutes(minutes); dismiss() }, target, shape = WildStringShapes.pill,
                        contentPadding = PaddingValues(horizontal = WildStringSpacing.group)) {
                        Text(stringResource(R.string.minutes_value, minutes),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                    }
                }
            }
            var custom by rememberSaveable { mutableStateOf("45") }
            val minutes = custom.toIntOrNull()
            OutlinedTextField(custom, { custom = it.filter(Char::isDigit).take(3) },
                label = { Text(stringResource(R.string.sleep_custom_minutes)) },
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            Button({ minutes?.let { vm.sleep.minutes(it); dismiss() } },
                target.fillMaxWidth(), enabled = minutes in 1..240, shape = WildStringShapes.pill) {
                Text(stringResource(R.string.sleep_pause_after))
            }
            OutlinedButton({ vm.state.value.entryId?.let { vm.sleep.endOfTrack(it) }; dismiss() },
                target.fillMaxWidth(), enabled = player.entryId != null, shape = WildStringShapes.pill) {
                Text(stringResource(R.string.sleep_end_stop))
            }
        }
    }, confirmButton = { TextButton({ vm.sleep.cancel(); dismiss() }) { Text(stringResource(R.string.sleep_cancel)) } }, dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.close)) } })
}

/** A local pending flag gives instant feedback and prevents duplicate mutations. */
private val PROCESSING_STATUS get() = AppLanguage.string(R.string.mob_feat_processing)
internal val DONE_STATUS get() = AppLanguage.string(R.string.completed)
internal class FeatureAction {
    var busy by mutableStateOf(false)
    var diagnostic by mutableStateOf<String?>(null)
        private set
    private var text by mutableStateOf<String?>(null)
    var message: String?
        get() = text
        set(value) { text = value; diagnostic = null }
    suspend fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true; message = PROCESSING_STATUS
        try { block(); if (message == PROCESSING_STATUS) message = DONE_STATUS }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = friendlyError(e); diagnostic = e.diagnosticForDisplay() }
        finally { busy = false }
    }
}
@Composable internal fun ActionStatus(action: FeatureAction) {
    if (action.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    // Loading surfaces already provide the visual progress cue. Keep transient
    // processing text from competing with skeletons and the wave indicator;
    // final messages and errors remain visible after the operation settles.
    action.message?.takeIf { !action.busy }?.let {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(if (it == DONE_STATUS) stringResource(R.string.completed) else it, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
        }
        action.diagnostic?.let { DiagnosticCopy(it) }
    }
}

@Composable
internal fun DiagnosticCopy(id: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var feedback by remember(id) { mutableStateOf<Int?>(null) }
    TextButton(onClick = {
        feedback = try {
            context.getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("WildString", id))
            R.string.copied
        } catch (_: SecurityException) {
            R.string.diagnostic_copy_failed
        }
    }) { Text(stringResource(feedback ?: R.string.diagnostic_copy)) }
    if (feedback == R.string.diagnostic_copy_failed) {
        androidx.compose.foundation.text.selection.SelectionContainer { Text(id) }
    }
}

internal fun offlineSize(bytes: Long): String = when {
    bytes == 0L -> "0 MiB"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KiB"
    else -> "${bytes / 1024 / 1024} MiB"
}

@Composable
private fun OfflinePanel(vm: MusicViewModel, phone: Boolean, settings: Boolean, browse: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var notificationsGranted by remember { mutableStateOf(android.os.Build.VERSION.SDK_INT < 33 ||
        androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) }
    val requestNotifications = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { notificationsGranted = it }
    val allowNotifications: (() -> Unit)? = if (android.os.Build.VERSION.SDK_INT >= 33 && !notificationsGranted) {
        { requestNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
    } else null
    val list = rememberLazyListState()
    if (phone && settings) {
        OfflineSettings(vm, allowNotifications)
        return
    }
    val downloads = vm.repository.downloads
    val entries by downloads.entries.collectAsStateWithLifecycle()
    var capacity by remember { mutableIntStateOf(downloads.capacityGb) }
    var confirm by remember { mutableStateOf<OfflineEntry?>(null) }
    val panel = MaterialTheme.colorScheme.surfaceContainer
    val shape = MaterialTheme.shapes.large
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val numbers = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    LazyColumn(Modifier.fillMaxSize().testTag("offline-list"), state = list, contentPadding = PaddingValues(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        item(key = "summary") {
            Surface(Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(bottom = 12.dp).testTag("offline-summary"), shape = shape, color = panel) {
                Column(Modifier.padding(16.dp)) {
                    val failed = entries.count { it.state == "failed" }
                    val paused = entries.count { it.state == "paused" }
                    val active = entries.count { it.state == "queued" || it.state == "downloading" }
                    val summary = listOfNotNull(
                        if (failed > 0) stringResource(R.string.download_failed_count, failed) else null,
                        if (paused > 0) stringResource(R.string.download_paused_count, paused) else null,
                        if (active > 0) stringResource(R.string.download_active_count, active) else null,
                    ).joinToString(" · ")
                    if (summary.isNotEmpty()) {
                        Text(summary, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
                    }
                    val used = entries.sumOf { it.bytes }
                    val saved = entries.count { it.state == "complete" }
                    if (phone) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.offline_saved_count, saved), style = numbers, color = muted)
                            Text(stringResource(R.string.offline_usage, offlineSize(used), capacity), style = numbers, color = muted)
                        }
                        LinearProgressIndicator(
                            progress = { (used / (capacity * 1024f * 1024 * 1024)).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            drawStopIndicator = {},
                        )
                    } else {
                        Text(stringResource(R.string.download_summary, saved, offlineSize(used), capacity), style = numbers, color = muted)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.download_capacity), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            IconButton({ capacity = (capacity / 2).coerceAtLeast(1); downloads.capacityGb = capacity }, enabled = capacity > 1) {
                                Icon(Icons.Default.Remove, stringResource(R.string.decrease))
                            }
                            Text("$capacity GiB", Modifier.testTag("offline-capacity"), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                            IconButton({ capacity = (capacity * 2).coerceAtMost(64); downloads.capacityGb = capacity }, enabled = capacity < 64) {
                                Icon(Icons.Default.Add, stringResource(R.string.increase))
                            }
                        }
                        Text(stringResource(R.string.offline_capacity_hint), style = MaterialTheme.typography.bodySmall, color = muted)
                    }
                    val batchSize = if (phone) 2 else 1
                    FlowRow(
                        Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (active >= batchSize) {
                            OutlinedButton(
                                { vm.changeOfflineQueue { pauseAll(it) } },
                                shape = WildStringShapes.control,
                            ) { Text(stringResource(R.string.download_pause_all)) }
                        }
                        if (paused + failed >= batchSize) {
                            FilledTonalButton(
                                { vm.changeOfflineQueue(restart = true) { resumeAll(it) } },
                                shape = WildStringShapes.control,
                                colors = tonalActionColors(),
                            ) { Text(stringResource(R.string.download_resume_all)) }
                        }
                    }
                }
            }
        }
        if (!phone) item(key = "settings") {
            Surface(Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(bottom = 12.dp), shape = shape, color = panel) {
                OfflineSettings(vm, allowNotifications)
            }
        }
        if (entries.isEmpty()) item(key = "empty") {
            Surface(Modifier.widthIn(max = 760.dp).fillMaxWidth().testTag("offline-empty"), shape = shape,
                color = if (phone) androidx.compose.ui.graphics.Color.Transparent else panel) {
                Column(Modifier.padding(horizontal = 24.dp, vertical = if (phone) 48.dp else 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                    Icon(Icons.Default.Download, null, Modifier.size(32.dp), tint = muted)
                    Text(stringResource(R.string.offline_empty_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.offline_empty_hint), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium, color = muted)
                    FilledTonalButton(
                        onClick = browse,
                        shape = WildStringShapes.control,
                        colors = tonalActionColors(),
                    ) {
                        Text(stringResource(R.string.download_browse))
                    }
                }
            }
        }
        itemsIndexed(entries, key = { _, entry -> "track-${entry.track.id}" }) { index, item ->
            Surface(Modifier.widthIn(max = 760.dp).fillMaxWidth().testTag("offline-track-${item.track.id}"),
                shape = WildStringShapes.groupedRow(first = index == 0, last = index == entries.lastIndex), color = panel) {
                Column(Modifier.padding(start = 16.dp, end = 8.dp)) {
                    if (index > 0) HorizontalDivider()
                    Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.track.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                            val quality = if (item.audioFormat == "m4a" && item.bitrate > 0) downloadQualityLabel(item.bitrate)
                                else stringResource(R.string.download_original_format, item.track.format.uppercase())
                            val state = when (item.state) {
                                "complete" -> R.string.completed
                                "paused" -> R.string.playback_paused
                                "failed" -> R.string.download_failed
                                "downloading" -> R.string.favorite_saving
                                else -> R.string.download_waiting
                            }
                            if (phone) {
                                val size = if (item.bytes > 0) offlineSize(item.bytes) else null
                                Text(listOfNotNull(stringResource(state), quality, size).joinToString(" · "), style = numbers, color = muted)
                            } else {
                                Text(quality, style = numbers, color = muted)
                                Text("${stringResource(state)} · ${offlineSize(item.bytes)}", style = numbers, color = muted)
                            }
                            item.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            if (item.state == "downloading" && item.total > 0) LinearProgressIndicator(
                                progress = { (item.bytes.toFloat() / item.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        }
                        when (item.state) {
                            "complete" -> IconButton({ vm.play(listOf(item.track)) }) { Icon(Icons.Default.PlayArrow, stringResource(R.string.play)) }
                            "queued", "downloading" -> IconButton({ vm.changeOfflineQueue { pause(item.track.id, it) } }) { Icon(Icons.Default.Pause, stringResource(R.string.pause)) }
                            else -> IconButton({ vm.changeOfflineQueue(restart = true) { resume(item.track.id, it) } }) {
                                if (item.state == "paused") Icon(if (phone) Icons.Default.Downloading else Icons.Default.PlayArrow, stringResource(R.string.download_continue))
                                else Icon(Icons.Default.Refresh, stringResource(R.string.retry))
                            }
                        }
                        Box {
                            var menu by remember { mutableStateOf(false) }
                            IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.track_actions_named, item.track.title), tint = muted) }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) },
                                    onClick = { menu = false; confirm = item })
                            }
                        }
                    }
                }
            }
        }
    }
    confirm?.let { item -> AlertDialog(onDismissRequest = { confirm = null }, title = { Text(stringResource(R.string.offline_delete_title)) }, text = { Text(item.track.title) }, confirmButton = { TextButton({ vm.changeOfflineQueue { remove(item.track.id, it) }; confirm = null }, destructive = true) { Text(stringResource(R.string.delete)) } }, dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) } }) }
}

@Composable
private fun DevicesPanel(vm: MusicViewModel) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val player by vm.state.collectAsStateWithLifecycle()
    val syncMode by vm.sharing.mode.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope(); val action = remember { FeatureAction() }
    var remote by remember { mutableStateOf<SharedPlayback?>(null) }
    val device = remember { vm.deviceId() }
    var manualOpen by rememberSaveable { mutableStateOf(syncMode == "off") }
    suspend fun fetchQueue() = action.run {
        remote = vm.repository.api().sharedPlayback()
        action.message = null
    }
    LaunchedEffect(manualOpen) {
        if (manualOpen) fetchQueue()
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        SettingsGroup(stringResource(R.string.handoff_mode)) {
            Column(Modifier.selectableGroup()) {
                val options = listOf(
                    Triple("ask", R.string.handoff_ask_option, R.string.handoff_ask_hint),
                    Triple("auto", R.string.handoff_auto_option, R.string.handoff_auto_hint),
                    Triple("off", R.string.handoff_off_option, R.string.handoff_off_hint),
                )
                options.forEachIndexed { index, (id, label, hint) ->
                    if (index > 0) {
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    val selected = syncMode == id
                    Row(Modifier.fillMaxWidth().testTag("handoff-$id")
                        .selectable(selected, role = Role.RadioButton) {
                            if (!selected) {
                                vm.syncMode(id)
                                if (id == "off") manualOpen = true
                            }
                        }.padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected, onClick = null)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
                            Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Text(
                stringResource(R.string.handoff_behavior_hint),
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SettingsGroup {
            Row(
                Modifier.fillMaxWidth().testTag("handoff-manual").clickable { manualOpen = !manualOpen }
                    .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.handoff_manual), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Icon(if (manualOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (manualOpen) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val saved = remote
                            Text(if (saved == null) stringResource(R.string.handoff_cloud)
                                else if (saved.trackIds.isEmpty()) stringResource(R.string.handoff_empty)
                                else stringResource(R.string.handoff_position, saved.index + 1, saved.trackIds.size, formatTime(saved.positionMs)),
                                style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
                            if (saved != null && saved.deviceId == device && saved.trackIds.isNotEmpty()) {
                                Text(stringResource(R.string.handoff_this_device), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        OutlinedIconButton({ scope.launch { fetchQueue() } }, enabled = !action.busy) {
                            Icon(Icons.Default.Refresh, stringResource(R.string.handoff_refresh))
                        }
                    }
                    remote?.takeIf { it.trackIds.isNotEmpty() || player.queue.isNotEmpty() }?.let { saved ->
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { scope.launch { action.run { vm.resumeShared(saved); action.message = resources.getString(R.string.handoff_loaded) } } },
                                modifier = Modifier.weight(1f).testTag("handoff-load"),
                                shape = WildStringShapes.control,
                                enabled = !action.busy && saved.trackIds.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                            ) { Text(stringResource(R.string.handoff_continue)) }
                            OutlinedButton(
                                onClick = { scope.launch { action.run { remote = vm.sharePlayback(); action.message = resources.getString(R.string.handoff_synced) } } },
                                modifier = Modifier.weight(1f).testTag("handoff-upload"),
                                shape = WildStringShapes.control,
                                enabled = !action.busy && player.queue.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                            ) { Text(stringResource(R.string.handoff_upload)) }
                        }
                    }
                    if (action.busy || action.message != null) ActionStatus(action)
                }
            }
        }
    }
}

internal suspend fun saveRecommendations(vm: MusicViewModel, name: String, items: List<RecommendationItem>) {
    val owner = vm.repository.session.cacheScope() ?: throw CancellationException(AppLanguage.string(R.string.mob_feat_login_expired))
    fun requireOwner() { if (owner != vm.repository.session.cacheScope()) throw CancellationException(AppLanguage.string(R.string.mob_feat_server_account_changed)) }
    val api = vm.repository.api()
    val base = vm.repository.url("api", "v1", "playlists")
    val playlist = api.createPlaylist(PlaylistRequest(name.take(100)))
    requireOwner()
    try { api.addTracks("$base/${playlist.id}/tracks", AddTracks(playlist.version, items.map { it.track.id })); requireOwner() }
    catch (cancel: CancellationException) { throw cancel }
    catch (error: Exception) {
        if (owner == vm.repository.session.cacheScope()) runCatching { api.deletePlaylist("$base/${playlist.id}", playlist.version) }
        throw error
    }
    requireOwner(); vm.load()
}
