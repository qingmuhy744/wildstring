@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.text.HtmlCompat
import com.wildstring.app.data.mayAdd
import com.wildstring.app.data.PodcastDetail
import com.wildstring.app.data.PodcastEpisode
import com.wildstring.app.data.PodcastShowQueuePreference
import com.wildstring.app.data.PodcastSummary
import com.wildstring.app.data.PodcastPublisher
import com.wildstring.app.data.EpisodeProgress
import com.wildstring.app.data.effectiveShowPreference
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.podcastPublishedMillis
import com.wildstring.app.data.normalizeDeliveryAction
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import com.wildstring.app.ui.designsystem.SkeletonBlock
import com.wildstring.app.ui.designsystem.SkeletonLine
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.TwoPaneSplitShell
import com.wildstring.app.ui.designsystem.DetailHeroShell

private fun podcastDescription(raw: String): String =
    HtmlCompat.fromHtml(raw, HtmlCompat.FROM_HTML_MODE_COMPACT)
        .toString()
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

@Composable
fun PodcastChannelPage(
    vm: MusicViewModel,
    tabReselections: Flow<String>,
    modifier: Modifier = Modifier,
    foreground: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    val state by vm.state.collectAsStateWithLifecycle()
    val output by vm.cast.state.collectAsStateWithLifecycle()
    val currentEpisode = output.displayedTrack(state.current)?.podcastEpisodeId
    val playing = if (output.isCasting) output.activeState?.state in setOf("playing", "buffering") else state.playing
    val positions by vm.podcastProgress.positions.collectAsStateWithLifecycle()
    val browser by vm.podcastBrowser.state.collectAsStateWithLifecycle()
    val cloud by vm.podcastCloud.collectAsStateWithLifecycle()
    val queuedEpisodes = remember(cloud.queue) { cloud.queue.mapTo(mutableSetOf()) { it.episodeId } }
    val owner = vm.repository.session.cacheScope()
    val podcasts = browser.podcasts.takeIf { browser.owner == owner }.orEmpty()
    val loading = browser.owner != owner || !browser.listLoaded || browser.listLoading
    val pageStates = rememberSaveableStateHolder()
    val subscriptions = rememberLazyListState()
    val podcastPage = vm.navigation.podcastPage
    val selectedId = podcastPage.selectedId
    LaunchedEffect(tabReselections, podcastPage, foreground) {
        if (!foreground) return@LaunchedEffect
        tabReselections.collect { tab ->
            if (tab != "podcast") return@collect
            if (podcastPage.panes.size > 1) podcastPage.open(PodcastPane.Subscriptions)
            else subscriptions.requestScrollToItem(0)
        }
    }
    var exploring by remember(owner) { mutableStateOf(false) }
    var showQueueSheet by remember(owner) { mutableStateOf(false) }
    var autoDownloadPodcast by remember(owner) { mutableStateOf<PodcastSummary?>(null) }
    val sharing = state.sharing
    val libraries = sharing.data?.spaces.orEmpty().filter { it.kind == "podcast" }
    val displayed = libraries.filter { it.displayed }
    val targets = libraries.filter { it.role.mayAdd }
    var browsing by rememberSaveable(owner) { mutableStateOf(false) }
    if (browsing) PodcastLibraryDialog(
        displayed, podcasts, browser.listLoading || sharing.data == null, sharing.error ?: browser.listError,
        retry = { vm.refreshSharing(); vm.podcastBrowser.reloadList() },
        close = { browsing = false },
        select = { id -> browsing = false; vm.openPodcast(id) },
    )
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val currentPending = currentEpisode?.takeIf { it in queuedEpisodes && vm.followsPodcastQueue }
    val favoriteIds by vm.repository.podcastFavoriteIds.collectAsStateWithLifecycle()
    LaunchedEffect(owner) { vm.refreshSharing() }

    LaunchedEffect(owner, browser.listLoaded) { vm.podcastBrowser.ensureList() }
    LaunchedEffect(owner) {
        if (owner != null) {
            vm.refreshPodcastCloud()
            vm.refreshPodcastFavoriteIds()
        }
    }
    LaunchedEffect(cloud.notice) {
        cloud.notice?.let { vm.notify(it); vm.clearPodcastQueueNotice() }
    }
    LaunchedEffect(owner, selectedId, selectedId in browser.loadedDetails) { selectedId?.let(vm.podcastBrowser::ensureDetail) }
    val pageNotice by vm.podcastProgress.pageNotice.collectAsStateWithLifecycle()

    Box(modifier = modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val canSplit = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad && maxWidth >= 760.dp
            val list: @Composable () -> Unit = {
                pageStates.SaveableStateProvider("list") {
                    PodcastListView(
                        vm = vm,
                        listState = subscriptions,
                        podcasts = podcasts.filter { it.followed },
                        selectedId = selectedId,
                        onLibrary = { browsing = true },
                        librariesEmpty = libraries.isEmpty(),
                        displayed = displayed.isNotEmpty(),
                        canAdd = targets.isNotEmpty(),
                        onFollow = vm::togglePodcastFollow,
                        onAutoDownload = { autoDownloadPodcast = it },
                        loading = loading || (sharing.data == null && sharing.error == null),
                        loadError = sharing.error ?: browser.listError.takeIf { browser.owner == owner },
                        onSelect = { vm.openPodcast(it.id) },
                        onExplore = { exploring = true },
                        onRefreshAll = {
                            vm.refreshSharing()
                            vm.podcastBrowser.reloadList()
                            vm.refreshPodcastCloud()
                        },
                        queueHeader = {
                            PodcastUnifiedQueueBanner(
                                cloud = cloud,
                                currentPending = currentPending,
                                playing = playing,
                                onOpenQueue = { showQueueSheet = true },
                                onPlayAll = {
                                    if (phone && currentPending != null) vm.toggle() else vm.playPodcastPendingQueue()
                                },
                                onRetry = vm::retryPodcastQueueSync,
                            )
                        },
                    )
                }
            }
            PodcastSpeechLayout(vm, selectedId) { openSpeech, side ->
                val split = canSplit && !side
                TwoPaneSplitShell(if (split) 260.dp else null,
                    Modifier.fillMaxSize().testTag(if (split) "podcast-two-pane" else "podcast-single-pane"), sidebar = list) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        val provider = entryProvider<PodcastPane> {
                            entry(PodcastPane.Subscriptions, contentKey = PodcastPane.Subscriptions.contentKey) {
                                if (!split) list()
                                else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(stringResource(R.string.podcast_select_show), Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            entry<PodcastPane.Publisher>(clazzContentKey = { it.contentKey }) { entry ->
                                Box(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                                    PodcastPublisherPage(vm, entry.publisher, onBack = vm::back, onSelect = { vm.openPodcast(it.id) })
                                }
                            }
                            entry<PodcastPane.Show>(clazzContentKey = { it.contentKey }) { (id) ->
                                val selectedDetail = browser.details[id].takeIf { browser.owner == owner }
                                val selectedPodcast = selectedDetail?.podcast ?: podcasts.find { it.id == id }
                                    ?: PodcastSummary(id, state.current?.takeIf { it.podcast?.podcastId == id }?.album
                                        ?: stringResource(R.string.pod_scr_episodes_fallback), feedUrl = "")
                                val detailLoading = browser.owner != owner || id !in browser.loadedDetails || id in browser.loadingDetails
                                Box(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                                    pageStates.SaveableStateProvider("detail:${selectedPodcast.id}") {
                                        PodcastDetailView(
                                            vm = vm,
                                            onFindSpeech = { openSpeech(null, "") },
                                            podcast = selectedPodcast,
                                            detail = selectedDetail,
                                            positions = positions,
                                            loading = detailLoading,
                                            loadError = browser.detailErrors[selectedPodcast.id].takeIf { browser.owner == owner },
                                            onBack = vm::back,
                                            showBack = !split,
                                            onRefresh = { vm.podcastBrowser.refresh(selectedPodcast.id) },
                                            onSync = { library -> vm.podcastBrowser.refresh(selectedPodcast.id, library) },
                                            onPlayEpisode = { ep ->
                                                if (ep.id == currentEpisode) vm.toggle() else vm.playPodcastEpisode(ep, selectedPodcast)
                                            },
                                            onRestartEpisode = { ep -> vm.playPodcastEpisode(ep, selectedPodcast, positionMs = 0L) },
                                            onQueueEpisode = { ep, next ->
                                                vm.addPodcastEpisodeToQueue(ep, selectedPodcast, next)
                                            },
                                            onRemoveQueuedEpisode = vm::removePodcastQueueEpisode,
                                            isEpisodeQueued = { it in queuedEpisodes },
                                            isEpisodeActive = { it == currentEpisode },
                                            playing = playing,
                                            isEpisodeFavorite = { epId -> epId in favoriteIds },
                                            onToggleFavorite = { episodeId, loved ->
                                                vm.togglePodcastEpisodeFavorite(episodeId, loved)
                                            },
                                            onToggleCompleted = { episodeId, completed ->
                                                vm.markPodcastEpisodeCompleted(episodeId, completed)
                                            },
                                            showPreference = cloud.preferences?.let { effectiveShowPreference(it, selectedPodcast.id) },
                                            preferenceLoading = cloud.preferencesLoading && cloud.preferences == null,
                                            preferenceError = cloud.preferencesError,
                                            onShowPreference = { action, limit -> vm.updatePodcastShowPreference(selectedPodcast.id, action, limit) },
                                            onRetryPreference = vm::refreshPodcastQueuePreferences,
                                            onFollow = { vm.togglePodcastFollow(selectedPodcast) },
                                            onAutoDownload = { autoDownloadPodcast = selectedPodcast },
                                            onReadDownloads = { vm.podcastBrowser.refresh(selectedPodcast.id) },
                                            onSaveEpisode = { episode -> scope.launch {
                                                try {
                                                    val result = vm.repository.savePodcastEpisode(episode.id, !episode.resourceSaved)
                                                    if (owner != vm.repository.session.cacheScope()) return@launch
                                                    val current = vm.podcastBrowser.state.value.details[episode.podcastId]
                                                    current?.let { detail -> vm.podcastBrowser.remember(detail.copy(episodes = detail.episodes.map { item ->
                                                        if (item.id == episode.id) item.copy(resourceSaved = result.saved, downloadStatus = if (result.saved) (if (result.reused) "downloaded" else "queued") else item.downloadStatus) else item
                                                    })) }
                                                    vm.notify(if (!result.saved) AppLanguage.string(R.string.pod_scr_unsaved_shared_retained) else if (result.reused) AppLanguage.string(R.string.pod_scr_saved_reused) else AppLanguage.string(R.string.pod_scr_saved_preparing))
                                                } catch (e: CancellationException) { throw e }
                                                catch (e: Exception) { vm.notify(friendlyError(e)) }
                                            } },
                                            canEditPublisher = selectedPodcast.canEdit,
                                            onOpenPublisher = { podcastPage.open(PodcastPane.Publisher(it)) },
                                        )
                                    }
                                }
                            }
                        }
                        val entries = rememberDecoratedNavEntries(
                            entries = podcastPage.panes.map(provider),
                            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
                        )
                        PageDisplay(entries, LocalWaveformMotion.current && playbackMotionAllowed(), foreground, vm::back,
                            containerColor = MaterialTheme.colorScheme.background)
                    }
                }
            }
        }

        autoDownloadPodcast?.let { podcast ->
            PodcastDownloadSettingsDialog(vm, podcast, onDismiss = { autoDownloadPodcast = null }, onSaved = {
                vm.podcastBrowser.refresh(podcast.id)
                vm.notify(AppLanguage.string(R.string.pod_scr_download_settings_saved))
            })
        }
        if (exploring && targets.isNotEmpty()) key(owner) {
            PodcastExploreDialog(vm, targets, onDismiss = { exploring = false }) { id ->
                exploring = false
                vm.podcastBrowser.reloadList()
                vm.openPodcast(id)
            }
        }
        if (showQueueSheet) {
            PodcastUnifiedQueueSheet(
                vm = vm,
                cloud = cloud,
                followedShows = podcasts.filter { it.followed },
                playingEpisodeId = currentEpisode,
                playing = playing,
                buffering = state.buffering,
                onDismiss = { showQueueSheet = false },
                onPlayAll = {
                    vm.playPodcastPendingQueue()
                    if (!phone) showQueueSheet = false
                },
                onUpdateShowDelivery = { podcastId, action -> vm.updatePodcastShowPreference(podcastId, action, 3) },
                onBrowse = { showQueueSheet = false; browsing = true },
                onRetry = vm::retryPodcastQueueSync,
            )
        }

        // Only actionable progress problems reach the page; "已听完" stays in the player because the
        // row already carries that badge. The notice floats above the mini player, never over a row.
        pageNotice?.let { notice ->
            LaunchedEffect(notice.id) {
                kotlinx.coroutines.delay(2800)
                if (vm.podcastProgress.pageNotice.value?.id == notice.id) vm.podcastProgress.clearPageNotice()
            }
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp, start = 16.dp, end = 16.dp)
                    .widthIn(max = 360.dp)
                    .testTag("podcast-page-notice"),
                shape = WildStringShapes.card,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Text(
                    notice.message,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

    }
}

