@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.wildstring.app.ui

import com.wildstring.app.diagnostics.DiagnosticLog

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import coil.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.activity.compose.LocalActivity
import androidx.core.view.WindowCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.gson.JsonObject
import coil.compose.AsyncImage
import com.wildstring.app.BuildConfig
import com.wildstring.app.R
import com.wildstring.app.playback.MUSIC_QUEUE_LIMIT
import com.wildstring.app.update.AppUpdater
import com.wildstring.app.update.UpdatePrompt
import com.wildstring.app.update.UpdateSettingsDialog
import com.wildstring.app.data.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

private val Accent: Color @Composable get() = MaterialTheme.colorScheme.primary
private val Background: Color @Composable get() = MaterialTheme.colorScheme.background
private val Muted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant

/** Horizontal track navigation is limited to the artwork stage so lyric scrolling and system back gestures stay untouched. */
internal fun Modifier.trackSwipeGestures(
    enabled: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onDragOffset: (Float, Boolean) -> Unit = { _, _ -> },
): Modifier = if (!enabled) this else pointerInput(enabled) {
    var distance = 0f
    detectHorizontalDragGestures(
        onDragStart = {
            distance = 0f
            onDragOffset(0f, false)
        },
        onHorizontalDrag = { change, amount ->
            distance += amount
            onDragOffset(distance, true)
            change.consume()
        },
        onDragEnd = {
            onDragOffset(0f, false)
            if (abs(distance) >= 72.dp.toPx()) {
                if (distance < 0) onNext() else onPrevious()
            }
        },
        onDragCancel = {
            distance = 0f
            onDragOffset(0f, false)
        },
    )
}

internal val PlayerFlingVelocity = 1100.dp

/** A vertical swipe collapses the player on downward drag or opens the queue on upward drag. */
internal fun Modifier.dismissPlayerSwipe(
    enabled: Boolean,
    onDismiss: () -> Unit,
    onDragOffset: (Float, Boolean) -> Unit = { _, _ -> },
    onThresholdCrossed: () -> Unit = {},
    onSwipeUp: (() -> Unit)? = null,
): Modifier = if (!enabled) this else pointerInput(enabled, onSwipeUp != null) {
    var distance = 0f
    var crossedDown = false
    var crossedUp = false
    val threshold = 52.dp.toPx()
    val flingDistance = 16.dp.toPx()
    val flingVelocity = PlayerFlingVelocity.toPx()
    val velocity = VelocityTracker()
    detectVerticalDragGestures(
        onDragStart = {
            distance = 0f
            crossedDown = false
            crossedUp = false
            velocity.resetTracking()
            onDragOffset(0f, false)
        },
        onVerticalDrag = { change, amount ->
            velocity.addPointerInputChange(change)
            distance += amount
            if (distance > 0f) {
                onDragOffset(distance, true)
                if (distance >= threshold && !crossedDown) {
                    crossedDown = true
                    onThresholdCrossed()
                }
            } else if (onSwipeUp != null && distance < 0f) {
                onDragOffset(distance, true)
                if (distance <= -threshold && !crossedUp) {
                    crossedUp = true
                    onThresholdCrossed()
                }
            } else {
                onDragOffset(0f, false)
            }
            change.consume()
        },
        onDragEnd = {
            // A quick flick counts as much as a long pull, so short confident swipes are not ignored.
            val speed = velocity.calculateVelocity().y
            when {
                distance >= threshold || (distance >= flingDistance && speed >= flingVelocity) -> onDismiss()
                onSwipeUp != null && (distance <= -threshold || (distance <= -flingDistance && speed <= -flingVelocity)) -> {
                    onDragOffset(0f, false)
                    onSwipeUp()
                }
                else -> onDragOffset(0f, false)
            }
        },
        onDragCancel = {
            distance = 0f
            onDragOffset(0f, false)
        },
    )
}
@Composable
fun WildStringApp(model: MusicViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    var servers by rememberSaveable { mutableStateOf(false) }
    val preferences by model.settings.state.collectAsStateWithLifecycle()
    val recording by DiagnosticLog.enabled.collectAsStateWithLifecycle()
    if (recording) {
        LaunchedEffect(state.connected, state.tab, state.readingBook) {
            val page = when {
                !state.connected -> "connection"
                state.readingBook -> "reader"
                state.tab in setOf("search", "library", "podcast", "books", "assistant", "mine") -> state.tab
                else -> "other"
            }
            DiagnosticLog.record("page", page)
        }
    }
    val systemDark = isSystemInDarkTheme()
    val dark = when (preferences.appearance) { "light" -> false; "dark" -> true; else -> systemDark }
    val window = LocalActivity.current?.window
    val view = androidx.compose.ui.platform.LocalView.current
    var appliedWindowBgDark by remember { mutableStateOf<Boolean?>(null) }
    SideEffect {
        if (appliedWindowBgDark != dark) {
            appliedWindowBgDark = dark
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable((if (dark) darkColors else lightColors).background.toArgb()))
        }
        if (!(state.tab == "books" && state.readingBook)) {
            window?.let { WindowCompat.getInsetsController(it, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            } }
        }
    }
    CompositionLocalProvider(LocalDarkAppearance provides dark,
        LocalCovers provides rememberCoverState(model),
        LocalAndroidLayoutMode provides currentAndroidLayoutMode(),
        LocalSongListSize provides preferences.songListSize,
        LocalWaveformMotion provides preferences.interfaceAnimations,
        LocalTactileFeedback provides rememberTactileFeedback { model.settings.state.value.haptics }) {
        MaterialTheme(colorScheme = if (dark) darkColors else lightColors, shapes = appShapes) {
            Surface(Modifier.fillMaxSize().testTag(if (dark) "appearance-dark" else "appearance-light"), color = MaterialTheme.colorScheme.background) {
                if (!state.connected && state.restore != SessionRestore.Idle) {
                    RestoringSession(state, model::retrySession, model::showSignIn) { servers = true }
                } else key(state.serverSelection) { Crossfade(state.connected, animationSpec = tween(220), label = "connection") { connected ->
                    if (!connected) {
                        val routes by model.repository.session.routes.collectAsStateWithLifecycle()
                        ConnectionScreen(state, model::connect, routes = routes, onEdit = model::clearConnectionError,
                            connectQr = model::connectQr, cancelQr = model::cancelQr) { servers = true }
                    } else {
                        val indication = ListFeedback(MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.primary)
                        CompositionLocalProvider(androidx.compose.foundation.LocalIndication provides indication) {
                            ProvideAssistantModels(model) { LibraryApp(model, state) }
                        }
                    }
                } }
                if (state.connected) UpdatePrompt()
                LaunchedEffect(state.playing, state.handoff?.pauseEvent()) {
                    if (state.playing && state.current != null && state.handoff != null) model.dismissHandoff()
                }
                if (servers) ServersScreen(model) { servers = false }
            }
        }
    }
}

@Composable
private fun PlaybackHandoffNotice(model: MusicViewModel, state: MusicState, motionAllowed: Boolean, barHeightPx: Int, inAssistant: Boolean) {
    AnimatedVisibility(
        visible = state.handoff != null && !state.playing && !state.readingBook,
        enter = if (motionAllowed) {
            fadeIn(tween(220, easing = FastOutSlowInEasing)) +
                scaleIn(
                    initialScale = 0.95f,
                    transformOrigin = TransformOrigin(0.5f, 1f),
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                ) +
                slideInVertically(
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                ) { it / 2 }
        } else EnterTransition.None,
        exit = if (motionAllowed) {
            fadeOut(tween(180, easing = FastOutSlowInEasing)) +
                scaleOut(
                    targetScale = 0.95f,
                    transformOrigin = TransformOrigin(0.5f, 1f),
                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                ) +
                slideOutVertically(
                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                ) { it / 2 }
        } else ExitTransition.None,
    ) {
        state.handoff?.let { saved ->
            val action = remember(saved.pauseEvent()) { FeatureAction() }; val scope = rememberCoroutineScope()
            val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val barHeight = with(LocalDensity.current) { barHeightPx.toDp() }
            val assistantComposer = if (inAssistant) 72.dp else 0.dp
            val bottomPad = maxOf(navBarBottom, barHeight) + assistantComposer + 12.dp
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).padding(horizontal = 16.dp).padding(bottom = bottomPad), contentAlignment = Alignment.BottomCenter) {
                Surface(
                    Modifier.widthIn(max = 380.dp).fillMaxWidth().testTag("playback-handoff-notice"),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        Modifier.padding(start = 14.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Default.Devices, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            val longForm = saved.longForm
                            Text(longForm?.title ?: stringResource(R.string.handoff_available),
                                style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (longForm != null) {
                                Text(longForm.subtitle, style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Text(
                                if (longForm != null) stringResource(R.string.handoff_long_position, formatTime(longForm.positionMs))
                                else stringResource(R.string.handoff_position, saved.index + 1, saved.trackIds.size, formatTime(saved.positionMs)),
                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            ActionStatus(action)
                        }
                        Button(
                            onClick = { scope.launch { action.run { model.acceptHandoff() } } },
                            enabled = !action.busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text(stringResource(R.string.load), style = MaterialTheme.typography.labelMedium)
                        }
                        IconButton(onClick = model::dismissHandoff, enabled = !action.busy) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close),
                                modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RestoringSession(state: MusicState, retry: () -> Unit, login: () -> Unit, servers: () -> Unit) {
    val waiting = state.restore == SessionRestore.Checking
    Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("session-restore"), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 360.dp).verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (waiting) {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.connecting), style = MaterialTheme.typography.titleMedium)
            } else {
                Text(stringResource(R.string.session_unreachable), style = MaterialTheme.typography.titleMedium)
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Button(retry, Modifier.fillMaxWidth()) { Text(stringResource(R.string.retry)) }
                TextButton(login) { Text(stringResource(R.string.session_sign_in_again)) }
            }
            TextButton(servers) { Text(stringResource(R.string.server_select)) }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ConnectionScreen(
    state: MusicState,
    connect: (String, String, String, Boolean) -> Unit,
    routes: List<ServerRoute> = emptyList(),
    updater: AppUpdater = AppUpdater.get(LocalContext.current),
    onEdit: () -> Unit = {},
    connectQr: (String, Boolean) -> Unit = { _, _ -> },
    cancelQr: () -> Unit = {},
    manageServers: () -> Unit = {},
) {
    var server by rememberSaveable(state.serverSelection) { mutableStateOf(state.server) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var localHttp by rememberSaveable { mutableStateOf(state.localHttp) }
    val serverFocus = remember { FocusRequester() }
    val serverBounds = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    var missingAddress by remember(state.serverSelection) { mutableStateOf(false) }
    var warnForQr by remember { mutableStateOf<Boolean?>(null) }
    var updates by rememberSaveable { mutableStateOf(false) }
    fun submit(qr: Boolean) {
        if (server.trim().startsWith("http://", ignoreCase = true) && !localHttp) {
            warnForQr = qr
        } else if (qr) {
            connectQr(server, localHttp)
        } else {
            connect(server, username, password, localHttp)
        }
    }
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 440.dp).fillMaxWidth().imePadding().verticalScroll(scroll).padding(horizontal = 28.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(painterResource(R.drawable.ic_wildstring), null, Modifier.size(48.dp), tint = Color.Unspecified)
            Text(stringResource(R.string.brand_name), fontSize = 32.sp, fontWeight = FontWeight.Medium)
            Text(stringResource(R.string.connect_collection), color = Muted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(manageServers, Modifier.heightIn(min = 48.dp).testTag("connection-servers")) {
                    Icon(Icons.Default.Dns, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.servers))
                }
                TextButton({ updates = true }, Modifier.heightIn(min = 48.dp).testTag("connection-app-updates")) {
                    Icon(Icons.Default.Update, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.update_title))
                }
            }
            if (routes.size > 1) {
                Text(stringResource(R.string.ws_app_choose_saved_route), style = MaterialTheme.typography.bodySmall)
                routes.forEach { route -> TextButton({ server = route.url; missingAddress = false; localHttp = route.allowHttp; password = ""; onEdit() }, enabled = !state.connecting) { Text(route.name + " · " + route.url) } }
            }
            OutlinedTextField(server, { server = it; missingAddress = false; localHttp = false; onEdit() },
                Modifier.fillMaxWidth().focusRequester(serverFocus).bringIntoViewRequester(serverBounds), isError = missingAddress,
                supportingText = if (missingAddress) { { Text(stringResource(R.string.qr_server_required)) } } else null,
                label = { Text(stringResource(R.string.server_address)) }, placeholder = { Text("music.your-domain.com") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = !state.connecting)
            OutlinedTextField(username, { username = it; onEdit() }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.account)) }, singleLine = true, enabled = !state.connecting)
            OutlinedTextField(password, { password = it; onEdit() }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.password)) }, visualTransformation = PasswordVisualTransformation(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), enabled = !state.connecting)
            Row(Modifier.fillMaxWidth().clickable(enabled = !state.connecting) { localHttp = !localHttp }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(localHttp, { localHttp = it }, enabled = !state.connecting)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.server_allow_http), fontSize = 13.sp)
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = { submit(false) }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !state.connecting && server.isNotBlank() && username.isNotBlank()) {
                if (state.connecting) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                else Text(stringResource(R.string.connect_sign_in))
            }
            val supportsQr = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
            if (supportsQr) {
                OutlinedButton({
                    if (server.isBlank()) {
                        missingAddress = true
                        serverFocus.requestFocus()
                        scope.launch { serverBounds.bringIntoView() }
                    } else submit(true)
                }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !state.connecting) {
                    Icon(Icons.Default.QrCode, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.qr_login))
                }
            }
            val connectionHint = when {
                state.connecting -> null
                !supportsQr && (server.isBlank() || username.isBlank()) -> R.string.connection_fields_required
                server.trim().startsWith("http://", ignoreCase = true) && !localHttp -> R.string.connection_allow_http_hint
                else -> R.string.connection_protocol_hint
            }
            connectionHint?.let { Text(stringResource(it), color = Muted, fontSize = 12.sp) }
        }
    }
    if (!state.connected) {
        if (updates) UpdateSettingsDialog(updater) { updates = false }
        else UpdatePrompt(updater)
    }
    state.qrLogin?.let { QrLoginDialog(it, cancelQr) }
    warnForQr?.let { qr -> AlertDialog(
        onDismissRequest = { warnForQr = null },
        title = { Text(stringResource(R.string.http_warning_title)) },
        text = { Text(stringResource(R.string.http_warning_message)) },
        confirmButton = { TextButton({ warnForQr = null; localHttp = true; submit(qr) }) { Text(stringResource(R.string.http_warning_confirm)) } },
        dismissButton = { TextButton({ warnForQr = null }) { Text(stringResource(R.string.cancel)) } },
    ) }
}

private enum class OutputPicker { Player, Book }

