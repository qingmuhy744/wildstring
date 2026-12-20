@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.wildstring.app.ui

import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import coil.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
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
import androidx.media3.common.Player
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
internal val classicDarkColors = darkColorScheme(
    primary = Color(0xFFE98A6D), onPrimary = Color(0xFF211B17), primaryContainer = Color(0xFF43302A), onPrimaryContainer = Color(0xFFFFDBCC),
    secondary = Color(0xFFB4C09E), onSecondary = Color(0xFF1B2312), secondaryContainer = Color(0xFF2E2924), onSecondaryContainer = Color(0xFFE3DDD0),
    outline = Color(0xFF9A948A), outlineVariant = Color(0xFF3A352F),
    background = Color(0xFF181614), surface = Color(0xFF181614),
    surfaceVariant = Color(0xFF2E2924), onSurface = Color(0xFFE8E3D9), onSurfaceVariant = Color(0xFFAAA59A),
    surfaceContainerLowest = Color(0xFF131110), surfaceContainerLow = Color(0xFF1D1A18),
    surfaceContainer = Color(0xFF211E1B), surfaceContainerHigh = Color(0xFF2A2622),
    surfaceContainerHighest = Color(0xFF34302A),
    inverseSurface = Color(0xFF2A2622), inverseOnSurface = Color(0xFFE8E3D9),
    inversePrimary = Color(0xFFE98A6D),
    tertiary = Color(0xFFE98A6D), onTertiary = Color(0xFF211B17), tertiaryContainer = Color(0xFF43302A), onTertiaryContainer = Color(0xFFFFDBCC),
    error = Color(0xFFF2A392), onError = Color(0xFF211B17), errorContainer = Color(0xFF3F241E), onErrorContainer = Color(0xFFF2A392),
)
@Composable
fun WildStringApp(model: MusicViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    var servers by rememberSaveable { mutableStateOf(false) }
    val preferences by model.settings.state.collectAsStateWithLifecycle()
    val systemDark = isSystemInDarkTheme()
    val dark = when (preferences.appearance) { "light" -> false; "dark" -> true; else -> systemDark }
    val window = LocalActivity.current?.window
    val view = androidx.compose.ui.platform.LocalView.current
    var appliedWindowBgDark by remember { mutableStateOf<Boolean?>(null) }
    SideEffect {
        if (appliedWindowBgDark != dark) {
            appliedWindowBgDark = dark
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(if (dark) 0xFF181614.toInt() else 0xFFF6F3ED.toInt()))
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
        MaterialTheme(colorScheme = if (dark) classicDarkColors else classicLightColors, motionScheme = MotionScheme.expressive()) {
            Surface(Modifier.fillMaxSize().testTag(if (dark) "appearance-dark" else "appearance-light")) {
                if (!state.connected && state.restore != SessionRestore.Idle) {
                    RestoringSession(state, model::retrySession, model::showSignIn) { servers = true }
                } else key(state.serverSelection) { Crossfade(state.connected, animationSpec = tween(220), label = "connection") { connected ->
                    if (!connected) {
                        val routes by model.repository.session.routes.collectAsStateWithLifecycle()
                        ConnectionScreen(state, model::connect, routes = routes, onEdit = model::clearConnectionError) { servers = true }
                    } else {
                        val indication = ListFeedback(MaterialTheme.colorScheme.onSurface)
                        CompositionLocalProvider(androidx.compose.foundation.LocalIndication provides indication) {
                            ProvideAssistantModels(model) { LibraryApp(model, state) }
                        }
                    }
                } }
                if (state.connected) UpdatePrompt()
                LaunchedEffect(state.playing, state.handoff?.pauseEvent()) {
                    if (state.playing && state.current != null && state.handoff != null) model.dismissHandoff()
                }
                val motionAllowed = preferences.interfaceAnimations && playbackMotionAllowed()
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
                        val isTablet = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
                        val bookState by model.bookPlayback.state.collectAsStateWithLifecycle()
                        val bookBarVisible = bookState.book != null &&
                            showBookMiniPlayer(state, bookState.playing || bookState.buffering) &&
                            (state.tab != "assistant" || bookState.playing || bookState.buffering)
                        val castState by model.cast.state.collectAsStateWithLifecycle()
                        val miniVisible = bookBarVisible || (castState.remoteTrackId != null) ||
                            (state.current != null && (state.tab != "assistant" || state.playing || state.buffering))
                        val dockHeight = (if (miniVisible) 62.dp else 0.dp) + (if (!isTablet && state.tab != "assistant") 80.dp else 0.dp)
                        val assistantComposer = if (state.tab == "assistant") 72.dp else 0.dp
                        val bottomPad = navBarBottom + dockHeight + assistantComposer + 12.dp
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
                if (servers) ServersScreen(model) { servers = false }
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
    manageServers: () -> Unit = {},
) {
    var server by rememberSaveable(state.serverSelection) { mutableStateOf(state.server) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var localHttp by rememberSaveable { mutableStateOf(state.localHttp) }
    var insecureHttpWarning by rememberSaveable { mutableStateOf(false) }
    var updates by rememberSaveable { mutableStateOf(false) }
    fun submit() {
        if (server.trim().startsWith("http://", ignoreCase = true) && !localHttp) {
            insecureHttpWarning = true
        } else {
            connect(server, username, password, localHttp)
        }
    }
    val scroll = rememberScrollState()
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    var keyboardWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (!imeVisible && keyboardWasVisible) scroll.scrollTo(0)
        keyboardWasVisible = imeVisible
    }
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
                routes.forEach { route -> TextButton({ server = route.url; localHttp = route.allowHttp; password = ""; onEdit() }, enabled = !state.connecting) { Text(route.name + " · " + route.url) } }
            }
            OutlinedTextField(server, { server = it; localHttp = false; onEdit() }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.server_address)) }, placeholder = { Text("music.your-domain.com") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = !state.connecting)
            OutlinedTextField(username, { username = it; onEdit() }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.account)) }, singleLine = true, enabled = !state.connecting)
            OutlinedTextField(password, { password = it; onEdit() }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.password)) }, visualTransformation = PasswordVisualTransformation(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), enabled = !state.connecting)
            Row(Modifier.fillMaxWidth().clickable(enabled = !state.connecting) { localHttp = !localHttp }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(localHttp, { localHttp = it }, enabled = !state.connecting)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.server_allow_http), fontSize = 13.sp)
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = ::submit, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !state.connecting && server.isNotBlank() && username.isNotBlank()) {
                if (state.connecting) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                else Text(stringResource(R.string.connect_sign_in))
            }
            val connectionHint = when {
                state.connecting -> null
                server.isBlank() || username.isBlank() -> R.string.connection_fields_required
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
    if (insecureHttpWarning) AlertDialog(
        onDismissRequest = { insecureHttpWarning = false },
        title = { Text(stringResource(R.string.http_warning_title)) },
        text = { Text(stringResource(R.string.http_warning_message)) },
        confirmButton = { TextButton({ insecureHttpWarning = false; localHttp = true; connect(server, username, password, true) }) { Text(stringResource(R.string.http_warning_confirm)) } },
        dismissButton = { TextButton({ insecureHttpWarning = false }) { Text(stringResource(R.string.cancel)) } },
    )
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
    val rotation = rememberSaveable(saver = PlaybackRotation.Saver) { PlaybackRotation() }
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
    var catalogBottomPx by remember { mutableIntStateOf(0) }
    var settingsBottomPx by remember { mutableIntStateOf(0) }
    var settings by rememberSaveable { mutableStateOf(false) }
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
    var refreshAlbum by remember { mutableStateOf<String?>(null) }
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
    var featureAlbumId by remember { mutableStateOf<String?>(null) }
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
    var assistantReturnTab by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.tab) {
        if (state.tab != "assistant") assistantReturnTab = null
    }
    fun exitAssistant() {
        val target = assistantReturnTab?.takeIf { it != "assistant" } ?: "search"
        assistantReturnTab = null
        vm.navigate(target)
    }
    fun selectTab(tab: String) {
        bookDetailReturnTab = null
        val currentTab = vm.state.value.tab
        if (tab == "assistant" && currentTab != "assistant") assistantReturnTab = currentTab
        else if (tab != "assistant") assistantReturnTab = null
        if (tab != currentTab) vm.navigate(tab)
        else if (tab != "assistant" && (tab == "podcast" || tab == "books" || !vm.returnToCatalogHome())) tabReselections.tryEmit(tab)
    }
    val hasAI = LocalAssistantModels.current.isNotEmpty()
    LaunchedEffect(hasAI, state.tab) {
        if (!hasAI && state.tab == "assistant") exitAssistant()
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
    LaunchedEffect(destination) {
        if (destination != "player") {
            queuePull.floatValue = 0f
            playerFromSettings = false
            playerReturnFeature = null
        } else settlePlayerDrag()
    }
    val baseIsSettings = settings || (destination == "player" && playerFromSettings)
    val baseSurfaceColor = if (baseIsSettings) MaterialTheme.colorScheme.surfaceContainerLow else Background
    Box(Modifier.fillMaxSize().background(baseSurfaceColor))
    BoxWithConstraints(Modifier.fillMaxSize()) {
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
        val rail = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
        val compact = safeHeight < 600.dp
        val floatingQueue = expanded && hasPlayback && wide && !compact
        var wasWide by rememberSaveable { mutableStateOf(wide) }
        var wasLandscapeWindow by rememberSaveable { mutableStateOf(landscapeWindow) }
        var previousStyle by rememberSaveable { mutableStateOf(preferences.playbackStyle) }
        LaunchedEffect(wide, landscapeWindow, preferences.playbackStyle) {
            if (expanded && preferences.playbackStyle == "cassette" &&
                (wasWide != wide || wasLandscapeWindow != landscapeWindow || previousStyle != "cassette")) lyrics = false
            else if (wasWide && !wide && expanded && !queue) lyrics = true
            wasWide = wide
            wasLandscapeWindow = landscapeWindow
            previousStyle = preferences.playbackStyle
        }
        LaunchedEffect(state.contentKey, state.server, state.account?.id) { selectionJob?.cancel() }
        DisposableEffect(state.contentKey, settings, feature, selectedTracks != null, expanded) {
            onDispose { vm.cancelCollectionPlayback() }
        }
        BackHandler(enabled = !settings && (bookExpanded || expanded || queue || selectedTracks != null || state.canGoBack || state.tab != "search")) {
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
                state.canGoBack -> vm.back()
                state.tab == "assistant" -> exitAssistant()
                else -> vm.navigate("search")
            }
        }
        val baseDestinationContent by rememberUpdatedState<@Composable (String) -> Unit> { target ->
            val readingBook = target != "settings" && state.tab == "books" && state.readingBook
            Box(
                Modifier.fillMaxSize().then(
                    if (readingBook) Modifier
                    else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                ),
            ) {
            if (target == "settings") savedPages.SaveableStateProvider("settings") { SettingsScreen(vm, wide = rail && safeWidth >= 840.dp, bottomBar = {
                val showBookInSettings = bookState.book != null &&
                    showBookMiniPlayer(state, bookState.playing || bookState.buffering)
                Box(Modifier.onSizeChanged { settingsBottomPx = it.height }) {
                    if (showBookInSettings) {
                        BookMiniPlayer(
                            vm = vm,
                            bookState = bookState,
                            includeBottomInset = true,
                            onCast = { outputPicker = OutputPicker.Book },
                            onChapters = { settings = false; bookExpanded = true; bookChaptersOpen = true },
                            expand = { settings = false; bookExpanded = true; bookChaptersOpen = false },
                        )
                    } else {
                        MiniPlayer(vm, state, onQueue = { queue = true }, onCast = { outputPicker = OutputPicker.Player }, includeBottomInset = true) { playerFromSettings = true; settings = false; expanded = true; lyrics = false; queue = false }
                    }
                }
            }) { settings = false } }
            else {
                val showBookMini = bookState.book != null &&
                    showBookMiniPlayer(state, bookState.playing || bookState.buffering) &&
                    (state.tab != "assistant" || bookState.playing || bookState.buffering)
                val showMiniPlayer = showBookMini || remoteTrackId != null ||
                    (state.current != null && (state.tab != "assistant" || state.playing || state.buffering))
                Scaffold(
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    bottomBar = {
                        if (!readingBook) {
                            val showBottomNav = !rail && state.tab != "assistant"
                            Surface(
                                modifier = Modifier.onSizeChanged { catalogBottomPx = it.height },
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
                                    if (showBottomNav) {
                                        NavigationBar(
                                            windowInsets = WindowInsets(0, 0, 0, 0),
                                            containerColor = Color.Transparent,
                                            tonalElevation = 0.dp,
                                            modifier = Modifier.testTag("bottom-navigation"),
                                        ) {
                                            BottomItems(state, ::selectTab)
                                        }
                                    }
                                }
                            }
                        }
                    },
                ) { padding ->
                    Row(Modifier.fillMaxSize().padding(padding)) {
                        if (rail && !readingBook) NavigationRail(windowInsets = WindowInsets(0, 0, 0, 0), modifier = Modifier.width(CatalogRailWidth).testTag("navigation-rail")) {
                            Column(Modifier.fillMaxHeight().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(painterResource(R.drawable.ic_wildstring), null, Modifier.padding(top = 20.dp, bottom = 16.dp).size(36.dp), tint = Color.Unspecified)
                                RailItems(state, ::selectTab)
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
                            val selection = selectedTracks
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
                            } else if (state.tab != "assistant" &&
                                !readingBook &&
                                (!rail || state.canGoBack) &&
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
                                    showSettings = !rail,
                                )
                            }
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            if (state.kind == "podcast") {
                                savedPages.SaveableStateProvider("podcast") { PodcastChannelPage(vm, tabReselections, Modifier.fillMaxSize()) }
                            } else if (state.kind == "books") {
                                savedPages.SaveableStateProvider("books") {
                                    BookshelfScreen(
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
                            } else if (state.kind == "assistant" && hasAI) {
                                savedPages.SaveableStateProvider("assistant") {
                                MobileAssistantPage(vm, assistantTopic, { assistantTopic = null }, unread,
                                    onNotifications = if (rail) null else ({ feature = "notifications" }),
                                    onSettings = if (rail) null else ({ settings = true }),
                                    onBack = if (!rail) ::exitAssistant else null) {
                                    playerReturnDepth = -1; playerFromSettings = false; expanded = true; lyrics = false; queue = false
                                }
                                }
                            } else {
                            Column(Modifier.fillMaxSize()) {
                                MusicLibraryChoice(vm)
                                if (state.tab == "library" && state.collection == null) LibraryTabs(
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
                                val header: @Composable () -> Unit = {
                                Column(Modifier.fillMaxWidth()) {
                                    if (albumDetail != null) AlbumDetailHeader(vm, albumDetail, state, rail) { showAlbumInfo = true }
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
                                    if (state.kind == "artists" && state.collection == null) {
                                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = CATALOG_TOOLBAR_HEIGHT).testTag("catalog-toolbar"), verticalAlignment = Alignment.CenterVertically) {
                                            ArtistRoleChips(state.role, vm::role, Modifier.weight(1f))
                                            if (state.query.isNotBlank() && !state.loading && state.error == null) {
                                                Spacer(Modifier.width(8.dp))
                                                Text(stringResource(R.string.artist_count, state.total), Modifier.testTag("catalog-result-count"), color = Muted, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), maxLines = 1, softWrap = false)
                                            }
                                        }
                                    }
                                    if (state.collection == "artists" && state.albumFilter == null) {
                                        Column(Modifier.fillMaxWidth().padding(horizontal = if (state.kind == "albums") 0.dp else 16.dp)) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                FilterChip(state.kind == "albums", { vm.kind("albums") }, label = { Text(stringResource(R.string.albums)) })
                                                FilterChip(state.kind == "tracks", { vm.kind("tracks") }, label = { Text(stringResource(R.string.tracks)) })
                                            }
                                            ArtistRoleChips(state.role, vm::role)
                                        }
                                    }
                                    if (state.tab == "search" && state.kind == "discover") MobileShortcuts(discovery = true, compactWidth = rail) { feature = it }
                                    state.error?.let { ErrorMessage(it, vm::load) }
                                    if (state.offline && state.hasContent && state.total > 0) Text(stringResource(R.string.catalog_offline), color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = if (state.kind == "albums") 0.dp else 16.dp, vertical = 6.dp))
                                    if (state.kind == "albums") Row(Modifier.fillMaxWidth().heightIn(min = CATALOG_TOOLBAR_HEIGHT).testTag("catalog-toolbar"),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        CatalogSortControls(state, vm::sort, vm::toggleSortOrder)
                                        if (state.query.isNotBlank() && !state.loading && state.error == null) Text(stringResource(R.string.album_count, state.total), Modifier.weight(1f).testTag("catalog-result-count"), color = Muted, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (state.kind == "tracks" || state.kind == "recent") CatalogToolbar(state,
                                        play = tactile { vm.playCollection { playerReturnDepth = -1; expanded = true; lyrics = false; queue = false } }, sort = vm::sort, reverse = vm::toggleSortOrder,
                                        multi = { selectTracks() }, download = { vm.downloadCollection() },
                                        edit = { featurePlaylist = state.activePlaylist; feature = "playlist" },
                                        order = { featurePlaylist = state.activePlaylist; feature = "order" },
                                        delete = { deletingPlaylist = state.activePlaylist },
                                        ask = if (hasAI && state.collection == "playlists" && albumId == null) {
                                            { askAssistant(AssistantTopic(Topic.Playlist, state.title, state.collectionId.orEmpty())) }
                                        } else null,
                                        clearMetadataFilter = vm::clearMetadataFilter)
                                }
                            }
                            var manualRefresh by remember { mutableStateOf(false) }
                            fun refreshCatalog(): Boolean {
                                if (state.loading) return false
                                manualRefresh = true
                                albumDetail?.let { it.refresh++ }
                                vm.load()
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
                                        if (state.kind == "discover") DiscoveryPage(vm, state, tabReselections,
                                            play = { tracks, index -> vm.play(tracks, index); playerReturnDepth = -1; expanded = true; lyrics = false; queue = false }, recent = vm::recent, header = header,
                                            albumActions = { albumActions = it })
                                        else CatalogBrowser(vm, state, tabReselections, header,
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
        // Catalog and settings stay in one composition slot. Through 0.8.13 they were
        // moved with movableContentOf into the player backdrop and back again on
        // swipe-dismiss, in the same frame as the player's exit animation. That move
        // races Compose 1.12 lazy item reuse / pausable prefetch and crashes with
        // "onReuse is only expected on attached node". The player is now an overlay;
        // a downward swipe only translates and then removes it. movableContentOf is
        // still used for the settings <-> catalog transition, where the saveable
        // registry must not be recreated mid-flight.
        val settingsContent = remember { movableContentOf { baseDestinationContent("settings") } }
        val catalogContent = remember { movableContentOf { baseDestinationContent("catalog") } }
        @Composable fun BaseDestination(target: String) {
            if (target == "settings") settingsContent() else catalogContent()
        }
        val showPlayer = destination == "player"
        playerVisibleState.targetState = showPlayer
        val baseDestination = if (settings || (showPlayer && playerFromSettings)) "settings" else "catalog"
        val motionAllowed = preferences.interfaceAnimations && playbackMotionAllowed()
        PlayerTransitionLayout(showPlayer, motionAllowed, playerDismissY, sharedElements = playerState.current?.isPodcast == false) { base ->
            Box(
                base.fillMaxSize()
                    .then(if (showPlayer || destination == "book-player") Modifier.clearAndSetSemantics {} else Modifier)
                    .drawWithContent {
                        if (!showPlayer || !playerVisibleState.isIdle || playerDismissY.floatValue > 0.5f) drawContent()
                    },
            ) {
                if (!motionAllowed) {
                    BaseDestination(baseDestination)
                } else {
                    AnimatedContent(baseDestination, transitionSpec = {
                        if (targetState == "settings" || initialState == "settings") {
                            (fadeIn(tween(180, easing = FastOutSlowInEasing)) + slideInHorizontally(tween(240, easing = FastOutSlowInEasing)) { if (targetState == "settings") it / 6 else -it / 12 }) togetherWith fadeOut(tween(120, easing = FastOutSlowInEasing))
                        } else fadeIn(tween(140, easing = FastOutSlowInEasing)) togetherWith fadeOut(tween(120, easing = FastOutSlowInEasing))
                    }, label = "app-destination") { currentDestination ->
                        BaseDestination(currentDestination)
                    }
                }
            }
            AnimatedVisibility(
                visible = destination == "book-player" && bookState.book != null,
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
                    // Keep the drag offset until the overlay has faded out.
                    DisposableEffect(Unit) { onDispose { playerSettle.value?.cancel(); playerDismissY.floatValue = 0f } }
                    PlayerScreen(vm, playerState, wide, landscape, landscapeWindow, rail, lyrics, queue, rotation,
                        onUpdateDrag = ::updatePlayerDrag,
                        onBack = ::collapsePlayer,
                        onDismiss = ::collapsePlayer,
                        onLyrics = { lyrics = !lyrics; queue = false }, onQueue = { queue = !queue }, onCast = { outputPicker = OutputPicker.Player },
                        onAlbum = { shownTrack?.let(::openTrackAlbum) },
                        onArtist = { name -> shownTrack?.let { openTrackArtist(it, name) } },
                        onInfo = { shownTrack?.let { trackInfoTarget = SongActionTarget(it, fromPlayer = true) } },
                        onAdd = { shownTrack?.let { actions = SongActionTarget(it, fromPlayer = true) } }, onSleep = { sleepDialog = true },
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
    feature?.let { route -> FeatureDialog(vm, route, featureTrack, featurePlaylist, albumId = featureAlbumId, dismiss = { feature = null; featureTrack = null; featurePlaylist = null; featureBatchId = null; featureAlbumId = null }, initialBatchId = featureBatchId, onOpenAction = ::openFeatureAction) }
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
        onEdit = { albumActions = null; featureAlbumId = album.id; feature = "album-edit" },
        onReview = { albumActions = null; featureAlbumId = album.id; feature = "management" },
        onRefresh = { albumActions = null; refreshAlbum = album.id },
    ) }
    lyricScanAlbum?.let { albumId -> FeatureDialog(vm, "lyric-scans", albumId = albumId, dismiss = { lyricScanAlbum = null }) }
    refreshAlbum?.let { albumId -> MetadataRefreshPrompt(vm, "album", albumId) { refreshAlbum = null } }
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
        TrackInfoSheet(vm, track, state, shownTrack,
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
    val albumQuery = CatalogQuery(tab = "library", kind = "tracks", title = album.title, collection = "albums", collectionId = album.id, sort = "title")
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
            if (accountState.account?.profile in listOf("owner", "librarian", "editor")) {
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

/** Rail keeps Discover at top; phone bottom bar centers Discover symmetrically across 5 destinations. */
@Composable
private fun railNavItems(): List<Triple<String, String, ImageVector>> = listOf(
    Triple("search", androidx.compose.ui.res.stringResource(R.string.nav_discover), Icons.Default.Explore),
    Triple("library", androidx.compose.ui.res.stringResource(R.string.nav_music), Icons.Default.LibraryMusic),
    Triple("podcast", androidx.compose.ui.res.stringResource(R.string.nav_radio), Icons.Default.Podcasts),
    Triple("books", androidx.compose.ui.res.stringResource(R.string.nav_books), Icons.AutoMirrored.Filled.MenuBook),
    Triple("assistant", androidx.compose.ui.res.stringResource(R.string.nav_assistant), Icons.Default.AutoAwesome),
    Triple("mine", androidx.compose.ui.res.stringResource(R.string.nav_mine), Icons.Default.Person),
)

@Composable
private fun bottomNavItems(): List<Triple<String, String, ImageVector>> = listOf(
    Triple("library", androidx.compose.ui.res.stringResource(R.string.nav_music), Icons.Default.LibraryMusic),
    Triple("podcast", androidx.compose.ui.res.stringResource(R.string.nav_radio), Icons.Default.Podcasts),
    Triple("search", androidx.compose.ui.res.stringResource(R.string.nav_discover), Icons.Default.Explore),
    Triple("books", androidx.compose.ui.res.stringResource(R.string.nav_books), Icons.AutoMirrored.Filled.MenuBook),
    Triple("mine", androidx.compose.ui.res.stringResource(R.string.nav_mine), Icons.Default.Person),
)

@Composable
private fun RailItems(state: MusicState, select: (String) -> Unit) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val hasAI = LocalAssistantModels.current.isNotEmpty()
    railNavItems().forEach { (id, label, icon) ->
        if (id == "assistant" && !hasAI) return@forEach
        NavigationRailItem(state.tab == id, { keyboard?.hide(); select(id) }, modifier = Modifier.testTag("nav-$id"), icon = { Icon(icon, label) }, label = { Text(label) })
    }
}
@Composable
private fun RowScope.BottomItems(state: MusicState, select: (String) -> Unit) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    bottomNavItems().forEach { (id, label, icon) ->
        NavigationBarItem(
            selected = state.tab == id,
            onClick = { keyboard?.hide(); select(id) },
            modifier = Modifier.testTag("nav-$id"),
            icon = { Icon(icon, label) },
            label = { Text(label, maxLines = 1, softWrap = false) },
        )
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
        val scrimColor = if (darkAppearance) Color.Black else Color(0xFF181614)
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
                        onClose = dismiss,
                        // Rows scroll to the sheet edge; only the end of the list clears the gesture bar.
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
    val fallback = painterResource(R.drawable.ic_wildstring)
    // The player swaps covers on track change; holding the last image avoids flashing the app logo in between.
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
        contentScale = contentScale, modifier = modifier.clip(RoundedCornerShape(10.dp)))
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
        else Modifier.semantics { selected = current }.combinedClickable(
            onClick = tactile(play),
            onLongClickLabel = select?.let { stringResource(R.string.track_select_multiple) },
            onLongClick = select,
        )
    val sameArtist = album && albumArtist != null && track.artists.singleOrNull() == albumArtist &&
        (track.artistCredit.isBlank() || track.artistCredit == albumArtist)
    val compact = !columns && sameArtist && track.unavailableReason == null && metric == null
    Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else size.rowDp.dp).testTag("catalog-item-$index")
        .background(if (current || checked == true) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent)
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
            Text(track.title, Modifier.testTag("track-title-$index"), color = if (!track.isAvailable) Muted else MaterialTheme.colorScheme.onSurface, fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium, style = MaterialTheme.typography.bodyLarge, fontSize = size.titleSp.sp, lineHeight = size.titleLineSp.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
            .then(if (selectionMode) Modifier else Modifier.combinedClickable(
                interactionSource = source, indication = ListFeedback(colors.onSurface),
                enabled = enabled, role = Role.Button, hapticFeedbackEnabled = false,
                onLongClickLabel = stringResource(R.string.track_actions_named, name),
                onLongClick = tactile(TactileKind.DragStart) { menu = true },
                onClick = tactile { activated = true; open() },
            ))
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

@Composable
private fun ArtistRoleChips(role: String, onRoleSelected: (String) -> Unit, modifier: Modifier = Modifier) {
    val activeChip = remember(role) { BringIntoViewRequester() }
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(
            "album_artist" to R.string.album_artists,
            "artist" to R.string.artists,
            "vocalist" to R.string.vocalists,
            "lyricist" to R.string.lyricists,
            "composer" to R.string.composers,
            "arranger" to R.string.arrangers,
        ).forEach { (key, label) ->
            val selected = role == key
            FilterChip(
                selected = selected,
                onClick = { onRoleSelected(key) },
                label = { Text(stringResource(label)) },
                modifier = Modifier.testTag("artist-role-$key")
                    .then(if (selected) Modifier.bringIntoViewRequester(activeChip) else Modifier),
            )
        }
    }
    LaunchedEffect(activeChip) {
        withFrameNanos { }
        activeChip.bringIntoView()
    }
}

@Composable
internal fun CatalogToolbar(state: MusicState, play: () -> Unit, sort: (String) -> Unit, reverse: () -> Unit, multi: () -> Unit,
    download: () -> Unit, edit: () -> Unit, order: () -> Unit, delete: () -> Unit,
    ask: (() -> Unit)? = null, clearMetadataFilter: () -> Unit = {}) {
    val filter = when {
        state.tagFilter != null -> stringResource(R.string.track_info_filter_tag, state.tagFilter)
        state.genreFilter != null -> stringResource(R.string.track_info_filter_genre, state.genreFilter)
        state.labelFilter != null -> stringResource(R.string.track_info_filter_label, state.labelFilter)
        else -> null
    }
    var more by remember { mutableStateOf(false) }
    val album = state.collection == "albums" || state.albumFilter != null
    val showMore = state.collection != null && !album
    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = CATALOG_TOOLBAR_HEIGHT).testTag("catalog-toolbar")) {
        // Measure the current labels with the actual font scale. Use one row
        // whenever all controls and the full count fit, including the rail gutter.
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        fun textWidth(text: String, style: androidx.compose.ui.text.TextStyle) = with(density) {
            measurer.measure(AnnotatedString(text), style = style, softWrap = false, maxLines = 1).size.width.toDp()
        }
        val playLabel = stringResource(when {
            state.collecting && state.preparingTrackId == null -> R.string.preparing
            state.total > MUSIC_QUEUE_LIMIT -> R.string.play_from_start
            else -> R.string.play_all
        })
        val countInHeader = album
        val countLabel = if (countInHeader) "" else stringResource(R.string.track_count, state.total)
        val sortContext = catalogSortContext(state.kind, state.collection, state.albumFilter)
        val sortLabel = sortContext?.let { stringResource(catalogSortLabel(state.sort, it)) }
        val requiredWidth = maxOf(64.dp, textWidth(playLabel, MaterialTheme.typography.labelLarge) + 50.dp) +
            textWidth(countLabel, MaterialTheme.typography.labelMedium) + (if (album) textWidth(stringResource(R.string.info_download), MaterialTheme.typography.labelLarge) + 54.dp else if (showMore) 64.dp else 16.dp) +
            (if (ask != null) 48.dp else 0.dp) +
            (if (state.collection != "playlists" && sortLabel != null) maxOf(64.dp, textWidth(sortLabel, MaterialTheme.typography.labelLarge) + 36.dp) else 0.dp)
        val stacked = maxWidth < requiredWidth
        val playback: @Composable RowScope.() -> Unit = {
            FilledTonalButton(play, Modifier.testTag("catalog-play-all"), enabled = state.total > 0 && !state.collecting, contentPadding = PaddingValues(horizontal = 14.dp)) {
                Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                Text(playLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            if (countInHeader) Spacer(Modifier.weight(1f))
            else Text(countLabel, Modifier.padding(start = 8.dp).weight(1f).testTag("catalog-count"),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), color = Muted, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
        val actions: @Composable RowScope.() -> Unit = {
            if (state.collection != "playlists") CatalogSortControls(state, sort, reverse, if (stacked) Modifier.weight(1f) else Modifier)
            ask?.let { open ->
                IconButton(open, Modifier.testTag("catalog-ask-assistant")) {
                    Icon(Icons.Default.AutoAwesome, stringResource(R.string.ask_assistant))
                }
            }
            if (album) {
                TextButton(onClick = download, enabled = state.total > 0 && !state.collecting,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("album-download")) {
                    Icon(Icons.Default.Download, null, Modifier.size(18.dp))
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
            if (stacked) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = playback)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = actions)
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                playback(); actions()
            }
        }
    }
}
@Composable
private fun PlayerScreen(vm: MusicViewModel, state: MusicState, wide: Boolean, landscape: Boolean, landscapeWindow: Boolean, tabletWindow: Boolean, lyrics: Boolean, queue: Boolean, rotation: PlaybackRotation,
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
    val spinning = state.playing && !state.buffering && state.playbackError == null && !artworkPreview
    val thresholdTick = { feedback(TactileKind.Tap) }
    // A phone propped on a stand reads landscape on the accelerometer even with auto-rotate off.
    val context = LocalContext.current
    val canPrompt = LocalAndroidLayoutMode.current == AndroidLayoutMode.Phone && !wide && !landscape && preferences.playbackStyle == "cassette"
    val dock = remember { LandscapeDock() }
    var heldLandscape by remember { mutableStateOf(false) }
    var landscapePrompt by remember { mutableStateOf(false) }
    DisposableEffect(canPrompt) {
        val manager = context.getSystemService(android.content.Context.SENSOR_SERVICE) as android.hardware.SensorManager
        val sensor = manager.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)
        val listener = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(event: android.hardware.SensorEvent) {
                heldLandscape = dock.update(event.values[0], event.values[1], event.values[2])
            }
            override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) = Unit
        }
        if (canPrompt && sensor != null) manager.registerListener(listener, sensor, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
        onDispose { manager.unregisterListener(listener); dock.stop(); heldLandscape = false }
    }
    LaunchedEffect(heldLandscape, canPrompt) {
        landscapePrompt = false
        if (heldLandscape && canPrompt && dock.armed) {
            delay(4_000)
            dock.prompted()
            landscapePrompt = true
            delay(10_000)
            landscapePrompt = false
        }
    }
    Box(playerModifier) {
    if (preferences.playbackStyle == "vinyl") {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
    } else {
        ArtworkBackdrop(vm, track, fluidCover = preferences.playbackStyle == "cover",
            playing = spinning && preferences.interfaceAnimations)
    }
    // The cassette deck in landscape moves the top actions to a side rail and gives that height to the cassette.
    val deckLayout = landscapeWindow && preferences.playbackStyle == "cassette"
    Column(Modifier.testTag(if (wide) "player-tablet" else if (landscape) "player-landscape" else "player-phone")
        .fillMaxSize()
        // The landscape deck is full-bleed like a fullscreen video: it draws behind the cutout and keeps only its content clear of it.
        .then(if (deckLayout) Modifier else Modifier.safeDrawingPadding().padding(horizontal = if (wide) 24.dp else 20.dp))) {
        val split = wide && preferences.playbackStyle != "cassette"
        val header: @Composable () -> Unit = {
            PlayerColumnHeader(
                modifier = Modifier.testTag("music-player-header").dismissPlayerSwipe(true, onDismiss, onUpdateDrag, thresholdTick),
                navigation = {
                    PlayerCollapseButton(onBack)
                    CastHeaderButton(vm, onCast)
                },
            ) {
                IconButton(tactile(onSleep), Modifier.testTag("music-sleep-timer").semantics { selected = sleepActive }) {
                    Icon(Icons.Default.Bedtime, stringResource(R.string.sleep_timer), tint = if (sleepActive) Accent else Muted)
                }
                PlayerInfoButton(onInfo)
                PlayerMoreButton(onAdd)
            }
        }
        if (!deckLayout && !split) header()
        val openQueueOnSwipeUp = { if (!queue) onQueue() }
        if (deckLayout) CassetteDeckScreen(vm, track, state, spinning, rotation, queue, lyrics, sleepActive, tabletWindow,
            stageGestures = Modifier
                .pointerInput(onLyrics, onQueue, showArtwork, queue, tabletWindow) { detectTapGestures(onLongPress = { if (!queue) showArtwork() }, onTap = { if (tabletWindow) { if (queue) onQueue() } else onLyrics() }) }
                .dismissPlayerSwipe(!queue && !lyrics, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp)
                .trackSwipeGestures(!queue && !lyrics,
                    onPrevious = { feedback(TactileKind.Tap); vm.previous() },
                    onNext = { feedback(TactileKind.Tap); vm.next() }),
            onBack = { if (vm.playerLandscape.value) vm.playerLandscape.value = false else onBack() },
            onLyrics = onLyrics, onQueue = onQueue, onCast = onCast, onSleep = onSleep, onInfo = onInfo, onMore = onAdd, onAlbum = onAlbum, onArtist = onArtist, onArtwork = showArtwork)
        else if (landscape) Row(Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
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
                    else -> PlaybackVisual(vm, track, preferences.playbackStyle, spinning, true, state.duration, rotation,
                        Modifier.size(minOf(maxWidth, maxHeight)), showArtwork, onLyrics)
                }
            }
            Column(Modifier.weight(1.15f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
                    PlaybackControls(vm, state, onQueue, onCast, onAlbum, onArtist, compact = true, queueOpen = queue)
            }
        } else if (split) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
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
                    BoxWithConstraints(
                        Modifier.weight(1f).widthIn(max = PlayerColumnMaxWidth).fillMaxWidth().testTag("player-visual-stage-tablet")
                            .dismissPlayerSwipe(!lyrics && !queue, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp)
                            .trackSwipeGestures(
                                !lyrics && !queue,
                                onPrevious = { feedback(TactileKind.Tap); vm.previous() },
                                onNext = { feedback(TactileKind.Tap); vm.next() },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        val visualSize = minOf(maxWidth, maxHeight)
                        PlaybackVisual(
                            vm, track, preferences.playbackStyle, spinning, true, state.duration, rotation,
                            Modifier.size(visualSize), showArtwork,
                        ) { if (queue) onQueue() }
                    }
                    Spacer(Modifier.height(10.dp))
                    PlaybackControls(
                        vm, state, onQueue, onCast, onAlbum, onArtist,
                        queueOpen = queue,
                        modifier = Modifier.widthIn(max = PlayerColumnMaxWidth).dismissPlayerSwipe(true, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp),
                    )
                }
                val rightLyricsMotion = preferences.interfaceAnimations && playbackMotionAllowed()
                val rightLyricsAlpha by animateFloatAsState(
                    targetValue = if (queue) 0f else 1f,
                    animationSpec = if (rightLyricsMotion) tween(180, easing = FastOutSlowInEasing) else snap(),
                    label = "player-split-lyrics-alpha",
                )
                Column(
                    Modifier.weight(1.25f).fillMaxHeight().padding(top = 12.dp, bottom = 12.dp)
                        .graphicsLayer { alpha = if (rightLyricsMotion) rightLyricsAlpha else if (queue) 0f else 1f }
                        .then(if (queue) Modifier.clearAndSetSemantics {} else Modifier),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    LyricsPanel(vm, state, Modifier.weight(1f).fillMaxWidth(), onArtwork = showArtwork)
                }
            }
        } else {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().testTag("player-visual-stage")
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
                    else if (preferences.playbackStyle == "cassette") {
                        // A landscape cassette leaves vertical room in portrait: pin it high and give lyrics the rest.
                        // The layout must not depend on lyric state, or the cassette jumps on every track change.
                        Column(Modifier.fillMaxSize().padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            CassetteStage(vm, track, spinning, state.duration, rotation, visualSize, showArtwork, onLyrics)
                            LyricPreview(vm, track.id, state.lyrics, state.lyricsLoading, Modifier.weight(1f).fillMaxWidth().padding(top = 24.dp, bottom = 8.dp))
                        }
                    } else PlaybackVisual(vm, track, preferences.playbackStyle, spinning, true, state.duration, rotation,
                        Modifier.size(visualSize), showArtwork, onLyrics)
                }
            }
            PlaybackControls(vm, state, onQueue, onCast, onAlbum, onArtist, queueOpen = queue,
                modifier = Modifier.align(Alignment.CenterHorizontally).widthIn(max = 400.dp).dismissPlayerSwipe(true, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp))
        }
    }
    AnimatedVisibility(landscapePrompt, Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 4.dp), enter = fadeIn(), exit = fadeOut()) {
        Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.testTag("landscape-prompt")) {
            Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.player_landscape_prompt), style = MaterialTheme.typography.bodySmall)
                TextButton({ landscapePrompt = false; vm.playerLandscape.value = true }) { Text(stringResource(R.string.player_landscape_prompt_action)) }
            }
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
private fun PlaybackModeButton(vm: MusicViewModel, state: MusicState) {
    val modeIcon = if (state.shuffle) Icons.Default.Shuffle else if (state.repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat
    IconButton(tactile(vm::cycleMode), Modifier.semantics { selected = state.shuffle || state.repeatMode != Player.REPEAT_MODE_OFF }) {
        Icon(modeIcon, stringResource(R.string.play_mode_change), tint = if (state.shuffle || state.repeatMode != Player.REPEAT_MODE_OFF) Accent else Muted)
    }
}

@Composable
private fun PlaybackControls(vm: MusicViewModel, state: MusicState, onQueue: () -> Unit, onCast: () -> Unit, onAlbum: () -> Unit,
    onArtist: (String) -> Unit = {}, compact: Boolean = false, queueOpen: Boolean = false, modifier: Modifier = Modifier) {
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val castingMusic = castState.isCasting && state.current?.isPodcast != true
    val effectiveDuration = if (castingMusic) castState.activeState?.durationMs?.takeIf { it > 0L } ?: state.duration else state.duration
    val remotePosition = if (castingMusic) castState.activeState?.positionMs else null
    Column(modifier.fillMaxWidth()) {
        PlaybackHeader(vm, state, onAlbum, onArtist, compact, castState = castState, onCast = onCast)
        Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
        PlaybackSeekSection(vm, effectiveDuration, remotePositionMs = remotePosition)
        PlaybackTransport(vm, state, onQueue, compact, queueOpen, castState = castState)
    }
}

/** Title, favorite, artists, album and quality badge. */
@Composable
private fun PlaybackHeader(vm: MusicViewModel, state: MusicState, onAlbum: () -> Unit, onArtist: (String) -> Unit, compact: Boolean, showQuality: Boolean = true, showFavorite: Boolean = true, castState: com.wildstring.app.cast.CastUiState? = null, onCast: (() -> Unit)? = null) {
    val track = state.current
    if (track == null) {
        Text(stringResource(R.string.cast_remote_playback), style = MaterialTheme.typography.titleLarge)
        return
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(track.title, fontFamily = FontFamily.Serif, fontSize = if (compact) 20.sp else 23.sp, fontWeight = FontWeight.Medium, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(end = 8.dp).playerElement("title"))
            if (showFavorite) FavoriteControl(track.loved, track.id in state.pendingFavorites, tactile { vm.favorite(track) })
        }
        Spacer(Modifier.height(if (compact) 2.dp else 4.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Layout(
                modifier = Modifier.weight(1f, fill = false),
                content = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (track.artists.isEmpty()) {
                            Text(stringResource(R.string.unknown_artist), color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        } else {
                            track.artists.forEachIndexed { index, name ->
                                if (index > 0) Text(" / ", color = Muted, fontSize = 13.sp, maxLines = 1)
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable(role = Role.Button) { onArtist(name) }
                                        .padding(vertical = 2.dp)
                                        .testTag("player-artist-$name"),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(name, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    Text(" · ", color = Muted, fontSize = 13.sp, maxLines = 1)
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .clickable(role = Role.Button) { onAlbum() }
                            .padding(vertical = 2.dp)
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
            if (showQuality && state.playbackQuality.isNotBlank()) {
                var qualityDialog by remember { mutableStateOf(false) }
                val feedback = tactile {}
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f),
                    modifier = Modifier.clickable { feedback(); qualityDialog = true }
                ) {
                    Text(state.playbackQuality, color = Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp).testTag("playback-quality"))
                }
                if (qualityDialog) {
                    val preferences by vm.settings.state.collectAsStateWithLifecycle()
                    val choices = listOf(0 to stringResource(R.string.quality_original), 128 to "AAC · 128 kbps", 192 to "AAC · 192 kbps", 256 to "AAC · 256 kbps", 320 to "AAC · 320 kbps")
                    val format = track.format.uppercase().ifBlank { "MP3" }
                    AlertDialog(
                        onDismissRequest = { qualityDialog = false },
                        title = { Text(stringResource(R.string.settings_quality)) },
                        text = {
                            Column {
                                Text(
                                    stringResource(R.string.current_source, format),
                                    Modifier.padding(bottom = 12.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Muted
                                )
                                choices.forEach { (rate, label) ->
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .selectable(preferences.aacBitrate == rate, role = Role.RadioButton, onClick = {
                                                feedback()
                                                vm.settings.quality(rate)
                                                qualityDialog = false
                                            })
                                            .padding(vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        RadioButton(selected = preferences.aacBitrate == rate, onClick = null)
                                        Text(label, Modifier.padding(start = 16.dp))
                                    }
                                }
                            }
                        },
                        confirmButton = { TextButton({ qualityDialog = false }) { Text(stringResource(R.string.close)) } }
                    )
                }
            }
        }
        val activeCast = castState?.takeIf { it.isCasting && !track.isPodcast }?.activeTarget
        if (activeCast != null) {
            Spacer(Modifier.height(4.dp))
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .testTag("player-cast-chip")
                    .clickable(enabled = onCast != null) { onCast?.invoke() },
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
private fun PlaybackTransport(vm: MusicViewModel, state: MusicState, onQueue: () -> Unit, compact: Boolean, queueOpen: Boolean = false, castState: com.wildstring.app.cast.CastUiState? = null) {
    val casting = castState?.isCasting == true && state.current?.isPodcast != true
    val effectivePlaying = if (casting) castState.activeState?.state in setOf("playing", "buffering") else state.playing
    val effectiveBuffering = if (casting) castState.activeState?.state == "buffering" || castState.busy else state.buffering
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 4.dp else 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            PlaybackModeButton(vm, state)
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
internal fun PlaybackSeekSection(vm: MusicViewModel, duration: Long, inline: Boolean = false, remotePositionMs: Long? = null) {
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
    if (inline) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        timeStyle(elapsed); slider(Modifier.weight(1f)); timeStyle(total)
    } else {
        slider(Modifier)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { timeStyle(elapsed); timeStyle(total) }
    }
}

/**
 * Landscape cassette player that fills the screen: cassette, one-line progress and a row of deck keys on the left,
 * with title and lyrics on the right. The shared queue opens above the player.
 */
@Composable
private fun CassetteDeckScreen(vm: MusicViewModel, track: Track, state: MusicState, playing: Boolean, rotation: PlaybackRotation,
    queue: Boolean, lyrics: Boolean, sleepActive: Boolean, tabletWindow: Boolean, stageGestures: Modifier,
    onBack: () -> Unit, onLyrics: () -> Unit, onQueue: () -> Unit, onCast: () -> Unit, onSleep: () -> Unit, onInfo: () -> Unit, onMore: () -> Unit,
    onAlbum: () -> Unit, onArtist: (String) -> Unit, onArtwork: () -> Unit) {
    val dark = LocalDarkAppearance.current
    val immersive by vm.playerLandscape.collectAsStateWithLifecycle()
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val castingMusic = castState.isCasting && !track.isPodcast
    val deckPlaying = if (castingMusic) castState.activeState?.state in setOf("playing", "buffering") else playing
    val deckDuration = if (castingMusic) castState.activeState?.durationMs?.takeIf { it > 0L } ?: state.duration else state.duration
    val deckRemotePos = if (castingMusic) castState.activeState?.positionMs else null
    Box(Modifier.fillMaxSize().testTag("cassette-deck")
        .background(Brush.verticalGradient(if (dark) listOf(Color(0xFF2B2822), Color(0xFF211F1A)) else listOf(Color(0xFFE9E6DA), Color(0xFFDAD6C7))))) {
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(if (immersive) WindowInsets.displayCutout else WindowInsets.safeDrawing)) {
        val pad = 18.dp
        val gap = 24.dp
        val widthLimit = ((minOf(maxWidth, 1120.dp) - pad * 2 - gap) * .58f).coerceAtLeast(0.dp)
        val wrapKeys = widthLimit < 318.dp
        // Reserve the progress bar and keys before sizing the cassette so short windows stay usable.
        val side = minOf(480.dp, widthLimit, (maxHeight - pad * 2 - if (wrapKeys) 172.dp else 112.dp) / .62f).coerceAtLeast(0.dp)
        val leftWidth = minOf(widthLimit, maxOf(side, if (wrapKeys) 156.dp else 318.dp))
        Row(Modifier.fillMaxHeight().widthIn(max = 1120.dp).fillMaxWidth().align(Alignment.Center).padding(pad), horizontalArrangement = Arrangement.spacedBy(gap)) {
            Column(Modifier.width(leftWidth).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Box(stageGestures.size(side, side * .62f).testTag("player-visual-stage")) {
                    CassetteStage(vm, track, deckPlaying, deckDuration, rotation, side, onArtwork, onLyrics)
                }
                Spacer(Modifier.height(4.dp))
                PlaybackSeekSection(vm, deckDuration, inline = true, remotePositionMs = deckRemotePos)
                Spacer(Modifier.height(6.dp))
                DeckKeys(vm, track, state, queue, sleepActive, wrapKeys, onQueue, onSleep, castState = castState)
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    CastHeaderButton(vm, onCast)
                    PlaybackModeButton(vm, state)
                    PlayerInfoButton(onInfo)
                    PlayerMoreButton(onMore)
                    PlayerCollapseButton(onBack)
                }
                PlaybackHeader(vm, state, onAlbum, onArtist, compact = true, showQuality = false, showFavorite = false, castState = castState, onCast = onCast)
                Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp).testTag("cassette-deck-lyrics")) {
                    if (lyrics || (tabletWindow && (state.lyricsLoading || state.lyricsError != null || state.lyrics.lines.isNotEmpty()))) {
                        LyricsPanel(vm, state, Modifier.fillMaxSize(), if (tabletWindow) ({}) else onLyrics, onArtwork)
                    } else LyricPreview(vm, track.id, state.lyrics, state.lyricsLoading, Modifier.fillMaxSize(), alignStart = true)
                }
            }
        }
    }
    }
}

private val FavoriteRed = Color(0xFFE5534B)

/** Previous, play/pause, next, queue, favorite and sleep timer; state shows in the icon (pause glyph, accent queue/sleep, red heart). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeckKeys(vm: MusicViewModel, track: Track, state: MusicState, queueOpen: Boolean, sleepActive: Boolean, wrap: Boolean, onQueue: () -> Unit, onSleep: () -> Unit, castState: com.wildstring.app.cast.CastUiState? = null) {
    val pending = track.id in state.pendingFavorites
    val favorite = tactile { if (!pending) vm.favorite(track) }
    val casting = castState?.isCasting == true && !track.isPodcast
    val effectivePlaying = if (casting) castState.activeState?.state in setOf("playing", "buffering") else state.playing
    val effectiveBuffering = if (casting) castState.activeState?.state == "buffering" || castState.busy else state.buffering
    Column(Modifier.fillMaxWidth()) {
        FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (wrap) 3 else 6, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val key = Modifier.weight(1f).height(54.dp)
            DeckKey(stringResource(R.string.previous_track), key, onClick = tactile(vm::previous)) { Icon(Icons.Default.SkipPrevious, null) }
            DeckKey(stringResource(if (effectivePlaying) R.string.pause else R.string.play), key, enabled = castState?.waitingForDirectStart != true, onClick = tactile(vm::toggle)) {
                if (castState?.waitingForDirectStart == true || delayed(effectiveBuffering, 300)) CircularProgressIndicator(Modifier.size(30.dp), color = Accent.copy(alpha = .7f), strokeWidth = 2.dp)
                Icon(if (effectivePlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null, Modifier.size(28.dp))
            }
            DeckKey(stringResource(R.string.next_track), key, onClick = tactile(vm::next)) { Icon(Icons.Default.SkipNext, null) }
            DeckKey(stringResource(R.string.play_queue), key, active = queueOpen, onClick = tactile(onQueue)) { Icon(Icons.AutoMirrored.Filled.QueueMusic, null, tint = if (queueOpen) Accent else LocalContentColor.current) }
            DeckKey(stringResource(if (track.loved) R.string.favorite_remove else R.string.favorite_add), key, active = track.loved, onClick = favorite) {
                Icon(if (track.loved) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null, tint = if (track.loved) FavoriteRed else LocalContentColor.current)
            }
            DeckKey(stringResource(R.string.sleep_timer), key, active = sleepActive, onClick = tactile(onSleep)) {
                Icon(Icons.Default.Bedtime, null, tint = if (sleepActive) Accent else Muted)
            }
        }
        state.playbackError?.let { ErrorMessage(it) { vm.toggle() } }
    }
}

/** A raised key: it travels down 3dp while pressed and springs back; state is shown by the icon, not by latching. The travel is a transform, so reduced motion only shortens it. */
@Composable
private fun DeckKey(label: String, modifier: Modifier, active: Boolean? = null, enabled: Boolean = true, onClick: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    val dark = LocalDarkAppearance.current
    val source = remember { MutableInteractionSource() }
    val held by source.collectIsPressedAsState()
    val down = held
    val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
    val targetTravel = if (down) 3.dp else 0.dp
    val animatedTravel by animateDpAsState(
        targetValue = targetTravel,
        animationSpec = if (down) tween(90) else MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "deck-key",
    )
    val travel = if (motionAllowed) animatedTravel else targetTravel
    val top = if (dark) Color(0xFF3B372F) else Color(0xFFF6F3ED)
    val bottom = if (dark) Color(0xFF2A2722) else Color(0xFFD8D4C5)
    val shape = RoundedCornerShape(9.dp)
    Box(modifier) {
        // The well the key travels in, visible below it as it goes down.
        Box(Modifier.matchParentSize().padding(top = 3.dp).clip(shape).background(Color.Black.copy(alpha = if (dark) .55f else .28f)))
        Box(Modifier.fillMaxSize().padding(bottom = 3.dp).graphicsLayer { translationY = travel.toPx() }.clip(shape)
            .background(Brush.verticalGradient(if (down) listOf(bottom, top) else listOf(top, bottom)))
            .border(.75.dp, Color.White.copy(alpha = if (dark) .10f else .55f), shape)
            .clickable(source, null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label; if (active != null) selected = active },
            contentAlignment = Alignment.Center, content = content)
    }
}

/** Cassette body is 62% as tall as it is wide; crop the square visual canvas so only the body takes space. */
@Composable
private fun CassetteStage(vm: MusicViewModel, track: Track, playing: Boolean, duration: Long, rotation: PlaybackRotation,
    side: Dp, onArtwork: () -> Unit, onLyrics: () -> Unit) {
    Box(Modifier.size(side, side * .62f).clipToBounds()) {
        // requiredSize content larger than the parent is centered, which already shows the middle 62%.
        PlaybackVisual(vm, track, "cassette", playing, true, duration, rotation, Modifier.requiredSize(side), onArtwork, onLyrics)
    }
}

/**
 * Fixed-height lyric area under the cassette. Loading, synced, and empty states share one frame so the
 * cassette, title and controls never move when lyrics arrive or are missing.
 */
@Composable
private fun LyricPreview(vm: MusicViewModel, trackId: String, lyrics: Lyrics, loading: Boolean, modifier: Modifier = Modifier, alignStart: Boolean = false) {
    // One random verse per track; the deck shows every verse once before any repeats, so the rotation is not noticeable.
    val verseCount = stringArrayResource(R.array.freedom_verses).size
    val deck = remember(verseCount) { VerseDeck(verseCount) }
    var verse by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(trackId) { verse = deck.next() }
    val lines = remember(lyrics) { lyrics.lines.filter { it.timeMs != null && it.text.isNotBlank() } }
    val motion = LocalWaveformMotion.current && playbackMotionAllowed()
    val phase = when { lines.isNotEmpty() -> 2; loading -> 0; else -> 1 }
    val previewContent: @Composable (Int) -> Unit = { current ->
        when (current) {
            0 -> LyricSkeletonBars()
            1 -> FreedomVerse(verse, motion, alignStart)
            else -> SyncedLyricLines(vm, lines, alignStart)
        }
    }
    if (!motion) {
        Box(modifier.clipToBounds()) { previewContent(phase) }
    } else {
        Crossfade(phase, modifier.clipToBounds(), animationSpec = tween(220), label = "lyric-preview", content = previewContent)
    }
}

@Composable
private fun SyncedLyricLines(vm: MusicViewModel, lines: List<LyricLine>, alignStart: Boolean) {
    val position by vm.position.collectAsStateWithLifecycle()
    val index by remember(lines) { derivedStateOf { lines.indexOfLast { (it.timeMs ?: 0) <= position }.coerceAtLeast(0) } }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = if (alignStart) Alignment.TopStart else Alignment.Center) {
        val capacity = (maxHeight / 34.dp).toInt().coerceAtLeast(1)
        val before = if (capacity >= 4) 1 else 0
        val from = (index - before).coerceAtLeast(0)
        Column(Modifier.fillMaxWidth(), horizontalAlignment = if (alignStart) Alignment.Start else Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (i in from until minOf(lines.size, from + capacity)) {
                val current = i == index
                Text(lines[i].text, Modifier.fillMaxWidth(), fontFamily = if (current) FontFamily.Serif else FontFamily.Default,
                    fontSize = if (current) 18.sp else 14.sp, textAlign = if (alignStart) TextAlign.Start else TextAlign.Center, maxLines = if (current) 2 else 1,
                    overflow = TextOverflow.Ellipsis, color = if (current) LocalContentColor.current else Muted.copy(alpha = if (i < index) .55f else .85f))
            }
        }
    }
}

/** Faint bars in the lyric rows' positions while lyrics load. */
@Composable
private fun LyricSkeletonBars() {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterVertically)) {
        listOf(.46f, .62f, .38f).forEach { fraction ->
            Box(Modifier.fillMaxWidth(fraction).height(14.dp).clip(RoundedCornerShape(7.dp)).background(Muted.copy(alpha = .14f)))
        }
    }
}

/** No lyrics: say so quietly, then one short public-domain verse about freedom with its attribution on its own line. */
@Composable
private fun FreedomVerse(index: Int, motion: Boolean, alignStart: Boolean) {
    val verses = stringArrayResource(R.array.freedom_verses)
    val horizontal = if (alignStart) Alignment.Start else Alignment.CenterHorizontally
    val textAlign = if (alignStart) TextAlign.Start else TextAlign.Center
    BoxWithConstraints(Modifier.fillMaxSize().testTag("lyrics-empty-verse"), contentAlignment = if (alignStart) Alignment.TopStart else Alignment.Center) {
        val compact = maxHeight < 150.dp
        Column(Modifier.fillMaxWidth(), horizontalAlignment = horizontal) {
            Text(stringResource(R.string.no_lyrics), Modifier.fillMaxWidth(), color = Muted, fontSize = 13.sp, textAlign = textAlign)
            Spacer(Modifier.height(if (compact) 10.dp else 20.dp))
            val verseContent: @Composable (Int) -> Unit = { i ->
                val parts = verses[i].lines()
                Column(Modifier.fillMaxWidth(), horizontalAlignment = horizontal) {
                    Text(parts.dropLast(1).joinToString("\n"), Modifier.fillMaxWidth(), fontFamily = FontFamily.Serif, fontSize = if (compact) 15.sp else 17.sp,
                        lineHeight = if (compact) 22.sp else 28.sp, textAlign = textAlign, color = LocalContentColor.current.copy(alpha = .78f))
                    if (!compact) Text(parts.last(), Modifier.fillMaxWidth().padding(top = 8.dp), fontSize = 12.sp, textAlign = textAlign, color = Muted)
                }
            }
            if (!motion) {
                Box(Modifier.fillMaxWidth()) { verseContent(index % verses.size) }
            } else {
                Crossfade(index % verses.size, Modifier.fillMaxWidth(), animationSpec = tween(400), label = "freedom-verse", content = verseContent)
            }
        }
    }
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
            state.lyricsError != null -> Text(state.lyricsError, color = Muted)
            state.lyrics.lines.isEmpty() -> Text(stringResource(R.string.no_lyrics), color = Muted)
            else -> LyricViewport(state.lyrics, position, vm::seek, onBlank, Modifier.fillMaxSize(), onArtwork,
                followDelayMs = preferences.lyricFollowSeconds * 1_000L, playing = state.playing,
                lyricSize = preferences.lyricSize)
        }
    }
}

@Composable
internal fun ErrorMessage(message: String, retry: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { androidx.compose.foundation.text.selection.SelectionContainer(Modifier.weight(1f)) { Text(message, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }; TextButton(retry) { Text(stringResource(R.string.retry)) } }
}
@Composable
private fun NameDialog(title: String, initial: String, dismiss: () -> Unit, save: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { OutlinedTextField(name, { name = it.take(100) }, label = { Text(stringResource(R.string.playlist_name)) }, singleLine = true) },
        confirmButton = { TextButton({ save(name.trim()) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } }, dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } })
}

internal fun showBookMiniPlayer(state: MusicState, bookPlaying: Boolean): Boolean =
    (state.bookBarActive || state.current == null) && (bookPlaying || (!state.playing && !state.buffering))
