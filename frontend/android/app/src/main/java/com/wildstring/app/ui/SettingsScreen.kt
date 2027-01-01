@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.formatBytes
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.ui.designsystem.WildProgressBar
import com.wildstring.app.diagnostics.DiagnosticLog

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.wildstring.app.data.CacheLimits
import com.wildstring.app.data.FontDownloadState
import com.wildstring.app.data.ReaderFont
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import com.wildstring.app.R
import com.wildstring.app.update.AppUpdater
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.BuildConfig
import kotlinx.coroutines.launch
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.WildStringSizes

private val LocalSettingsFeedback = staticCompositionLocalOf<() -> Unit> { {} }

internal enum class SettingsSection(@androidx.annotation.StringRes val title: Int, @androidx.annotation.StringRes val summary: Int, val icon: ImageVector) {
    Account(R.string.settings_category_account, R.string.settings_account_summary, Icons.Default.AccountCircle),
    Content(R.string.content_display, R.string.content_display_summary, Icons.Default.LibraryMusic),
    Playback(R.string.settings_category_playback, R.string.settings_playback_summary, Icons.Default.GraphicEq),
    Podcast(R.string.settings_category_podcast, R.string.settings_podcast_summary, Icons.Default.Podcasts),
    Appearance(R.string.settings_category_appearance, R.string.settings_appearance_summary, Icons.Default.Palette),
    Storage(R.string.settings_category_storage, R.string.settings_storage_summary, Icons.Default.Storage),
    ReaderModels(R.string.reader_models_title, R.string.reader_models_summary, Icons.Default.RecordVoiceOver),
    Assistant(R.string.settings_group_assistant, R.string.settings_assistant_summary, Icons.Default.AutoAwesome),
    About(R.string.settings_group_about, R.string.settings_about_summary, Icons.Default.Info),
}