@Composable
private fun LibraryApp(vm: MusicViewModel, state: MusicState) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val libraryLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(libraryLifecycle, state.serverSelection, state.podcastId) {
        libraryLifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            // Ask mode needs a dialog; leaving the foreground releases any blocked preparation.
            vm.podcastProgress.setPromptHosted(true)
            try {
                vm.refreshLibraries()
                vm.podcastProgress.refreshMode()
                state.podcastId?.let(vm.podcastBrowser::refreshForeground)
                while (true) { kotlinx.coroutines.delay(30_000); vm.refreshLibraries() }
            } finally {
                vm.podcastProgress.setPromptHosted(false)
            }
        }
    }
    val progressPrompt by vm.podcastProgress.prompt.collectAsStateWithLifecycle()
    progressPrompt?.let { prompt ->
        AlertDialog(onDismissRequest = { vm.podcastProgress.answer(null) }, title = { Text(prompt.title) },
            text = { Text(stringResource(R.string.podcast_resume_question)) },
            confirmButton = { TextButton({ vm.podcastProgress.answer(true) }) { Text(stringResource(R.string.pod_scr_continue_listening)) } },
            dismissButton = { TextButton({ vm.podcastProgress.answer(false) }) { Text(stringResource(R.string.podcast_resume_restart)) } })
    }
    val inbox by vm.agent.inbox.collectAsStateWithLifecycle()
    val feedback = LocalTactileFeedback.current
    val unread = inbox.unread.takeIf { inbox.owner == vm.repository.session.cacheScope() } ?: 0
    var expanded by rememberSaveable { mutableStateOf(false) }
    var playerReturnDepth by rememberSaveable { mutableIntStateOf(-1) }
    var playerReturnTab by rememberSaveable { mutableStateOf("") }
    var returnLyrics by rememberSaveable { mutableStateOf(false) }
    var returnQueue by rememberSaveable { mutableStateOf(false) }
    var returnFromSettings by rememberSaveable { mutableStateOf(false) }
    var playerFromSettings by rememberSaveable { mutableStateOf(false) }
    var lyrics by rememberSaveable { mutableStateOf(false) }
    var queue by rememberSaveable { mutableStateOf(false) }
    var outputPicker by rememberSaveable { mutableStateOf<OutputPicker?>(null) }
    var assistantBottomPx by remember { mutableIntStateOf(0) }
    var catalogBottomPx by remember { mutableIntStateOf(0) }
    var settingsBottomPx by remember { mutableIntStateOf(0) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var contentSettings by rememberSaveable { mutableStateOf(false) }
    var readerModelsLanguage by rememberSaveable { mutableStateOf<String?>(null) }
    val bookState by vm.bookPlayback.state.collectAsStateWithLifecycle()
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val remoteTrackId = castState.remoteTrackId
    val shownTrack = castState.displayedTrack(state.current)
    val hasPlayback = shownTrack != null || remoteTrackId != null
    val playerState = if (remoteTrackId == null) state else state.copy(
        current = shownTrack,
        playing = castState.activeState?.state == "playing",
        buffering = castState.activeState?.state == "buffering",
        duration = castState.activeState?.durationMs?.takeIf { it > 0 } ?: shownTrack?.durationMs ?: 0L,
        playbackQuality = "",
        playbackError = null,
    )
    var bookDetailReturnTab by rememberSaveable { mutableStateOf<String?>(null) }
    var bookExpanded by rememberSaveable { mutableStateOf(false) }
    var bookChaptersOpen by rememberSaveable { mutableStateOf(false) }
    val recording by DiagnosticLog.enabled.collectAsStateWithLifecycle()
    if (recording) LaunchedEffect(settings, expanded, bookExpanded, queue) {
        DiagnosticLog.record("overlay", when {
            settings -> "settings"
            queue -> "queue"
            bookExpanded -> "audiobook"
            expanded -> "player"
            else -> "none"
        })
    }
    LaunchedEffect(bookState.book?.id) {
        if (bookState.book == null) {
            bookExpanded = false
            bookChaptersOpen = false
        }
    }
    var feature by remember { mutableStateOf<String?>(null) }
    var playerReturnFeature by remember { mutableStateOf<String?>(null) }
    var featureTrack by remember { mutableStateOf<Track?>(null) }
    var featurePlaylist by remember { mutableStateOf<Playlist?>(null) }
    var featureBatchId by remember { mutableStateOf<String?>(null) }
    var sleepDialog by remember { mutableStateOf(false) }
    var refreshAlbum by remember { mutableStateOf<Album?>(null) }
    var lyricScanAlbum by remember { mutableStateOf<String?>(null) }
    var deletingPlaylist by remember { mutableStateOf<Playlist?>(null) }
    var playlistActions by remember { mutableStateOf<Playlist?>(null) }
    var albumActions by remember { mutableStateOf<Album?>(null) }
    val playlistAction = remember { FeatureAction() }
    var actions by remember { mutableStateOf<SongActionTarget?>(null) }
    var trackInfoTarget by remember { mutableStateOf<SongActionTarget?>(null) }
    val albumId = state.albumFilter ?: state.collectionId?.takeIf { state.collection == "albums" }
    val albumDetail = albumId?.let { rememberAlbumDetail(vm, it, state.selectedLibraryId) }
    var showAlbumInfo by rememberSaveable(albumId, state.selectedLibraryId) { mutableStateOf(false) }
    val offlineConfirmation by vm.offlineConfirmation.collectAsStateWithLifecycle()
    var selectedTracks by remember(state.contentKey, state.server, state.account?.id) {
        mutableStateOf<TrackSelection?>(null)
    }
    var selectionBusy by remember { mutableStateOf(false) }
    var selectionJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun exitTrackSelection() {
        selectionJob?.cancel()
        selectedTracks = null
    }
    fun selectTracks(track: Track? = null) {
        selectedTracks = TrackSelection(if (track == null) emptyMap() else mapOf(track.id to track))
        actions = null
    }
    fun toggleTrackSelection(track: Track) {
        val current = selectedTracks ?: return
        selectedTracks = current.toggle(track)
    }
    var playlistChoices by remember { mutableStateOf<List<Playlist>?>(null) }
    var playlistTracksToAdd by remember { mutableStateOf<List<Track>?>(null) }
    var featureAlbum by remember { mutableStateOf<Album?>(null) }
    var chooseTrack by remember { mutableStateOf<Track?>(null) }
    var createAndAddOpen by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    fun collapsePlayer() {
        vm.cancelAlbumNavigation()
        vm.playerLandscape.value = false
        expanded = false
        queue = false
        if (state.current?.isPodcast == true) {
            lyrics = false
            settings = false
            playerFromSettings = false
            vm.openPlayingPodcast()
        } else if (playerFromSettings) settings = true
        // A player opened from a full-screen feature returns to that feature, not the catalog.
        playerReturnFeature?.let { feature = it; playerReturnFeature = null }
    }
    fun openTrackDestination(open: (fromPlayer: Boolean, onOpened: () -> Unit) -> Unit) {
        actions = null
        val fromPlayer = expanded
        val originalLyrics = lyrics
        val originalQueue = queue
        val originalSettings = playerFromSettings
        open(fromPlayer) {
            if (fromPlayer) {
                playerReturnDepth = vm.state.value.navigationDepth - 1
                playerReturnTab = vm.state.value.tab
                returnLyrics = originalLyrics; returnQueue = originalQueue; returnFromSettings = originalSettings
            }
            expanded = false; queue = false; lyrics = false; settings = false; playerFromSettings = false
        }
    }
    fun openTrackAlbum(track: Track) = openTrackDestination { fromPlayer, onOpened ->
        vm.openTrackAlbum(track, fromPlayer, onOpened)
    }
    fun openTrackArtist(track: Track, name: String, role: String = "artist") = openTrackDestination { _, onOpened ->
        vm.openArtistName(name, role, track.libraryId, onOpened)
    }
    LaunchedEffect(state.tab, state.navigationDepth) {
        if (playerReturnDepth >= 0) {
            if (state.tab != playerReturnTab) playerReturnDepth = -1
            else if (state.navigationDepth <= playerReturnDepth) {
                expanded = true; lyrics = returnLyrics; queue = returnQueue; playerFromSettings = returnFromSettings
                playerReturnDepth = -1
            }
        }
    }
    val scope = rememberCoroutineScope()
    val playerVisibleState = remember { MutableTransitionState(false) }
    // Collapse first, then open the show after the overlay's exit animation so
    // catalog navigation does not start mid-slide.
    var openShowGeneration by remember { mutableIntStateOf(0) }
    fun openPlayingShowFromPlayer() {
        vm.cancelAlbumNavigation()
        vm.playerLandscape.value = false
        expanded = false
        queue = false
        lyrics = false
        settings = false
        playerFromSettings = false
        val generation = ++openShowGeneration
        scope.launch {
            snapshotFlow { playerVisibleState.isIdle && !playerVisibleState.currentState }
                .first { it }
            if (generation != openShowGeneration || expanded) return@launch
            vm.openPlayingPodcast()
        }
    }
    val mutationSnackbar = remember { SnackbarHostState() }
    val directNotice = castState.directPlaybackNotice?.takeIf {
        !castState.busy && (bookState.casting || castState.bookTrack == null)
    }
    val retryLabel = stringResource(R.string.retry)
    LaunchedEffect(directNotice) {
        // The open output picker already presents the failure with its local-output action.
        if (directNotice == null || outputPicker != null) return@LaunchedEffect
        val failed = castState.activeState
        val result = mutationSnackbar.showSnackbar(directNotice, retryLabel, duration = SnackbarDuration.Short)
        if (result == SnackbarResult.ActionPerformed && vm.cast.state.value.activeState === failed) {
            if (castState.bookTrack != null) vm.bookPlayback.togglePlay() else vm.toggle()
        }
    }
    val context = LocalContext.current
    var crashReportOpen by rememberSaveable { mutableStateOf(false) }
    val crashDetectedMessage = stringResource(R.string.crash_detected_message)
    val crashViewAction = stringResource(R.string.crash_view_action)
    LaunchedEffect(Unit) {
        if (com.wildstring.app.diagnostics.CrashHandler.hasNewCrash(context)) {
            com.wildstring.app.diagnostics.CrashHandler.clearNewCrashFlag(context)
            val result = mutationSnackbar.showSnackbar(crashDetectedMessage, crashViewAction, duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) {
                crashReportOpen = true
            }
        }
    }
    val podcastCloud by vm.podcastCloud.collectAsStateWithLifecycle()
    val podcastRetry = stringResource(R.string.podcast_sync_retry)
    val syncError = podcastCloud.syncError.takeUnless { state.tab == "podcast" }
    LaunchedEffect(state.mutationMessage, syncError) {
        val message = nextSnackbarMessage(state, syncError)
        if (message != null) {
            try {
                if (syncError != null && message == syncError) {
                    val result = mutationSnackbar.showSnackbar(message, podcastRetry, duration = SnackbarDuration.Long)
                    if (result == SnackbarResult.ActionPerformed) vm.retryPodcastQueueSync()
                } else mutationSnackbar.showSnackbar(message)
            } finally { if (message == state.mutationMessage) vm.acknowledgeMessage(message) }
        }
    }
    if (podcastCloud.conflict != null) AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.podcast_queue_conflict_title)) },
            text = { Text(stringResource(R.string.podcast_queue_conflict_body)) },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton({ vm.resolvePodcastQueueConflict(com.wildstring.app.data.PodcastQueueConflictChoice.USE_SERVER) }) { Text(stringResource(R.string.podcast_queue_use_server)) }
                    TextButton({ vm.resolvePodcastQueueConflict(com.wildstring.app.data.PodcastQueueConflictChoice.OVERWRITE) }) { Text(stringResource(R.string.podcast_queue_overwrite)) }
                    TextButton({ vm.resolvePodcastQueueConflict(com.wildstring.app.data.PodcastQueueConflictChoice.KEEP_LOCAL) }) { Text(stringResource(R.string.podcast_queue_keep_local)) }
                }
            },
        )
    val savedPages = rememberSaveableStateHolder()
    val tabReselections = remember { MutableSharedFlow<String>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST) }
    var focusSearch by remember { mutableStateOf(false) }
    val rail = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val focusManager = LocalFocusManager.current
    var assistantOpen by rememberSaveable(state.contentKey) { mutableStateOf(false) }
    var assistantReturnTab by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.tab) {
        if (state.tab != "assistant") assistantReturnTab = null
    }
    fun exitAssistant() {
        if (state.tab != "assistant") {
            assistantOpen = false
            return
        }
        val target = assistantReturnTab?.takeIf { it != "assistant" } ?: "search"
        assistantReturnTab = null
        vm.navigate(target)
    }
    fun selectTab(tab: String) {
        if (tab == "assistant" && (!rail || assistantOpen)) {
            vm.cancelCollectionPlayback()
            focusManager.clearFocus()
            assistantOpen = true
            return
        }
        if (assistantOpen) {
            assistantOpen = false
            if (tab == vm.state.value.tab) return
        }
        bookDetailReturnTab = null
        val currentTab = vm.state.value.tab
        if (tab == "assistant" && currentTab != "assistant") assistantReturnTab = currentTab
        else if (tab != "assistant") assistantReturnTab = null
        if (tab != currentTab) vm.navigate(tab)
        else if (tab != "assistant" && (tab == "podcast" || tab == "books" || !vm.returnToCatalogHome())) tabReselections.tryEmit(tab)
    }
    val activity = LocalActivity.current as? com.wildstring.app.MainActivity
    val findMusic by rememberUpdatedState {
        exitTrackSelection()
        vm.playerLandscape.value = false
        expanded = false
        bookExpanded = false
        queue = false
        lyrics = false
        settings = false
        bookChaptersOpen = false
        selectTab("search")
        if (vm.state.value.collection != null || vm.state.value.kind == "recent") vm.returnToCatalogHome()
        focusSearch = true
    }
    val useBook = bookState.book != null &&
        (bookExpanded || showBookMiniPlayer(state, bookState.playing || bookState.buffering))
    DisposableEffect(activity, useBook, hasPlayback, state.readingBook) {
        activity?.onFind = if (state.readingBook) null else ({ findMusic() })
        activity?.onTogglePlayback = when {
            useBook -> vm.bookPlayback::togglePlay
            hasPlayback -> vm::toggle
            else -> null
        }
        onDispose {
            activity?.onFind = null
            activity?.onTogglePlayback = null
        }
    }
    val hasAI = LocalAssistantModels.current.isNotEmpty()
    LaunchedEffect(hasAI, state.tab) {
        if (!hasAI && (assistantOpen || state.tab == "assistant")) exitAssistant()
    }
    var assistantTopic by rememberSaveable { mutableStateOf<AssistantTopic?>(null) }
    fun askAssistant(topic: AssistantTopic) {
        assistantTopic = topic
        selectTab("assistant")
    }
    val pullRefresh = rememberPullToRefreshState()
    val savedKeys = remember { ArrayDeque<String>() }
    LaunchedEffect(state.contentKey) {
        savedKeys.remove(state.contentKey); savedKeys.addLast(state.contentKey)
        if (savedKeys.size > 32) savedPages.removeState(savedKeys.removeFirst())
    }
    val destination = when {
        settings -> "settings"
        bookExpanded && bookState.book != null -> "book-player"
        expanded && hasPlayback -> "player"
        else -> "catalog"
    }
    // Only the queue observes upward pulls. Downward pulls affect placement and drawing.
    val queuePull = remember { mutableFloatStateOf(0f) }
    val playerDismissY = remember { mutableFloatStateOf(0f) }
    val playerSettle = remember { mutableStateOf<Job?>(null) }
    fun settlePlayerDrag() {
        playerSettle.value?.cancel()
        if (playerDismissY.floatValue > 0f) playerSettle.value = scope.launch {
            animate(playerDismissY.floatValue, 0f, animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) { value, _ ->
                playerDismissY.floatValue = value
            }
        }
    }
    fun updatePlayerDrag(offset: Float, active: Boolean) {
        queuePull.floatValue = if (active) (-offset).coerceAtLeast(0f) else 0f
        if (active) {
            playerSettle.value?.cancel()
            playerDismissY.floatValue = offset.coerceAtLeast(0f)
        } else settlePlayerDrag()
    }
    val playerFocus = remember { FocusRequester() }
    val playerOpen = destination == "player" || destination == "book-player"
    LaunchedEffect(destination) {
        if (playerOpen) playerFocus.requestFocus()
        if (destination != "player") {
            queuePull.floatValue = 0f
            playerFromSettings = false
            playerReturnFeature = null
        } else settlePlayerDrag()
    }
    val baseIsSettings = settings || (destination == "player" && playerFromSettings)
    Box(Modifier.fillMaxSize().background(Background))
    // A focusable ancestor would consume Back/Esc as a focus exit from the reader.
    BoxWithConstraints(
        Modifier.fillMaxSize().focusRequester(playerFocus).focusProperties { canFocus = playerOpen }.focusTarget(),
    ) {
        val insets = WindowInsets.safeDrawing.asPaddingValues()
        val safeWidth = (maxWidth - insets.calculateLeftPadding(androidx.compose.ui.unit.LayoutDirection.Ltr) - insets.calculateRightPadding(androidx.compose.ui.unit.LayoutDirection.Ltr)).coerceAtLeast(0.dp)
        val safeHeight = (maxHeight - insets.calculateTopPadding() - insets.calculateBottomPadding()).coerceAtLeast(0.dp)
        val wideEnough = safeWidth >= 840.dp
        val wideMinHeight = 480.dp
        val wide = wideEnough && safeHeight >= wideMinHeight
        // Keep the chapter search composed when the keyboard reduces the usable height.
        val bookInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout).asPaddingValues()
        val bookHeight = maxHeight - bookInsets.calculateTopPadding() - bookInsets.calculateBottomPadding()
        val landscapeWindow = safeWidth > safeHeight
        val landscape = landscapeWindow && !wide
        val compact = safeHeight < 600.dp
        val floatingQueue = expanded && hasPlayback && wide && !compact
        var wasWide by rememberSaveable { mutableStateOf(wide) }
        LaunchedEffect(wide) {
            if (wasWide && !wide && expanded && !queue) lyrics = true
            wasWide = wide
        }
        LaunchedEffect(state.contentKey, state.server, state.account?.id) { selectionJob?.cancel() }
        DisposableEffect(state.contentKey, settings, feature, selectedTracks != null, expanded) {
            onDispose { vm.cancelCollectionPlayback() }
        }
        BackHandler(enabled = !settings && (bookExpanded || expanded || queue || selectedTracks != null || state.canGoBack || state.tab != "search")) {
            DiagnosticLog.record("navigation.back", "app")
            vm.cancelCollectionPlayback()
            when {
                bookExpanded -> {
                    if (bookChaptersOpen) bookChaptersOpen = false else bookExpanded = false
                }
                queue -> queue = false
                lyrics && !wide && state.current?.isPodcast != true -> lyrics = false
                expanded && vm.playerLandscape.value -> vm.playerLandscape.value = false
                expanded -> collapsePlayer()
                selectedTracks != null -> exitTrackSelection()
                state.kind == "podcast" && state.podcastId != null -> vm.back()
                state.canGoBack || state.selectedLibraryId != null -> vm.back()
                state.tab == "assistant" -> exitAssistant()
                else -> vm.navigate("search")
            }
        }
        val motionAllowed = preferences.interfaceAnimations && playbackMotionAllowed()
        val baseDestinationContent: @Composable (Boolean, Boolean) -> Unit = { inSettings, overlay ->
            val assistant = overlay || state.kind == "assistant"
            val readingBook = !inSettings && !assistant && state.tab == "books" && state.readingBook
            Box(
                Modifier.fillMaxSize().background(if (inSettings) MaterialTheme.colorScheme.surfaceContainerLow else Background).then(
                    if (readingBook) Modifier
                    else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                ),
            ) {
            if (inSettings) savedPages.SaveableStateProvider("settings") { SettingsScreen(vm,
                wide = rail && safeWidth >= 840.dp, foreground = settings,
                initialSection = if (contentSettings) SettingsSection.Content else null, bottomBar = {
                val showBookInSettings = bookState.book != null &&
                    showBookMiniPlayer(state, bookState.playing || bookState.buffering)
                Box(Modifier.onSizeChanged { settingsBottomPx = it.height }) {
                    if (showBookInSettings) {
                        BookMiniPlayer(
                            vm = vm,
                            bookState = bookState,
                            underRail = rail, includeBottomInset = true,
                            onCast = { outputPicker = OutputPicker.Book },
                            onChapters = { settings = false; bookExpanded = true; bookChaptersOpen = true },
                            expand = { settings = false; bookExpanded = true; bookChaptersOpen = false },
                        )
                    } else {
                        MiniPlayer(vm, state, onQueue = { queue = true }, onCast = { outputPicker = OutputPicker.Player }, underRail = rail, includeBottomInset = true) { playerFromSettings = true; settings = false; expanded = true; lyrics = false; queue = false }
                    }
                }
            }) { settings = false; contentSettings = false } }
            else {
                val showBookMini = bookState.book != null &&
                    showBookMiniPlayer(state, bookState.playing || bookState.buffering) &&
                    (!assistant || bookState.playing || bookState.buffering)
                val showMiniPlayer = showBookMini || remoteTrackId != null ||
                    (state.current != null && (!assistant || state.playing || state.buffering))
                Scaffold(
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    bottomBar = {
                        if (!readingBook) {
                            val showBottomNav = !rail && !assistant
                            Surface(
                                modifier = Modifier.onSizeChanged {
                                    if (overlay) assistantBottomPx = it.height else catalogBottomPx = it.height
                                },
                                color = if (showBookMini || showMiniPlayer || showBottomNav) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent,
                                tonalElevation = 0.dp,
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().then(
                                        if (!rail || !showMiniPlayer) {
                                            Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                                        } else {
                                            Modifier
                                        }
                                    )
                                ) {
                                    if (showBookMini) {
                                        BookMiniPlayer(
                                            vm = vm,
                                            bookState = bookState,
                                            underRail = rail, includeBottomInset = rail,
                                            onCast = { outputPicker = OutputPicker.Book },
                                            onChapters = { bookExpanded = true; bookChaptersOpen = true },
                                            expand = { bookExpanded = true; bookChaptersOpen = false },
                                        )
                                    } else if (showMiniPlayer) {
                                        MiniPlayer(vm, state, onQueue = { queue = true }, onCast = { outputPicker = OutputPicker.Player }, underRail = rail, includeBottomInset = rail) {
                                            playerReturnDepth = -1; playerFromSettings = false; expanded = true; lyrics = false; queue = false
                                        }
                                    }
                                    if (showBottomNav) BottomItems(state.tab, ::selectTab)
                                }
                            }
                        }
                    },
                ) { padding ->
                    Row(Modifier.fillMaxSize().padding(padding)) {
                        if (rail && !readingBook) NavigationRail(windowInsets = WindowInsets(0, 0, 0, 0), modifier = Modifier.width(CatalogRailWidth).testTag("navigation-rail")) {
                            Column(Modifier.fillMaxHeight().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(painterResource(R.drawable.ic_wildstring), null, Modifier.padding(top = 20.dp, bottom = 16.dp).size(36.dp), tint = Color.Unspecified)
                                RailItems(if (assistant) "assistant" else state.tab, ::selectTab)
                                Spacer(Modifier.height(12.dp))
                                Spacer(Modifier.weight(1f))
                                Column(
                                    Modifier.padding(bottom = 12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    IconButton({ feature = "notifications" }, Modifier.testTag("open-notifications")) {
                                        BadgedBox(badge = { if (unread > 0) Badge { Text(if (unread > 99) "99+" else unread.toString()) } }) {
                                            Icon(Icons.Default.NotificationsNone, stringResource(R.string.notifications))
                                        }
                                    }
                                    IconButton({ settings = true }, Modifier.testTag("rail-settings")) {
                                        Icon(Icons.Default.Settings, stringResource(R.string.settings_title))
                                    }
                                }
                            }
                        }
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            val selection = selectedTracks.takeUnless { assistant }
                            val replaceTabs = selection != null && rail && !state.canGoBack &&
                                state.tab == "library" && state.collection == null
                            val catalogHeader: @Composable () -> Unit = {
                                if (!assistant && !readingBook && (!rail || state.canGoBack) &&
                                    (state.tab != "podcast" || state.podcastId == null)
                                ) {
                                    CatalogTopBar(
                                        state = state,
                                        back = vm::back,
                                        settings = { settings = true },
                                        compact = true,
                                        unread = unread,
                                        notifications = if (rail) null else ({ feature = "notifications" }),
                                        openSearch = if (!rail && state.tab == "library" && state.collection == null) ({
                                            focusSearch = true
                                            selectTab("search")
                                            val restored = vm.state.value
                                            if (restored.collection != null || restored.kind == "recent") vm.returnToCatalogHome()
                                        }) else null,
                                        assistant = if (!rail && hasAI) ({ selectTab("assistant") }) else null,
                                        personal = if (!rail && state.tab != "mine") vm::openPersonalPage else null,
                                        showSettings = !rail,
                                    )
                                }
                            }
                            if (selection != null) {
                                val count = selection.count(state.total)
                                fun useTracks(accept: suspend (List<Track>) -> Unit) {
                                    selectionJob = scope.launch {
                                        selectionBusy = true
                                        try {
                                            accept(selection.resolve(state.window, state.total) { vm.collectTracksForSelection() })
                                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                        catch (e: Exception) { localError = friendlyError(e) }
                                        finally { selectionBusy = false }
                                    }
                                }
                                Box {
                                    TopAppBar(
                                        modifier = if (replaceTabs) Modifier.height(48.dp) else Modifier,
                                        title = { Text(stringResource(R.string.pl_tools_selected_count, count),
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")) },
                                        navigationIcon = {
                                            IconButton(::exitTrackSelection, Modifier.testTag("catalog-exit-selection")) {
                                                Icon(Icons.Default.Close, stringResource(R.string.close))
                                            }
                                        },
                                        actions = {
                                            val ready = !selectionBusy
                                            IconButton({
                                                selectedTracks = TrackSelection(all = true)
                                            }, Modifier.testTag("catalog-select-all"), enabled = ready && state.total > 0) {
                                                Icon(Icons.Default.SelectAll, stringResource(R.string.catalog_select_all_tracks))
                                            }
                                            IconButton({
                                                useTracks { tracks ->
                                                    val choices = vm.playlistsForAdd()
                                                    playlistTracksToAdd = tracks
                                                    playlistChoices = choices
                                                }
                                            }, enabled = ready && count > 0) {
                                                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.playlist_add))
                                            }
                                            IconButton({ useTracks { vm.download(it) } },
                                                Modifier.testTag("catalog-download-selection"), enabled = ready && count > 0) {
                                                Icon(Icons.Default.Download, stringResource(R.string.offline_save_selection, count))
                                            }
                                        },
                                        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                                        windowInsets = WindowInsets(0, 0, 0, 0),
                                    )
                                    if (selectionBusy) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
                                }
                            } else if (state.kind != "books") {
                                catalogHeader()
                            }
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            if (assistant) {
                                savedPages.SaveableStateProvider("assistant") {
                                    MobileAssistantPage(vm, assistantTopic, { assistantTopic = null }, unread,
                                        onNotifications = if (rail) null else ({ feature = "notifications" }),
                                        onSettings = if (rail) null else ({ settings = true }),
                                        onBack = if (overlay || (!rail && !state.canGoBack)) ::exitAssistant else null) {
                                        playerReturnDepth = -1; playerFromSettings = false; expanded = true; lyrics = false; queue = false
                                    }
                                }
                            } else if (state.kind == "podcast") {
                                savedPages.SaveableStateProvider("podcast") { PodcastChannelPage(vm, tabReselections, Modifier.fillMaxSize()) }
                            } else if (state.kind == "books") {
                                savedPages.SaveableStateProvider("books") {
                                    BookshelfScreen(
                                        shelfTopBar = catalogHeader,
                                        foreground = destination == "catalog" && !queue && !assistantOpen && feature == null,
                                        phoneMenu = { onUpload, uploadEnabled ->
                                            PhoneShelfMenu(
                                                onUpload = onUpload,
                                                uploadEnabled = uploadEnabled,
                                                onAssistant = if (hasAI) ({ selectTab("assistant") }) else null,
                                                unread = unread,
                                                onNotifications = { feature = "notifications" },
                                                onPersonal = vm::openPersonalPage,
                                                onSettings = { settings = true },
                                            )
                                        },
                                        onAsk = if (hasAI) ::askAssistant else null,
                                        vm = vm,
                                        suppressSystemBars = bookExpanded,
                                        openHandwritingModels = { lang -> readerModelsLanguage = lang },
                                        onCloseDetail = {
                                            bookDetailReturnTab?.let(vm::navigate)
                                            bookDetailReturnTab = null
                                        },
                                        onExpandBookPlayer = { bookExpanded = true; bookChaptersOpen = false },
                                    )
                                }
                            } else {
                            Column(Modifier.fillMaxSize()) {
                                if (!replaceTabs && state.tab == "library" && state.collection == null) LibraryTabs(
                                    state.kind,
                                    vm::kind,
                                    openSearch = if (rail) ({
                                        focusSearch = true
                                        selectTab("search")
                                        val restored = vm.state.value
                                        if (restored.collection != null || restored.kind == "recent") vm.returnToCatalogHome()
                                    }) else null,
                                )
                                // Keep the editor outside query-keyed pages and discover/result branches.
                                if (state.tab == "search" && state.collection == null && state.kind != "recent") {
                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        val requester = remember { FocusRequester() }
                                        LaunchedEffect(focusSearch) {
                                            if (focusSearch) {
                                                requester.requestFocus()
                                                focusSearch = false
                                            }
                                        }
                                        CatalogSearch(state.query, modifier = Modifier.focusRequester(requester)
                                            .then(if (rail) Modifier.widthIn(max = 1040.dp) else Modifier),
                                            horizontalPadding = if (rail) 20.dp else 16.dp, search = vm::search)
                                    }
                                }
                                // Keep the role strip out of the query-keyed grid and its variable alphabet gutter.
                                if (state.kind == "artists" && state.collection == null && !state.catalogAccessDenied) {
                                    Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 1180.dp)
                                        .fillMaxWidth().padding(horizontal = 16.dp)) {
                                        ArtistRoleFilter(state.role, vm::role,
                                            Modifier.fillMaxWidth().heightIn(min = CATALOG_TOOLBAR_HEIGHT).testTag("catalog-toolbar"))
                                        if (state.query.isNotBlank() && !state.loading && state.error == null && state.total > 0) {
                                            Text(stringResource(R.string.artist_count, state.total),
                                                Modifier.padding(vertical = 4.dp).testTag("catalog-result-count"),
                                                color = Muted, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
                                        }
                                    }
                                }
                            val splitAlbum = albumDetail != null && rail && wideEnough
                            val playCatalog = tactile { vm.playCollection { playerReturnDepth = -1; expanded = true; lyrics = false; queue = false } }
                            val header: @Composable () -> Unit = {
                                Column(Modifier.fillMaxWidth()) {
                                    if (albumDetail != null && !splitAlbum) AlbumDetailHeader(vm, albumDetail, state, rail, play = playCatalog) { showAlbumInfo = true }
                                    if (state.tab == "mine" && state.collection == null && state.kind != "recent") {
                                        val openShortcut: (String) -> Unit = { route ->
                                            if (route == "recent") vm.recent() else feature = route
                                        }
                                        if (rail) {
                                            Column(Modifier.fillMaxWidth()) {
                                                Row(
                                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    PersonalHeader(
                                                        vm = vm,
                                                        openLogins = { feature = "login-devices" },
                                                        state = state,
                                                        compact = false,
                                                        modifier = Modifier.widthIn(max = 280.dp),
                                                        contentPadding = PaddingValues(0.dp),
                                                    )
                                                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                                                        MobileShortcuts(
                                                            modifier = Modifier.widthIn(max = 540.dp),
                                                            horizontalPadding = 0.dp,
                                                            open = openShortcut,
                                                        )
                                                    }
                                                }
                                                Row(
                                                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Text(stringResource(R.string.my_playlists), style = MaterialTheme.typography.titleMedium)
                                                    IconButton({ featurePlaylist = null; feature = "playlist" }) { Icon(Icons.Default.Add, stringResource(R.string.playlist_new)) }
                                                }
                                            }
                                        } else {
                                            PersonalHeader(
                                                vm = vm,
                                                openLogins = { feature = "login-devices" },
                                                state = state,
                                                compact = compact,
                                                modifier = Modifier.fillMaxWidth(),
                                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                            )
                                            MobileShortcuts(horizontalPadding = 16.dp, open = openShortcut)
                                            Row(
                                                Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(stringResource(R.string.my_playlists), style = MaterialTheme.typography.titleMedium)
                                                IconButton({ featurePlaylist = null; feature = "playlist" }) { Icon(Icons.Default.Add, stringResource(R.string.playlist_new)) }
                                            }
                                        }
                                    }
                                    if (state.tab == "mine") {
                                        when {
                                            state.kind == "playlists" -> MissingTracks(vm, null)
                                            state.collection == "playlists" -> state.activePlaylist?.let { MissingTracks(vm, it) }
                                        }
                                    }
                                    if (state.collection == "artists" && state.albumFilter == null) {
                                        Column(Modifier.fillMaxWidth().padding(horizontal = if (state.kind == "albums") 0.dp else 16.dp)) {
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                FilterChip(state.kind == "albums", { vm.kind("albums") }, label = { Text(stringResource(R.string.albums)) })
                                                FilterChip(state.kind == "tracks", { vm.kind("tracks") }, label = { Text(stringResource(R.string.tracks)) })
                                                if (!rail) {
                                                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                                                        ArtistRoleFilter(state.role, vm::role, compact = true)
                                                    }
                                                }
                                            }
                                            if (rail) ArtistRoleFilter(state.role, vm::role)
                                        }
                                    }
                                    state.error?.takeUnless { state.kind == "discover" }?.let { message ->
                                        Box(Modifier.padding(horizontal = if (state.kind == "albums") 0.dp else 16.dp)) {
                                            ErrorMessage(message, if (state.catalogAccessDenied) null else ({ vm.load() }))
                                        }
                                    }
                                    if (state.offline && state.hasContent && state.total > 0) Text(stringResource(R.string.catalog_offline), color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = if (state.kind == "albums") 0.dp else 16.dp, vertical = 6.dp))
                                    if (!state.catalogAccessDenied && state.kind == "albums") Row(Modifier.fillMaxWidth().heightIn(min = CATALOG_TOOLBAR_HEIGHT).testTag("catalog-toolbar"),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        CatalogSortControls(state, vm::sort, vm::toggleSortOrder)
                                        if (state.tab == "library" && state.collection == null) MusicUpload(vm, state)
                                        if (state.query.isNotBlank() && !state.loading && state.error == null) Text(stringResource(R.string.album_count, state.total), Modifier.weight(1f).testTag("catalog-result-count"), color = Muted, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (!state.catalogAccessDenied && (state.kind == "tracks" || state.kind == "recent")) CatalogToolbar(state,
                                        play = playCatalog, splitAlbum = splitAlbum, sort = vm::sort, reverse = vm::toggleSortOrder,
                                        multi = { selectTracks() }, download = { vm.downloadCollection() },
                                        edit = { featurePlaylist = state.activePlaylist; feature = "playlist" },
                                        order = { featurePlaylist = state.activePlaylist; feature = "order" },
                                        delete = { deletingPlaylist = state.activePlaylist },
                                        ask = if (hasAI && state.collection == "playlists" && albumId == null) {
                                            { askAssistant(AssistantTopic(Topic.Playlist, state.title, state.collectionId.orEmpty())) }
                                        } else null,
                                        clearMetadataFilter = vm::clearMetadataFilter, filterSongs = vm::filterSongs)
                                }
                            }
                            var manualRefresh by remember { mutableStateOf(false) }
                            fun refreshCatalog(): Boolean {
                                if (state.loading) return false
                                manualRefresh = true
                                albumDetail?.let { it.refresh++ }
                                vm.load()
                                if (state.kind == "discover" && state.hasHomeMusic) vm.loadDaily()
                                return true
                            }
                            LaunchedEffect(state.loading) {
                                if (!state.loading) manualRefresh = false
                            }
                            val showRefreshIndicator = if (manualRefresh) state.loading else delayed(state.loading && state.hasContent, 320)
                            Box(Modifier.weight(1f)) {
                                PullToRefreshBox(isRefreshing = showRefreshIndicator, onRefresh = { refreshCatalog() },
                                    modifier = Modifier.fillMaxSize().clipToBounds().catalogEntry(
                                        state.tab, state.navigationDepth,
                                        albumId != null || state.collection == "artists",
                                        preferences.interfaceAnimations && playbackMotionAllowed(),
                                    ).testTag("catalog-refresh-area").semantics {
                                        customActions = listOf(CustomAccessibilityAction(resources.getString(R.string.refresh_page)) {
                                            refreshCatalog()
                                        })
                                    }, state = pullRefresh,
                                    indicator = { WildRefreshIndicator(showRefreshIndicator, pullRefresh, Modifier.align(Alignment.TopCenter)) }) {
                                    savedPages.SaveableStateProvider(state.contentKey.ifBlank { "initial" }) {
                                        if (state.kind == "discover") DiscoveryPage(vm, playerState, tabReselections,
                                            openDisplay = { contentSettings = true; settings = true },
                                            openFeature = { feature = it },
                                            openPlayer = { playerReturnDepth = -1; expanded = true; lyrics = false; queue = false },
                                            openBook = { book, resume ->
                                                if (resume && book.resumeKind == "listening") {
                                                    vm.bookPlayback.open(book)
                                                    bookExpanded = true
                                                    bookChaptersOpen = false
                                                } else {
                                                    bookDetailReturnTab = state.tab
                                                    vm.openBookDetail(book.id, resumeReading = resume)
                                                }
                                            },
                                            albumActions = { albumActions = it }, trackActions = { actions = SongActionTarget(it, fromPlayer = false) })
                                        else Row(Modifier.fillMaxSize()) {
                                            if (splitAlbum) {
                                                Surface(Modifier.width(((safeWidth - CatalogRailWidth) * .3f).coerceIn(240.dp, 300.dp))
                                                    .fillMaxHeight().testTag("album-side"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                                    Column(Modifier.verticalScroll(rememberScrollState())) {
                                                        AlbumDetailHeader(vm, albumDetail, state, rail, side = true, play = playCatalog) { showAlbumInfo = true }
                                                    }
                                                }
                                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                            }
                                            Box(Modifier.weight(1f)) {
                                                CatalogBrowser(vm, state, tabReselections, header,
                                                    play = { track, index -> vm.playCollection(track.id, index) { playerReturnDepth = -1; expanded = true; lyrics = false; queue = false } },
                                                    albumArtist = albumDetail?.album?.artists?.singleOrNull(),
                                                    actions = {
                                                        actions = SongActionTarget(it, fromPlayer = false)
                                                    }, select = ::selectTracks, selection = selectedTracks, selectionEnabled = !selectionBusy, toggleSelection = ::toggleTrackSelection, playlistActions = { playlistActions = it }, albumActions = { albumActions = it })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        }
                    }
                }
                }
            }
            }
            }
        }
        // Never move a lazy catalog between slots when the player opens or closes.
        // Both player overlays share the same underlying destination.
        val showPlayer = destination == "player"
        playerVisibleState.targetState = showPlayer
        val bookVisibleState = remember { MutableTransitionState(false) }
        bookVisibleState.targetState = destination == "book-player"
        PlayerTransitionLayout(showPlayer, motionAllowed, playerDismissY, music = playerState.current?.isPodcast == false) { base ->
            Box(
                base.fillMaxSize()
                    .then(if (showPlayer || destination == "book-player") Modifier.clearAndSetSemantics {} else Modifier)
                    .layout { measurable, constraints ->
                        val page = measurable.measure(constraints)
                        layout(page.width, page.height) {
                            // Keep scroll state and transition targets, but exclude the covered
                            // page from keyboard traversal as well as drawing once the player lands.
                            val covered = (showPlayer && playerVisibleState.isIdle) ||
                                (bookVisibleState.targetState && bookVisibleState.isIdle)
                            if (!covered || playerDismissY.floatValue > 0.5f) page.place(0, 0)
                        }
                    },
            ) {
                val baseVisible = !showPlayer && destination != "book-player"
                CompositionLocalProvider(LocalWaveformMotion provides (baseVisible && preferences.interfaceAnimations)) {
                    SettingsTransition(baseIsSettings, motionAllowed, isDetail = { it }) { inSettings ->
                        if (inSettings) baseDestinationContent(true, false)
                        else AssistantStack(
                            open = assistantOpen && hasAI,
                            foreground = destination == "catalog" && !queue && feature == null,
                            motion = motionAllowed && !rail,
                            dismiss = ::exitAssistant,
                        ) { overlay -> baseDestinationContent(false, overlay) }
                    }
                }
                // An offer belongs to the underlying page. Keep it available when the player collapses.
                val barHeight = when {
                    baseIsSettings -> settingsBottomPx
                    assistantOpen -> assistantBottomPx
                    else -> catalogBottomPx
                }
                PlaybackHandoffNotice(vm, state, motionAllowed, barHeight, !baseIsSettings && (assistantOpen || state.tab == "assistant"))
            }
            AnimatedVisibility(
                visibleState = bookVisibleState,
                modifier = Modifier.fillMaxSize(),
                enter = if (motionAllowed) fadeIn(tween(220)) + slideInVertically(tween(240, easing = FastOutSlowInEasing)) { it / 12 } else EnterTransition.None,
                exit = if (motionAllowed) fadeOut(tween(180)) + slideOutVertically(tween(240, easing = FastOutSlowInEasing)) { it } else ExitTransition.None,
                label = "book-player-overlay",
            ) {
                if (!motionAllowed && destination != "book-player") return@AnimatedVisibility
                DisposableEffect(Unit) { onDispose { playerSettle.value?.cancel(); playerDismissY.floatValue = 0f } }
                BookAudioPlayerScreen(
                    vm = vm,
                    onDragOffset = if (motionAllowed) ::updatePlayerDrag else { _, _ -> },
                    bookState = bookState,
                    wide = wideEnough && bookHeight >= wideMinHeight,
                    chaptersSheetOpen = bookChaptersOpen,
                    onCast = { outputPicker = OutputPicker.Book },
                    onChaptersSheetChange = { bookChaptersOpen = it },
                    onDismiss = { bookExpanded = false; bookChaptersOpen = false },
                    onOpenBook = { bookId ->
                        bookExpanded = false
                        bookChaptersOpen = false
                        if (state.tab != "books") bookDetailReturnTab = state.tab
                        vm.openBookDetail(bookId)
                    },
                )
            }
            PlayerOverlay(playerVisibleState, motionAllowed) {
                Box(Modifier.fillMaxSize()) {
                    // Keep the drag offset through the last frame of the exit.
                    DisposableEffect(Unit) { onDispose { playerSettle.value?.cancel(); playerDismissY.floatValue = 0f } }
                    PlayerScreen(vm, playerState, wide, landscape, rail, lyrics, queue,
                        detailsOpen = rail && trackInfoTarget?.fromPlayer == true,
                        onUpdateDrag = ::updatePlayerDrag,
                        onBack = ::collapsePlayer,
                        onDismiss = ::collapsePlayer,
                        onLyrics = { lyrics = !lyrics; queue = false }, onQueue = { queue = !queue }, onCast = { outputPicker = OutputPicker.Player },
                        onAlbum = { shownTrack?.let(::openTrackAlbum) },
                        onArtist = { name -> shownTrack?.let { openTrackArtist(it, name) } },
                        onInfo = { shownTrack?.let { trackInfoTarget = SongActionTarget(it, fromPlayer = true) } },
                        onAdd = { shownTrack?.let {
                            actions = SongActionTarget(it, fromPlayer = true, phoneLyrics = lyrics.takeUnless { wide || rail })
                        } },
                        onSleep = { sleepDialog = true },
                        onOpenShow = ::openPlayingShowFromPlayer)
                }
            }
        }
        PlayerQueueOverlay(vm, playerState, queue, floatingQueue, motionAllowed, queuePull) { queue = false }
        if (outputPicker != null) {
            CastOutputSheet(
                vm = vm,
                floating = wide && !compact,
                bookOutput = outputPicker == OutputPicker.Book,
                onDismiss = { outputPicker = null },
            )
        }
        // Overlay keeps PdfReader alive underneath so page, zoom, and ink.selection survive returning from Settings.
        readerModelsLanguage?.let { lang ->
            BackHandler(enabled = true) { readerModelsLanguage = null }
            Surface(
                Modifier.fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                SettingsScreen(
                    vm = vm,
                    wide = rail && safeWidth >= 840.dp,
                    initialSection = SettingsSection.Storage,
                    highlightLanguage = lang,
                ) { readerModelsLanguage = null }
            }
        }
    }
    val playerFeedback = ((expanded && hasPlayback) || (bookExpanded && bookState.book != null)) && !settings
    val density = LocalDensity.current
    val bottomInsetPx = WindowInsets.safeDrawing.getBottom(density)
    val barsPx = when {
        settings -> settingsBottomPx
        assistantOpen -> assistantBottomPx
        state.tab == "books" && state.readingBook -> 0
        else -> catalogBottomPx
    }
    val extraBottom = with(density) { (barsPx - bottomInsetPx).coerceAtLeast(0).toDp() }
    Box(
        Modifier.fillMaxSize().safeDrawingPadding(),
        contentAlignment = if (playerFeedback) Alignment.TopCenter else Alignment.BottomCenter,
    ) {
        SnackbarHost(
            mutationSnackbar,
            Modifier.padding(
                start = 16.dp, end = 16.dp,
                top = if (playerFeedback) 64.dp else 0.dp,
                bottom = if (playerFeedback) 0.dp else extraBottom + 16.dp,
            ).testTag("mutation-feedback"),
        )
    }
    fun openFeatureAction(target: String, params: JsonObject?) {
        val batchId = params?.text("batch_id")?.takeIf { it.isNotBlank() }
        when (target) {
            "library" -> selectTab("library")
            "metadata-center", "metadata-review" -> { feature = "management"; featureBatchId = batchId }
            "lyric-scan" -> { feature = "lyric-scans"; featureBatchId = batchId }
            // Features are dialogs above the shell, so close the dialog before expanding the player.
            "player", "queue" -> {
                playerReturnFeature = feature; feature = null
                playerReturnDepth = -1; playerFromSettings = false; expanded = true; lyrics = false; queue = target == "queue"
            }
        }
    }
    feature?.let { route -> FeatureDialog(vm, route, featureTrack, featurePlaylist, albumId = featureAlbum?.id, albumLibraryId = featureAlbum?.libraryId, dismiss = { feature = null; featureTrack = null; featurePlaylist = null; featureBatchId = null; featureAlbum = null }, initialBatchId = featureBatchId, onOpenAction = ::openFeatureAction) }
    offlineConfirmation?.let { request ->
        AlertDialog(
            onDismissRequest = { vm.respondToOfflineConfirmation(request, false) },
            title = { Text(stringResource(R.string.offline_confirm_title, request.count)) },
            text = { Text(stringResource(R.string.offline_confirm_body)) },
            confirmButton = {
                TextButton({ vm.respondToOfflineConfirmation(request, true) }) {
                    Text(stringResource(R.string.offline_download_count, request.count))
                }
            },
            dismissButton = { TextButton({ vm.respondToOfflineConfirmation(request, false) }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    playlistActions?.let { playlist -> ModalBottomSheet(onDismissRequest = { playlistActions = null }) {
        CatalogSheetEscape { playlistActions = null }
        val followed by produceState<Boolean?>(null, playlist.id, state.serverSelection) {
            value = withContext(Dispatchers.IO) { playlist.id in vm.repository.downloads.followedPlaylists() }
        }
        Text(playlist.name, Modifier.padding(horizontal = 20.dp, vertical = 12.dp), style = MaterialTheme.typography.titleLarge)
        SongAction(stringResource(R.string.playlist_open), Icons.AutoMirrored.Filled.PlaylistPlay) { playlistActions = null; vm.openPlaylist(playlist) }
        followed?.let { enabled -> SongAction(if (enabled) stringResource(R.string.auto_download_off) else stringResource(R.string.playlist_auto_download), Icons.Default.Download) {
            vm.followPlaylist(playlist, !enabled); playlistActions = null
        }
        }
        if (playlist.kind != "favorites") {
            SongAction(stringResource(R.string.playlist_edit), Icons.Default.Edit) { featurePlaylist = playlist; feature = "playlist"; playlistActions = null }
            if (playlist.kind == "manual") SongAction(stringResource(R.string.playlist_manage_tracks), Icons.AutoMirrored.Filled.QueueMusic) { featurePlaylist = playlist; feature = "order"; playlistActions = null }
            SongAction(stringResource(R.string.playlist_delete), Icons.Default.Delete, destructive = true) { deletingPlaylist = playlist; playlistActions = null }
        }
        Spacer(Modifier.height(24.dp))
    } }
    albumActions?.let { album -> AlbumActionsSheet(
        vm = vm,
        album = album,
        onDismiss = { albumActions = null },
        onAddPlaylist = { tracks ->
            albumActions = null
            playlistTracksToAdd = tracks
            scope.launch { try { playlistChoices = vm.playlistsForAdd() } catch (e: Exception) { localError = friendlyError(e) } }
        },
        onEdit = { albumActions = null; featureAlbum = album; feature = "album-edit" },
        onReview = { albumActions = null; featureAlbum = album; feature = "management" },
        onRefresh = { albumActions = null; refreshAlbum = album },
    ) }
    lyricScanAlbum?.let { albumId -> FeatureDialog(vm, "lyric-scans", albumId = albumId, dismiss = { lyricScanAlbum = null }) }
    refreshAlbum?.takeIf { state.canEditMusic(it.libraryId) }?.let { album -> MetadataRefreshPrompt(vm, "album", album.id, requireNotNull(album.libraryId)) { refreshAlbum = null } }
    if (sleepDialog) SleepDialog(vm) { sleepDialog = false }
    if (crashReportOpen) CrashReportsDialog { crashReportOpen = false }
    deletingPlaylist?.let { playlist -> AlertDialog(onDismissRequest = { if (!playlistAction.busy) deletingPlaylist = null }, title = { Text(stringResource(R.string.playlist_delete_title)) }, text = { Column { Text(playlist.name); ActionStatus(playlistAction) } }, confirmButton = { TextButton({ scope.launch { playlistAction.run { vm.deletePlaylist(playlist); deletingPlaylist = null } } }, enabled = !playlistAction.busy, destructive = true) { Text(stringResource(R.string.delete)) } }, dismissButton = { TextButton({ deletingPlaylist = null }, enabled = !playlistAction.busy) { Text(stringResource(R.string.cancel)) } }) }
    fun addSongToPlaylist(track: Track) {
        chooseTrack = track
        scope.launch {
            try { playlistChoices = vm.playlistsForAdd() }
            catch (e: Exception) { localError = friendlyError(e) }
        }
    }
    if (showAlbumInfo && albumDetail != null) {
        AlbumInfoSheet(vm, albumDetail, state,
            close = { showAlbumInfo = false; trackInfoTarget = null },
            back = if (trackInfoTarget != null) ({ showAlbumInfo = false }) else null,
            onMulti = { selectTracks() },
            onAsk = { askAssistant(AssistantTopic(Topic.Album, albumDetail.album?.title ?: state.title, albumId)) },
        )
    } else trackInfoTarget?.let { target ->
        val track = target.track
        TrackInfoSheet(vm, track, state, shownTrack, fromPlayer = target.fromPlayer,
            onDismiss = { trackInfoTarget = null },
            onAlbum = {
                if (!target.fromPlayer && albumId != null && albumId == track.albumId) showAlbumInfo = true
                else {
                    trackInfoTarget = null
                    openTrackAlbum(track)
                }
            },
            onEdit = { featureTrack = track; feature = "metadata" },
            onMore = { actions = target }, onPlaylist = { addSongToPlaylist(track) },
            onArtist = { name, role -> openTrackArtist(track, name, role) },
            onTag = { tag -> openTrackDestination { _, opened -> vm.openTagFilter(tag, opened) } },
            onGenre = { genre -> openTrackDestination { _, opened -> vm.openGenreFilter(genre, opened) } },
            onLabel = { label -> openTrackDestination { _, opened -> vm.openLabelFilter(label, opened) } },
        )
    }
    actions?.let { target ->
        val track = target.track
        SongActionsSheet(
            vm, target, state, shownTrack,
            onDismiss = { actions = null },
            onAlbum = { openTrackAlbum(track) },
            onArtist = { openTrackArtist(track, it) },
            onInfo = { actions = null; trackInfoTarget = target },
            onSleep = { sleepDialog = true; actions = null },
            onToggleLyrics = { lyrics = !lyrics; actions = null },
            onSelect = { selectTracks(track) },
            onFeature = { featureTrack = track; feature = it; actions = null },
            onPlaylist = { actions = null; addSongToPlaylist(track) },
            onRemove = { playlist ->
                actions = null
                scope.launch {
                    try { vm.removePlaylistTrack(track, playlist) }
                    catch (e: Exception) { localError = friendlyError(e) }
                }
            },
        )
    }
    playlistChoices?.let { choices -> AlertDialog(onDismissRequest = { playlistChoices = null; playlistTracksToAdd = null }, title = { Text(stringResource(R.string.playlist_add)) }, text = {
        Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
            if (choices.isEmpty()) Text(stringResource(R.string.playlist_empty_hint), color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
            choices.forEach { p ->
                ListItem(
                    headlineContent = { Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(stringResource(R.string.track_count, p.trackCount), fontSize = 12.sp, color = Muted) },
                    leadingContent = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null, tint = Muted) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable {
                        val selectedAlbumTracks = playlistTracksToAdd
                        if (selectedAlbumTracks != null) scope.launch { try { vm.addTracksToPlaylist(selectedAlbumTracks, p) } catch (e: Exception) { localError = friendlyError(e) } finally { playlistTracksToAdd = null; playlistChoices = null } }
                        else { feedback(TactileKind.Tap); chooseTrack?.let { vm.addToPlaylist(it, p) }; playlistChoices = null }
                    },
                )
            }
        }
    }, dismissButton = {
        TextButton({ createAndAddOpen = true }) {
            Icon(Icons.Default.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.playlist_new))
        }
    }, confirmButton = { TextButton({ playlistChoices = null; playlistTracksToAdd = null }) { Text(stringResource(R.string.close)) } }) }
    if (createAndAddOpen) NameDialog(stringResource(R.string.playlist_create_add), "", { createAndAddOpen = false }) { name ->
        createAndAddOpen = false
        val tracksToAdd = playlistTracksToAdd ?: listOfNotNull(chooseTrack)
        playlistTracksToAdd = null; playlistChoices = null
        scope.launch { try { vm.createPlaylistAndAdd(name, tracksToAdd) } catch (e: Exception) { localError = friendlyError(e) } }
    }
    localError?.let { text -> AlertDialog(onDismissRequest = { localError = null }, text = { Text(text) }, confirmButton = { TextButton({ localError = null }) { Text(stringResource(R.string.close)) } }) }
}

@Composable
private fun AlbumActionsSheet(
    vm: MusicViewModel,
    album: Album,
    onDismiss: () -> Unit,
    onAddPlaylist: (List<Track>) -> Unit,
    onEdit: () -> Unit,
    onReview: () -> Unit = {},
    onRefresh: () -> Unit,
) {
    val accountState by vm.state.collectAsStateWithLifecycle()
    val action = remember { FeatureAction() }
    val resources = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    val albumQuery = CatalogQuery(tab = "library", kind = "tracks", title = album.title, collection = "albums", collectionId = album.id, sort = "title", libraryId = accountState.selectedLibraryId)
    suspend fun tracks(): List<Track> = vm.repository.collectionTracks(albumQuery)
    fun withPlaybackPage(apply: suspend (Page<Track>) -> Boolean) {
        scope.launch {
            action.run {
                val page = vm.repository.playbackPage(albumQuery, 0, MUSIC_QUEUE_LIMIT)
                if (apply(page)) onDismiss()
            }
        }
    }
    val dark = LocalDarkAppearance.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("album-actions-sheet"),
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        sheetGesturesEnabled = false,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        properties = ModalBottomSheetProperties(isAppearanceLightStatusBars = !dark, isAppearanceLightNavigationBars = !dark),
        dragHandle = null,
    ) {
        CatalogSheetEscape(onDismiss)
        MusicSheetHeader(vm, album.coverTrackId, album.title, stringResource(R.string.album_actions_close), onDismiss) {
            val artist = album.artists.joinToString(" / ")
            Text(listOf(artist, stringResource(R.string.track_count, album.trackCount)).filter(String::isNotBlank).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"), color = Muted,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).verticalScroll(rememberScrollState(), overscrollEffect = null)) {
            ActionStatus(action)
            SongAction(stringResource(R.string.album_play), Icons.Default.PlayArrow, onClick = tactile {
                withPlaybackPage(vm::playAlbumTracks)
            })
            SongAction(stringResource(R.string.play_next), Icons.AutoMirrored.Filled.PlaylistPlay, onClick = tactile {
                withPlaybackPage { page -> vm.enqueueAlbumTracks(page, next = true).also { if (it) vm.notify(resources.getString(R.string.queued_next)) } }
            })
            SongAction(stringResource(R.string.queue_add), Icons.AutoMirrored.Filled.QueueMusic, onClick = tactile {
                withPlaybackPage { page -> vm.enqueueAlbumTracks(page).also { if (it) vm.notify(resources.getString(R.string.queued_added)) } }
            })
            SongAction(stringResource(R.string.album_save_offline), Icons.Default.Download, onClick = tactile {
                scope.launch { action.run { vm.download(tracks()); onDismiss() } }
            })
            SongAction(stringResource(R.string.playlist_add), Icons.AutoMirrored.Filled.PlaylistAdd, onClick = {
                scope.launch { action.run { onAddPlaylist(tracks()) } }
            })
            HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            if (accountState.canEditMusic(album.libraryId)) {
                SongAction(stringResource(R.string.album_edit), Icons.Default.Edit, navigate = true, onClick = onEdit)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SongAction(label: String, icon: ImageVector, navigate: Boolean = false, destructive: Boolean = false, onClick: () -> Unit) {
    val color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    ListItem(
        headlineContent = { Text(label, style = MaterialTheme.typography.bodyLarge) },
        leadingContent = { Icon(icon, null, Modifier.size(24.dp)) },
        trailingContent = { if (navigate) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp), tint = Muted) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent, headlineColor = color, leadingIconColor = if (destructive) color else Muted),
        modifier = Modifier.fillMaxWidth().testTag("song-action-$label").clickable(onClick = onClick),
    )
}


@Composable
private fun MobileAssistantPage(vm: MusicViewModel, topic: AssistantTopic?, consumed: () -> Unit, unread: Int, onNotifications: (() -> Unit)?, onSettings: (() -> Unit)?, onBack: (() -> Unit)? = null, onPlayer: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    var draft by remember { mutableStateOf<String?>(null) }
    AgentChat(vm, onNotifications, onSettings, unread,
        onPlayer = onPlayer.takeIf { state.current != null && !state.playing && !state.buffering },
        onBack = onBack, incoming = topic, consumed = consumed, standalone = true) { draft = it }
    draft?.let { FeatureDialog(vm, "drafts", initialBatchId = it) { draft = null } }
}

private class ContentDestination(
    val id: String,
    @StringRes val label: Int,
    val railIcon: ImageVector,
    @DrawableRes val outline: Int,
    @DrawableRes val filled: Int,
)

/** Phone and rail share the same destinations, order and localized names. */
private val contentDestinations = listOf(
    ContentDestination("search", R.string.nav_discover, Icons.Default.Explore,
        R.drawable.ic_nav_discover, R.drawable.ic_nav_discover_selected),
    ContentDestination("library", R.string.nav_music, Icons.Default.LibraryMusic,
        R.drawable.ic_nav_music, R.drawable.ic_nav_music_selected),
    ContentDestination("podcast", R.string.nav_radio, Icons.Default.Podcasts,
        R.drawable.ic_nav_radio, R.drawable.ic_nav_radio_selected),
    ContentDestination("books", R.string.nav_books, Icons.AutoMirrored.Filled.MenuBook,
        R.drawable.ic_nav_books, R.drawable.ic_nav_books_selected),
)

@Composable
private fun RailItems(tab: String, select: (String) -> Unit) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    @Composable fun item(id: String, label: String, icon: ImageVector) {
        NavigationRailItem(
            selected = tab == id,
            onClick = { keyboard?.hide(); select(id) },
            modifier = Modifier.testTag("nav-$id"),
            icon = { Icon(icon, null) },
            label = { Text(label, maxLines = 1) },
        )
    }
    contentDestinations.forEach { item(it.id, stringResource(it.label), it.railIcon) }
    HorizontalDivider(Modifier.width(40.dp).padding(vertical = 12.dp))
    item("mine", stringResource(R.string.nav_mine), Icons.Default.Person)
    if (LocalAssistantModels.current.isNotEmpty()) {
        item("assistant", stringResource(R.string.nav_assistant), Icons.Default.AutoAwesome)
    }
}

@Composable
internal fun BottomItems(current: String, select: (String) -> Unit) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val feedback = LocalTactileFeedback.current
    val colors = MaterialTheme.colorScheme
    val tabFeedback = ListFeedback(colors.onSurface, colors.primary, showPress = false)
    Row(Modifier.fillMaxWidth().height(48.dp).selectableGroup().testTag("bottom-navigation")) {
        contentDestinations.forEach { destination ->
            val active = current == destination.id
            val label = stringResource(destination.label)
            Box(Modifier.weight(1f)) {
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                    tooltip = { PlainTooltip { Text(label) } },
                    state = rememberTooltipState(),
                    focusable = false,
                ) {
                    Icon(
                        painterResource(if (active) destination.filled else destination.outline),
                        contentDescription = label,
                        modifier = Modifier.fillMaxSize().testTag("nav-${destination.id}")
                            .selectable(
                                selected = active, role = Role.Tab,
                                interactionSource = null, indication = tabFeedback,
                            ) {
                                keyboard?.hide()
                                if (!active) feedback(TactileKind.Select)
                                select(destination.id)
                            }
                            .wrapContentSize(),
                        tint = if (active) colors.primary else colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun BoxScope.PlayerQueueOverlay(
    vm: MusicViewModel,
    playerState: MusicState,
    queue: Boolean,
    floatingQueue: Boolean,
    motionAllowed: Boolean,
    queuePull: FloatState,
    dismiss: () -> Unit,
) {
    val feedback = LocalTactileFeedback.current
    val animatedQueuePopupProgress = animateFloatAsState(
        targetValue = if (floatingQueue && queue) 1f else 0f,
        animationSpec = if (motionAllowed) tween(240, easing = FastOutSlowInEasing) else snap(),
        label = "queue-popup-progress",
    )
    val popupExiting by remember(animatedQueuePopupProgress) { computedStateOf { animatedQueuePopupProgress.value > 0.001f } }
    if (floatingQueue && (queue || motionAllowed && popupExiting)) {
        val darkAppearance = LocalDarkAppearance.current
        val scrimColor = if (darkAppearance) Color.Black else Color(0xFF121212)
        val scrimAlpha = if (darkAppearance) 0.30f else 0.08f
        val popupSlidePx = with(LocalDensity.current) { 20.dp.toPx() }
        Box(
            Modifier.fillMaxSize()
                .drawBehind { drawRect(scrimColor, alpha = scrimAlpha * if (motionAllowed) animatedQueuePopupProgress.value else 1f) }
                .then(
                    if (queue) Modifier.pointerInput(Unit) { detectTapGestures { dismiss() } }
                    else Modifier
                )
                .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.navigationBarsIgnoringVisibility)),
        ) {
            Surface(
                Modifier.align(Alignment.CenterEnd)
                    .padding(top = 16.dp, bottom = 16.dp, end = 24.dp)
                    .width(400.dp)
                    .fillMaxHeight()
                    .graphicsLayer {
                        val queuePopupProgress = if (motionAllowed) animatedQueuePopupProgress.value else 1f
                        alpha = queuePopupProgress
                        translationY = (1f - queuePopupProgress) * popupSlidePx
                        val scale = 0.97f + 0.03f * queuePopupProgress
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = TransformOrigin(1f, 0.5f)
                    }
                    .testTag("player-queue-popup")
                    .then(
                        if (queue) Modifier.pointerInput(Unit) { detectTapGestures {} }
                        else Modifier
                    ),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 14.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
            ) {
                Box(if (!queue) Modifier.clearAndSetSemantics {} else Modifier) {
                    QueuePanel(
                        vm, playerState, Modifier.fillMaxSize(), onClose = dismiss,
                        flatRows = true, panelColor = MaterialTheme.colorScheme.surface,
                    )
                }
            }
        }
    }
    val usePhoneQueueSheet = !floatingQueue
    val density = LocalDensity.current
    val defaultMaxQueueSheetPx = with(density) { 560.dp.toPx() }
    var measuredQueueSheetPx by remember { mutableFloatStateOf(0f) }
    val maxQueueSheetPx = if (measuredQueueSheetPx > 1f) measuredQueueSheetPx else defaultMaxQueueSheetPx
    var rawQueueDragY by remember { mutableFloatStateOf(0f) }
    var queueDragging by remember { mutableStateOf(false) }
    LaunchedEffect(queue) {
        if (!queue) {
            rawQueueDragY = 0f
            queueDragging = false
        }
    }
    val isActivelyDraggingQueue = usePhoneQueueSheet && (
        (!queue && queuePull.floatValue > 0f) ||
        (queue && queueDragging)
    )
    val targetQueueRevealPx = when {
        !usePhoneQueueSheet -> 0f
        queue -> (maxQueueSheetPx - rawQueueDragY.coerceAtLeast(0f)).coerceIn(0f, maxQueueSheetPx)
        queuePull.floatValue > 0f -> queuePull.floatValue.coerceAtMost(maxQueueSheetPx)
        else -> 0f
    }
    val animatedQueueRevealPx = animateFloatAsState(
        targetValue = targetQueueRevealPx,
        animationSpec = if (!motionAllowed || isActivelyDraggingQueue) snap() else spring(stiffness = Spring.StiffnessMediumLow),
        label = "queue-sheet-reveal",
    )
    val effectiveQueueRevealPx = if (motionAllowed) animatedQueueRevealPx.value else targetQueueRevealPx
    val sheetRevealed by remember(effectiveQueueRevealPx) { computedStateOf { effectiveQueueRevealPx > 0.5f } }
    if (usePhoneQueueSheet && (queue || sheetRevealed)) {
        val queueDismissModifier = Modifier.dismissPlayerSwipe(
            enabled = queue,
            onDismiss = dismiss,
            onDragOffset = { offset, active -> rawQueueDragY = offset; queueDragging = active },
            onThresholdCrossed = { feedback(TactileKind.Tap) },
        )
        Box(
            Modifier.fillMaxSize()
                .then(if (!queue) Modifier.clearAndSetSemantics {} else Modifier)
                .drawBehind {
                    val reveal = (effectiveQueueRevealPx / maxQueueSheetPx).coerceIn(0f, 1f)
                    drawRect(Color.Black, alpha = reveal * 0.45f)
                }
                .pointerInput(queue) {
                    if (queue) {
                        detectTapGestures { dismiss() }
                    }
                },
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                Modifier.fillMaxWidth().heightIn(min = 280.dp, max = 560.dp)
                    .onSizeChanged { if (it.height > 0) measuredQueueSheetPx = it.height.toFloat() }
                    .graphicsLayer {
                        val sheetH = if (size.height > 1f) size.height else maxQueueSheetPx
                        translationY = (sheetH - effectiveQueueRevealPx).coerceAtLeast(0f)
                    }
                    .pointerInput(Unit) { detectTapGestures {} },
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp)
                            .then(queueDismissModifier),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(width = 36.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)))
                    }
                    QueuePanel(
                        vm = vm,
                        state = playerState,
                        modifier = Modifier.fillMaxWidth(),
                        headerModifier = queueDismissModifier,
                        showPlayback = true,
                        onClose = dismiss,
                        bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
                        flatRows = true,
                        panelColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    )
                }
            }
        }
    }
}