@Composable
private fun PodcastUnifiedQueueBanner(
    cloud: PodcastCloudState,
    currentPending: String?,
    playing: Boolean,
    onOpenQueue: () -> Unit,
    onPlayAll: () -> Unit,
    onRetry: () -> Unit,
) {
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val pendingCount = cloud.queue.size
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(bottom = if (phone) 0.dp else 6.dp)) {
        if (cloud.queueFull) PodcastQueueFullNote()
        cloud.syncError?.let { message ->
            PodcastStatusCard(message, onRetry, stringResource(R.string.podcast_sync_retry), tag = "podcast-sync-error")
        }
        Surface(
            shape = WildStringShapes.card,
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .clip(WildStringShapes.card)
                .clickable(onClickLabel = stringResource(R.string.pod_scr_open_queue), onClick = onOpenQueue)
                .testTag("podcast-queue-banner"),
        ) {
            if (phone) {
                val preview = cloud.queueRows.firstOrNull { it.episodeId == currentPending } ?: cloud.queueRows.firstOrNull()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                            Text(
                                stringResource(R.string.podcast_queue_unified_title),
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (pendingCount > 0) Text(
                                pendingCount.toString(), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (preview != null) Text(
                            preview.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (pendingCount > 0) {
                        val pause = playing && currentPending != null
                        IconButton(tactile(onPlayAll), Modifier.size(48.dp).testTag("podcast-banner-play-all")) {
                            Icon(
                                if (pause) Icons.Default.Pause else Icons.Default.PlayArrow,
                                stringResource(if (pause) R.string.pause else R.string.play),
                                Modifier.size(40.dp).background(MaterialTheme.colorScheme.primary, CircleShape).padding(8.dp),
                                tint = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                    } else {
                        Text(stringResource(R.string.pod_queue_pick_action), Modifier.padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            } else Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.QueueMusic,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.podcast_queue_unified_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (pendingCount > 0) {
                            Surface(
                                shape = WildStringShapes.compact,
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    pendingCount.toString(),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    if (pendingCount == 0) {
                        Text(
                            stringResource(R.string.pod_scr_pending_empty_prompt),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (pendingCount > 0) {
                    FilledTonalButton(
                        onClick = onPlayAll,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = WildStringShapes.control,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("podcast-banner-play-all")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.pod_scr_play_btn), fontSize = 13.sp, maxLines = 1, softWrap = false)
                    }
                } else {
                    OutlinedButton(
                        onClick = onOpenQueue,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = WildStringShapes.control,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(stringResource(R.string.pod_scr_manage_btn), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun PodcastQueueWindow(
    phone: Boolean,
    showRules: Boolean,
    onDismiss: () -> Unit,
    content: @Composable (close: () -> Unit) -> Unit,
) {
    if (phone) {
        val dark = LocalDarkAppearance.current
        val motion = LocalWaveformMotion.current && playbackMotionAllowed()
        val sheet = rememberBottomSheetState(
            initialValue = if (motion) SheetValue.Hidden else SheetValue.Expanded,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        val scope = rememberCoroutineScope()
        // Recreate the dialog window on a theme switch, keeping the open position and list.
        key(dark) {
            ModalBottomSheet(
                onDismissRequest = onDismiss,
                sheetState = sheet,
                containerColor = MaterialTheme.colorScheme.surface,
                dragHandle = null,
                properties = ModalBottomSheetProperties(
                    isAppearanceLightStatusBars = !dark, isAppearanceLightNavigationBars = !dark,
                    shouldDismissOnBackPress = !showRules,
                ),
            ) {
                content {
                    if (motion) scope.launch { sheet.hide(); onDismiss() } else onDismiss()
                }
            }
        }
        return
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        content(onDismiss)
    }
}

@Composable
private fun PodcastUnifiedQueueSheet(
    vm: MusicViewModel,
    cloud: PodcastCloudState,
    followedShows: List<PodcastSummary>,
    playingEpisodeId: String?,
    playing: Boolean,
    buffering: Boolean,
    onDismiss: () -> Unit,
    onPlayAll: () -> Unit,
    onUpdateShowDelivery: (String, String) -> Unit,
    onBrowse: () -> Unit,
    onRetry: () -> Unit,
) {
    val pendingRows = cloud.queueRows
    var showRules by rememberSaveable { mutableStateOf(false) }
    var chosenShowId by rememberSaveable { mutableStateOf<String?>(null) }
    val sortedShows = remember(followedShows, cloud.preferences) {
        followedShows.sortedBy { show ->
            val pref = cloud.preferences?.let { effectiveShowPreference(it, show.id) }
            when (normalizeDeliveryAction(pref?.action ?: "queue_last")) {
                "queue_next" -> 0
                "queue_last" -> 1
                else -> 2
            }
        }
    }

    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val episodesList = rememberLazyListState()
    PodcastQueueWindow(phone, showRules, onDismiss) { close ->
        // The sheet owns its own window. Keep system icons readable if the theme changes while open.
        val view = androidx.compose.ui.platform.LocalView.current
        val darkBars = LocalDarkAppearance.current
        LaunchedEffect(view, darkBars) {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { window ->
                if (!phone) androidx.core.view.WindowCompat.enableEdgeToEdge(window)
                if (android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
                androidx.core.view.WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !darkBars
                    isAppearanceLightNavigationBars = !darkBars
                }
            }
        }
        val playAllButton: @Composable () -> Unit = {
            FilledTonalButton(
                onClick = onPlayAll,
                shape = WildStringShapes.control,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 48.dp).testTag("podcast-play-all-pending"),
            ) {
                Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp))
                Spacer(Modifier.width(WildStringSpacing.inline))
                Text(stringResource(R.string.podcast_play_all), style = MaterialTheme.typography.labelLarge)
            }
        }
        val headerRow: @Composable (Boolean) -> Unit = { widePad ->
            val rulesPage = !widePad && showRules
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(
                    horizontal = if (widePad) 12.dp else 0.dp,
                    vertical = if (widePad) 10.dp else 0.dp,
                ),
            ) {
                if (rulesPage) {
                    IconButton(onClick = { showRules = false }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.pod_scr_back))
                    }
                } else if (!phone) {
                    IconButton(onClick = close) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.pod_scr_close))
                    }
                }
                Text(
                    text = stringResource(if (rulesPage) R.string.podcast_rules_tab else R.string.podcast_queue_unified_title),
                    style = if (phone) MaterialTheme.typography.titleMedium else
                        MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Default),
                    fontWeight = if (widePad) FontWeight.Medium else FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (widePad && pendingRows.isNotEmpty()) playAllButton()
                if (phone && !showRules && pendingRows.size > 1) {
                    val label = stringResource(R.string.podcast_play_all)
                    IconButton(onPlayAll, Modifier.testTag("podcast-play-all-pending")) {
                        Icon(Icons.AutoMirrored.Filled.PlaylistPlay, label, tint = MaterialTheme.colorScheme.primary)
                    }
                }
                if (!widePad && !showRules) {
                    TextButton(onClick = { showRules = true }, modifier = Modifier.testTag("podcast-queue-rules")) {
                        Text(stringResource(R.string.podcast_rules_tab),
                            color = if (phone) MaterialTheme.colorScheme.onSurfaceVariant else LocalContentColor.current)
                    }
                }
                if (phone) IconButton(onClick = close) {
                    Icon(Icons.Default.Close, stringResource(R.string.pod_scr_close), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        val episodesPane: @Composable (Modifier, Boolean) -> Unit = { paneModifier, compact ->
            PodcastQueueRows(
                rows = pendingRows,
                currentEpisodeId = playingEpisodeId,
                list = episodesList,
                phoneSheet = phone,
                followingQueue = vm.followsPodcastQueue,
                playing = playing,
                buffering = buffering,
                onPlay = { row ->
                    if (phone && row.episodeId == playingEpisodeId && vm.followsPodcastQueue) vm.toggle()
                    else vm.playPodcastPendingQueue(row.episodeId)
                    if (!phone) close()
                },
                onRemove = { vm.removePodcastQueueEpisode(it.episodeId) },
                onRestore = vm::restorePodcastQueueRow,
                onReorder = vm::reorderPodcastPending,
                modifier = paneModifier,
                horizontalContentPadding = 0.dp,
                empty = {
                    if (compact) {
                        PodcastQueuePicker(
                            vm, cloud, followedShows, playingEpisodeId, playing, chosenShowId,
                            onChoose = { chosenShowId = it }, onBrowse = onBrowse,
                        )
                    } else Surface(
                        shape = WildStringShapes.card,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.podcast_unified_queue_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = onBrowse) { Text(stringResource(R.string.podcast_browse_shows)) }
                        }
                    }
                },
            )
        }
        val rulesPane: @Composable (Modifier) -> Unit = { paneModifier ->
            LazyColumn(
                modifier = paneModifier,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (sortedShows.isEmpty()) {
                    item {
                        Surface(
                            shape = WildStringShapes.card,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.pod_scr_no_followed_shows),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(onClick = onBrowse) {
                                    Text(stringResource(R.string.podcast_browse_shows))
                                }
                            }
                        }
                    }
                } else {
                    items(sortedShows, key = { it.id }) { show ->
                        val pref = cloud.preferences?.let { effectiveShowPreference(it, show.id) }
                        val currentAction = normalizeDeliveryAction(pref?.action ?: "queue_last")
                        var menuOpen by remember(show.id) { mutableStateOf(false) }
                        val actionLabelRes = when (currentAction) {
                            "queue_next" -> R.string.podcast_action_queue_next_short
                            "ignore" -> R.string.podcast_action_ignore_short
                            else -> R.string.podcast_action_queue_last_short
                        }
                        val isActiveRule = currentAction != "ignore"
                        Surface(
                            shape = WildStringShapes.card,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(WildStringShapes.cover)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    PodcastArtworkImage(vm, show, Modifier.fillMaxSize())
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = show.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (show.author.isNotBlank()) {
                                        Text(
                                            text = show.author,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                Box {
                                    if (isActiveRule) {
                                        FilledTonalButton(
                                            onClick = { menuOpen = true },
                                            shape = WildStringShapes.control,
                                            contentPadding = PaddingValues(start = 12.dp, end = 6.dp),
                                            modifier = Modifier.width(100.dp).heightIn(min = 48.dp),
                                        ) {
                                            Text(stringResource(actionLabelRes), fontSize = 13.sp, maxLines = 1, softWrap = false, modifier = Modifier.weight(1f))
                                            Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(16.dp))
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = { menuOpen = true },
                                            shape = WildStringShapes.control,
                                            contentPadding = PaddingValues(start = 12.dp, end = 6.dp),
                                            modifier = Modifier.width(100.dp).heightIn(min = 48.dp),
                                        ) {
                                            Text(stringResource(actionLabelRes), fontSize = 13.sp, maxLines = 1, softWrap = false, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                                            Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                        listOf(
                                            "queue_last" to R.string.podcast_action_queue_last,
                                            "queue_next" to R.string.podcast_action_queue_next,
                                            "ignore" to R.string.podcast_action_ignore,
                                        ).forEach { (action, labelRes) ->
                                            DropdownMenuItem(
                                                text = { Text(stringResource(labelRes)) },
                                                leadingIcon = if (currentAction == action) {
                                                    { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                                } else null,
                                                onClick = {
                                                    menuOpen = false
                                                    onUpdateShowDelivery(show.id, action)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        BoxWithConstraints(if (phone) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) {
            val widePad = !phone && maxWidth >= 840.dp
            if (phone) {
                CatalogSheetEscape { if (showRules) showRules = false else close() }
                BackHandler(showRules) { showRules = false }
                Column(
                    Modifier.fillMaxWidth().heightIn(max = maxHeight * .88f)
                        .testTag("podcast-unified-queue-dialog").padding(horizontal = 16.dp),
                ) {
                    Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp, bottom = 6.dp)
                        .size(36.dp, 4.dp).background(MaterialTheme.colorScheme.outlineVariant, CircleShape))
                    headerRow(false)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
                    cloud.syncError?.let {
                        PodcastStatusCard(it, onRetry, stringResource(R.string.podcast_sync_retry), tag = "podcast-sync-error")
                    }
                    if (cloud.queueFull) PodcastQueueFullNote()
                    val body = Modifier.fillMaxWidth().weight(1f, fill = false).padding(vertical = 8.dp)
                    if (showRules) rulesPane(body) else episodesPane(body, true)
                }
            } else if (widePad) {
                Box(
                    Modifier.fillMaxSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.28f))
                        .pointerInput(Unit) { detectTapGestures { onDismiss() } },
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        modifier = Modifier
                            .safeDrawingPadding()
                            .padding(24.dp)
                            .widthIn(max = 1000.dp)
                            .heightIn(max = 760.dp)
                            .fillMaxSize()
                            .pointerInput(Unit) { detectTapGestures {} }
                            .testTag("podcast-unified-queue-dialog"),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        shadowElevation = 10.dp,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            headerRow(true)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                            cloud.syncError?.let {
                                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                    PodcastStatusCard(it, onRetry, stringResource(R.string.podcast_sync_retry), tag = "podcast-sync-error")
                                }
                            }
                            if (cloud.queueFull) {
                                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                    PodcastQueueFullNote()
                                }
                            }
                            Row(Modifier.weight(1f).fillMaxWidth()) {
                                Column(
                                    Modifier.weight(0.56f).fillMaxHeight().padding(16.dp).testTag("podcast-queue-episodes-pane"),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        "${stringResource(R.string.podcast_pending_episodes_title)} (${pendingRows.size})",
                                        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    episodesPane(Modifier.fillMaxWidth().weight(1f), false)
                                }
                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                                Column(
                                    Modifier.weight(0.44f).fillMaxHeight().padding(16.dp).testTag("podcast-queue-rules-pane"),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        "${stringResource(R.string.podcast_rules_tab)} (${followedShows.size})",
                                        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    rulesPane(Modifier.fillMaxWidth().weight(1f))
                                }
                            }
                        }
                    }
                }
            } else {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("podcast-unified-queue-dialog"),
                ) {
                    Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
                        Column(
                            modifier = Modifier
                                .widthIn(max = 720.dp)
                                .fillMaxSize()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            headerRow(false)
                            BackHandler(enabled = showRules) { showRules = false }
                            cloud.syncError?.let {
                                PodcastStatusCard(it, onRetry, stringResource(R.string.podcast_sync_retry), tag = "podcast-sync-error")
                            }
                            if (cloud.queueFull) PodcastQueueFullNote()
                            if (showRules) {
                                rulesPane(Modifier.fillMaxWidth().weight(1f))
                            } else {
                                if (pendingRows.isNotEmpty()) playAllButton()
                                episodesPane(Modifier.fillMaxWidth().weight(1f), true)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PodcastQueuePicker(
    vm: MusicViewModel,
    cloud: PodcastCloudState,
    shows: List<PodcastSummary>,
    currentEpisode: String?,
    playing: Boolean,
    chosenShowId: String?,
    onChoose: (String) -> Unit,
    onBrowse: () -> Unit,
) {
    val browser by vm.podcastBrowser.state.collectAsStateWithLifecycle()
    val show = shows.singleOrNull() ?: shows.find { it.id == chosenShowId }
    val listError = browser.listError
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (cloud.queueLoading || cloud.queue.isNotEmpty() || (shows.isEmpty() && browser.listLoading)) {
            if (delayedSkeleton(true)) repeat(2) { SkeletonLine(widthFraction = .75f) }
            return@Column
        }
        if (cloud.queueError != null) {
            PodcastStatusCard(cloud.queueError, { vm.refreshPodcastCloud() }, stringResource(R.string.retry), "podcast-queue-error")
            return@Column
        }
        if (listError != null) {
            PodcastStatusCard(listError, { vm.podcastBrowser.reloadList() }, stringResource(R.string.retry), "podcast-queue-shows-error")
        }
        if (shows.isEmpty()) {
            if (listError == null) {
                Text(stringResource(R.string.pod_scr_no_followed_shows_yet), style = MaterialTheme.typography.bodyMedium)
                FilledTonalButton(onClick = onBrowse) { Text(stringResource(R.string.podcast_browse_shows)) }
            }
            return@Column
        }

        Text(stringResource(R.string.pod_queue_pick), style = MaterialTheme.typography.titleMedium)
        var expanded by remember { mutableStateOf(false) }
        Box {
            Row(
                modifier = Modifier.fillMaxWidth().clip(WildStringShapes.control)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .then(if (shows.size > 1) Modifier.clickable { expanded = true } else Modifier)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (show != null) PodcastArtworkImage(vm, show, Modifier.size(40.dp).clip(WildStringShapes.cover))
                Text(show?.title ?: stringResource(R.string.podcast_select_show), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (shows.size > 1) Icon(Icons.Default.ArrowDropDown, null)
            }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                shows.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        onClick = { expanded = false; onChoose(option.id) },
                    )
                }
            }
        }
        if (show == null) return@Column

        val id = show.id
        val loaded = id in browser.loadedDetails
        LaunchedEffect(id, loaded) { vm.podcastBrowser.ensureDetail(id) }
        val episodes = browser.details[id]?.episodes
        val recent = remember(episodes) { sortedPodcastEpisodes(episodes.orEmpty(), descending = true).take(2) }
        browser.detailErrors[id]?.let {
            PodcastStatusCard(it, { vm.podcastBrowser.refresh(id) }, stringResource(R.string.retry), "podcast-queue-episodes-error")
        }
        if (recent.isEmpty()) {
            if (!loaded || id in browser.loadingDetails) {
                if (delayedSkeleton(true)) repeat(2) { SkeletonLine(widthFraction = .75f) }
            } else if (id !in browser.detailErrors) {
                Text(stringResource(R.string.pod_scr_no_episodes), color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onBrowse) { Text(stringResource(R.string.podcast_browse_shows)) }
            }
        }
        val queueButton = rememberEpisodeQueueButton()
        recent.forEach { episode ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(episode.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val meta = listOf(formatShortPubDate(episode.pubDate), formatDuration(episode.durationSeconds))
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    if (meta.isNotEmpty()) Text(meta, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val active = episode.id == currentEpisode
                EpisodeQueueAction(queueButton, false, active, active && playing) {
                    vm.addPodcastEpisodeToQueue(episode, show)
                }
            }
        }
    }
}

@Composable
private fun PodcastStatusCard(message: String, onAction: () -> Unit, action: String, tag: String) {
    Surface(shape = WildStringShapes.card, color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            TextButton(onAction) { Text(action) }
        }
    }
}


/** Follow state plus everything that only matters once a show is followed: new-episode rule, auto download, unfollow. */
@Composable
internal fun PodcastFollowedMenu(
    preference: PodcastShowQueuePreference?,
    loading: Boolean,
    error: String?,
    onChange: (String, Int) -> Unit,
    onRetry: () -> Unit,
    onAutoDownload: () -> Unit,
    onUnfollow: () -> Unit,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = false,
) {
    var open by remember { mutableStateOf(false) }
    val action = preference?.let { normalizeDeliveryAction(it.action) }
    fun label(value: String) = when (value) {
        "queue_next" -> R.string.podcast_action_queue_next_short
        "ignore" -> R.string.podcast_action_ignore_short
        else -> R.string.podcast_action_queue_last_short
    }
    Box(modifier) {
        OutlinedButton(
            onClick = { open = true },
            shape = MaterialTheme.shapes.small,
            contentPadding = PaddingValues(start = 16.dp, end = 12.dp),
            modifier = Modifier.heightIn(min = 48.dp).then(if (fillWidth) Modifier.fillMaxWidth() else Modifier).testTag("podcast-follow-menu"),
        ) {
            // The current rule rides on the button; "仅关注" is the quiet default and adds nothing.
            Text(
                stringResource(R.string.pod_exp_followed) + if (action != null && action != "ignore") " · " + stringResource(label(action)) else "",
                fontSize = 13.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(2.dp))
            Icon(Icons.Default.ExpandMore, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        DropdownMenu(open, { open = false }, Modifier.testTag("podcast-follow-options")) {
            Text(
                stringResource(R.string.podcast_new_episode_summary),
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                error != null -> DropdownMenuItem(text = { Text(stringResource(R.string.podcast_sync_retry)) }, onClick = { onRetry() })
                loading || preference == null -> Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                else -> listOf("queue_last", "queue_next", "ignore").forEach { value ->
                    DropdownMenuItem(
                        text = { Text(stringResource(label(value))) },
                        trailingIcon = { if (action == value) Icon(Icons.Default.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) },
                        onClick = { open = false; if (action != value) onChange(value, preference.autoLimit) },
                        modifier = Modifier.testTag("podcast-follow-option-$value"),
                    )
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            DropdownMenuItem(text = { Text(stringResource(R.string.pod_scr_auto_download)) }, onClick = { open = false; onAutoDownload() })
            DropdownMenuItem(text = { Text(stringResource(R.string.pod_scr_unfollow_show), color = MaterialTheme.colorScheme.error) }, onClick = { open = false; onUnfollow() })
        }
    }
}

@Composable
private fun PodcastRefreshBox(loading: Boolean, onRefresh: () -> Unit, tag: String,
    actionLabel: String, content: @Composable BoxScope.() -> Unit) {
    val refresh = rememberPullToRefreshState()
    var manualRefresh by remember { mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (!loading) manualRefresh = false
    }
    val showIndicator = manualRefresh && loading
    PullToRefreshBox(isRefreshing = showIndicator,
        onRefresh = { if (!loading) { manualRefresh = true; onRefresh() } }, state = refresh,
        modifier = Modifier.fillMaxSize().testTag(tag).semantics {
            customActions = listOf(CustomAccessibilityAction(actionLabel) {
                if (loading) false else { manualRefresh = true; onRefresh(); true }
            })
        },
        indicator = { WildRefreshIndicator(showIndicator, refresh, Modifier.align(Alignment.TopCenter)) },
        content = content)
}

@Composable
private fun PodcastListView(
    vm: MusicViewModel,
    listState: LazyListState,
    podcasts: List<PodcastSummary>,
    onLibrary: () -> Unit,
    librariesEmpty: Boolean,
    displayed: Boolean,
    canAdd: Boolean,
    onFollow: (PodcastSummary) -> Unit,
    onAutoDownload: (PodcastSummary) -> Unit,
    loading: Boolean,
    loadError: String?,
    onSelect: (PodcastSummary) -> Unit,
    onExplore: () -> Unit,
    onRefreshAll: () -> Unit,
    queueHeader: @Composable () -> Unit = {},
    selectedId: String? = null,
) {
    val showSkeleton = delayedSkeleton(podcasts.isEmpty() && loading && loadError == null)
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val followsHeader: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (phone) 4.dp else 16.dp, vertical = if (phone) 0.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.podcast_my_follows),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (displayed && (podcasts.isNotEmpty() || loading)) IconButton(onLibrary, Modifier.testTag("podcast-library")) {
                Icon(Icons.Default.Podcasts, stringResource(R.string.podcast_library))
            }
            if (canAdd) FilledTonalIconButton(
                onClick = onExplore,
                modifier = Modifier.size(48.dp).testTag("podcast-open-explore"),
            ) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = stringResource(R.string.pod_scr_explore_and_add),
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (!phone) followsHeader()
        PodcastRefreshBox(loading, onRefreshAll, "podcast-list-refresh", stringResource(R.string.pod_scr_refresh_subscriptions)) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("podcast-list"),
                state = listState,
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp, top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item { queueHeader() }
                if (phone) item { followsHeader() }
                if (showSkeleton) items(4) {
                    Surface(shape = WildStringShapes.card, color = MaterialTheme.colorScheme.surfaceContainer) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            SkeletonBlock(Modifier.size(44.dp))
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SkeletonLine(widthFraction = .7f)
                                SkeletonLine(widthFraction = .42f)
                            }
                        }
                    }
                }
                if (loadError != null) item {
                    PodcastStatusCard(loadError, onRefreshAll, stringResource(R.string.retry), tag = "podcast-list-error")
                }
                if (podcasts.isEmpty() && !loading && loadError == null) item {
                    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(when {
                            librariesEmpty -> R.string.podcast_no_access
                            !displayed -> R.string.podcast_choose_display
                            else -> R.string.pod_scr_no_followed_shows_yet
                        }))
                        if (displayed) TextButton(onLibrary, Modifier.testTag("podcast-library")) { Text(stringResource(R.string.podcast_browse)) }
                    }
                }
                items(podcasts, key = { it.id }) { podcast ->
                    PodcastCardItem(
                        vm = vm,
                        podcast = podcast,
                        onClick = { onSelect(podcast) },
                        onFollow = { onFollow(podcast) },
                        onAutoDownload = { onAutoDownload(podcast) },
                        selected = podcast.id == selectedId,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PodcastCardItem(
    vm: MusicViewModel,
    podcast: PodcastSummary,
    onClick: () -> Unit,
    onFollow: () -> Unit,
    onAutoDownload: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
) {
    var showMenu by remember { mutableStateOf(false) }

    Surface(
        shape = WildStringShapes.card,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        modifier = modifier.testTag("podcast-show-${podcast.id}").semantics { this.selected = selected }.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(WildStringShapes.cover)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                PodcastArtworkImage(vm, podcast, Modifier.fillMaxSize())
            }

            Spacer(Modifier.width(14.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = podcast.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = podcast.author.ifBlank { stringResource(R.string.pod_scr_unknown_host) },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Wraps under the count when the pane is narrow instead of clipping "N left".
                FlowRow(
                    itemVerticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.pod_scr_episodes_count, podcast.totalEpisodes),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, softWrap = false,
                    )
                    if (podcast.unplayedEpisodes > 0) {
                        Text(
                            text = stringResource(R.string.pod_scr_unplayed_count, podcast.unplayedEpisodes),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, softWrap = false,
                        )
                    }
                }
            }

            Spacer(Modifier.width(8.dp))

            if (!podcast.followed) {
                FilledTonalButton(
                    onClick = onFollow,
                    shape = WildStringShapes.pill,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.pod_scr_follow), fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
            }

            if (podcast.followed) {
                Box {
                    IconButton(
                        onClick = { showMenu = true },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.pod_scr_more_options),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.pod_scr_menu_auto_download)) },
                            onClick = { showMenu = false; onAutoDownload() },
                            leadingIcon = { Icon(Icons.Default.Download, null) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.pod_scr_menu_unfollow)) },
                            onClick = { showMenu = false; onFollow() },
                            leadingIcon = { Icon(Icons.Default.RemoveCircleOutline, null) },
                        )
                    }
                }
            }
        }
    }
}

private fun sortedPodcastEpisodes(list: List<PodcastEpisode>, descending: Boolean): List<PodcastEpisode> {
    val parseNum = { ep: PodcastEpisode ->
        if (ep.episodeNumber != null) ep.episodeNumber
        else {
            val match = Regex("""#(\d+)|第\s*(\d+)\s*期""").find(ep.title)
            match?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: match?.groupValues?.getOrNull(2)?.toIntOrNull()
                ?: 0
        }
    }
    val keys = list.associate { it.id to (podcastPublishedMillis(it.pubDate) to parseNum(it)) }
    val comparator = compareBy<PodcastEpisode> { keys.getValue(it.id).first }.thenBy { keys.getValue(it.id).second }
    return list.sortedWith(if (descending) comparator.reversed() else comparator)
}

@Composable
private fun PodcastDetailView(
    vm: MusicViewModel,
    onSync: (String) -> Unit,
    podcast: PodcastSummary,
    onFindSpeech: () -> Unit,
    detail: PodcastDetail?,
    positions: Map<String, EpisodeProgress>,
    loading: Boolean,
    loadError: String?,
    onBack: () -> Unit,
    showBack: Boolean = true,
    onRefresh: () -> Unit,
    onPlayEpisode: (PodcastEpisode) -> Unit,
    onRestartEpisode: (PodcastEpisode) -> Unit,
    onQueueEpisode: (PodcastEpisode, Boolean) -> Unit,
    onRemoveQueuedEpisode: (String) -> Unit = {},
    isEpisodeQueued: (String) -> Boolean = { false },
    isEpisodeActive: (String) -> Boolean = { false },
    playing: Boolean = false,
    isEpisodeFavorite: (String) -> Boolean = { false },
    onToggleFavorite: (String, Boolean) -> Unit = { _, _ -> },
    onToggleCompleted: (String, Boolean) -> Unit = { _, _ -> },
    showPreference: PodcastShowQueuePreference? = null,
    preferenceLoading: Boolean = false,
    preferenceError: String? = null,
    onShowPreference: (String, Int) -> Unit = { _, _ -> },
    onRetryPreference: () -> Unit = {},
    onSaveEpisode: (PodcastEpisode) -> Unit,
    onFollow: () -> Unit,
    onAutoDownload: () -> Unit,
    onReadDownloads: () -> Unit,
    canEditPublisher: Boolean,
    onOpenPublisher: (PodcastPublisher) -> Unit,
) {
    var episodeScope by rememberSaveable(podcast.id) { mutableStateOf("all") }
    var sortDescending by rememberSaveable(podcast.id) { mutableStateOf(true) }
    var showDescription by remember(podcast.id) { mutableStateOf(false) }

    val queueButton = rememberEpisodeQueueButton()
    val sortedEpisodes = remember(detail?.episodes, sortDescending, episodeScope, isEpisodeFavorite) {
        val list = detail?.episodes.orEmpty().filter {
            when (episodeScope) {
                "favorite" -> it.loved || it.favorite || isEpisodeFavorite(it.id)
                "unplayed" -> !it.completed
                else -> true
            }
        }
        sortedPodcastEpisodes(list, sortDescending)
    }

    val showSkeleton = delayedSkeleton(sortedEpisodes.isEmpty() && loading && loadError == null)
    val context = androidx.compose.ui.platform.LocalContext.current
    val shareTitle = stringResource(R.string.pod_scr_share_show)
    var editingInfo by rememberSaveable(podcast.id) { mutableStateOf(false) }
    if (editingInfo && podcast.canEdit) PodcastInfoDialog(vm, podcast) { editingInfo = false }
    var headerActionsExpanded by rememberSaveable(podcast.id) { mutableStateOf(false) }
    var editingPublisher by remember(podcast.id) { mutableStateOf(false) }

    if (canEditPublisher && editingPublisher) {
        PublisherAssignmentDialog(vm, podcast, onClose = { editingPublisher = false }) {
            vm.podcastBrowser.remember(it)
            vm.notify(AppLanguage.string(R.string.pod_scr_publisher_saved))
            editingPublisher = false
        }
    }

    val showActions: @Composable () -> Unit = {
        Box {
            IconButton(
                onClick = { headerActionsExpanded = true },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("podcast-more-actions"),
            ) {
                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.pod_scr_more_options))
            }
            DropdownMenu(
                expanded = headerActionsExpanded,
                onDismissRequest = { headerActionsExpanded = false },
                modifier = Modifier.testTag("podcast-show-actions-menu"),
            ) {
                if (podcast.canEdit) DropdownMenuItem(
                    text = { Text(stringResource(R.string.podcast_edit_info)) },
                    leadingIcon = { Icon(Icons.Default.Edit, null) },
                    onClick = { headerActionsExpanded = false; editingInfo = true },
                )
                podcast.managedLibrary?.let { library ->
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.podcast_sync_source)) },
                        leadingIcon = { Icon(Icons.Default.Refresh, null) },
                        onClick = { headerActionsExpanded = false; onSync(library.id) },
                        enabled = !loading,
                    )
                }
                DropdownMenuItem(text = { Text(stringResource(R.string.pod_scr_share_show)) }, onClick = {
                    headerActionsExpanded = false
                    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, podcast.title + " · " + podcast.feedUrl)
                    context.startActivity(android.content.Intent.createChooser(intent, shareTitle))
                }, leadingIcon = { Icon(Icons.Default.Share, contentDescription = null) })
                if (canEditPublisher) DropdownMenuItem(
                    text = { Text(stringResource(R.string.pod_pub_set)) },
                    leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                    onClick = { headerActionsExpanded = false; editingPublisher = true },
                )
                if (podcast.followed) DropdownMenuItem(text = { Text(stringResource(R.string.pod_scr_unfollow_show), color = MaterialTheme.colorScheme.error) }, onClick = {
                    headerActionsExpanded = false
                    onFollow()
                }, leadingIcon = { Icon(Icons.Default.PersonOff, contentDescription = null, tint = MaterialTheme.colorScheme.error) })
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (showBack) Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.pod_scr_back))
            }
            Text(
                text = podcast.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            showActions()
        }

        PodcastRefreshBox(loading, onRefresh, "podcast-detail-refresh", stringResource(R.string.pod_scr_refresh_episodes)) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("podcast-episodes"),
                contentPadding = PaddingValues(bottom = 96.dp),
            ) {
                item {
                    PodcastHero(podcast.id) { onArtwork ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(92.dp)
                                    .testTag("podcast-show-cover")
                                    .clip(WildStringShapes.cover)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                contentAlignment = Alignment.Center,
                            ) {
                                PodcastArtworkImage(vm, podcast, Modifier.fillMaxSize(), onArtwork)
                            }

                            Spacer(Modifier.width(16.dp))

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = podcast.title,
                                    style = MaterialTheme.typography.titleLarge.copy(lineHeight = 30.sp),
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Default,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                                PodcastByline(podcast, onOpenPublisher)
                                val episodeTotal = podcast.totalEpisodes.coerceAtLeast(detail?.episodes?.size ?: 0)
                                if (episodeTotal > 0 || podcast.unplayedEpisodes > 0) {
                                    Text(
                                        text = buildAnnotatedString {
                                            append(stringResource(R.string.pod_scr_total_episodes, episodeTotal))
                                            if (podcast.unplayedEpisodes > 0) {
                                                append(" · ")
                                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.tertiary)) {
                                                    append(stringResource(R.string.pod_scr_unplayed_episodes, podcast.unplayedEpisodes))
                                                }
                                            }
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                            }
                            if (!showBack) showActions()
                        }

                        Spacer(Modifier.height(WildStringSpacing.group))

                        // Header actions: primary continue/latest pill paired on one row with the follow/rule pill.
                        val playable = detail?.episodes.orEmpty().map { episode ->
                            positions[episode.id]?.let { episode.copy(positionSeconds = it.positionSeconds.toInt(), completed = it.completed) } ?: episode
                        }
                        val nextPlayable = playable.filter { !it.completed && it.positionSeconds > 0 && it.lastListenedAt != null }
                            .maxByOrNull { it.lastListenedAt.orEmpty() }
                            ?: playable.filterNot { it.completed }.maxByOrNull { podcastPublishedMillis(it.pubDate) ?: 0L }
                            ?: playable.maxByOrNull { podcastPublishedMillis(it.pubDate) ?: 0L }
                        val nextResumable = (nextPlayable?.positionSeconds ?: 0) > 0
                        val isPad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(if (isPad) 10.dp else 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            nextPlayable?.let { target ->
                                Button(
                                    onClick = tactile { onPlayEpisode(target) },
                                    shape = MaterialTheme.shapes.small,
                                    contentPadding = PaddingValues(horizontal = 16.dp),
                                    modifier = (if (isPad) Modifier.widthIn(min = 200.dp, max = 280.dp) else Modifier.weight(1f))
                                        .heightIn(min = 48.dp)
                                        .testTag("podcast-primary-play"),
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        stringResource(if (nextResumable) R.string.pod_scr_continue_listening else R.string.pod_scr_play_latest),
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (!podcast.followed) {
                                FilledTonalButton(
                                    onClick = onFollow,
                                    shape = MaterialTheme.shapes.small,
                                    contentPadding = PaddingValues(horizontal = 18.dp),
                                    modifier = (if (nextPlayable != null || isPad) Modifier else Modifier.weight(1f)).heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.pod_scr_follow_show), fontSize = 13.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            } else {
                                PodcastFollowedMenu(
                                    preference = showPreference,
                                    loading = preferenceLoading,
                                    error = preferenceError,
                                    onChange = onShowPreference,
                                    onRetry = onRetryPreference,
                                    onAutoDownload = onAutoDownload,
                                    onUnfollow = onFollow,
                                    fillWidth = nextPlayable == null && !isPad,
                                )
                            }
                        }

                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.pod_speech_people), Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium)
                            TextButton(tactile(onFindSpeech), Modifier.heightIn(min = 48.dp).testTag("speech-find")) {
                                Icon(Icons.Default.Search, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.pod_speech_find))
                            }
                        }
                        val summary = remember(podcast.description) { podcastDescription(podcast.description) }
                        if (summary.isNotBlank()) {
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                lineHeight = 18.sp,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .clickable { showDescription = true }.padding(vertical = 12.dp),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val colors = MaterialTheme.colorScheme
                        for ((scope, label) in listOf(
                            "all" to R.string.pod_scr_filter_all,
                            "unplayed" to R.string.pod_scr_filter_unplayed,
                            "favorite" to R.string.podcast_filter_favorites,
                        )) {
                            FilterChip(
                                selected = episodeScope == scope,
                                onClick = { episodeScope = scope },
                                label = { Text(stringResource(label), maxLines = 1, softWrap = false) },
                                shape = MaterialTheme.shapes.small,
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = colors.primaryContainer,
                                    selectedLabelColor = colors.onPrimaryContainer,
                                ),
                            )
                        }
                    }
                    Spacer(Modifier.height(WildStringSpacing.group))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.pod_scr_episodes_fallback),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FilledTonalButton(
                            onClick = { sortDescending = !sortDescending },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Icon(
                                if (sortDescending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (sortDescending) stringResource(R.string.pod_scr_sort_latest) else stringResource(R.string.pod_scr_sort_oldest), fontSize = 12.sp)
                        }
                    }
                }

                if (loadError != null) item {
                    PodcastStatusCard(loadError, onRefresh, stringResource(R.string.retry), tag = "podcast-detail-error")
                }
                if (showSkeleton) {
                    items(4) {
                        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SkeletonBlock(Modifier.size(38.dp), CircleShape)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    SkeletonLine(widthFraction = .9f)
                                    SkeletonLine(widthFraction = .55f)
                                }
                            }
                        }
                    }
                } else if (sortedEpisodes.isEmpty() && !loading && loadError == null) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
                            Text(when (episodeScope) {
                                "favorite" -> stringResource(R.string.podcast_favorites_empty)
                                "saved" -> stringResource(R.string.pod_scr_no_downloads)
                                else -> stringResource(R.string.pod_scr_no_episodes)
                            }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else {
                    items(sortedEpisodes, key = { it.id }) { episode ->
                        val ep = positions[episode.id]?.let { progress ->
                            episode.copy(positionSeconds = progress.positionSeconds.toInt(), completed = progress.completed)
                        } ?: episode
                        val fav = ep.loved || ep.favorite || isEpisodeFavorite(ep.id)
                        val queued = isEpisodeQueued(ep.id)
                        val active = isEpisodeActive(ep.id)
                        HorizontalDivider(Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        EpisodeRowItem(
                            episode = ep,
                            transcriptionVm = vm.takeIf { podcast.canEdit || podcast.canManage },
                            queueButton = queueButton,
                            isQueued = queued,
                            isActive = active,
                            playing = active && playing,
                            isFavorite = fav,
                            onPlay = { onPlayEpisode(ep) },
                            onRestart = { onRestartEpisode(ep) },
                            onPlayNext = { onQueueEpisode(ep, true) },
                            onAddToQueue = { onQueueEpisode(ep, false) },
                            onRemoveFromQueue = { onRemoveQueuedEpisode(ep.id) },
                            onToggleFavorite = { loved -> onToggleFavorite(ep.id, loved) },
                            onToggleCompleted = { completed -> onToggleCompleted(ep.id, completed) },
                            onSave = { onSaveEpisode(ep) },
                        )
                    }
                }
            }
        }
    }
    if (showDescription) AlertDialog(onDismissRequest = { showDescription = false },
        title = { Text(podcast.title) },
        text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            PodcastArticleText(podcast.description.ifBlank { stringResource(R.string.pod_scr_no_show_intro) }, Modifier.fillMaxWidth())
        } },
        confirmButton = { TextButton({ showDescription = false }) { Text(stringResource(R.string.pod_scr_close_btn)) } })
}