@Composable internal fun SettingsScreen(
    vm: MusicViewModel,
    updater: AppUpdater,
    wide: Boolean = false,
    initialSection: SettingsSection? = null,
    foreground: Boolean = true,
    highlightLanguage: String? = null,
    bottomBar: @Composable () -> Unit = {},
    back: () -> Unit,
) {
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val settingsOwner = vm.repository.session.cacheScope()
    var section by rememberSaveable(settingsOwner, initialSection) { mutableStateOf<SettingsSection?>(initialSection) }
    val activeSection = section ?: if (wide) SettingsSection.Account else null
    val modelStates by vm.handwritingModels.states.collectAsStateWithLifecycle()
    val readerFontsState by vm.readerFonts.state.collectAsStateWithLifecycle()
    var deletingFont by remember(settingsOwner) { mutableStateOf<ReaderFont?>(null) }
    val sidebarScroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val snackbar = remember { SnackbarHostState() }
    val copiedMessage = stringResource(R.string.about_hash_copied)
    var usage by remember(settingsOwner) { mutableStateOf(Triple(0L, 0L, 0L)) }
    var message by remember(settingsOwner) { mutableStateOf<String?>(null) }
    var clearing by remember(settingsOwner) { mutableStateOf(false) }
    var profile by remember(settingsOwner) { mutableStateOf(false) }
    var password by remember(settingsOwner) { mutableStateOf(false) }
    var servers by remember(settingsOwner) { mutableStateOf(false) }
    var logout by remember(settingsOwner) { mutableStateOf(false) }
    var developerOptions by remember(settingsOwner) { mutableStateOf(false) }
    var diagnostics by remember(settingsOwner) { mutableStateOf(false) }
    var crashReports by remember(settingsOwner) { mutableStateOf(false) }
    var downloadTasks by remember(settingsOwner) { mutableStateOf(false) }
    var castNodesOpen by remember(settingsOwner) { mutableStateOf(false) }
    var feature by remember(settingsOwner) { mutableStateOf<String?>(null) }
    var podcastPlayback by remember(settingsOwner) { mutableStateOf<com.wildstring.app.data.PodcastPlaybackSettings?>(null) }
    var savingPodcastPlayback by remember(settingsOwner) { mutableStateOf(false) }
    val inbox by vm.agent.inbox.collectAsStateWithLifecycle()
    LaunchedEffect(activeSection, preferences, clearing, feature, state.current?.id) {
        if (activeSection == SettingsSection.Storage) {
            usage = vm.cacheUsage()
            vm.handwritingModels.refresh()
            vm.readerFonts.refresh()
        }
    }
    LaunchedEffect(settingsOwner, activeSection) {
        vm.podcastProgress.refreshMode()
        if (activeSection != SettingsSection.Podcast) return@LaunchedEffect
        try {
            val loaded = vm.repository.podcastPlaybackSettings()
            if (settingsOwner == vm.repository.session.cacheScope()) podcastPlayback = loaded
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { if (settingsOwner == vm.repository.session.cacheScope()) podcastPlayback = null }
    }
    val resources = LocalResources.current
    val sidebar: (@Composable () -> Unit)? = if (wide) {
        {
            SettingsSection.entries.forEach { item ->
                NavigationDrawerItem(
                    label = { Text(stringResource(item.title)) },
                    selected = activeSection == item,
                    onClick = { section = item; message = null },
                    icon = { Icon(item.icon, null) },
                    modifier = Modifier.fillMaxWidth().testTag("setting-category-${item.name.lowercase()}"),
                )
            }
        }
    } else null
    val copyHash: (String) -> Unit = { hash ->
        clipboard.setText(AnnotatedString(hash))
        scope.launch { snackbar.showSnackbar(copiedMessage) }
    }
    CompositionLocalProvider(LocalSettingsFeedback provides tactile {}) {
        key(settingsOwner) {
            SettingsPage(back = { if (wide || section == null || section == initialSection) back() else { section = null; message = null } }, bottomBar = bottomBar,
                backEnabled = foreground, section = activeSection,
                handleSystemBack = !wide && section != null && section != initialSection,
                motion = preferences.interfaceAnimations && playbackMotionAllowed(),
                snackbarHost = { SnackbarHost(snackbar, Modifier.navigationBarsPadding()) },
                sidebarScrollState = sidebarScroll, sidebar = sidebar) { displayed ->
            when (displayed) {
                null -> if (LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone) {
                    SettingsGroup {
                        SettingsAction(stringResource(SettingsSection.Account.title), SettingsSection.Account.icon,
                            subtitle = state.account?.let {
                                "${it.displayName?.takeIf(String::isNotBlank) ?: it.username} · ${stringResource(roleLabel(it.profile))}"
                            }, tag = "category-account") { section = SettingsSection.Account }
                        SettingsAction(stringResource(SettingsSection.Content.title), SettingsSection.Content.icon,
                            tag = "category-content") { section = SettingsSection.Content }
                    }
                    SettingsGroup(stringResource(R.string.settings_listening_section)) {
                        for (item in listOf(SettingsSection.Playback, SettingsSection.Podcast, SettingsSection.Storage, SettingsSection.ReaderModels)) {
                            SettingsAction(stringResource(item.title), item.icon, tag = "category-${item.name.lowercase()}") { section = item }
                        }
                    }
                    SettingsGroup(stringResource(R.string.settings_app_section)) {
                        for (item in listOf(SettingsSection.Appearance, SettingsSection.Assistant, SettingsSection.About)) {
                            SettingsAction(stringResource(item.title), item.icon, tag = "category-${item.name.lowercase()}") { section = item }
                        }
                    }
                } else Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
                    Column {
                        SettingsSection.entries.forEach { item ->
                            SettingsAction(stringResource(item.title), item.icon,
                                subtitle = if (item == SettingsSection.Account) state.account?.let {
                                    "${it.displayName?.takeIf(String::isNotBlank) ?: it.username} · ${stringResource(roleLabel(it.profile))}"
                                } ?: stringResource(item.summary) else stringResource(item.summary),
                                tag = "category-${item.name.lowercase()}") { section = item }
                        }
                    }
                }
                SettingsSection.Account -> {
                    SettingsGroup(stringResource(R.string.settings_group_account)) {
                        val acc = state.account
                        val role = acc?.let { stringResource(roleLabel(it.profile)) }
                        val header = if (acc != null) {
                            if (!acc.displayName.isNullOrBlank()) "${acc.displayName} (${acc.username}) · $role"
                            else "${acc.username} · $role"
                        } else stringResource(R.string.settings_connected)
                        ListItem(headlineContent = { Text(header) },
                            supportingContent = { Text(state.server) }, leadingContent = { Icon(Icons.Default.AccountCircle, null) })
                        SettingsAction(stringResource(R.string.settings_servers), Icons.Default.Dns) { servers = true }
                        if (state.account != null) SettingsAction(stringResource(R.string.settings_profile), Icons.Default.Badge) { profile = true }
                        if (state.account != null) SettingsAction(stringResource(R.string.login_devices), Icons.Default.QrCodeScanner,
                            tag = "login-devices") { feature = "login-devices" }
                        if (state.account != null) AvatarSettings(vm)
                        if (state.account != null) SettingsAction(stringResource(R.string.settings_change_password), Icons.Default.Lock) { password = true }
                        SettingsAction(stringResource(R.string.logout), Icons.AutoMirrored.Filled.Logout) { logout = true }
                    }
                    SettingsGroup("Last.fm") { LastfmSettings(vm) }
                    if (state.account?.isOwner == true) SettingsGroup(stringResource(R.string.settings_group_server_admin)) {
                        ModelRoleSettings(vm, settingsOwner)
                        ModelRoutingSettings(vm, settingsOwner)
                        WebManagement(vm, compact = true)
                    }
                }
                SettingsSection.Content -> ContentDisplay(vm, state)
                SettingsSection.Playback -> {
                    SettingsGroup(stringResource(R.string.settings_group_playback)) {
                        val qualityLabel: (Int) -> String = { rate -> if (rate == 0) resources.getString(R.string.quality_original) else resources.getString(R.string.quality_aac, rate) }
                        SettingsChoice(stringResource(R.string.settings_quality), qualityLabel(preferences.aacBitrate), Icons.Default.GraphicEq,
                            com.wildstring.app.data.PlaybackRequest.bitrates.map { it to qualityLabel(it) }, preferences.aacBitrate,
                            stringResource(R.string.settings_quality_hint), vm.settings::quality, tag = "quality")
                        SettingsChoice(stringResource(R.string.settings_lyric_follow), stringResource(R.string.seconds_value, preferences.lyricFollowSeconds), Icons.Default.Lyrics,
                            listOf(1, 2, 3, 5, 10).map { it to resources.getString(R.string.seconds_value, it) }, preferences.lyricFollowSeconds,
                            stringResource(R.string.settings_lyric_follow_hint), vm.settings::lyricFollowSeconds)
                        SettingsChoice(stringResource(R.string.settings_lyric_size), stringResource(lyricSizeLabel(preferences.lyricSize)), Icons.Default.FormatSize,
                            com.wildstring.app.data.LyricSize.entries.map { it to resources.getString(lyricSizeLabel(it)) }, preferences.lyricSize,
                            stringResource(R.string.settings_lyric_size_hint), vm.settings::lyricSize)
                        SettingsAction(stringResource(R.string.settings_diagnostics), Icons.Default.Troubleshoot, subtitle = stringResource(R.string.settings_diagnostics_hint)) { diagnostics = true }
                    }
                    SettingsGroup(stringResource(R.string.settings_group_devices)) {
                        val syncMode by vm.sharing.mode.collectAsStateWithLifecycle()
                        val syncSubtitle = stringResource(when (syncMode) {
                            "off" -> R.string.handoff_off_option
                            "auto" -> R.string.handoff_auto_option
                            else -> R.string.handoff_ask_option
                        })
                        SettingsAction(stringResource(R.string.settings_music_handoff), Icons.Default.Devices, subtitle = syncSubtitle) { feature = "devices" }

                        val castState by vm.cast.state.collectAsStateWithLifecycle()
                        val onlineCount = castState.nodes.count { it.online }
                        val castSubtitle = when {
                            onlineCount > 0 -> stringResource(R.string.cast_settings_summary_online, onlineCount)
                            castState.nodes.isNotEmpty() -> stringResource(R.string.cast_settings_summary_offline, castState.nodes.size)
                            else -> stringResource(R.string.cast_settings_summary_empty)
                        }
                        SettingsAction(
                            title = stringResource(R.string.cast_settings_heading),
                            icon = Icons.Default.Cast,
                            subtitle = castSubtitle,
                            tag = "cast-nodes",
                        ) { castNodesOpen = true }
                    }
                }
                SettingsSection.Podcast -> {
                    SettingsGroup(stringResource(R.string.settings_podcast_resume)) {
                        val podcastMode by vm.podcastProgress.mode.collectAsStateWithLifecycle()
                        SettingsChoice(stringResource(R.string.settings_podcast_resume), stringResource(when(podcastMode) { "auto" -> R.string.podcast_resume_auto_value; "restart" -> R.string.podcast_resume_restart_value; else -> R.string.podcast_resume_ask_value }), Icons.Default.Podcasts,
                            listOf("ask" to stringResource(R.string.podcast_resume_ask), "auto" to stringResource(R.string.podcast_resume_auto), "restart" to stringResource(R.string.podcast_resume_restart)), podcastMode,
                            change = vm.podcastProgress::mode)
                    }
                    SettingsGroup(stringResource(R.string.podcast_continue_group)) {
                        val cloud by vm.podcastCloud.collectAsStateWithLifecycle()
                        LaunchedEffect(settingsOwner) { vm.refreshPodcastQueuePreferences() }
                        val autoContinue = cloud.preferences?.autoContinue ?: vm.settings.podcastContinuePreference().autoContinue
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.podcast_continue)) },
                            supportingContent = { Text(stringResource(R.string.podcast_continue_hint)) },
                            leadingContent = { Icon(Icons.Default.Podcasts, null) },
                            trailingContent = { Switch(autoContinue, vm::updatePodcastAutoContinue) },
                        )
                        cloud.preferencesError?.let { message ->
                            Text(message, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            SettingsButton({ vm.updatePodcastAutoContinue(autoContinue) }, Modifier.padding(horizontal = 8.dp)) { Text(stringResource(R.string.podcast_sync_retry)) }
                        }
                    }
                    podcastPlayback?.let { playback ->
                        SettingsGroup(stringResource(R.string.settings_group_podcast_cache)) {
                            val savePodcastPlayback: (com.wildstring.app.data.PodcastPlaybackSettings) -> Unit = save@{ next ->
                                if (savingPodcastPlayback || settingsOwner != vm.repository.session.cacheScope()) return@save
                                podcastPlayback = next; savingPodcastPlayback = true
                                scope.launch {
                                    try {
                                        val saved = vm.repository.updatePodcastPlaybackSettings(next, settingsOwner)
                                        if (settingsOwner == vm.repository.session.cacheScope()) {
                                            podcastPlayback = saved; message = resources.getString(R.string.podcast_cache_saved)
                                        }
                                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                    catch (_: Exception) {
                                        if (settingsOwner == vm.repository.session.cacheScope()) {
                                            podcastPlayback = playback; message = resources.getString(R.string.podcast_cache_failed)
                                        }
                                    } finally { if (settingsOwner == vm.repository.session.cacheScope()) savingPodcastPlayback = false }
                                }
                            }
                            ListItem(
                                headlineContent = { Text(stringResource(R.string.podcast_cache_current)) },
                                supportingContent = { Text(stringResource(R.string.podcast_cache_current_hint)) },
                                leadingContent = { Icon(Icons.Default.Podcasts, null) },
                                trailingContent = { Switch(playback.autoCacheCurrent, { enabled -> savePodcastPlayback(playback.copy(autoCacheCurrent = enabled)) }, enabled = !savingPodcastPlayback) },
                            )
                            ListItem(
                                headlineContent = { Text(stringResource(R.string.podcast_prefetch)) },
                                supportingContent = { Text(stringResource(R.string.podcast_prefetch_hint)) },
                                leadingContent = { Icon(Icons.Default.SkipNext, null) },
                                trailingContent = { Switch(playback.prefetchNext, { enabled -> savePodcastPlayback(playback.copy(prefetchNext = enabled)) }, enabled = !savingPodcastPlayback) },
                            )
                            SettingsChoice(
                                stringResource(R.string.podcast_cache_network),
                                stringResource(when (playback.networkPolicy) { "off" -> R.string.network_off; "any" -> R.string.network_any; else -> R.string.network_wifi }),
                                Icons.Default.NetworkCheck,
                                listOf("off" to stringResource(R.string.network_off), "wifi" to stringResource(R.string.network_wifi_recommended), "any" to stringResource(R.string.network_any)),
                                playback.networkPolicy,
                                stringResource(R.string.podcast_cache_network_hint),
                                change = { policy -> savePodcastPlayback(playback.copy(networkPolicy = policy)) },
                            )
                        }
                    }
                    SettingsGroup(stringResource(R.string.podcast_download_tasks)) {
                        SettingsAction(stringResource(R.string.podcast_download_tasks), Icons.Default.Downloading, tag = "podcast-download-tasks") {
                            downloadTasks = true
                        }
                    }
                }
                SettingsSection.Appearance -> {
                    SettingsGroup {
                        ThemeChoices(preferences.appearance, vm.settings::appearance)
                        state.account?.let { account -> LanguageChoice(vm, account.language) { message = it } }
                        SettingsChoice(stringResource(R.string.settings_song_list_size), stringResource(songListSizeLabel(preferences.songListSize)), Icons.Default.FormatSize,
                            com.wildstring.app.data.SongListSize.entries.map { it to resources.getString(songListSizeLabel(it)) }, preferences.songListSize,
                            change = vm.settings::songListSize, tag = "song-list-size")
                        ListItem(headlineContent = { Text(stringResource(R.string.settings_interface_animations)) }, supportingContent = { Text(stringResource(R.string.settings_interface_animations_hint)) },
                            leadingContent = { Icon(Icons.Default.Animation, null) },
                            trailingContent = { Switch(preferences.interfaceAnimations, null) },
                            modifier = Modifier.testTag("interface-animations").toggleable(value = preferences.interfaceAnimations, role = Role.Switch, onValueChange = vm.settings::interfaceAnimations))
                        SettingsChoice(stringResource(R.string.settings_orientation), stringResource(when (preferences.orientation) { "portrait" -> R.string.orientation_portrait; "sensor" -> R.string.orientation_sensor; else -> R.string.orientation_auto }), Icons.Default.ScreenRotation,
                            listOf("auto" to stringResource(R.string.orientation_auto_option), "portrait" to stringResource(R.string.orientation_portrait), "sensor" to stringResource(R.string.orientation_sensor_option)), preferences.orientation,
                            stringResource(R.string.settings_orientation_hint), change = vm.settings::orientation)
                        HapticSettings(preferences.haptics, vm.settings::haptics)
                    }
                }
                SettingsSection.Storage -> {
                    SettingsGroup(stringResource(R.string.settings_group_cache)) {
                        CacheLimit(stringResource(R.string.cache_metadata), usage.first, preferences.metadataMb, CacheLimits.metadataMb) { vm.settings.limits(it, preferences.artworkMb, preferences.audioMb) }
                        CacheLimit(stringResource(R.string.cache_artwork), usage.second, preferences.artworkMb, CacheLimits.artworkMb) { vm.settings.limits(preferences.metadataMb, it, preferences.audioMb) }
                        CacheLimit(stringResource(R.string.cache_audio), usage.third, preferences.audioMb, CacheLimits.audioMb, tag = "audio-cache") { vm.settings.limits(preferences.metadataMb, preferences.artworkMb, it) }
                        SettingsAction(stringResource(if (clearing) R.string.cache_clearing else R.string.cache_clear), Icons.Default.DeleteOutline, enabled = !clearing) {
                            clearing = true
                            scope.launch { vm.clearCache().join(); clearing = false; message = resources.getString(R.string.cache_cleared) }
                        }
                        Text(stringResource(R.string.cache_summary, formatBytes(usage.first + usage.second + usage.third)),
                            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    SettingsGroup(stringResource(R.string.settings_downloads)) {
                        SettingsAction(stringResource(R.string.offline_music), Icons.Default.Download,
                            subtitle = stringResource(R.string.settings_downloads_summary), tag = "downloads") { feature = "offline" }
                    }
                    SettingsGroup(stringResource(R.string.ink_model_group)) {
                        HANDWRITING_LANGUAGES.forEachIndexed { idx, lang ->
                            if (idx > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                            val packState = modelStates[lang] ?: ModelPackState.Unknown
                            val langName = stringResource(if (lang == "zh-Hans") R.string.ink_language_cn else R.string.ink_language_en)
                            val statusText = when (packState) {
                                ModelPackState.Unknown -> stringResource(R.string.ink_model_status_unknown)
                                ModelPackState.NotDownloaded -> stringResource(R.string.ink_model_status_not_downloaded)
                                ModelPackState.Downloading -> stringResource(R.string.ink_model_status_downloading)
                                ModelPackState.Downloaded -> stringResource(R.string.ink_model_status_downloaded)
                                is ModelPackState.Failed -> stringResource(R.string.ink_model_status_failed)
                            }
                            val highlighted = highlightLanguage == lang
                            val target = if (highlighted) remember { BringIntoViewRequester() } else null
                            if (target != null) LaunchedEffect(target) { target.bringIntoView() }
                            ListItem(
                                modifier = Modifier.testTag("ink-model-row-$lang").then(
                                    if (target != null) Modifier.bringIntoViewRequester(target) else Modifier
                                ),
                                colors = ListItemDefaults.colors(
                                    containerColor = if (highlighted) MaterialTheme.colorScheme.secondaryContainer
                                        else MaterialTheme.colorScheme.surface,
                                ),
                                headlineContent = { Text(langName) },
                                supportingContent = {
                                    Text(
                                        statusText,
                                        color = if (packState is ModelPackState.Failed) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                leadingContent = { Icon(Icons.Default.Translate, null) },
                                trailingContent = {
                                    when (packState) {
                                        ModelPackState.Downloading -> WildSpinner(SpinnerSize.Md20)
                                        ModelPackState.Downloaded -> SettingsButton(
                                            onClick = { vm.handwritingModels.remove(lang) },
                                            modifier = Modifier.testTag("ink-model-remove-$lang"),
                                        ) { Text(stringResource(R.string.ink_model_remove)) }
                                        is ModelPackState.Failed -> SettingsButton(
                                            onClick = { vm.handwritingModels.download(lang) },
                                            modifier = Modifier.testTag("ink-model-retry-$lang"),
                                        ) { Text(stringResource(R.string.books_retry)) }
                                        else -> SettingsButton(
                                            onClick = { vm.handwritingModels.download(lang) },
                                            modifier = Modifier.testTag("ink-model-download-$lang"),
                                        ) { Text(stringResource(R.string.ink_model_download)) }
                                    }
                                },
                            )
                        }
                        if (modelStates.values.any { it is ModelPackState.Downloading }) {
                            Text(
                                stringResource(R.string.ink_model_bg_hint),
                                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    SettingsGroup(stringResource(R.string.reader_fonts_group)) {
                        val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                            if (uri != null) vm.readerFonts.upload(uri)
                        }
                        if (readerFontsState.loading && readerFontsState.items.isEmpty()) {
                            WildProgressBar(Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                        } else if (readerFontsState.items.isEmpty()) {
                            Text(
                                stringResource(R.string.reader_fonts_empty),
                                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            readerFontsState.items.forEachIndexed { idx, font ->
                                if (idx > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                                val dl = readerFontsState.downloads[font.id] ?: FontDownloadState.NotDownloaded
                                val statusText = when (dl) {
                                    FontDownloadState.Downloading -> stringResource(R.string.reader_fonts_downloading)
                                    FontDownloadState.Downloaded -> stringResource(R.string.reader_fonts_cached)
                                    is FontDownloadState.Failed -> dl.message.ifBlank { stringResource(R.string.reader_fonts_failed) }
                                    FontDownloadState.NotDownloaded -> stringResource(R.string.reader_fonts_not_downloaded)
                                }
                                ListItem(
                                    modifier = Modifier.testTag("reader-font-row-${font.id}"),
                                    headlineContent = { Text(font.name, fontFamily = readerFontsState.loadedFamilies[font.id] ?: FontFamily.Default) },
                                    supportingContent = {
                                        Text(
                                            "${font.format.uppercase()} · ${formatBytes(font.fileSize)} · $statusText",
                                            style = WildStringType.numeric(MaterialTheme.typography.bodyMedium),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            color = if (dl is FontDownloadState.Failed) MaterialTheme.colorScheme.error
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    },
                                    leadingContent = { Icon(Icons.Default.FontDownload, null) },
                                    trailingContent = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            when (dl) {
                                                FontDownloadState.Downloading -> WildSpinner(SpinnerSize.Md20)
                                                FontDownloadState.Downloaded -> SettingsButton(onClick = { vm.readerFonts.removeLocal(font) }) {
                                                    Text(stringResource(R.string.reader_fonts_remove_local))
                                                }
                                                is FontDownloadState.Failed -> SettingsButton(onClick = { vm.readerFonts.ensureDownloaded(font) }) {
                                                    Text(stringResource(R.string.books_retry))
                                                }
                                                FontDownloadState.NotDownloaded -> SettingsButton(onClick = { vm.readerFonts.ensureDownloaded(font) }) {
                                                    Text(stringResource(R.string.reader_fonts_download))
                                                }
                                            }
                                            if (readerFontsState.canManage) {
                                                IconButton(onClick = { deletingFont = font }) {
                                                    Icon(Icons.Default.DeleteOutline, stringResource(R.string.reader_fonts_delete_server))
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                        readerFontsState.error?.let {
                            Text(
                                it,
                                Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (readerFontsState.canManage) {
                            SettingsAction(
                                stringResource(if (readerFontsState.uploading) R.string.reader_fonts_uploading else R.string.reader_fonts_upload),
                                Icons.Default.UploadFile,
                                enabled = !readerFontsState.uploading,
                                tag = "reader-font-upload",
                            ) {
                                fontPicker.launch(
                                    arrayOf(
                                        "font/ttf",
                                        "font/otf",
                                        "application/x-font-ttf",
                                        "application/vnd.ms-opentype",
                                        "application/octet-stream",
                                    )
                                )
                            }
                        }
                        deletingFont?.let { target ->
                            AlertDialog(
                                onDismissRequest = { deletingFont = null },
                                title = { Text(stringResource(R.string.reader_fonts_delete_server)) },
                                text = { Text(stringResource(R.string.reader_fonts_delete_confirm, target.name)) },
                                confirmButton = {
                                    TextButton(onClick = {
                                        deletingFont = null
                                        vm.readerFonts.deleteServer(target)
                                    }) { Text(stringResource(R.string.books_delete)) }
                                },
                                dismissButton = {
                                    TextButton(onClick = { deletingFont = null }) { Text(stringResource(R.string.cancel)) }
                                },
                            )
                        }
                    }
                }
                SettingsSection.ReaderModels -> ReaderModelSettings(vm.readerModels)
                SettingsSection.Assistant -> {
                    SettingsGroup() {
                        val unread = if (inbox.owner == vm.repository.session.cacheScope() && inbox.unread > 0)
                            stringResource(R.string.settings_unread, inbox.unread) else null
                        SettingsAction(stringResource(R.string.notifications), Icons.Default.Notifications,
                            subtitle = unread, tag = "inbox") { feature = "notifications" }
                        SettingsAction(stringResource(R.string.settings_research), Icons.Default.TravelExplore) { feature = "research" }
                        SettingsAction(stringResource(R.string.settings_notifications), Icons.Default.Notifications) { feature = "channels" }
                    }
                }
                SettingsSection.About -> {
                    SettingsGroup(stringResource(R.string.update_title)) {
                        com.wildstring.app.update.UpdateSettings(updater)
                    }
                    SettingsGroup(stringResource(R.string.settings_diagnostics_group)) {
                        val logging by DiagnosticLog.enabled.collectAsStateWithLifecycle()
                        SettingsAction(stringResource(R.string.developer_options), Icons.Default.Code,
                            subtitle = stringResource(if (logging) R.string.diagnostics_active else R.string.diagnostics_idle),
                            tag = "developer-options") { developerOptions = true }
                        SettingsAction(
                            stringResource(R.string.settings_crash_reports),
                            Icons.Default.BugReport,
                            subtitle = stringResource(R.string.settings_crash_reports_summary),
                            tag = "crash-reports",
                        ) { crashReports = true }
                    }
                    SettingsGroup(stringResource(R.string.settings_version_group)) {
                        AboutBuild(
                            title = stringResource(R.string.about_client),
                            showLogo = true,
                            version = "${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}" + if (BuildConfig.BUILD_DIRTY) " dirty" else "",
                            commitTime = BuildConfig.COMMIT_TIME,
                            sha = BuildConfig.GIT_SHA,
                            copy = copyHash,
                        )
                        state.serverVersion?.let { version ->
                            val build = state.serverBuild
                            AboutBuild(
                                title = stringResource(R.string.about_server),
                                version = version + (build?.buildNumber?.let { "+$it" } ?: "") + if (build?.dirty == true) " dirty" else "",
                                commitTime = build?.commitTime.orEmpty(),
                                sha = build?.commitSha.orEmpty(),
                                copy = copyHash,
                            )
                        }
                    }
                }
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Spacer(Modifier.height(WildStringSpacing.related))
            }
        }
    }
    if (servers) ServersScreen(vm) { servers = false }
    if (developerOptions) DeveloperOptionsDialog { developerOptions = false }
    if (diagnostics) PlaybackDiagnosticsDialog(vm) { diagnostics = false }
    if (crashReports) CrashReportsDialog { crashReports = false }
    if (downloadTasks) PodcastDownloadQueueDialog(vm = vm, onDismiss = { downloadTasks = false })
    if (castNodesOpen) CastNodesDialog(vm) { castNodesOpen = false }
    feature?.let { route ->
        FeatureDialog(vm, route, onOpenAction = { target, _ ->
            if (target == "library") { back(); vm.navigate("library") }
        }) { feature = null }
    }
    if (logout) AlertDialog(onDismissRequest = { logout = false }, title = { Text(stringResource(R.string.logout_title)) }, text = { Text(stringResource(R.string.logout_message)) }, confirmButton = { TextButton({ logout = false; back(); vm.logout() }, destructive = true) { Text(stringResource(R.string.logout)) } }, dismissButton = { TextButton({ logout = false }) { Text(stringResource(R.string.cancel)) } })
    if (profile) ProfileDialog(vm) { profile = false }
    if (password) PasswordDialog(vm) { password = false }
}

@Composable private fun AboutBuild(title: String, version: String, commitTime: String, sha: String, copy: (String) -> Unit, showLogo: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    if (!showLogo) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (showLogo) Image(painterResource(R.drawable.ic_wildstring), null, Modifier.size(40.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                Text(version, style = WildStringType.numeric(MaterialTheme.typography.bodyMedium), fontFamily = FontFamily.Monospace, color = colors.onSurface)
            }
        }
        if (commitTime.isNotBlank()) {
            val label = stringResource(R.string.about_commit_time, "")
            Text(
                buildAnnotatedString {
                    append(label)
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum", color = colors.onSurface)) {
                        append(commitTime)
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        if (sha.isNotBlank()) {
            SettingsButton({ copy(sha) }, Modifier.fillMaxWidth().testTag("about-hash-$title")) {
                Column(Modifier.weight(1f).padding(vertical = WildStringSpacing.related),
                    verticalArrangement = Arrangement.spacedBy(WildStringSpacing.optical)) {
                    Text(stringResource(R.string.about_commit_hash), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Text(sha, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = colors.onSurface)
                }
                Spacer(Modifier.width(WildStringSpacing.related))
                Icon(Icons.Default.ContentCopy, stringResource(android.R.string.copy))
            }
        }
    }
}

@Composable
private fun ThemeChoices(value: String, change: (String) -> Unit) {
    val previewHeight = 58.dp
    val titleStroke = 4.dp
    val subtitleStroke = 3.dp
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.settings_day_night), style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth().selectableGroup().testTag("setting-day-night"),
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for ((mode, label) in listOf("system" to R.string.appearance_system,
                "light" to R.string.appearance_light, "dark" to R.string.appearance_dark)) {
                val selected = mode == value
                val colors = MaterialTheme.colorScheme
                val shape = MaterialTheme.shapes.medium
                Column(Modifier.weight(1f).clip(shape)
                    .border(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
                    .selectable(selected, role = Role.RadioButton) { change(mode) }
                    .testTag("setting-theme-$mode").padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.fillMaxWidth().height(previewHeight).clip(MaterialTheme.shapes.extraSmall)
                        .background(if (mode == "dark") darkColors.surfaceVariant else lightColors.surfaceVariant)) {
                        if (mode == "system") Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                            .fillMaxWidth(.5f).background(darkColors.surfaceVariant))
                        Row(Modifier.align(Alignment.Center).widthIn(max = 104.dp).padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.weight(1f, fill = false).widthIn(max = 38.dp).aspectRatio(1f)
                                .background(lightColors.primaryContainer, MaterialTheme.shapes.extraSmall),
                                contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.MusicNote, null, Modifier.size(18.dp), tint = lightColors.primary)
                            }
                            val tint = if (mode == "light") lightColors.onSurface else darkColors.onSurface
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Box(Modifier.fillMaxWidth().height(titleStroke).background(tint, WildStringShapes.pill))
                                Box(Modifier.fillMaxWidth(.65f).height(subtitleStroke).background(tint.copy(alpha = .5f), WildStringShapes.pill))
                            }
                        }
                        if (selected) Icon(Icons.Default.CheckCircle, null, Modifier.align(Alignment.TopEnd)
                            .padding(2.dp).size(17.dp).background(colors.surface, androidx.compose.foundation.shape.CircleShape), tint = colors.primary)
                    }
                    Text(stringResource(label), color = if (selected) colors.primary else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}

@Composable
internal fun SettingsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick = onClick, modifier = modifier.heightIn(min = WildStringSizes.touchTarget), enabled = enabled,
        shape = WildStringShapes.control, contentPadding = PaddingValues(horizontal = WildStringSpacing.group),
        colors = if (destructive) destructiveOutlinedColors() else ButtonDefaults.outlinedButtonColors(),
        content = content,
    )
}

@Composable internal fun SettingsGroup(
    title: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (trailing != null) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (title != null) {
                    Text(
                        title,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                trailing()
            }
        } else if (title != null) {
            Text(title, Modifier.padding(start = 16.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable internal fun SettingsAction(title: String, icon: ImageVector, enabled: Boolean = true, subtitle: String? = null, tag: String = title, action: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = subtitle?.let { { Text(it) } },
        leadingContent = { Icon(icon, null) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
        modifier = Modifier.testTag("setting-$tag").clickable(enabled = enabled, onClick = action),
    )
}

@Composable internal fun <T> SettingsChoice(title: String, value: String, icon: ImageVector, choices: List<Pair<T, String>>, selected: T,
    description: String? = null, change: (T) -> Unit, tag: String = title) {
    var open by rememberSaveable { mutableStateOf(false) }
    val feedback = LocalSettingsFeedback.current
    ListItem(headlineContent = { Text(title) }, supportingContent = { Text(value, style = WildStringType.numeric(LocalTextStyle.current)) }, leadingContent = { Icon(icon, null) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) }, modifier = Modifier.testTag("setting-$tag").clickable { open = true })
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(title) }, text = {
        Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()).testTag("setting-choices-$tag")) {
            description?.let { Text(it, Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodySmall) }
            choices.forEach { (id, label) ->
                Row(Modifier.fillMaxWidth().testTag("setting-option-$tag-$id").selectable(selected == id, role = Role.RadioButton, onClick = { feedback(); change(id); open = false })
                    .padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected == id, onClick = null)
                    Text(label, Modifier.padding(start = 16.dp), style = WildStringType.numeric(LocalTextStyle.current))
                }
            }
        }
    }, confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable private fun PasswordDialog(vm: MusicViewModel, dismiss: () -> Unit) {
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val count = next.codePointCount(0, next.length)
    AlertDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text(stringResource(R.string.settings_change_password)) },
        text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.password_note), fontSize = 12.sp)
            listOf(stringResource(R.string.current_password) to current, stringResource(R.string.new_password) to next, stringResource(R.string.confirm_password) to confirm).forEachIndexed { index, (label, value) ->
                OutlinedTextField(value, { text -> when (index) { 0 -> current = text.take(256); 1 -> next = text.take(256); else -> confirm = text.take(256) } }, label = { Text(label) },
                    singleLine = true, enabled = !busy, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
        } },
        confirmButton = { TextButton({
            busy = true; error = null
            scope.launch {
                try { vm.changePassword(current, next); dismiss() }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { error = com.wildstring.app.data.friendlyError(e) }
                finally { busy = false }
            }
        }, enabled = !busy && current.isNotEmpty() && count in 12..128 && confirm == next) { Text(stringResource(if (busy) R.string.password_changing else R.string.password_save)) } },
        dismissButton = { TextButton(dismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) } })
}

@Composable private fun ProfileDialog(vm: MusicViewModel, dismiss: () -> Unit) {
    val account = vm.state.value.account ?: return
    var username by remember { mutableStateOf(account.username) }
    var displayName by remember { mutableStateOf(account.displayName.orEmpty()) }
    var email by remember { mutableStateOf(account.email.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val usernameValid = username.trim().length in 1..32 && username.trim().all { it.isLetterOrDigit() || it in "_-." }
    val emailValid = email.isBlank() || (email.contains('@') && email.length <= 254)
    val changed = username.trim() != account.username || displayName.trim() != account.displayName.orEmpty() || email.trim() != account.email.orEmpty()

    AlertDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text(stringResource(R.string.profile_title)) },
        text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.profile_note), fontSize = 12.sp)
            OutlinedTextField(username, { username = it.take(32) }, label = { Text(stringResource(R.string.login_id)) },
                singleLine = true, enabled = !busy)
            OutlinedTextField(displayName, { displayName = it.take(50) }, label = { Text(stringResource(R.string.display_name)) },
                singleLine = true, enabled = !busy)
            OutlinedTextField(email, { email = it.take(254) }, label = { Text(stringResource(R.string.email_profile)) },
                singleLine = true, enabled = !busy,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Email))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
        } },
        confirmButton = { TextButton({
            busy = true; error = null
            scope.launch {
                try {
                    vm.updateProfile(username.trim(), displayName.trim(), email.trim())
                    dismiss()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = com.wildstring.app.data.friendlyError(e)
                } finally {
                    busy = false
                }
            }
        }, enabled = !busy && usernameValid && emailValid && changed) { Text(stringResource(if (busy) R.string.saving else R.string.profile_save)) } },
        dismissButton = { TextButton(dismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) } })
}

@Composable private fun CacheLimit(label: String, used: Long, value: Int, options: List<Int>, tag: String = label, change: (Int) -> Unit) {
    val resources = LocalResources.current
    val limit: (Int) -> String = { mb -> when {
        mb == 0 -> resources.getString(R.string.cache_off)
        mb >= 1024 -> resources.getString(R.string.cache_gb, mb / 1024)
        else -> resources.getString(R.string.cache_mb, mb)
    } }
    SettingsChoice(label, stringResource(R.string.cache_limit_value, limit(value), formatBytes(used)), Icons.Default.Storage,
        options.map { it to limit(it) }, value, change = change, tag = tag)
}

/** Account-wide interface language; saved on the server so every device follows it. */
@Composable private fun LanguageChoice(vm: MusicViewModel, current: String?, report: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var saving by remember { mutableStateOf(false) }
    val selected = com.wildstring.app.AppLanguage.normalize(current)
    val choices = listOf("auto" to stringResource(R.string.language_auto), "zh" to stringResource(R.string.language_zh), "en" to stringResource(R.string.language_en))
    SettingsChoice(stringResource(R.string.settings_language), choices.first { it.first == selected }.second, Icons.Default.Language,
        choices, selected, stringResource(R.string.settings_language_hint), change = { next ->
            if (!saving && next != selected) {
                saving = true
                scope.launch {
                    // MainActivity applies the saved account language, so no local apply here.
                    try { vm.updateLanguage(next) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { report(resources.getString(R.string.language_failed)) }
                    finally { saving = false }
                }
            }
        }, tag = "language")
}

@androidx.annotation.StringRes internal fun roleLabel(profile: String): Int = when (profile) {
    "owner" -> R.string.role_owner
    else -> R.string.role_user
}

@androidx.annotation.StringRes internal fun lyricSizeLabel(size: com.wildstring.app.data.LyricSize): Int = when (size) {
    com.wildstring.app.data.LyricSize.SMALL -> R.string.size_small
    com.wildstring.app.data.LyricSize.MEDIUM -> R.string.size_medium_default
    com.wildstring.app.data.LyricSize.LARGE -> R.string.size_large
}

@androidx.annotation.StringRes internal fun songListSizeLabel(size: com.wildstring.app.data.SongListSize): Int = when (size) {
    com.wildstring.app.data.SongListSize.SMALL -> R.string.size_small
    com.wildstring.app.data.SongListSize.MEDIUM -> R.string.size_medium_recommended
    com.wildstring.app.data.SongListSize.LARGE -> R.string.size_large
}

@Composable
internal fun HapticSettings(enabled: Boolean, change: (Boolean) -> Unit) {
    val feedback = LocalTactileFeedback.current
    var preview by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_haptics)) },
        supportingContent = { Text(stringResource(R.string.settings_haptics_hint)) },
        leadingContent = { Icon(Icons.Default.Vibration, null) },
        trailingContent = { Switch(enabled, null) },
        modifier = Modifier.testTag("haptics-toggle").toggleable(value = enabled, role = Role.Switch) {
            change(it)
            if (it) feedback(TactileKind.ToggleOn) else preview = false
        },
    )
    if (enabled) {
        OutlinedButton(
            onClick = { preview = true },
            shape = WildStringShapes.control,
            modifier = Modifier.padding(start = 56.dp, bottom = 12.dp).testTag("haptics-preview"),
        ) {
            Text(stringResource(R.string.haptics_preview))
        }
    }
    if (enabled && preview) {
        AlertDialog(
            onDismissRequest = { preview = false },
            title = { Text(stringResource(R.string.haptics_preview)) },
            text = {
                Column {
                    Text(stringResource(R.string.haptics_preview_hint), style = MaterialTheme.typography.bodyMedium)
                    listOf(
                        R.string.haptics_tap to TactileKind.Tap,
                        R.string.haptics_select to TactileKind.Select,
                        R.string.haptics_confirm to TactileKind.Confirm,
                    ).forEach { (label, kind) ->
                        SettingsButton(onClick = { feedback(kind) }, modifier = Modifier.fillMaxWidth().padding(top = WildStringSpacing.related)) {
                            Text(stringResource(label))
                        }
                    }
                }
            },
            confirmButton = { SettingsButton(onClick = { preview = false }) { Text(stringResource(R.string.done)) } },
        )
    }
}