private class CoverState(val profile: State<String?>, val revisions: State<Map<String, Long>>)
private val LocalCovers = staticCompositionLocalOf<CoverState?> { null }

@Composable
private fun rememberCoverState(vm: MusicViewModel): CoverState {
    val profile = vm.repository.session.profiles.collectAsStateWithLifecycle()
    val revisions = vm.repository.cache.coverRevisions.collectAsStateWithLifecycle()
    return remember(profile, revisions) { CoverState(profile, revisions) }
}

@Composable
internal fun Cover(vm: MusicViewModel, id: String?, title: String, modifier: Modifier, contentScale: ContentScale = ContentScale.Crop,
    keepPrevious: Boolean = false) {
    val covers = LocalCovers.current ?: rememberCoverState(vm)
    val profile = covers.profile.value
    val context = LocalContext.current
    val fallback = rememberMissingArtwork()
    // Keep the last image only while the next one is loading.
    var previous by remember(profile) { mutableStateOf<androidx.compose.ui.graphics.painter.Painter?>(null) }
    AsyncImage(model = id?.let {
        val url = vm.repository.cover(it)
        val revision by remember(covers, url) { computedStateOf { covers.revisions.value[url] ?: 0L } }
        remember(context, profile, url, revision, keepPrevious) {
            ImageRequest.Builder(context).data(url).memoryCacheKey("$profile:$url:$revision")
                .crossfade(if (keepPrevious) 0 else 180).build()
        }
    }, imageLoader = vm.imageLoader, contentDescription = title,
        placeholder = if (keepPrevious) previous ?: fallback else fallback, error = fallback, fallback = fallback,
        onSuccess = { if (keepPrevious) previous = it.painter },
        onError = { if (keepPrevious) previous = null },
        contentScale = contentScale, modifier = modifier.clip(MaterialTheme.shapes.extraSmall)
            .then(if (LocalDarkAppearance.current) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.extraSmall) else Modifier))
}
@Composable
internal fun TrackRow(vm: MusicViewModel, track: Track, state: MusicState, index: Int, indexed: Boolean, play: () -> Unit, actions: () -> Unit, columns: Boolean = false, albumArtist: String? = null, select: (() -> Unit)? = null, checked: Boolean? = null, selectionEnabled: Boolean = true, toggle: () -> Unit = {}) {
    val current = state.current?.id == track.id
    val preparing = state.preparingTrackId == track.id
    val album = state.collection == "albums" || state.albumFilter != null
    val size = LocalSongListSize.current
    val metric = when (state.sort) {
        "play_count" -> stringResource(R.string.play_count_value, track.playCount)
        "listened_ms" -> stringResource(R.string.minutes_value, track.listenedMs / 60_000)
        "last_played_at" -> track.lastPlayedAt?.take(10)
        else -> null
    }
    val interaction = if (checked != null) Modifier.toggleable(checked, enabled = selectionEnabled, role = Role.Checkbox, onValueChange = { toggle() })
        else Modifier.semantics { selected = current }.catalogInput(actions, Modifier.combinedClickable(
            onClick = tactile(play),
            onLongClickLabel = select?.let { stringResource(R.string.track_select_multiple) },
            onLongClick = select,
        ))
    val sameArtist = album && albumArtist != null && track.artists.singleOrNull() == albumArtist &&
        (track.artistCredit.isBlank() || track.artistCredit == albumArtist)
    val compact = !columns && sameArtist && track.unavailableReason == null && metric == null
    Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else size.rowDp.dp).testTag("catalog-item-$index")
        .background(when {
            checked == true -> MaterialTheme.colorScheme.secondaryContainer
            current -> MaterialTheme.colorScheme.primaryContainer
            else -> Color.Transparent
        }, MaterialTheme.shapes.small)
        .then(interaction)
        .padding(start = 16.dp, end = if (indexed) 0.dp else 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val preparingIndicator: @Composable () -> Unit = {
            val label = stringResource(R.string.preparing)
            Box(Modifier.size(24.dp).background(MaterialTheme.colorScheme.surface, CircleShape), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(16.dp).semantics { contentDescription = label }, strokeWidth = 2.dp)
            }
        }
        if (album) Box(Modifier.width(30.dp), contentAlignment = Alignment.Center) {
            if (preparing) preparingIndicator() else if (current) PlaybackIndicator(state.playing, state.buffering)
            else Text(track.trackNumber?.toString()?.padStart(2, '0') ?: "—", color = Muted, style = MaterialTheme.typography.bodySmall, fontSize = size.artistSp.sp, lineHeight = size.artistLineSp.sp)
        } else Box(Modifier.size(size.coverDp.dp).clip(RoundedCornerShape(10.dp)).testTag("track-cover-$index"), contentAlignment = Alignment.Center) {
            Cover(vm, track.coverId, track.title, Modifier.fillMaxSize())
            if (preparing) preparingIndicator() else if (current) {
                // Preserve contrast over artwork and the similarly coloured fallback logo.
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface.copy(alpha = .94f)),
                    contentAlignment = Alignment.Center) {
                    PlaybackIndicator(state.playing, state.buffering)
                }
            }
        }
        Column(Modifier.weight(if (columns) 2.4f else 1f).padding(start = 14.dp, end = 8.dp)) {
            Text(track.title, Modifier.testTag("track-title-$index"), color = if (!track.isAvailable) Muted else if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium, style = MaterialTheme.typography.bodyLarge, fontSize = size.titleSp.sp, lineHeight = size.titleLineSp.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val subtitle = listOfNotNull(track.unavailableReason, if (album && state.discs.size > 1 && state.sort !in listOf("title", "track_number")) "Disc ${track.discNumber ?: 1}" else null, if (!columns && !sameArtist) track.artist else null, metric).joinToString(" · ")
            if (subtitle.isNotBlank()) Text(subtitle, Modifier.testTag("track-subtitle-$index"), color = Muted,
                style = MaterialTheme.typography.bodySmall, fontSize = size.artistSp.sp, lineHeight = size.artistLineSp.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (columns) {
            TrackMetadataColumns(vm, track, "track", index.toString(), selectionMode = checked != null, showAlbum = !album)
            Text(formatTime(track.durationMs), Modifier.width(52.dp).testTag("track-duration-$index"), color = Muted,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.End)
        }
        if (checked != null) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Checkbox(checked, null) }
        else IconButton(actions, Modifier.size(48.dp).testTag("track-action-$index")) {
            Icon(Icons.Default.MoreVert, stringResource(R.string.track_actions_named, track.title),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun RowScope.TrackMetadataColumns(
    vm: MusicViewModel, track: Track, tagPrefix: String, index: String,
    selectionMode: Boolean = false, showAlbum: Boolean = true,
) {
    val artists = track.artists.filter { it.isNotBlank() }
    var choosing by remember(track.id) { mutableStateOf(false) }
    Box(Modifier.weight(1.4f)) {
        TrackNameLink(
            tag = "$tagPrefix-artist-$index", name = track.artist, artist = true,
            enabled = artists.isNotEmpty(), selectionMode = selectionMode,
        ) {
            if (artists.size == 1) vm.openArtistName(artists.single(), libraryId = track.libraryId)
            else choosing = true
        }
        DropdownMenu(choosing, { choosing = false }) {
            artists.forEachIndexed { artistIndex, name ->
                DropdownMenuItem(text = { Text(name) }, modifier = Modifier.testTag("$tagPrefix-artist-choice-$index-$artistIndex"),
                    onClick = { choosing = false; vm.openArtistName(name, libraryId = track.libraryId) })
            }
        }
    }
    if (showAlbum) Box(Modifier.weight(1.7f)) {
        TrackNameLink(
            tag = "$tagPrefix-album-$index", name = track.album.orEmpty(), artist = false,
            enabled = !track.album.isNullOrBlank() || !track.albumId.isNullOrBlank(), selectionMode = selectionMode,
        ) { vm.openTrackAlbum(track) }
    }
}

@Composable
private fun TrackNameLink(
    tag: String, name: String, artist: Boolean, enabled: Boolean, selectionMode: Boolean, open: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    var menu by remember(name, selectionMode) { mutableStateOf(false) }
    var activated by remember(name) { mutableStateOf(false) }
    // A short tap in a scrolling list can emit press and release within a single frame.
    LaunchedEffect(activated) {
        if (activated) { delay(150); activated = false }
    }
    val label = stringResource(if (artist) R.string.open_artist else R.string.open_album)
    val description = if (artist) stringResource(R.string.open_artist_named, name)
        else listOf(label, name).filter { it.isNotBlank() }.joinToString(" · ")
    val colors = MaterialTheme.colorScheme
    val highlight = menu || activated
    val tint = if (highlight) colors.onSurface else Muted
    Box(Modifier.padding(end = 12.dp)) {
        Row(Modifier.testTag(tag).heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
            .background(if (highlight) colors.onSurface.copy(alpha = .10f) else Color.Transparent)
            .then(if (selectionMode) Modifier else Modifier.catalogInput({ menu = true }, Modifier.combinedClickable(
                interactionSource = source, indication = ListFeedback(colors.onSurface, colors.primary),
                enabled = enabled, role = Role.Button, hapticFeedbackEnabled = false,
                onLongClickLabel = stringResource(R.string.track_actions_named, name),
                onLongClick = tactile(TactileKind.DragStart) { menu = true },
                onClick = tactile { activated = true; open() },
            ), enabled = enabled))
            .semantics { contentDescription = description }.padding(end = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (enabled) Icon(if (artist) Icons.Default.Person else Icons.Default.Album, null,
                Modifier.size(18.dp), tint = tint)
            Text(name.ifBlank { "—" }, color = tint, style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (menu) DropdownMenu(expanded = true, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(label) }, modifier = Modifier.testTag("$tag-view"),
                leadingIcon = { Icon(if (artist) Icons.Default.Person else Icons.Default.Album, null) },
                onClick = { menu = false; open() })
            if (name.isNotBlank()) {
                val copy = copyMusicText(name, R.string.track_copy_name)
                DropdownMenuItem(text = { Text(stringResource(R.string.track_copy_name)) },
                    modifier = Modifier.testTag("$tag-copy"),
                    leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                    onClick = { copy(); menu = false })
            }
        }
    }
}

private val artistRoles = listOf(
    "album_artist" to R.string.album_artists,
    "artist" to R.string.artists,
    "vocalist" to R.string.vocalists,
    "lyricist" to R.string.lyricists,
    "composer" to R.string.composers,
    "arranger" to R.string.arrangers,
)

@Composable
private fun ArtistRoleFilter(
    role: String, onRoleSelected: (String) -> Unit, modifier: Modifier = Modifier, compact: Boolean = false,
) {
    val phone = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val current = artistRoles.firstOrNull { it.first == role } ?: artistRoles.first()
    var expanded by remember { mutableStateOf(false) }
    val activeChip = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (!compact) {
            val scroll = rememberScrollState()
            Row(
                Modifier.weight(1f).testTag("artist-role-strip")
                    .drawWithCache {
                        val edge = 14.dp.toPx()
                        val clear = colors.background.copy(alpha = 0f)
                        val left = Brush.horizontalGradient(listOf(colors.background, clear), endX = edge)
                        val right = Brush.horizontalGradient(listOf(clear, colors.background), startX = size.width - edge)
                        val ltr = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr
                        onDrawWithContent {
                            drawContent()
                            if (scroll.canScrollBackward) drawRect(if (ltr) left else right)
                            if (scroll.canScrollForward) drawRect(if (ltr) right else left)
                        }
                    }.horizontalScroll(scroll),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                artistRoles.forEach { (key, label) ->
                    val active = current.first == key
                    FilterChip(
                        selected = active,
                        onClick = { if (!active) onRoleSelected(key) },
                        label = { Text(stringResource(label), maxLines = 1) },
                        shape = CircleShape,
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = colors.surface,
                            labelColor = colors.onSurfaceVariant,
                            selectedContainerColor = colors.primary,
                            selectedLabelColor = colors.onPrimary,
                        ),
                        border = if (active) null else BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.testTag("artist-role-$key")
                            .then(if (active) Modifier.bringIntoViewRequester(activeChip) else Modifier),
                    )
                }
            }
            LaunchedEffect(role) {
                withFrameNanos { }
                activeChip.bringIntoView()
            }
        }
        if (phone) Box {
            if (compact) {
                TextButton(
                    onClick = { expanded = true },
                    modifier = Modifier.heightIn(min = CATALOG_TOOLBAR_HEIGHT).testTag("artist-role-menu"),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Icon(Icons.Default.FilterList, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(current.second), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Icon(Icons.Default.ArrowDropDown, null)
                }
            } else {
                IconButton(
                    onClick = { expanded = true },
                    modifier = Modifier.testTag("artist-role-menu"),
                ) {
                    Box(
                        Modifier.size(32.dp).background(colors.surfaceContainerHighest, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            stringResource(R.string.artist_role_picker), Modifier.size(20.dp))
                    }
                }
            }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                artistRoles.forEach { (key, label) ->
                    val active = current.first == key
                    DropdownMenuItem(
                        text = { Text(stringResource(label), color = if (active) colors.primary else colors.onSurface) },
                        trailingIcon = { if (active) Icon(Icons.Default.Check, null, tint = colors.primary) },
                        modifier = Modifier.testTag("artist-role-option-$key").semantics { selected = active },
                        onClick = {
                            expanded = false
                            if (!active) onRoleSelected(key)
                            else if (!compact) scope.launch { activeChip.bringIntoView() }
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun CollectionActionIcon(icon: ImageVector, preparing: Boolean) {
    val size = Modifier.size(18.dp)
    if (!delayed(preparing, 320)) {
        Icon(icon, null, size)
    } else {
        val label = stringResource(R.string.preparing)
        if (LocalWaveformMotion.current && playbackMotionAllowed()) {
            CircularProgressIndicator(size.semantics { contentDescription = label }, color = LocalContentColor.current, strokeWidth = 2.dp)
        } else Icon(Icons.Default.HourglassEmpty, label, size)
    }
}

@Composable
internal fun CatalogPlayButton(state: MusicState, play: () -> Unit, modifier: Modifier = Modifier) {
    // A short queue request keeps the pressed button in place until the player covers it.
    val colors = ButtonDefaults.buttonColors()
    Button(play, modifier.minimumInteractiveComponentSize().testTag("catalog-play-all"),
        enabled = state.total > 0 && !state.collecting, shape = MaterialTheme.shapes.small,
        colors = if (state.total > 0 && state.collecting) colors.copy(
            disabledContainerColor = colors.containerColor, disabledContentColor = colors.contentColor,
        ) else colors,
        contentPadding = PaddingValues(horizontal = 16.dp)) {
        CollectionActionIcon(Icons.Default.PlayArrow, state.collectionRequest == CollectionRequest.PlayAll)
        Spacer(Modifier.width(6.dp))
        Text(stringResource(playLabel(state)), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun playLabel(state: MusicState) =
    if (state.total > MUSIC_QUEUE_LIMIT) R.string.play_from_start else R.string.play_all

@Composable
internal fun CatalogToolbar(state: MusicState, play: () -> Unit, sort: (String) -> Unit, reverse: () -> Unit, multi: () -> Unit,
    download: () -> Unit, edit: () -> Unit, order: () -> Unit, delete: () -> Unit,
    ask: (() -> Unit)? = null, clearMetadataFilter: () -> Unit = {}, splitAlbum: Boolean = false,
    filterSongs: (String?) -> Unit = {}) {
    val filter = when {
        state.tagFilter != null -> stringResource(R.string.track_info_filter_tag, state.tagFilter)
        state.genreFilter != null -> stringResource(R.string.track_info_filter_genre, state.genreFilter)
        state.labelFilter != null -> stringResource(R.string.track_info_filter_label, state.labelFilter)
        else -> null
    }
    val leadingSort = state.isMusicRoot && state.kind == "tracks"
    val phoneSongs = leadingSort && LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone
    val libraries = if (leadingSort) state.libraries.filter { it.displayed } else emptyList()
    val activeLibrary = libraries.find { it.id == state.selectedLibraryId }
    var more by remember { mutableStateOf(false) }
    val album = state.collection == "albums" || state.albumFilter != null
    val showMore = state.collection != null && !album
    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 16.dp, end = if (leadingSort) 16.dp else 4.dp).heightIn(min = CATALOG_TOOLBAR_HEIGHT).testTag("catalog-toolbar")) {
        // Measure the current labels with the actual font scale. Use one row
        // whenever all controls and the full count fit, including the rail gutter.
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        fun textWidth(text: String, style: androidx.compose.ui.text.TextStyle) = with(density) {
            measurer.measure(AnnotatedString(text), style = style, softWrap = false, maxLines = 1).size.width.toDp()
        }
        val playWidth = maxOf(64.dp,
            textWidth(stringResource(playLabel(state)), MaterialTheme.typography.labelLarge) + 56.dp)
        val countInHeader = album
        val countLabel = when {
            countInHeader -> ""
            phoneSongs -> stringResource(R.string.song_total_grouped, state.total)
            else -> stringResource(R.string.track_count, state.total)
        }
        val sortContext = catalogSortContext(state.kind, state.collection, state.albumFilter)
        val sortLabel = sortContext?.let { stringResource(catalogSortLabel(state.sort, it)) }
        val countStyle = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
        val sortChrome = if (leadingSort) 46.dp else 36.dp
        val libraryWidth = if (libraries.size > 1) 48.dp else 0.dp
        val trailingWidth = when {
            album -> textWidth(stringResource(R.string.info_download), MaterialTheme.typography.labelLarge) + 54.dp
            showMore -> 64.dp
            else -> 16.dp
        }
        val phoneTitle = stringResource(R.string.play_from_start)
        val playbackWidth = if (phoneSongs) {
            maxOf(textWidth(phoneTitle, MaterialTheme.typography.titleSmall), textWidth(countLabel, countStyle)) + 60.dp
        } else playWidth + textWidth(countLabel, countStyle) + trailingWidth + if (ask != null) 48.dp else 0.dp
        val sortWidth = if (state.collection != "playlists" && sortLabel != null)
            maxOf(64.dp, textWidth(sortLabel, MaterialTheme.typography.labelLarge) + sortChrome) else 0.dp
        val remaining = maxWidth - libraryWidth - sortWidth
        val stacked = remaining < playbackWidth + if (activeLibrary != null) 88.dp else 0.dp
        val libraryFilter: @Composable () -> Unit = {
            if (libraries.size > 1) {
                val chipWidth = (remaining - if (stacked) 0.dp else playbackWidth).coerceIn(88.dp, 208.dp)
                SongLibraryFilter(libraries, activeLibrary, chipWidth, filterSongs)
            }
        }
        val playback: @Composable RowScope.() -> Unit = {
            if (splitAlbum) Text(stringResource(R.string.tracks), style = MaterialTheme.typography.titleMedium)
            else if (!leadingSort) CatalogPlayButton(state, play)
            if (countInHeader) Spacer(Modifier.weight(1f))
            else Text(countLabel, Modifier.weight(1f).padding(start = 8.dp, end = if (leadingSort) 8.dp else 0.dp)
                .testTag("catalog-count"), style = countStyle, color = Muted, maxLines = 1, softWrap = false,
                overflow = TextOverflow.Ellipsis, textAlign = if (leadingSort) androidx.compose.ui.text.style.TextAlign.End else androidx.compose.ui.text.style.TextAlign.Start)
            if (leadingSort) CatalogPlayButton(state, play)
        }
        val actions: @Composable RowScope.() -> Unit = {
            if (phoneSongs) libraryFilter()
            if (state.collection != "playlists") CatalogSortControls(state, sort, reverse,
                if (stacked && !phoneSongs) Modifier.weight(1f) else Modifier, leading = leadingSort)
            if (!phoneSongs) libraryFilter()
            ask?.let { open ->
                IconButton(open, Modifier.testTag("catalog-ask-assistant")) {
                    Icon(Icons.Default.AutoAwesome, stringResource(R.string.ask_assistant))
                }
            }
            if (album) {
                TextButton(onClick = download, enabled = state.total > 0 && !state.collecting,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        disabledContentColor = if (state.total > 0) MaterialTheme.colorScheme.onSurface else Color.Unspecified,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("album-download")) {
                    CollectionActionIcon(Icons.Default.Download, state.collectionRequest == CollectionRequest.Download)
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.info_download), maxLines = 1)
                }
            }
            if (showMore) Box {
                IconButton({ more = true }, Modifier.testTag("catalog-more")) { Icon(Icons.Default.MoreVert, stringResource(R.string.list_actions)) }
                DropdownMenu(more, { more = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.multi_select_add)) }, onClick = { more = false; multi() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.offline_save)) }, onClick = { more = false; download() }, enabled = !state.collecting)
                    state.activePlaylist?.takeIf { it.kind != "favorites" }?.let { playlist ->
                        DropdownMenuItem(text = { Text(stringResource(R.string.playlist_edit)) }, onClick = { more = false; edit() })
                        if (playlist.kind == "manual") DropdownMenuItem(text = { Text(stringResource(R.string.reorder_drag)) }, onClick = { more = false; order() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.playlist_delete)) }, onClick = { more = false; delete() })
                    }
                }
            }
        }
        Column {
            if (filter != null) {
                InputChip(
                    selected = true,
                    onClick = clearMetadataFilter,
                    label = { Text(filter, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingIcon = { Icon(Icons.Default.Close, stringResource(R.string.track_info_clear_filter), Modifier.size(18.dp)) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("catalog-metadata-filter"),
                )
            }
            if (phoneSongs) {
                val enabled = state.total > 0 && !state.collecting
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).heightIn(min = 48.dp).testTag("catalog-play-all")
                        .clickable(enabled = enabled, role = Role.Button, onClick = play),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(shape = CircleShape, color = if (state.total == 0) MaterialTheme.colorScheme.surfaceVariant
                            else MaterialTheme.colorScheme.primary) {
                            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                                CollectionActionIcon(Icons.Default.PlayArrow, state.collectionRequest == CollectionRequest.PlayAll)
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            Text(phoneTitle, style = MaterialTheme.typography.titleSmall)
                            Text(countLabel, Modifier.fillMaxWidth().testTag("catalog-count"), color = Muted, style = countStyle,
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (!stacked) actions()
                }
                if (stacked) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically, content = actions)
                return@Column
            }
            val first = if (leadingSort) actions else playback
            val second = if (leadingSort) playback else actions
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                first()
                if (!stacked) second()
            }
            if (stacked) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = second)
        }
    }
}
@Composable
private fun PlayerScreen(vm: MusicViewModel, state: MusicState, wide: Boolean, landscape: Boolean, tabletWindow: Boolean, lyrics: Boolean, queue: Boolean,
    detailsOpen: Boolean,
    onUpdateDrag: (Float, Boolean) -> Unit,
    onBack: () -> Unit, onDismiss: () -> Unit, onLyrics: () -> Unit, onQueue: () -> Unit, onCast: () -> Unit, onAlbum: () -> Unit, onArtist: (String) -> Unit,
    onInfo: () -> Unit, onAdd: () -> Unit, onSleep: () -> Unit, onOpenShow: () -> Unit = {}) {
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val sleep by vm.sleep.state.collectAsStateWithLifecycle()
    val sleepActive = sleep.deadline != null || sleep.entryId != null
    val feedback = LocalTactileFeedback.current
    val track = state.current
    // Keep touches from reaching the catalog composed beneath the player.
    val playerModifier = Modifier.fillMaxSize().pointerInput(Unit) {}
    if (track == null) {
        val castState by vm.cast.state.collectAsStateWithLifecycle()
        if (castState.remoteTrackId == null) return
        Column(playerModifier.background(MaterialTheme.colorScheme.background).safeDrawingPadding().padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth()) {
                PlayerCollapseButton(onBack)
                CastHeaderButton(vm, onCast)
            }
            Spacer(Modifier.weight(1f))
            PlaybackControls(vm, state, onQueue, onCast, onAlbum, onArtist, queueOpen = queue)
        }
        return
    }
    if (track.isPodcast) {
        Box(playerModifier) {
            PodcastPlayerScreen(vm, state, landscape || wide, !queue,
                onBack, onDismiss, onUpdateDrag, onQueue, onSleep, onOpenShow, onCast)
        }
        return
    }
    var artworkPreview by rememberSaveable(track.id) { mutableStateOf(false) }
    val showArtwork = remember { { artworkPreview = true } }
    val dismissArtwork = remember { { artworkPreview = false } }
    val thresholdTick = { feedback(TactileKind.Tap) }
    Box(playerModifier) {
        ArtworkBackdrop(vm, track)
        Column(Modifier.testTag(if (wide) "player-tablet" else if (landscape) "player-landscape" else "player-phone")
            .fillMaxSize().safeDrawingPadding().padding(horizontal = if (wide) 24.dp else 20.dp)) {
            val header: @Composable () -> Unit = {
                PlayerColumnHeader(
                    modifier = Modifier.testTag("music-player-header").dismissPlayerSwipe(true, onDismiss, onUpdateDrag, thresholdTick),
                    navigation = {
                        PlayerCollapseButton(onBack)
                        CastHeaderButton(vm, onCast)
                    },
                ) {
                    if (wide || tabletWindow) {
                        IconButton(tactile(onSleep), Modifier.testTag("music-sleep-timer").semantics { selected = sleepActive }) {
                            Icon(Icons.Default.Bedtime, stringResource(R.string.sleep_timer), tint = if (sleepActive) Accent else Muted)
                        }
                        if (wide) PlayerInfoButton(onInfo)
                        else IconToggleButton(
                            checked = lyrics,
                            onCheckedChange = { onLyrics() },
                            modifier = Modifier.testTag("player-lyrics-toggle"),
                        ) {
                            Icon(Icons.Default.Lyrics, stringResource(R.string.lyrics), tint = if (lyrics) Accent else Muted)
                        }
                    } else if (sleepActive) {
                        ActiveSleepTimer(sleep.deadline, onSleep)
                    }
                    PlayerMoreButton(onAdd)
                }
            }
            if (!wide) header()
            val openQueueOnSwipeUp = { if (!queue) onQueue() }
            if (landscape) Row(Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().testTag("player-visual-stage")
                    .pointerInput(onLyrics, showArtwork, queue) {
                        detectTapGestures(
                            onLongPress = { if (!queue) showArtwork() },
                            onTap = { onLyrics() },
                        )
                    }
                    .dismissPlayerSwipe(!queue && !lyrics, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp)
                    .trackSwipeGestures(!queue && !lyrics,
                        onPrevious = { feedback(TactileKind.Tap); vm.previous() },
                        onNext = { feedback(TactileKind.Tap); vm.next() }), contentAlignment = Alignment.Center) {
                    when {
                        lyrics -> LyricsPanel(vm, state, Modifier.fillMaxSize(), onLyrics, showArtwork)
                        else -> PlaybackVisual(vm, track, Modifier.size(minOf(maxWidth, maxHeight)), showArtwork, onLyrics)
                    }
                }
                Column(Modifier.weight(1.15f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
                        PlaybackControls(vm, state, onQueue, onCast, onAlbum, onArtist, compact = true, queueOpen = queue, onInfo = onInfo, phone = !tabletWindow)
                }
            } else if (wide) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Row(
                    Modifier.fillMaxSize().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        Modifier.weight(1f).fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        header()
                        Column(
                            Modifier.weight(1f).widthIn(max = PlayerColumnMaxWidth).fillMaxWidth(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            BoxWithConstraints(
                                Modifier.weight(1f, fill = false).fillMaxWidth().testTag("player-visual-stage-tablet")
                                    .dismissPlayerSwipe(!lyrics && !queue, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp)
                                    .trackSwipeGestures(
                                        !lyrics && !queue,
                                        onPrevious = { feedback(TactileKind.Tap); vm.previous() },
                                        onNext = { feedback(TactileKind.Tap); vm.next() },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                val visualSize = minOf(maxWidth, maxHeight)
                                PlaybackVisual(vm, track, Modifier.size(visualSize), showArtwork,
                                    clickLabel = stringResource(if (queue) R.string.close else R.string.pb_vis_view_artwork),
                                    onClick = if (queue) onQueue else showArtwork)
                            }
                            Spacer(Modifier.height(10.dp))
                            PlaybackControls(
                                vm, state, onQueue, onCast, onAlbum, onArtist,
                                queueOpen = queue,
                                modifier = Modifier.dismissPlayerSwipe(true, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp),
                            )
                        }
                    }
                    val rightLyricsMotion = preferences.interfaceAnimations && playbackMotionAllowed()
                    val rightLyricsAlpha by animateFloatAsState(
                        targetValue = if (queue) 0f else 1f,
                        animationSpec = if (rightLyricsMotion) tween(180, easing = FastOutSlowInEasing) else snap(),
                        label = "player-split-lyrics-alpha",
                    )
                    Column(
                        Modifier.weight(1.25f).fillMaxHeight().padding(top = 12.dp, bottom = 12.dp)
                            .graphicsLayer { alpha = if (detailsOpen) 0f else rightLyricsAlpha }
                            .then(if (queue || detailsOpen) Modifier.clearAndSetSemantics {} else Modifier),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        LyricsPanel(vm, state, Modifier.weight(1f).fillMaxWidth(), onArtwork = showArtwork)
                    }
                }
            } else {
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp).testTag("player-visual-stage")
                    .pointerInput(onLyrics, showArtwork, lyrics) {
                        detectTapGestures(
                            onLongPress = { showArtwork() },
                            onTap = { onLyrics() },
                        )
                    }
                    .dismissPlayerSwipe(!lyrics, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp)
                    .trackSwipeGestures(!lyrics,
                        onPrevious = { feedback(TactileKind.Tap); vm.previous() },
                        onNext = { feedback(TactileKind.Tap); vm.next() }), contentAlignment = Alignment.Center) {
                    val visualSize = minOf(if (tabletWindow) 480.dp else 370.dp, maxWidth, maxHeight)
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (lyrics) LyricsPanel(vm, state, Modifier.fillMaxSize().padding(top = 8.dp, bottom = 32.dp), onLyrics, showArtwork)
                        else PlaybackVisual(vm, track, Modifier.size(visualSize), showArtwork, onLyrics)
                    }
                }
                PlaybackControls(vm, state, onQueue, onCast, onAlbum, onArtist, queueOpen = queue, onInfo = onInfo, phone = !tabletWindow,
                    modifier = Modifier.align(Alignment.CenterHorizontally).widthIn(max = if (tabletWindow) 400.dp else 370.dp).dismissPlayerSwipe(true, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp))
            }
        }
    }
    if (artworkPreview) ArtworkPreview(vm, track, dismissArtwork)
}