// Fade the artwork tint into the bounded detail pane on all four edges.
@Composable
private fun PodcastHero(id: String, content: @Composable ColumnScope.((android.graphics.Bitmap?) -> Unit) -> Unit) {
    val canvas = MaterialTheme.colorScheme.background
    val clear = canvas.copy(alpha = 0f)
    DetailHeroShell(artworkId = id) { artwork ->
        Column(
            Modifier.fillMaxWidth()
                .background(Brush.horizontalGradient(0f to canvas, .12f to clear, .88f to clear, 1f to canvas))
                .background(Brush.verticalGradient(0f to canvas, .18f to clear, .65f to clear, 1f to canvas))
                .padding(horizontal = WildStringSpacing.section, vertical = WildStringSpacing.group),
        ) { content(artwork) }
    }
}

internal data class EpisodeQueueButton(
    val labels: List<String>,
    val style: androidx.compose.ui.text.TextStyle,
    val width: androidx.compose.ui.unit.Dp,
)

@Composable
private fun rememberEpisodeQueueButton(): EpisodeQueueButton {
    val queueLabels = listOf(stringResource(R.string.podcast_queue_add), stringResource(R.string.podcast_queue_added), stringResource(R.string.podcast_playing), stringResource(R.string.playback_paused))
    val queueStyle = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium)
    val textMeasurer = rememberTextMeasurer(cacheSize = queueLabels.size)
    val density = LocalDensity.current
    val queueWidth = remember(textMeasurer, queueLabels, queueStyle, density) {
        with(density) {
            val widest = queueLabels.indices.maxOf { index ->
                val label = textMeasurer.measure(queueLabels[index], queueStyle, maxLines = 1, softWrap = false)
                label.size.width.toDp() + if (index == 1) 20.dp else 0.dp
            }
            (widest + 16.dp).coerceAtLeast(WildStringSizes.touchTarget)
        }
    }
    return remember(queueLabels, queueStyle, queueWidth) { EpisodeQueueButton(queueLabels, queueStyle, queueWidth) }
}

@Composable
private fun EpisodeQueueAction(
    queueButton: EpisodeQueueButton,
    isQueued: Boolean,
    isActive: Boolean,
    playing: Boolean,
    onClick: () -> Unit,
) {
    FilledTonalButton(
        onClick = tactile(onClick),
        enabled = !isActive,
        shape = WildStringShapes.control,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = if (isQueued) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
            contentColor = if (isQueued) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer,
            disabledContainerColor = MaterialTheme.colorScheme.primaryContainer,
            disabledContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
        modifier = Modifier.width(queueButton.width).heightIn(min = 48.dp),
    ) {
        if (isQueued && !isActive) {
            Icon(Icons.Default.Check, null, Modifier.size(16.dp))
            Spacer(Modifier.width(WildStringSpacing.inline))
        }
        Text(queueButton.labels[when { playing -> 2; isActive -> 3; isQueued -> 1; else -> 0 }], style = queueButton.style, maxLines = 1, softWrap = false)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EpisodeRowItem(
    episode: PodcastEpisode,
    queueButton: EpisodeQueueButton = rememberEpisodeQueueButton(),
    isQueued: Boolean = false,
    isActive: Boolean = false,
    playing: Boolean = false,
    isFavorite: Boolean = false,
    onPlay: () -> Unit,
    onRestart: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onRemoveFromQueue: () -> Unit = {},
    onToggleFavorite: (Boolean) -> Unit = {},
    onToggleCompleted: (Boolean) -> Unit = {},
    onSave: () -> Unit,
    transcriptionVm: MusicViewModel? = null,
) {
    var details by remember(episode.id) { mutableStateOf(false) }
    var showMenu by remember(episode.id) { mutableStateOf(false) }
    val transcription = transcriptionVm?.let {
        rememberTranscription(it, it.repository.session.cacheScope(), episode.id, showMenu || details)
    }
    val feedback = LocalTactileFeedback.current
    val durationText = formatDuration(episode.durationSeconds)
    val shortDate = formatShortPubDate(episode.pubDate)
    val wide = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val metadata: @Composable (Modifier) -> Unit = { modifier ->
        FlowRow(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            val muted = MaterialTheme.colorScheme.onSurfaceVariant
            val emphasis = if (isActive) MaterialTheme.colorScheme.primary else muted
            val separator = if (wide) "·  " else ""
            val statusPrefix = if (shortDate.isBlank() && durationText.isBlank()) "" else separator
            if (shortDate.isNotBlank()) {
                Text(
                    text = shortDate,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (durationText.isNotBlank()) {
                Text(
                    text = if (shortDate.isBlank()) durationText else separator + durationText,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = emphasis,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (episode.completed) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (statusPrefix.isNotEmpty()) {
                        Text(statusPrefix, style = MaterialTheme.typography.bodySmall, color = muted)
                    }
                    Icon(
                        Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = stringResource(R.string.pod_scr_completed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            if (!episode.completed && episode.positionSeconds > 0) {
                Text(
                    text = statusPrefix + stringResource(
                        R.string.pod_scr_remaining_minutes,
                        ((episode.durationSeconds - episode.positionSeconds + 59) / 60).coerceAtLeast(1),
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.tertiary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (isFavorite) {
                Icon(
                    Icons.Default.Favorite,
                    contentDescription = stringResource(R.string.pod_scr_favorite_desc),
                    modifier = Modifier.size(13.dp),
                    tint = if (episode.completed) muted else MaterialTheme.colorScheme.error,
                )
            }
            if (episode.resourceSaved || episode.resourceAutomatic) {
                Text(
                    text = if (episode.resourceSaved) stringResource(R.string.pod_scr_saved) else stringResource(R.string.pod_scr_auto_saved),
                    style = MaterialTheme.typography.bodySmall,
                    color = emphasis,
                    maxLines = 1,
                    softWrap = false,
                )
            } else if (episode.resourcePlaybackCached) {
                Text(
                    text = stringResource(R.string.pod_scr_playback_cached),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
    val queueAction: @Composable () -> Unit = {
        EpisodeQueueAction(queueButton, isQueued, isActive, playing, if (isQueued) onRemoveFromQueue else onAddToQueue)
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("podcast-episode-${episode.id}")
            .combinedClickable(onClick = { details = true }, onLongClick = { showMenu = true }, onLongClickLabel = stringResource(R.string.pod_scr_episode_actions))
            .padding(horizontal = 16.dp, vertical = 2.dp),
        shape = WildStringShapes.row,
        color = if (isActive) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledIconButton(
                    onClick = tactile(onPlay),
                    modifier = Modifier.size(WildStringSizes.touchTarget)
                        .alpha(if (episode.completed && !isActive) .65f else 1f),
                    shape = WildStringShapes.pill,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = if (isActive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                ) {
                    Icon(
                        if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = stringResource(if (playing) R.string.pause else R.string.pod_scr_play_episode_desc),
                        modifier = Modifier.size(20.dp).offset(x = if (playing) 0.dp else 1.dp),
                    )
                }

                Spacer(Modifier.width(6.dp))

                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = episode.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = if (episode.completed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (wide) metadata(Modifier.fillMaxWidth())
                }
                if (wide) {
                    Spacer(Modifier.width(8.dp))
                    queueAction()
                }
                Spacer(Modifier.width(4.dp))

                Box {
                    IconButton(
                        onClick = { showMenu = true },
                        modifier = Modifier.size(48.dp).testTag("podcast-episode-actions-${episode.id}"),
                    ) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.pod_scr_episode_actions_title, episode.title),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        transcription?.let { TranscribeMenuItem(it) { showMenu = false } }
                        DropdownMenuItem(text = { Text(stringResource(R.string.podcast_resume_restart)) },
                            leadingIcon = { Icon(Icons.Default.RestartAlt, null) },
                            onClick = { showMenu = false; feedback(TactileKind.Tap); onRestart() })
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.podcast_play_next)) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistPlay, null) },
                            onClick = { showMenu = false; feedback(TactileKind.Tap); onPlayNext() },
                            modifier = Modifier.testTag("podcast-episode-play-next-${episode.id}"),
                        )
                        if (isQueued) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.pod_scr_remove_from_queue)) },
                                leadingIcon = { Icon(Icons.Default.DeleteOutline, null) },
                                onClick = { showMenu = false; feedback(TactileKind.Tap); onRemoveFromQueue() },
                            )
                        } else {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.podcast_add_queue)) },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) },
                                onClick = { showMenu = false; feedback(TactileKind.Tap); onAddToQueue() },
                                modifier = Modifier.testTag("podcast-episode-enqueue-${episode.id}"),
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (episode.completed) stringResource(R.string.podcast_mark_unplayed) else stringResource(R.string.podcast_mark_completed)) },
                            leadingIcon = { Icon(if (episode.completed) Icons.Default.Replay else Icons.Default.CheckCircle, null) },
                            onClick = { showMenu = false; feedback(TactileKind.Tap); onToggleCompleted(!episode.completed) },
                        )
                        DropdownMenuItem(
                            text = { Text(if (isFavorite) stringResource(R.string.podcast_unfavorite_episode) else stringResource(R.string.podcast_favorite_episode)) },
                            leadingIcon = { Icon(if (isFavorite) Icons.Default.FavoriteBorder else Icons.Default.Favorite, null) },
                            onClick = { showMenu = false; feedback(favoriteFeedback(isFavorite)); onToggleFavorite(!isFavorite) },
                        )
                        DropdownMenuItem(
                            text = { Text(if (episode.resourceSaved) stringResource(R.string.pod_scr_cancel_personal_save) else stringResource(R.string.pod_scr_save_to_server)) },
                            leadingIcon = { Icon(if (episode.resourceSaved) Icons.Default.BookmarkRemove else Icons.Default.BookmarkAdd, null) },
                            onClick = { showMenu = false; onSave() },
                            modifier = Modifier.testTag("podcast-episode-save-${episode.id}"),
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.pod_scr_episode_details)) },
                            leadingIcon = { Icon(Icons.Default.Info, null) },
                            onClick = { showMenu = false; details = true },
                        )
                    }
                }
            }

            if (!wide) {
                Row(Modifier.fillMaxWidth().padding(start = 54.dp), verticalAlignment = Alignment.CenterVertically) {
                    metadata(Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    queueAction()
                }
            }
            // Full-width under the metadata: an unsized LinearProgressIndicator defaults to 240dp and
            // must never share a row with the title.
            if (episode.positionSeconds > 0 && !episode.completed && episode.durationSeconds > 0) {
                LinearProgressIndicator(
                    progress = { (episode.positionSeconds.toFloat() / episode.durationSeconds).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(start = 54.dp, top = 8.dp).height(WildStringSizes.episodeProgress).testTag("podcast-episode-progress-${episode.id}"),
                    color = MaterialTheme.colorScheme.tertiary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            }
        }
    }
    if (details) {
        AlertDialog(
            onDismissRequest = { details = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(episode.title, Modifier.weight(1f))
                    transcription?.let { TranscribeMore(it) }
                }
            },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PodcastArticleText(episode.description.ifBlank { stringResource(R.string.pod_scr_no_episode_intro) }, Modifier.fillMaxWidth())
                    if (episode.pubDate.isNotBlank()) Text(stringResource(R.string.pod_scr_pub_date, episode.pubDate), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (durationText.isNotBlank()) Text(stringResource(R.string.pod_scr_duration, durationText), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { Button(onClick = { details = false; onPlay() }) { Text(stringResource(R.string.pod_scr_play_episode_btn)) } },
            dismissButton = { TextButton(onClick = { details = false }) { Text(stringResource(R.string.pod_scr_close_btn)) } },
        )
    }
}

internal fun formatShortPubDate(raw: String): String {
    if (raw.isBlank()) return ""
    val ms = podcastPublishedMillis(raw)
    if (ms <= 0L) return ""
    val date = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    val now = java.time.LocalDate.now()
    val style = if (date.year == now.year) java.time.format.FormatStyle.SHORT else java.time.format.FormatStyle.MEDIUM
    return java.time.format.DateTimeFormatter.ofLocalizedDate(style).withLocale(java.util.Locale.getDefault()).format(date)
}

internal fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return ""
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) {
        String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(java.util.Locale.ROOT, "%02d:%02d", m, s)
    }
}