@Composable private fun PlayerCollapseButton(onBack: () -> Unit, modifier: Modifier = Modifier) = IconButton(onBack, modifier) { Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.player_collapse)) }
@Composable private fun PlayerInfoButton(onInfo: () -> Unit) {
    IconButton(onInfo, Modifier.testTag("player-info")) {
        Icon(Icons.Outlined.Info, stringResource(R.string.current_song_info), tint = Muted)
    }
}
@Composable
private fun RowScope.ActiveSleepTimer(deadline: Long?, onSleep: () -> Unit) {
    var now by remember(deadline) { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(deadline) {
        while (deadline != null && deadline > now) {
            delay((deadline - now - 1L) % 60_000L + 1L)
            now = android.os.SystemClock.elapsedRealtime()
        }
    }
    TextButton(
        tactile(onSleep),
        Modifier.weight(1f, fill = false).testTag("music-sleep-timer"),
        contentPadding = PaddingValues(horizontal = 8.dp),
    ) {
        Icon(Icons.Default.Bedtime, stringResource(R.string.sleep_timer), Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            if (deadline == null) stringResource(R.string.sleep_track_badge)
            else stringResource(R.string.minutes_value, (deadline - now + 59_999L) / 60_000L),
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable private fun PlayerMoreButton(onAdd: () -> Unit) = IconButton(onAdd) { Icon(Icons.Default.MoreVert, stringResource(R.string.current_track_actions)) }

@Composable
internal fun CastHeaderButton(vm: MusicViewModel, onCast: () -> Unit) {
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    IconButton(tactile(onCast), Modifier.testTag("player-cast-button")) {
        Icon(
            if (castState.isCasting) Icons.Default.CastConnected else Icons.Default.Cast,
            stringResource(R.string.cast_output_aria),
            tint = if (castState.isCasting) Accent else Muted,
        )
    }
}

@Composable
private fun PlaybackControls(vm: MusicViewModel, state: MusicState, onQueue: () -> Unit, onCast: () -> Unit, onAlbum: () -> Unit,
    onArtist: (String) -> Unit = {}, compact: Boolean = false, queueOpen: Boolean = false, onInfo: (() -> Unit)? = null, phone: Boolean = false, modifier: Modifier = Modifier) {
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val castingMusic = castState.isCasting && state.current?.isPodcast != true
    val effectiveDuration = if (castingMusic) castState.activeState?.durationMs?.takeIf { it > 0L } ?: state.duration else state.duration
    val remotePosition = if (castingMusic) castState.activeState?.positionMs else null
    Column(modifier.fillMaxWidth()) {
        PlaybackHeader(vm, state, onAlbum, onArtist, compact, onInfo, castState, onCast, phone)
        PlaybackSeekSection(vm, effectiveDuration, remotePositionMs = remotePosition)
        PlaybackTransport(vm, state, onQueue, compact, queueOpen, castState, phone)
    }
}

/** Title, favorite, artists, album and quality badge. */
@Composable
private fun PlaybackHeader(vm: MusicViewModel, state: MusicState, onAlbum: () -> Unit, onArtist: (String) -> Unit, compact: Boolean, onInfo: (() -> Unit)?, castState: com.wildstring.app.cast.CastUiState, onCast: () -> Unit, phone: Boolean) {
    val track = state.current
    if (track == null) {
        Text(stringResource(R.string.cast_remote_playback), style = MaterialTheme.typography.titleLarge)
        return
    }
    Column(Modifier.fillMaxWidth()) {
        val titleAction = if (onInfo == null) Modifier else Modifier.testTag("player-info")
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.current_song_info), onClick = onInfo)
        // Reserve two lines even for a short title so adjacent tracks share a cover and seek position.
        val titleHeight = if (compact) 48.dp else with(LocalDensity.current) { 64.sp.toDp() }
        Row(Modifier.fillMaxWidth().heightIn(min = titleHeight), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).heightIn(min = 48.dp).then(titleAction).padding(end = 8.dp),
                contentAlignment = Alignment.CenterStart) {
                Text(track.title, fontSize = if (compact) 20.sp else 23.sp, lineHeight = if (compact) 24.sp else 28.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = if (compact) 1 else 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.playerElement("title"))
            }
            FavoriteControl(track.loved, track.id in state.pendingFavorites, tactile { vm.favorite(track) })
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            val artists = track.artists.filter(String::isNotBlank)
            Layout(
                modifier = Modifier.weight(1f, fill = false),
                content = {
                    Box {
                        var choosing by remember(track.id) { mutableStateOf(false) }
                        Row(
                            Modifier.testTag("player-artists").heightIn(min = 48.dp)
                                .clickable(enabled = artists.isNotEmpty(), role = Role.Button) {
                                    if (artists.size == 1) onArtist(artists.single()) else choosing = true
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(if (artists.isEmpty()) stringResource(R.string.unknown_artist) else artists.joinToString(" / "),
                                Modifier.weight(1f, fill = false), color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (artists.size > 1) Icon(Icons.Default.ArrowDropDown, stringResource(R.string.song_artists, artists.size),
                                Modifier.size(18.dp), tint = Muted)
                        }
                        if (choosing) DropdownMenu(true, { choosing = false }) {
                            artists.forEach { name ->
                                DropdownMenuItem(text = { Text(name) }, onClick = { choosing = false; onArtist(name) })
                            }
                        }
                    }
                    Text(" · ", color = Muted, fontSize = 13.sp, maxLines = 1)
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { onAlbum() }
                            .testTag("player-album"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(track.album ?: stringResource(R.string.unknown_album), color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            ) { measurables, constraints ->
                val childConstraints = constraints.copy(minWidth = 0)
                val sep = measurables[1].measure(childConstraints)
                val (artistsMax, albumMax) = if (!constraints.hasBoundedWidth) {
                    constraints.maxWidth to constraints.maxWidth
                } else {
                    val contentMax = (constraints.maxWidth - sep.width).coerceAtLeast(0)
                    val artistsIntrinsic = measurables[0].maxIntrinsicWidth(constraints.maxHeight)
                    val albumIntrinsic = measurables[2].maxIntrinsicWidth(constraints.maxHeight)
                    if (artistsIntrinsic + albumIntrinsic <= contentMax) {
                        artistsIntrinsic.coerceAtMost(contentMax) to albumIntrinsic.coerceAtMost(contentMax)
                    } else {
                        val albumTarget = minOf(albumIntrinsic, maxOf((contentMax * 2) / 5, contentMax - artistsIntrinsic))
                        (contentMax - albumTarget).coerceAtLeast(0) to albumTarget.coerceAtLeast(0)
                    }
                }
                val artists = measurables[0].measure(childConstraints.copy(maxWidth = artistsMax))
                val album = measurables[2].measure(childConstraints.copy(maxWidth = albumMax))
                val width = (artists.width + sep.width + album.width).coerceIn(constraints.minWidth, constraints.maxWidth)
                val height = maxOf(artists.height, sep.height, album.height).coerceIn(constraints.minHeight, constraints.maxHeight)
                layout(width, height) {
                    artists.placeRelative(0, (height - artists.height) / 2)
                    sep.placeRelative(artists.width, (height - sep.height) / 2)
                    album.placeRelative(artists.width + sep.width, (height - album.height) / 2)
                }
            }
            if (state.playbackQuality.isNotBlank()) {
                var qualityDialog by remember { mutableStateOf(false) }
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier.testTag("playback-quality-button")
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.settings_quality),
                            onClick = tactile { qualityDialog = true })
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(state.playbackQuality, color = Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1,
                        modifier = Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp).testTag("playback-quality"))
                }
                if (qualityDialog) {
                    val preferences by vm.settings.state.collectAsStateWithLifecycle()
                    val bitrate = preferences.aacBitrate
                    val resources = androidx.compose.ui.platform.LocalResources.current
                    val close = { qualityDialog = false }
                    val select: (Int) -> Unit = { rate ->
                        vm.settings.quality(rate)
                        close()
                        if (phone && rate != bitrate) {
                            vm.notify(if (rate == 0) resources.getString(R.string.quality_selected_original)
                                else resources.getString(R.string.quality_selected_aac, rate))
                        }
                    }
                    val format = track.format.uppercase()
                    if (phone) {
                        PlaybackQualitySheet(format, bitrate, select, close)
                    } else AlertDialog(
                        onDismissRequest = close,
                        title = { Text(stringResource(R.string.settings_quality)) },
                        text = {
                            Column {
                                Text(
                                    stringResource(R.string.current_source, format.ifBlank { "MP3" }),
                                    Modifier.padding(bottom = 12.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Muted
                                )
                                PlaybackRequest.bitrates.forEach { rate ->
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .selectable(bitrate == rate, role = Role.RadioButton, onClick = tactile { select(rate) })
                                            .padding(vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        RadioButton(selected = bitrate == rate, onClick = null)
                                        Text(if (rate == 0) stringResource(R.string.quality_original) else stringResource(R.string.quality_aac, rate),
                                            Modifier.padding(start = 16.dp))
                                    }
                                }
                            }
                        },
                        confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } }
                    )
                }
            }
        }
        val activeCast = castState.takeIf { it.isCasting && !track.isPodcast }?.activeTarget
        if (activeCast != null) {
            Spacer(Modifier.height(4.dp))
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .clip(MaterialTheme.shapes.small)
                    .testTag("player-cast-chip")
                    .clickable(onClick = onCast),
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        Icons.Default.CastConnected,
                        contentDescription = null,
                        tint = Accent,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = if (castState.errorCode == "device_offline") {
                            "${activeCast.displayName} · ${stringResource(R.string.cast_device_offline_short)}"
                        } else {
                            stringResource(R.string.cast_casting_to, activeCast.displayName)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Mode, previous, play/pause, next and queue; also shows the playback error. */
@Composable
private fun PlaybackTransport(vm: MusicViewModel, state: MusicState, onQueue: () -> Unit, compact: Boolean, queueOpen: Boolean, castState: com.wildstring.app.cast.CastUiState?, phone: Boolean) {
    val casting = castState?.isCasting == true && state.current?.isPodcast != true
    val effectivePlaying = if (casting) castState.activeState?.state in setOf("playing", "buffering") else state.playing
    val effectiveBuffering = if (casting) castState.activeState?.state == "buffering" || castState.busy else state.buffering
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 4.dp else 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            PlaybackModeButton(vm, state, phone)
            IconButton(tactile(vm::previous)) { Icon(Icons.Default.SkipPrevious, stringResource(R.string.previous_track), Modifier.size(30.dp)) }
            FilledIconButton(
                tactile(vm::toggle),
                Modifier.size(if (compact) 56.dp else 64.dp),
                enabled = castState?.waitingForDirectStart != true,
                colors = playbackButtonColors(),
            ) {
                val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
                Box(contentAlignment = Alignment.Center) {
                    if (castState?.waitingForDirectStart == true || delayed(effectiveBuffering, 300)) {
                        val spinnerMod = Modifier.size(if (compact) 46.dp else 52.dp)
                        if (motionAllowed) {
                            CircularProgressIndicator(
                                spinnerMod,
                                color = LocalContentColor.current.copy(alpha = 0.88f),
                                trackColor = LocalContentColor.current.copy(alpha = 0.2f),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            CircularProgressIndicator(
                                progress = { .75f },
                                modifier = spinnerMod,
                                color = LocalContentColor.current.copy(alpha = 0.88f),
                                trackColor = LocalContentColor.current.copy(alpha = 0.2f),
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                    val playPauseIcon: @Composable (Boolean) -> Unit = { playing ->
                        Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) stringResource(R.string.pause) else stringResource(R.string.play), Modifier.size(if (compact) 28.dp else 32.dp).offset(x = if (playing) 0.dp else 1.dp))
                    }
                    if (!motionAllowed) {
                        playPauseIcon(effectivePlaying)
                    } else {
                        Crossfade(effectivePlaying, animationSpec = tween(130), label = "play-pause", content = playPauseIcon)
                    }
                }
            }
            IconButton(tactile(vm::next)) { Icon(Icons.Default.SkipNext, stringResource(R.string.next_track), Modifier.size(30.dp)) }
            IconButton(tactile(onQueue), Modifier.semantics { selected = queueOpen }) {
                Icon(
                    Icons.AutoMirrored.Filled.QueueMusic,
                    stringResource(R.string.play_queue),
                    tint = if (queueOpen) Accent else LocalContentColor.current,
                )
            }
        }
        val castErr = if (casting) {
            when {
                castState.errorCode == "device_offline" -> stringResource(R.string.cast_device_offline)
                castState.directPlaybackNotice != null -> null
                !castState.error.isNullOrBlank() -> castState.error
                else -> null
            }
        } else null
        when {
            castErr != null -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(castErr, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton({ vm.selectCastLocal() }) { Text(stringResource(R.string.cast_back_to_local)) }
            }
            else -> state.playbackError?.let { ErrorMessage(it) { vm.toggle() } }
        }
    }
}

@Composable
internal fun PlaybackSeekSection(vm: MusicViewModel, duration: Long, remotePositionMs: Long? = null) {
    val localPosition by vm.position.collectAsStateWithLifecycle()
    val position = remotePositionMs ?: localPosition
    var scrub by remember { mutableStateOf<Float?>(null) }
    val feedback = LocalTactileFeedback.current
    val elapsed = formatTime(scrub?.toLong() ?: position)
    val total = formatTime(duration)
    val timeStyle = @Composable { text: String -> Text(text, color = Muted, style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"), fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
    val buffered by vm.buffered.collectAsStateWithLifecycle()
    val slider = @Composable { modifier: Modifier ->
        PlaybackSlider(value = scrub ?: position.coerceAtMost(duration).toFloat(), onValueChange = { scrub = it }, bufferedValue = buffered.toFloat(), modifier = modifier,
            onValueChangeFinished = { scrub?.let { feedback(TactileKind.Tap); vm.seek(it.toLong()) }; scrub = null }, valueRange = 0f..duration.coerceAtLeast(0).toFloat(), enabled = duration > 0)
    }
    slider(Modifier)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { timeStyle(elapsed); timeStyle(total) }
}

@Composable
private fun LyricsPanel(vm: MusicViewModel, state: MusicState, modifier: Modifier, onBlank: () -> Unit = {}, onArtwork: () -> Unit = {}) {
    val localPosition by vm.position.collectAsStateWithLifecycle()
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val position = castState.activeState?.takeIf {
        castState.remoteTrackId == state.current?.id
    }?.positionMs ?: localPosition
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    Box(modifier, contentAlignment = Alignment.Center) {
        when {
            state.lyricsLoading && state.lyrics.lines.isEmpty() -> LyricsSkeleton()
            state.lyricsLoading -> {
                LyricViewport(state.lyrics, position, vm::seek, onBlank, Modifier.fillMaxSize(), onArtwork,
                    followDelayMs = preferences.lyricFollowSeconds * 1_000L, playing = state.playing,
                    lyricSize = preferences.lyricSize)
                LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
            }
            state.lyricsError != null -> ErrorMessage(state.lyricsError) { vm.refreshLyrics() }
            state.lyrics.lines.isEmpty() -> Text(stringResource(R.string.no_lyrics), color = Muted)
            else -> LyricViewport(state.lyrics, position, vm::seek, onBlank, Modifier.fillMaxSize(), onArtwork,
                followDelayMs = preferences.lyricFollowSeconds * 1_000L, playing = state.playing,
                lyricSize = preferences.lyricSize)
        }
    }
}

@Composable
internal fun ErrorMessage(message: String, retry: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.text.selection.SelectionContainer(Modifier.weight(1f)) {
            Text(message, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
        }
        if (retry != null) TextButton(retry) { Text(stringResource(R.string.retry)) }
    }
}
@Composable
private fun NameDialog(title: String, initial: String, dismiss: () -> Unit, save: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { OutlinedTextField(name, { name = it.take(100) }, label = { Text(stringResource(R.string.playlist_name)) }, singleLine = true) },
        confirmButton = { TextButton({ save(name.trim()) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } }, dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } })
}

internal fun showBookMiniPlayer(state: MusicState, bookPlaying: Boolean): Boolean =
    (state.bookBarActive || state.current == null) && (bookPlaying || (!state.playing && !state.buffering))
